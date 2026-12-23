package io.campusflow.maintenance;

import static io.campusflow.maintenance.EscalationPreparation.*;
import static io.campusflow.maintenance.EscalationProcessor.Result.*;
import static io.campusflow.maintenance.EscalationScan.*;
import static io.campusflow.maintenance.EscalationSchedule.*;
import static io.campusflow.maintenance.EscalationStore.*;
import static io.campusflow.maintenance.Lifecycle.Action.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;

@SpringBootTest
@Import(EscalationTest.TestEligibility.class)
class EscalationProcessorTest {
    static final UUID DEPT = EscalationTest.DEPT, ROOM = EscalationTest.ROOM, OWNER = EscalationTest.OWNER;
    static final UUID SYSTEM = EscalationTest.SYSTEM, MANAGER = EscalationTest.MANAGER, SECOND = UUID.randomUUID();
    static final Limits SHORT = EscalationTest.SHORT;
    static final Duration DELAY = Duration.ofMinutes(5);
    static EmbeddedPostgres pg;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws IOException {
        pg = EmbeddedPostgres.builder().setPort(0).setServerConfig("listen_addresses", "127.0.0.1").start();
        r.add("spring.datasource.url", () -> pg.getJdbcUrl("postgres","postgres"));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "");
        r.add("maintenance.d-url", () -> "http://127.0.0.1:1");
        r.add("maintenance.service-key", () -> UUID.randomUUID().toString());
        r.add("maintenance.audit-enabled", () -> false);
        r.add("m3.integration", () -> false);
    }

    @AfterAll static void close() throws IOException { pg.close(); }

    @Autowired EscalationScan scan;
    @Autowired EscalationProcessor unconfigured;
    @Autowired EscalationPreparation missingD;
    @Autowired PlatformTransactionManager manager;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper mapper;
    @Autowired Orders orders;
    @Autowired Dispatch dispatch;
    @Autowired Lifecycle lifecycle;

    // Test observer only. The audit row is the commit witness for simultaneous PostgreSQL readers.
    // This cannot prove the future escalation table's durability or its unique constraint.
    final class Observer implements EscalationStore {
        final Map<UUID, Entry> attempts = new ConcurrentHashMap<>();
        final Map<Round, Retry> failures = new ConcurrentHashMap<>();

        List<Entry> committed() {
            return db.queryForList("select event_id from audit_outbox", UUID.class).stream()
                    .map(attempts::get).filter(Objects::nonNull).toList();
        }
        public boolean recorded(Round round) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return committed().stream().anyMatch(e -> e.candidate().round().equals(round));
        }
        public Optional<Retry> pending(Round round) {
            return Optional.ofNullable(failures.get(round));
        }
        public boolean insert(Entry entry) {
            attempts.put(entry.auditEvent(), entry);
            afterCommit(() -> failures.remove(entry.candidate().round()));
            return true;
        }
        public void failed(Round round, Retry retry) {
            afterCommit(() -> failures.put(round, retry));
        }
        private void afterCommit(Runnable action) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                public void afterCommit() { action.run(); }
            });
        }
    }

    final Observer store = new Observer();
    UUID id;
    Candidate c;
    final AtomicInteger lookups = new AtomicInteger();
    final Recipients directory = scope -> {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(scope).isEqualTo(new Scope(DEPT, ROOM));
        lookups.incrementAndGet();
        return new Directory(scope, true, Set.of(MANAGER, SECOND));
    };

    EscalationProcessor processor(Recipients recipients) {
        var prep = new EscalationPreparation(scan, Optional.of(recipients), Optional.of(() -> SYSTEM));
        return new EscalationProcessor(db, manager, mapper, scan, prep, Optional.of(store));
    }

    @BeforeEach void createOrder() throws Exception {
        db.execute("truncate dispatch_results, work_orders cascade");
        var response = orders.create(new DClient.Actor(OWNER, DEPT, false, false),
                new DClient.Room(ROOM, DEPT, 1), UUID.randomUUID().toString(),
                new Orders.Input(ROOM, "OTHER", "private description"));
        id = UUID.fromString(mapper.readTree(response).required("id").asText());
        c = current();
    }

    Candidate current() { return scan.page(null, 1, SHORT).due().getFirst(); }

    void noEscalation() {
        assertThat(store.committed()).isEmpty();
        assertThat(db.queryForObject("select count(*) from audit_outbox", Long.class)).isOne();
        assertThat(db.queryForObject("select count(*) from work_order_notices", Long.class)).isZero();
        assertThat(db.queryForObject("select count(*) from work_order_history", Long.class)).isOne();
        assertThat(db.queryForObject("select count(*) from maintenance_intents", Long.class)).isZero();
    }

    @Test void noStorageAndNoDRemainClosed() {
        assertThatThrownBy(() -> unconfigured.process(c, SHORT, DELAY)).isInstanceOfSatisfying(Failure.class,
                e -> assertThat(e.code).isEqualTo("ESCALATION_STORAGE_NOT_READY"));
        var pending = new EscalationProcessor(db, manager, mapper, scan, missingD, Optional.of(store));
        assertThat(pending.process(c, SHORT, DELAY)).isEqualTo(RETRY_PENDING);
        assertThat(store.pending(c.round()).orElseThrow().reason()).isEqualTo("D_ESCALATION_DIRECTORY_NOT_READY");
        noEscalation();
    }

    @Test void onlyOneAuditAndOneNoticePerRecipientAcrossRescans() throws Exception {
        var before = db.queryForMap("select * from work_orders where id=?", id);
        assertThat(processor(directory).process(c, SHORT, DELAY)).isEqualTo(RECORDED);
        var entry = store.committed().getFirst();
        assertThat(processor(directory).process(current(), SHORT, DELAY)).isEqualTo(ALREADY_RECORDED);
        assertThat(lookups.get()).isOne();
        assertThat(store.committed()).containsExactly(entry);
        assertThat(entry.noticeByRecipient()).containsOnlyKeys(MANAGER, SECOND);
        assertThat(entry.noticeByRecipient().values()).doesNotHaveDuplicates().doesNotContain(entry.auditEvent());
        assertThat(entry.candidate()).isEqualTo(c);
        assertThat(db.queryForMap("select * from work_orders where id=?", id)).isEqualTo(before);
        assertThat(db.queryForObject("select count(*) from work_order_history", Long.class)).isOne();
        assertThat(db.queryForObject("select count(*) from maintenance_intents", Long.class)).isZero();
        assertThat(db.queryForObject("select count(*) from audit_outbox", Long.class)).isEqualTo(2);
        var payload = mapper.readTree(db.queryForObject(
                "select payload from audit_outbox where event_id=? and status='PENDING'", String.class, entry.auditEvent()));
        assertThat(payload.path("actorId").asText()).isEqualTo(SYSTEM.toString());
        assertThat(payload.path("eventId").asText()).isEqualTo(entry.auditEvent().toString());
        assertThat(payload.path("objectId").asText()).isEqualTo(id.toString());
        assertThat(payload.path("departmentId").asText()).isEqualTo(DEPT.toString());
        assertThat(payload.path("action").asText()).isEqualTo("MAINTENANCE.ESCALATED");
        assertThat(payload.toString()).doesNotContain("private description", OWNER.toString(), MANAGER.toString());
        var notices = db.queryForList("select * from work_order_notices where work_order_id=?", id);
        assertThat(notices).hasSize(2);
        for (var notice : notices) {
            assertThat(notice.get("event_id")).isEqualTo(entry.noticeByRecipient().get(notice.get("recipient_id")));
            assertThat(notice.get("accepted_at")).isNull();
            assertThat(notice.get("title").toString()).doesNotContain("private description");
        }
    }

    private static void meet(CyclicBarrier barrier) {
        try { barrier.await(10, TimeUnit.SECONDS); }
        catch (Exception e) { throw new AssertionError(e); }
    }

    @Test void concurrentPreparationsCommitOnlyOneRound() throws Exception {
        var both = new CyclicBarrier(2);
        var processor = processor(scope -> { meet(both); return directory.resolve(scope); });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> processor.process(c, SHORT, DELAY));
            var b = pool.submit(() -> processor.process(c, SHORT, DELAY));
            assertThat(List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(RECORDED, ALREADY_RECORDED);
        }
        assertThat(lookups.get()).isEqualTo(2);
        assertThat(store.attempts).hasSize(1);
        assertThat(store.committed()).hasSize(1);
        assertThat(db.queryForObject("select count(*) from work_order_notices", Long.class)).isEqualTo(2);
        assertThat(db.queryForObject("select count(*) from audit_outbox", Long.class)).isEqualTo(2);
    }

    @Test void lateFailureDoesNotOverwriteCommittedSuccess() {
        var late = processor(scope -> {
            assertThat(processor(directory).process(c, SHORT, DELAY)).isEqualTo(RECORDED);
            throw new Failure(503, "D_UNAVAILABLE");
        });
        assertThat(late.process(c, SHORT, DELAY)).isEqualTo(ALREADY_RECORDED);
        assertThat(store.committed()).hasSize(1);
        assertThat(store.failures).isEmpty();
    }

    @Test void failuresBackOffRedactAndResolveRecipientsAgain() {
        var down = processor(scope -> { throw new Failure(503, "private upstream detail"); });
        assertThat(down.process(c, SHORT, Duration.ofNanos(1))).isEqualTo(RETRY_PENDING);
        assertThat(store.pending(c.round()).orElseThrow().reason()).isEqualTo("ESCALATION_PREPARATION_FAILED");
        var empty = processor(scope -> new Directory(scope, true, Set.of()));
        assertThat(empty.process(c, SHORT, DELAY)).isEqualTo(RETRY_PENDING);
        var retry = store.pending(c.round()).orElseThrow();
        assertThat(retry.reason()).isEqualTo("D_ESCALATION_NO_RECIPIENT");
        assertThat(retry.attempts()).isEqualTo(2);
        assertThat(retry.retryAt()).isEqualTo(retry.failedAt().plus(DELAY));
        assertThat(processor(directory).process(c, SHORT, DELAY)).isEqualTo(DEFERRED);
        assertThat(lookups.get()).isZero();
        noEscalation();
        // Advance only the isolated retry fixture.
        store.failures.put(c.round(), new Retry(2, retry.reason(), retry.failedAt(), retry.failedAt()));
        assertThat(processor(directory).process(c, SHORT, DELAY)).isEqualTo(RECORDED);
        assertThat(lookups.get()).isOne();
        assertThat(store.failures).isEmpty();
        assertThat(store.committed()).hasSize(1);
    }

    @Test void secondNoticeFailureRollsBackAuditAndFirstNoticeThenRetriesWithFreshScope() {
        db.execute("""
                create function fail_second_notice() returns trigger language plpgsql as $$
                begin
                  if exists(select 1 from work_order_notices where work_order_id=new.work_order_id)
                    then raise exception 'injected'; end if;
                  return new;
                end $$
                """);
        db.execute("create trigger fail_notice before insert on work_order_notices for each row execute function fail_second_notice()");
        try {
            assertThat(processor(directory).process(c, SHORT, Duration.ofNanos(1))).isEqualTo(RETRY_PENDING);
            assertThat(store.pending(c.round()).orElseThrow().reason()).isEqualTo("ESCALATION_TRANSACTION_FAILED");
            assertThat(store.attempts).hasSize(1);
            noEscalation();
        } finally {
            db.execute("drop trigger fail_notice on work_order_notices");
            db.execute("drop function fail_second_notice()");
        }
        var changed = processor(s -> new Directory(s, true, Set.of(SECOND)));
        assertThat(changed.process(c, SHORT, DELAY)).isEqualTo(RECORDED);
        assertThat(store.committed()).hasSize(1);
        assertThat(store.failures).isEmpty();
        assertThat(db.queryForList("select recipient_id from work_order_notices", UUID.class)).containsExactly(SECOND);
    }

    void assign() {
        dispatch.assign(new DClient.Actor(MANAGER, DEPT, false, true), id, "assign-" + id,
                new Dispatch.Input(EscalationTest.WORKER, 1L));
    }

    @Test void staleAndForgedCandidatesNeverBecomeRetryable() {
        var forged = new Candidate(c.round(), c.version(), UUID.randomUUID(), ROOM, c.startedAt(), c.dueAt());
        var processor = processor(directory);
        assertThat(processor.process(forged, SHORT, DELAY)).isEqualTo(STALE);
        assertThat(processor.process(c, new Limits(DELAY, DELAY, DELAY, DELAY), DELAY)).isEqualTo(STALE);
        assertThat(lookups.get()).isZero();
        var racing = processor(scope -> {
            assign();
            return directory.resolve(scope);
        });
        assertThat(racing.process(c, SHORT, DELAY)).isEqualTo(STALE);
        assertThat(store.failures).isEmpty();
        assertThat(store.attempts).isEmpty();
        assertThat(db.queryForObject("select status from work_orders", String.class)).isEqualTo("ASSIGNED");
        assertThat(db.queryForObject("select count(*) from work_order_notices", Long.class)).isOne();
    }

    @Test void reworkEscalatesIndependentlyOfEarlierRepairAndStopsAtAcceptance() {
        assign();
        lifecycle.execute(EscalationTest.WORKER, id, START, "s", new Lifecycle.Input(2L, ""));
        var first = current();
        var process = processor(directory);
        assertThat(process.process(first, SHORT, DELAY)).isEqualTo(RECORDED);
        lifecycle.execute(EscalationTest.WORKER, id, COMPLETE, "c", new Lifecycle.Input(3L, "fixed"));
        lifecycle.execute(OWNER, id, REJECT, "r", new Lifecycle.Input(4L, "still broken"));
        var next = current();
        assertThat(process.process(first, SHORT, DELAY)).isEqualTo(STALE);
        assertThat(process.process(next, SHORT, DELAY)).isEqualTo(RECORDED);
        assertThat(store.committed()).extracting(Entry::candidate).containsExactlyInAnyOrder(first, next);
        assertThat(first.round().entryId()).isNotEqualTo(next.round().entryId());
        lifecycle.execute(EscalationTest.WORKER, id, COMPLETE, "c2", new Lifecycle.Input(5L, "fixed again"));
        var awaiting = current();
        lifecycle.execute(OWNER, id, PASS, "p", new Lifecycle.Input(6L, ""));
        assertThat(process.process(awaiting, SHORT, DELAY)).isEqualTo(STALE);
        assertThat(store.committed()).hasSize(2);
        assertThat(db.queryForObject("select count(*) from work_order_history", Long.class)).isEqualTo(7);
        assertThat(db.queryForObject("select count(*) from maintenance_intents", Long.class)).isEqualTo(2);
        assertThat(db.queryForObject("select version from work_orders", Long.class)).isEqualTo(7);
    }

    @Test void auditRetryReusesCommittedEventWithoutRerunningEscalation() {
        assertThat(processor(directory).process(c, SHORT, DELAY)).isEqualTo(RECORDED);
        var event = store.committed().getFirst().auditEvent();
        var attempts = new ArrayList<String>();
        var delivery = new AuditDelivery(db, payload -> {
            if (payload.contains(event.toString())) {
                attempts.add(payload);
                if (attempts.size() == 1) throw new Failure(503, "AUDIT_UNAVAILABLE");
            }
        });
        var tx = new TransactionTemplate(manager);
        tx.executeWithoutResult(status -> delivery.deliver());
        var retry = db.queryForMap("select * from audit_outbox where event_id=?",event);
        assertThat(retry.get("status")).isEqualTo("RETRY");
        assertThat(retry.get("last_error_code")).isEqualTo("AUDIT_UNAVAILABLE");
        assertThat(retry.get("attempts")).isEqualTo(1);
        db.update("update audit_outbox set next_attempt_at=now() where event_id=?", event);
        tx.executeWithoutResult(status -> delivery.deliver());
        var done = db.queryForMap("select * from audit_outbox where event_id=?",event);
        assertThat(done.get("status")).isEqualTo("DELIVERED");
        assertThat(done.get("attempts")).isEqualTo(2);
        assertThat(attempts).containsExactly(retry.get("payload").toString(), retry.get("payload").toString());
        assertThat(store.committed()).hasSize(1);
        assertThat(db.queryForObject("select count(*) from work_order_notices", Long.class)).isEqualTo(2);
    }

    @Test void noticeRetryKeepsEventAndSkipsAcceptedRecipient() throws Exception {
        assertThat(processor(directory).process(c, SHORT, DELAY)).isEqualTo(RECORDED);
        var ids = store.committed().getFirst().noticeByRecipient();
        var bodies = new CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        var key = UUID.randomUUID().toString();
        var d = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        d.createContext("/internal/v1/notifications", exchange -> {
            try (exchange) {
                if (!("Bearer " + key).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                var body = mapper.readTree(exchange.getRequestBody());
                boolean reject = body.path("recipientId").asText().equals(SECOND.toString())
                        && bodies.stream().noneMatch(body::equals);
                bodies.add(body);
                exchange.sendResponseHeaders(reject ? 503 : 202, -1);
            }
        });
        d.start();
        try {
            var notices = new WorkOrderNotices(db, mapper, "http://127.0.0.1:" + d.getAddress().getPort(), key);
            notices.tick();
            assertThat(bodies).hasSize(2);
            assertThat(db.queryForList("select event_id from work_order_notices where accepted_at is null", UUID.class))
                    .containsExactly(ids.get(SECOND));
            assertThat(db.queryForObject("select retry_at > now() from work_order_notices where event_id=?",
                    Boolean.class, ids.get(SECOND))).isTrue();
            db.update("update work_order_notices set retry_at=now()");
            notices.tick();
            assertThat(bodies).hasSize(3);
            var retry = bodies.getLast();
            assertThat(retry.path("eventId").asText()).isEqualTo(ids.get(SECOND).toString());
            assertThat(retry.path("recipientId").asText()).isEqualTo(SECOND.toString());
            assertThat(retry.path("objectId").asText()).isEqualTo(id.toString());
            assertThat(bodies.subList(0, 2)).containsOnlyOnce(retry);
            assertThat(bodies.toString()).doesNotContain(OWNER.toString(), "private description", key);
            assertThat(db.queryForObject("select count(*) from work_order_notices where accepted_at is not null",
                    Long.class)).isEqualTo(2);
            assertThat(store.committed()).hasSize(1);
        } finally {
            d.stop(0);
        }
    }

    @Test void anInsertConflictNeverQueuesEvents() {
        var conflict = new EscalationStore() {
            public boolean recorded(Round round) { return false; }
            public Optional<Retry> pending(Round round) { return Optional.empty(); }
            public boolean insert(Entry entry) { return false; }
            public void failed(Round round, Retry retry) { fail("conflict must not schedule a failure"); }
        };
        var prep = new EscalationPreparation(scan, Optional.of(directory), Optional.of(() -> SYSTEM));
        var p = new EscalationProcessor(db, manager, mapper, scan, prep, Optional.of(conflict));
        assertThat(p.process(c, SHORT, DELAY)).isEqualTo(ALREADY_RECORDED);
        assertThat(lookups.get()).isOne();
        noEscalation();
    }

    @Test void realTimerScansAndCommitsBeforeTheNextSweep() throws Exception {
        var rescanned = new CountDownLatch(1);
        var timedScan = new EscalationScan(db) {
            @Override Batch page(UUID after, int size, Limits limits) {
                var page = super.page(after, size, limits);
                if (!store.committed().isEmpty()) rescanned.countDown();
                return page;
            }
        };
        var timer = new EscalationSchedule(timedScan, processor(directory), Optional.of(SHORT),
                Optional.of(new Policy(1, Duration.ofMillis(25), DELAY)), Optional.of(store),
                Optional.of(directory), Optional.of(() -> SYSTEM));
        try {
            timer.afterSingletonsInstantiated();
            assertThat(rescanned.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            timer.stop();
        }
        assertThat(timer.running()).isFalse();
        assertThat(lookups.get()).isOne();
        assertThat(store.committed()).extracting(e -> e.candidate().round()).containsExactly(c.round());
        assertThat(db.queryForObject("select count(*) from audit_outbox", Long.class)).isEqualTo(2);
        assertThat(db.queryForList("select recipient_id from work_order_notices", UUID.class))
                .containsExactlyInAnyOrder(MANAGER, SECOND);
    }

    @Test void scheduledPagesSkipBrokenHistoryAndWrapWithoutDuplicateEvents() throws Exception {
        anotherReport();
        anotherReport();
        var ids = db.queryForList("select id from work_orders order by id", UUID.class);
        db.update("delete from work_order_history where work_order_id=?", ids.getFirst());
        var before = db.queryForList("select * from work_orders order by id");
        var worker = new Worker(scan, processor(directory), SHORT, new Policy(1, Duration.ofSeconds(1), DELAY));

        assertThat(worker.nextPage()).isEqualTo(new Report(Map.of(), 1, 0, true));
        assertThat(lookups.get()).isZero();
        assertThat(worker.nextPage()).isEqualTo(new Report(Map.of(RECORDED, 1), 0, 0, true));
        assertThat(store.committed()).extracting(e -> e.candidate().round().orderId()).containsExactly(ids.get(1));
        assertThat(worker.nextPage()).isEqualTo(new Report(Map.of(RECORDED, 1), 0, 0, false));
        assertThat(worker.nextPage()).isEqualTo(new Report(Map.of(), 1, 0, true));
        assertThat(worker.nextPage().results()).containsExactlyEntriesOf(Map.of(ALREADY_RECORDED, 1));
        assertThat(worker.nextPage()).isEqualTo(new Report(Map.of(ALREADY_RECORDED, 1), 0, 0, false));
        assertThat(store.committed()).extracting(e -> e.candidate().round().orderId())
                .containsExactlyInAnyOrder(ids.get(1), ids.get(2));
        assertThat(lookups.get()).isEqualTo(2);
        assertThat(db.queryForList("select * from work_orders order by id")).isEqualTo(before);
        assertThat(db.queryForObject("select count(*) from work_order_history", Long.class)).isEqualTo(2);
        assertThat(db.queryForObject("select count(*) from maintenance_intents", Long.class)).isZero();
        assertThat(db.queryForObject("select count(*) from audit_outbox", Long.class)).isEqualTo(5);
        assertThat(db.queryForObject("select count(*) from work_order_notices", Long.class)).isEqualTo(4);
    }

    @Test void scheduledPageIsolatesFailuresAndHonorsRetryDeadline() throws Exception {
        anotherReport();
        anotherReport();
        var rounds = scan.page(null, 3, SHORT).due().stream().map(Candidate::round).toList();
        var calls = new AtomicInteger();
        var p = processor(scope -> switch (calls.incrementAndGet()) {
            case 1 -> throw new IllegalStateException("unexpected adapter failure");
            case 2 -> throw new Failure(503, "D_UNAVAILABLE");
            default -> directory.resolve(scope);
        });
        var worker = new Worker(scan, p, SHORT, new Policy(3, Duration.ofSeconds(1), DELAY));
        assertThat(worker.nextPage()).isEqualTo(new Report(Map.of(RETRY_PENDING, 1, RECORDED, 1), 0, 1, false));
        assertThat(store.committed()).extracting(e -> e.candidate().round()).containsExactly(rounds.get(2));
        assertThat(store.failures).containsOnlyKeys(rounds.get(1));
        assertThat(store.failures.get(rounds.get(1)).reason()).isEqualTo("D_UNAVAILABLE");
        assertThat(worker.nextPage()).isEqualTo(
                new Report(Map.of(RECORDED, 1, DEFERRED, 1, ALREADY_RECORDED, 1), 0, 0, false));
        assertThat(calls.get()).isEqualTo(4);
        assertThat(store.committed()).extracting(e -> e.candidate().round())
                .containsExactlyInAnyOrder(rounds.get(0), rounds.get(2));
        assertThat(db.queryForObject("select count(*) from work_order_notices", Long.class)).isEqualTo(4);
    }

    void anotherReport() {
        orders.create(new DClient.Actor(OWNER, DEPT, false, false),
                new DClient.Room(ROOM, DEPT, 1), UUID.randomUUID().toString(),
                new Orders.Input(ROOM, "OTHER", "another report"));
    }

    @Test void noAmbientTransactionOrInvalidDelay() {
        var p = processor(directory);
        assertThatThrownBy(() -> p.process(c, SHORT, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        var tx = new TransactionTemplate(manager);
        assertThatThrownBy(() -> tx.execute(status -> p.process(c, SHORT, DELAY))).isInstanceOf(IllegalStateException.class);
        assertThat(lookups.get()).isZero();
        noEscalation();
    }
}
