package io.campusflow.maintenance;

import static io.campusflow.maintenance.EscalationPreparation.*;
import static io.campusflow.maintenance.EscalationScan.*;
import static io.campusflow.maintenance.Lifecycle.Action.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
class EscalationTest {
    static EmbeddedPostgres pg;
    static final UUID OWNER = UUID.randomUUID(), WORKER = UUID.randomUUID(), MANAGER = UUID.randomUUID();
    static final UUID DEPT = UUID.randomUUID(), ROOM = UUID.randomUUID(), SYSTEM = UUID.randomUUID();
    // Short, distinct limits belong only to this isolated test process.
    static final Limits SHORT = new Limits(Duration.ofNanos(1), Duration.ofNanos(2),
            Duration.ofNanos(3), Duration.ofNanos(4));
    static final Duration DAY = Duration.ofDays(1);

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry r) throws IOException {
        pg = EmbeddedPostgres.builder().setPort(0).setServerConfig("listen_addresses","127.0.0.1").start();
        r.add("spring.datasource.url", () -> pg.getJdbcUrl("postgres","postgres"));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "");
        r.add("maintenance.d-url", () -> "http://127.0.0.1:1");
        r.add("maintenance.service-key", () -> UUID.randomUUID().toString());
        r.add("maintenance.audit-enabled", () -> false);
        r.add("m3.integration", () -> false);
    }

    @TestConfiguration static class TestEligibility {
        @Bean @Primary AssigneeEligibility eligibility() {
            return r -> new AssigneeEligibility.Decision(r.assigneeId(), r.roomId(), r.departmentId(),
                    WORKER.equals(r.assigneeId()) && DEPT.equals(r.departmentId()), null);
        }
    }

    @AfterAll static void close() throws IOException { pg.close(); }

    @Autowired JdbcTemplate db;
    @Autowired Orders orders;
    @Autowired Dispatch dispatch;
    @Autowired Lifecycle lifecycle;
    @Autowired ObjectMapper mapper;
    @Autowired EscalationScan scan;
    @Autowired EscalationPreparation pending;
    @Autowired WorkOrderHistory history;

    @BeforeEach void clearTestDatabase() { db.execute("truncate dispatch_results, work_orders cascade"); }

    UUID create() throws IOException {
        String response = orders.create(new DClient.Actor(OWNER, DEPT, false, false),
                new DClient.Room(ROOM, DEPT, 1), UUID.randomUUID().toString(),
                new Orders.Input(ROOM, "LIGHTING", "light broken"));
        return UUID.fromString(mapper.readTree(response).required("id").asText());
    }

    void assign(UUID id) {
        dispatch.assign(new DClient.Actor(MANAGER, DEPT, false, true), id, "assign-" + id, new Dispatch.Input(WORKER, 1L));
    }

    void move(UUID id, Lifecycle.Action action, long version) {
        lifecycle.execute(action.acceptance ? OWNER : WORKER, id, action, "step-" + version,
                new Lifecycle.Input(version, "test step"));
    }

    Candidate current(UUID id, String status, long version, Duration limit) {
        var batch = scan.page(null, 1, SHORT);
        var entry = history.forOrder(id).getLast();
        assertThat(batch.invalidHistory()).isEmpty();
        assertThat(batch.nextAfter()).isNull();
        assertThat(batch.due()).containsExactly(new Candidate(new Round(id, status, entry.id()), version, DEPT,
                ROOM, entry.occurredAt(), entry.occurredAt().plus(limit)));
        return batch.due().getFirst();
    }

    @Test void boundaryAndInvalidLimits() {
        var start = Instant.parse("2026-12-23T16:00:00Z");
        assertThat(isDue(start, start.minusSeconds(1), DAY)).isFalse();
        assertThat(isDue(start, start.plus(DAY).minusNanos(1), DAY)).isFalse();
        assertThat(isDue(start, start.plus(DAY), DAY)).isTrue();
        assertThat(isDue(start, start.plus(DAY).plusNanos(1), DAY)).isTrue();
        assertThatThrownBy(() -> new Limits(DAY, Duration.ZERO, DAY, DAY)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Limits(DAY, DAY, DAY, DAY.negated())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scan.page(null, 0, SHORT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scan.page(null, 501, SHORT)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void lifecycleStartsNewRoundsWithoutChangingTheOrder() throws Exception {
        UUID id = create();
        current(id, "PENDING_DISPATCH", 1, SHORT.dispatch());
        assign(id);
        current(id, "ASSIGNED", 2, SHORT.start());
        move(id, START, 2);
        var first = current(id, "IN_PROGRESS", 3, SHORT.repair());
        move(id, COMPLETE, 3);
        var acceptance = current(id, "PENDING_ACCEPTANCE", 4, SHORT.acceptance());
        move(id, REJECT, 4);
        var rework = current(id, "IN_PROGRESS", 5, SHORT.repair());
        assertThat(rework.round()).isNotEqualTo(first.round());
        assertThat(rework.startedAt()).isAfter(acceptance.startedAt());
        assertThat(scan.stillDue(first, SHORT)).isFalse();
        move(id, COMPLETE, 5);
        var again = current(id, "PENDING_ACCEPTANCE", 6, SHORT.acceptance());
        assertThat(again.round()).isNotEqualTo(acceptance.round());
        assertThat(again.startedAt()).isAfter(rework.startedAt());
        assertThat(scan.page(null, 10, new Limits(SHORT.dispatch(), SHORT.start(), SHORT.repair(), DAY)).due()).isEmpty();
        move(id, PASS, 6);
        assertThat(scan.page(null, 10, SHORT)).isEqualTo(new Batch(List.of(), List.of(), null));
        assertThat(scan.stillDue(again, SHORT)).isFalse();
        assertThat(history.forOrder(id)).hasSize(7);
        assertThat(db.queryForObject("select version from work_orders", Long.class)).isEqualTo(7);
        assertThat(db.queryForObject("select status from work_orders", String.class)).isEqualTo("COMPLETED");
        assertThat(db.queryForObject("select count(*) from maintenance_intents", Long.class)).isEqualTo(2);
    }

    @Test void rescanPreservesRoundAcrossNewScannerAndNonTransitionUpdates() throws Exception {
        UUID id = create();
        var expected = current(id, "PENDING_DISPATCH", 1, SHORT.dispatch());
        db.update("update work_orders set updated_at=now(),version=version+1 where id=?", id);
        db.update("""
                insert into work_order_history(id,work_order_id,actor_id,action,from_status,status,occurred_at)
                values(?,?,?,'TEST_NOTE','PENDING_DISPATCH','PENDING_DISPATCH',now())
                """, UUID.randomUUID(), id, MANAGER);
        var next = new EscalationScan(db).page(null, 10, SHORT).due().getFirst();
        assertThat(next.round()).isEqualTo(expected.round());
        assertThat(next.startedAt()).isEqualTo(expected.startedAt());
        assertThat(next.version()).isEqualTo(2);
        assertThat(scan.stillDue(expected, SHORT)).isFalse();
        assertThat(scan.stillDue(next, SHORT)).isTrue();
    }

    @Test void reworkDoesNotInheritAnOverdueRepairDeadline() throws Exception {
        UUID id = create();
        assign(id);
        move(id, START, 2);
        // Move only test fixtures, preserving the original sequence and microsecond ordering.
        db.update("""
                update work_orders set created_at=created_at-interval '3 days',
                assigned_at=assigned_at-interval '3 days', updated_at=updated_at-interval '3 days' where id=?
                """, id);
        db.update("update work_order_history set occurred_at=occurred_at-interval '3 days' where work_order_id=?", id);
        var limits = new Limits(DAY, DAY, DAY, DAY);
        var old = scan.page(null, 10, limits).due().getFirst();
        assertThat(old.round().status()).isEqualTo("IN_PROGRESS");
        move(id, COMPLETE, 3);
        move(id, REJECT, 4);
        assertThat(scan.page(null, 10, limits)).isEqualTo(new Batch(List.of(), List.of(), null));
        assertThat(scan.stillDue(old, limits)).isFalse();
        assertThat(current(id, "IN_PROGRESS", 5, SHORT.repair()).round()).isNotEqualTo(old.round());
    }

    @Test void cursorContinuesPastBrokenAndNotDueRows() throws Exception {
        create(); create(); create(); create();
        var ids = db.queryForList("select id from work_orders order by id", UUID.class);
        db.update("delete from work_order_history where work_order_id=?", ids.getFirst());
        db.update("update work_order_history set action='ASSIGNED' where work_order_id=?", ids.get(1));
        var first = scan.page(null, 2, SHORT);
        assertThat(first.due()).isEmpty();
        assertThat(first.invalidHistory()).containsExactlyElementsOf(ids.subList(0, 2));
        assertThat(first.nextAfter()).isEqualTo(ids.get(1));
        var second = scan.page(first.nextAfter(), 1, new Limits(DAY, DAY, DAY, DAY));
        assertThat(second.due()).isEmpty();
        assertThat(second.invalidHistory()).isEmpty();
        assertThat(second.nextAfter()).isEqualTo(ids.get(2));
        var last = scan.page(second.nextAfter(), 1, SHORT);
        assertThat(last.due()).extracting(c -> c.round().orderId()).containsExactly(ids.getLast());
        assertThat(last.nextAfter()).isNull();
        assertThat(scan.page(null, 4, SHORT).due()).extracting(c -> c.round().orderId())
                .containsExactly(ids.get(2), ids.getLast());
    }

    private EscalationPreparation withDirectory(Recipients recipients) {
        return new EscalationPreparation(scan, Optional.of(recipients), Optional.of(() -> SYSTEM));
    }

    private void blocked(EscalationPreparation service, Candidate c, int status, String code) {
        assertThatThrownBy(() -> service.prepare(c, SHORT)).isInstanceOfSatisfying(Failure.class, e -> {
            assertThat(e.status).isEqualTo(status);
            assertThat(e.code).isEqualTo(code);
        });
    }

    @Test void missingOrInvalidDResponsesNeverProducePlans() throws Exception {
        var c = current(create(), "PENDING_DISPATCH", 1, SHORT.dispatch());
        blocked(pending, c, 503, "D_ESCALATION_DIRECTORY_NOT_READY");
        Recipients ok = scope -> new Directory(scope, true, Set.of(MANAGER));
        blocked(new EscalationPreparation(scan, Optional.of(ok), Optional.empty()), c, 503, "D_ESCALATION_AUDIT_NOT_READY");
        blocked(new EscalationPreparation(scan, Optional.of(ok), Optional.of(() -> null)), c, 503, "D_ESCALATION_AUDIT_NOT_READY");
        blocked(withDirectory(s -> null), c, 503, "D_ESCALATION_DIRECTORY_INVALID");
        blocked(withDirectory(s -> new Directory(s, false, Set.of(MANAGER))), c, 503, "D_ESCALATION_DIRECTORY_INVALID");
        blocked(withDirectory(s -> new Directory(new Scope(UUID.randomUUID(), ROOM), true, Set.of(MANAGER))),
                c, 503, "D_ESCALATION_DIRECTORY_INVALID");
        blocked(withDirectory(s -> new Directory(new Scope(DEPT, UUID.randomUUID()), true, Set.of(MANAGER))),
                c, 503, "D_ESCALATION_DIRECTORY_INVALID");
        blocked(withDirectory(s -> new Directory(s, true, Set.of())), c, 503, "D_ESCALATION_NO_RECIPIENT");
        blocked(withDirectory(s -> { throw new Failure(403, "D_ACCESS_DENIED"); }), c, 403, "D_ACCESS_DENIED");
        blocked(withDirectory(s -> { throw new Failure(503, "D_UNAVAILABLE"); }), c, 503, "D_UNAVAILABLE");
        assertThat(db.queryForObject("select count(*) from work_order_notices", Long.class)).isZero();
    }

    @Test void planUsesStoredScopeAndHasNoBusinessSideEffects() throws Exception {
        var c = current(create(), "PENDING_DISPATCH", 1, SHORT.dispatch());
        var ids = Set.of(MANAGER, UUID.randomUUID());
        var service = withDirectory(scope -> {
            assertThat(scope).isEqualTo(new Scope(DEPT, ROOM));
            return new Directory(scope, true, ids);
        });
        var expected = new Plan(c, ids, SYSTEM);
        assertThat(service.prepare(c, SHORT)).isEqualTo(expected);
        assertThat(service.prepare(c, SHORT)).isEqualTo(expected);
        assertThat(scan.page(null, 1, SHORT).due()).containsExactly(c);
        assertThat(history.forOrder(c.round().orderId())).hasSize(1);
        assertThat(db.queryForObject("select count(*) from audit_outbox", Long.class)).isEqualTo(1);
        assertThat(db.queryForObject("select count(*) from work_order_notices", Long.class)).isZero();
        assertThat(db.queryForObject("select count(*) from maintenance_intents", Long.class)).isZero();
    }

    @Test void staleOrTamperedScopeIsRejectedBeforeLookupAndAfterConcurrentChange() throws Exception {
        UUID id = create();
        var c = current(id, "PENDING_DISPATCH", 1, SHORT.dispatch());
        var forged = new Candidate(c.round(), c.version(), UUID.randomUUID(), ROOM, c.startedAt(), c.dueAt());
        var never = withDirectory(s -> { throw new AssertionError("Must not query D for stale or forged scope"); });
        blocked(never, forged, 409, "ESCALATION_STALE");
        blocked(withDirectory(scope -> {
            assign(id);
            return new Directory(scope, true, Set.of(MANAGER));
        }), c, 409, "ESCALATION_STALE");
        blocked(never, c, 409, "ESCALATION_STALE");
        current(id, "ASSIGNED", 2, SHORT.start());
        assertThat(history.forOrder(id)).hasSize(2);
        assertThat(db.queryForObject("select count(*) from work_order_notices", Long.class)).isEqualTo(1);
    }
}
