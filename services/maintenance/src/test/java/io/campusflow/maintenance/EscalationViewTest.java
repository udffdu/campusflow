package io.campusflow.maintenance;

import static io.campusflow.maintenance.EscalationScan.*;
import static io.campusflow.maintenance.EscalationStore.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;

@SpringBootTest
@AutoConfigureMockMvc
class EscalationViewTest {
    static final String BASE = "/api/v1/maintenance/management/work-orders";
    static final UUID DEPT = UUID.randomUUID(), USER = UUID.randomUUID(), ROOM = UUID.randomUUID();
    static final String KEY = UUID.randomUUID().toString();
    static final ObjectMapper JSON = new ObjectMapper();
    static EmbeddedPostgres pg;
    static HttpServer directory;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) throws IOException {
        pg = EmbeddedPostgres.builder().setPort(0).setServerConfig("listen_addresses","127.0.0.1").start();
        directory = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        directory.createContext("/internal/v1/authorization", exchange -> {
            try (exchange) {
                var body = JSON.readTree(exchange.getRequestBody());
                String token = body.path("sessionToken").asText();
                boolean service = ("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization"));
                var permissions = switch (token) {
                    case "manager" -> List.of("maintenance.read.scope", "maintenance.dispatch");
                    case "reader" -> List.of("maintenance.read.scope");
                    case "dispatchOnly" -> List.of("maintenance.dispatch");
                    default -> List.<String>of();
                };
                var identity = Map.of("id", USER, "departmentId", DEPT, "active", true,
                        "roles", List.of("MEMBER"), "permissions", permissions);
                byte[] response = JSON.writeValueAsBytes(Map.of("identity", identity,
                        "allowed", permissions.contains(body.path("permission").asText())));
                exchange.sendResponseHeaders(!service || token.equals("down") ? 503 : 200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        directory.start();
        r.add("spring.datasource.url", () -> pg.getJdbcUrl("postgres","postgres"));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "");
        r.add("maintenance.d-url", () -> "http://127.0.0.1:" + directory.getAddress().getPort());
        r.add("maintenance.service-key", () -> KEY);
        r.add("maintenance.audit-enabled", () -> false);
        r.add("m3.integration", () -> false);
    }

    @AfterAll static void close() throws IOException { directory.stop(0); pg.close(); }

    static class Fixture implements EscalationView.Records {
        List<Entry> entries = List.of();
        final List<UUID> reads = new ArrayList<>();
        Retry retry;
        public List<Entry> entries(UUID id) { reads.add(id); return entries; }
        public Optional<Retry> pending(Round round) { return Optional.ofNullable(retry); }
    }
    @TestConfiguration static class Config {
        @Bean Fixture records() { return new Fixture(); }
        @Bean Limits limits() { return new Limits(Duration.ofHours(2), Duration.ofDays(1),
                Duration.ofMinutes(45), Duration.ofDays(2)); }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired Orders orders;
    @Autowired ObjectMapper json;
    @Autowired Fixture source;
    @Autowired EscalationScan scan;
    @Autowired Limits limits;
    UUID id, other;
    Candidate candidate;

    UUID create(UUID dept) throws Exception {
        var response = orders.create(new DClient.Actor(USER, dept, false, false), new DClient.Room(ROOM, dept, 1),
                UUID.randomUUID().toString(), new Orders.Input(ROOM, "OTHER", "light fault"));
        return UUID.fromString(json.readTree(response).required("id").asText());
    }

    @BeforeEach void setup() throws Exception {
        db.execute("truncate work_orders cascade");
        source.reads.clear();
        source.entries = List.of();
        source.retry = null;
        id = create(DEPT);
        other = create(UUID.randomUUID());
        db.update("update work_orders set created_at=now()-interval '4 hours' where id=?", id);
        db.update("update work_order_history set occurred_at=(select created_at from work_orders where id=?) where work_order_id=?", id, id);
        candidate = scan.page(null, 10, limits).due().getFirst();
    }

    ResultActions read(String token, String path) throws Exception {
        return mvc.perform(get(BASE + path).cookie(new Cookie("CF_SESSION", token)));
    }

    Entry entry(Candidate c, Instant at) {
        return new Entry(c, UUID.randomUUID(), UUID.randomUUID(), at, Map.of(USER, UUID.randomUUID()));
    }

    @Test void listUsesAuthorizedPageAndDatabaseClockOnly() throws Exception {
        UUID recent = create(DEPT);
        read("manager","?page=0&size=1").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].id").value(recent.toString()))
                .andExpect(jsonPath("$.items[0].escalation.state").value("ON_TIME"));
        read("manager","?page=1&size=1&status=PENDING_DISPATCH").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.items[0].id").value(id.toString()))
                .andExpect(jsonPath("$.items[0].escalation.state").value("OVERDUE"))
                .andExpect(jsonPath("$.items[0].escalation.dueAt").value(candidate.dueAt().toString()))
                .andExpect(jsonPath("$.items[0].escalation.records").doesNotExist());
        assertThat(source.reads).isEmpty();
    }

    @Test void requiresBothPermissionsAndScopeBeforeReadingRecords() throws Exception {
        read("reader","").andExpect(status().isOk()).andExpect(jsonPath("$.items[0].escalation").doesNotExist());
        read("reader","/"+id).andExpect(status().isOk()).andExpect(jsonPath("$.escalation").doesNotExist());
        read("dispatchOnly","/"+id).andExpect(status().isForbidden());
        read("manager","/"+other).andExpect(status().isNotFound());
        read("manager","/"+id+"?departmentId="+DEPT).andExpect(status().isBadRequest());
        read("manager","?overdue=true").andExpect(status().isBadRequest());
        read("manager","/"+id+"/history").andExpect(status().isOk());
        read("down","/"+id).andExpect(status().isServiceUnavailable());
        assertThat(source.reads).isEmpty();
    }

    @Test void currentRoundAndHistoryAreSortedAndMinimized() throws Exception {
        // Represent an active repair with an earlier dispatch timeout.
        db.update("""
                update work_orders set status='IN_PROGRESS', assignee_id=?, dispatcher_id=?,
                    assigned_at=created_at+interval '10 minutes', version=3, updated_at=created_at+interval '2 hours'
                where id=?
                """, UUID.randomUUID(), USER, id);
        db.update("""
                insert into work_order_history(id,work_order_id,actor_id,action,from_status,status,occurred_at)
                select ?,id,dispatcher_id,'ASSIGNED','PENDING_DISPATCH','ASSIGNED',assigned_at from work_orders where id=?
                """, UUID.randomUUID(), id);
        db.update("""
                insert into work_order_history(id,work_order_id,actor_id,action,from_status,status,occurred_at)
                select ?,id,assignee_id,'REPAIR_STARTED','ASSIGNED','IN_PROGRESS',updated_at from work_orders where id=?
                """, UUID.randomUUID(), id);
        var previous = new Candidate(candidate.round(), 1L, DEPT, ROOM, candidate.startedAt(),
                candidate.startedAt().plusSeconds(300));
        candidate = scan.page(null, 10, limits).due().getFirst();
        var current = entry(candidate, candidate.dueAt().plusSeconds(15));
        source.entries = List.of(current, entry(previous, previous.dueAt().plusSeconds(10)));
        var body = read("manager","/"+id).andExpect(status().isOk())
                .andExpect(jsonPath("$.escalation.records.length()").value(2))
                .andExpect(jsonPath("$.escalation.records[0].current").value(false))
                .andExpect(jsonPath("$.escalation.records[1].current").value(true))
                .andExpect(jsonPath("$.escalation.records[1].occurredAt").value(current.occurredAt().toString()))
                .andReturn().getResponse().getContentAsString();
        assertThat(source.reads).containsExactly(id);
        var view = json.readTree(body).required("escalation");
        assertThat(view.toString()).doesNotContain(current.systemActor().toString(), current.auditEvent().toString(),
                USER.toString(), DEPT.toString(), "recipient", "reason");
        assertThat(view.at("/records/0").size()).isEqualTo(4);
    }

    @Test void retryIsSeparateFromRecordedEscalationAndRedactsCause() throws Exception {
        source.retry = new Retry(3, "private upstream failure", Instant.now(), Instant.now().plusSeconds(90));
        var body = read("manager","/"+id).andExpect(status().isOk())
                .andExpect(jsonPath("$.escalation.records").isEmpty())
                .andExpect(jsonPath("$.escalation.retry.attempts").value(3))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("private upstream failure");
        source.entries = List.of(entry(candidate,Instant.now()));
        read("manager","/"+id).andExpect(status().isOk()).andExpect(jsonPath("$.escalation.retry").doesNotExist());
    }

    @Test void invalidHistoryAndForeignRecordsFailClosed() throws Exception {
        db.update("delete from work_order_history where work_order_id=?",id);
        read("manager","/"+id).andExpect(status().isOk())
                .andExpect(jsonPath("$.escalation.state").value("INVALID_HISTORY"))
                .andExpect(jsonPath("$.escalation.dueAt").doesNotExist());
        var foreign = new Candidate(new Round(other,"PENDING_DISPATCH",UUID.randomUUID()), 1L,
                DEPT, ROOM, candidate.startedAt(), candidate.dueAt());
        source.entries = List.of(entry(foreign, Instant.now()));
        read("manager","/"+id).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ESCALATION_RECORDS_INVALID"));
    }

    @Test void closedOrdersPreserveRecordedHistoryAndSuppressRetries() throws Exception {
        source.entries = List.of(entry(candidate, Instant.now()));
        source.retry = new Retry(1, "failed", Instant.now(), Instant.now().plusSeconds(90));
        db.update("""
                update work_orders set status='COMPLETED', assigned_at=now(), dispatcher_id=?, assignee_id=?,
                    version=5, updated_at=now() where id=?
                """, USER, UUID.randomUUID(), id);
        read("manager","/"+id).andExpect(status().isOk())
                .andExpect(jsonPath("$.escalation.state").value("CLOSED"))
                .andExpect(jsonPath("$.escalation.dueAt").doesNotExist())
                .andExpect(jsonPath("$.escalation.retry").doesNotExist())
                .andExpect(jsonPath("$.escalation.records[0].current").value(false));
    }

    @Test void missingPolicyAndStorageDoNotImplyOnTimeOrEmptyHistory() {
        Map<String,Object> item = new HashMap<>(Map.of("id", id, "status", "PENDING_DISPATCH"));
        new EscalationView(scan, Optional.empty(), Optional.empty()).annotate(List.of(item), true);
        assertThat(item.get("escalation")).isEqualTo(Map.of("state","UNCONFIGURED","startedAt",candidate.startedAt()));
    }
}
