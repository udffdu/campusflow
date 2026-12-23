package io.campusflow.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Real V1-V5 and HTTP authorization client. Only the D server and unreviewed evaluation store are doubles. */
@SpringBootTest
@AutoConfigureMockMvc
class EvaluationTest {
    static final String BASE = "/api/v1/maintenance";
    static final String VALID = """
            {"expectedVersion":5,"rating":5,"comment":"  private text  "}
            """;
    static final UUID OWNER = UUID.randomUUID(), WORKER = UUID.randomUUID(), DEPT = UUID.randomUUID();
    static final UUID OTHER = UUID.randomUUID(), MANAGER = UUID.randomUUID(), FOREIGN = UUID.randomUUID();
    static final String KEY = UUID.randomUUID().toString();
    static final ObjectMapper JSON = new ObjectMapper();
    static EmbeddedPostgres pg;
    static HttpServer directory;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry props) throws IOException {
        pg = EmbeddedPostgres.builder().setPort(0).setServerConfig("listen_addresses","127.0.0.1").start();
        directory = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        directory.createContext("/internal/v1/authorization", exchange -> {
            var body = JSON.readTree(exchange.getRequestBody());
            String token = body.path("sessionToken").asText();
            boolean service = ("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization"));
            var permissions = switch (token) {
                case "owner" -> List.of("maintenance.read.own", "maintenance.evaluate");
                case "other", "inactive", "bad", "self" -> List.of("maintenance.evaluate");
                case "worker" -> List.of("maintenance.repair");
                case "manager", "foreign", "managerWorker" -> List.of("maintenance.read.scope", "maintenance.dispatch");
                case "readOnly" -> List.of("maintenance.read.scope");
                default -> List.<String>of();
            };
            UUID actor = switch (token) {
                case "other" -> OTHER;
                case "worker", "self", "managerWorker" -> WORKER;
                case "manager", "foreign", "readOnly" -> MANAGER;
                default -> OWNER;
            };
            Object result = Map.of("allowed", permissions.contains(body.path("permission").asText()),
                    "identity", Map.of("id", actor, "departmentId", token.equals("foreign") ? FOREIGN : DEPT,
                    "active", !token.equals("inactive"), "roles", List.of("MEMBER"), "permissions", permissions));
            if (token.equals("expired")) result = Map.of("allowed", false);
            if (token.equals("bad")) result = Map.of("allowed", true);
            byte[] bytes = JSON.writeValueAsBytes(result);
            exchange.sendResponseHeaders(!service || token.equals("down") ? 503 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        directory.start();
        props.add("spring.datasource.url", () -> pg.getJdbcUrl("postgres","postgres"));
        props.add("spring.datasource.username", () -> "postgres");
        props.add("spring.datasource.password", () -> "");
        props.add("maintenance.lifecycle-enabled", () -> true);
        props.add("maintenance.service-key", () -> KEY);
        props.add("maintenance.d-url", () -> "http://127.0.0.1:" + directory.getAddress().getPort());
        props.add("maintenance.cookie-secure", () -> false);
    }

    @AfterAll static void close() throws IOException { directory.stop(0); pg.close(); }

    // A test-only observer of committed writes, not a substitute for the future PostgreSQL constraint.
    static class TestStore implements EvaluationStore {
        final Map<UUID,Entry> saved = new ConcurrentHashMap<>();
        public Optional<Entry> find(UUID id) { return Optional.ofNullable(saved.get(id)); }
        public boolean insert(Entry entry) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                public void afterCommit() { saved.put(entry.orderId(), entry); }
            });
            return true;
        }
    }
    @TestConfiguration static class Storage {
        @Bean TestStore testStore() { return new TestStore(); }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired TestStore store;
    @Autowired ObjectMapper mapper;
    UUID id;
    String path;

    @BeforeEach void completedOrder() {
        id = UUID.randomUUID();
        path = BASE + "/work-orders/" + id + "/evaluation";
        db.update("""
                insert into work_orders(id, reporter_id, room_id, department_id, resource_version, fault_type,
                    description, status, created_at, updated_at, version, dispatcher_id, assignee_id, assigned_at)
                values(?,?,?,?,1,'OTHER','lamp fault','COMPLETED',now(),now(),5,?,?,now())
                """, id, OWNER, UUID.randomUUID(), DEPT, MANAGER, WORKER);
        db.update("""
                insert into maintenance_intents(work_order_id,operation_version,room_id,target,created_at,sync_status)
                select id,5,room_id,'RELEASED',now(),'CONFIRMED' from work_orders where id=?
                """, id);
    }

    ResultActions submit(String user, String key, String body) throws Exception {
        var res = mvc.perform(get(BASE + "/csrf")).andReturn().getResponse();
        var req = post(path).cookie(res.getCookie("M3-XSRF-TOKEN"))
                .header("X-M3-XSRF-TOKEN", JSON.readTree(res.getContentAsString()).get("token").asText())
                .contentType("application/json").content(body);
        if (user != null) req.cookie(new Cookie("CF_SESSION",user));
        if (key != null) req.header("Idempotency-Key", key);
        return mvc.perform(req);
    }

    ResultActions detail(String prefix,String token) throws Exception {
        return mvc.perform(get(BASE + prefix + "/work-orders/" + id).cookie(new Cookie("CF_SESSION",token)));
    }

    void checkEffects(int successes) {
        for (String table : List.of("work_order_history","lifecycle_results","audit_outbox"))
            assertThat(db.queryForObject("select count(*) from " + table + " where work_order_id=?",Integer.class,id))
                    .as(table).isEqualTo(successes);
        assertThat(db.queryForObject("select version from work_orders where id=?",Long.class,id)).isEqualTo(5L + successes);
        assertThat(db.queryForObject("select status from work_orders where id=?",String.class,id)).isEqualTo("COMPLETED");
        assertThat(db.queryForList("select operation_version from maintenance_intents where work_order_id=?",Long.class,id))
                .containsExactly(5L);
        assertThat(store.find(id).isPresent()).isEqualTo(successes == 1);
    }

    @Test void authorizationAndCsrfFailClosed() throws Exception {
        for (String token : new String[]{null,"inactive","expired"})
            submit(token,"e",VALID).andExpect(status().isUnauthorized());
        for (String token : List.of("worker","manager","revoked"))
            submit(token,"e",VALID).andExpect(status().isForbidden());
        for (String token : List.of("down","bad"))
            submit(token,"e",VALID).andExpect(status().isServiceUnavailable());
        mvc.perform(post(path).cookie(new Cookie("CF_SESSION","owner"),new Cookie("XSRF-TOKEN","d"))
                .header("X-XSRF-TOKEN","d").header("Idempotency-Key","e").contentType("application/json").content(VALID))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        checkEffects(0);
    }

    @Test void onlyActualReporterCanEvaluateOrReplay() throws Exception {
        submit("other","e",VALID).andExpect(status().isNotFound());
        checkEffects(0);
        submit("owner","e",VALID).andExpect(status().isOk());
        submit("other","e",VALID).andExpect(status().isNotFound());
        submit("revoked","e",VALID).andExpect(status().isForbidden());
        checkEffects(1);
    }

    @Test void selfEvaluationAndIncompleteOrdersRejected() throws Exception {
        db.update("update work_orders set status='PENDING_DISPATCH',assignee_id=null,dispatcher_id=null,assigned_at=null where id=?", id);
        submit("owner","e",VALID).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EVALUATION_NOT_COMPLETED"));
        db.update("update work_orders set status='COMPLETED',reporter_id=?,assignee_id=?,dispatcher_id=?,assigned_at=now() where id=?",
                WORKER, WORKER, MANAGER, id);
        submit("self","e",VALID).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SELF_EVALUATION_FORBIDDEN"));
        for (var stage : List.of("ASSIGNED","IN_PROGRESS","PENDING_ACCEPTANCE")) {
            db.update("update work_orders set status=?,reporter_id=? where id=?",stage,OWNER,id);
            submit("owner","e",VALID).andExpect(status().isConflict());
        }
        db.update("update work_orders set status='COMPLETED' where id=?", id);
        submit("owner","e",VALID.replaceFirst(":5,",":4,")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EVALUATION_CONFLICT"));
        checkEffects(0);
    }

    @Test void rejectCoercionForgedFieldsAndBadKeys() throws Exception {
        for (Object rating : List.of(0,6,4.5,5.0,"5",true,4294967297L))
            submit("owner","e",mapper.writeValueAsString(Map.of("expectedVersion",5,"rating",rating)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_RATING"));
        for (String field : List.of("actorId","reporterId","status","departmentId","assigneeId","createdAt"))
            submit("owner","e",mapper.writeValueAsString(Map.of("expectedVersion",5,"rating",5,field,"fake")))
                    .andExpect(status().isBadRequest());
        for (String key : new String[]{null,"","bad key","x".repeat(129)})
            submit("owner",key,VALID).andExpect(status().isBadRequest());
        for (String body : List.of("{}",VALID.replaceFirst(":5,",":5.1,"),VALID.replaceFirst(":5,",":0,"),
                mapper.writeValueAsString(Map.of("expectedVersion",5,"rating",5,"comment",123)),
                VALID.replace("private text","💡".repeat(501))))
            submit("owner","e",body).andExpect(status().isBadRequest());
        path += "?reporterId=" + OWNER;
        submit("owner","e",VALID).andExpect(status().isBadRequest());
        checkEffects(0);
    }

    @Test void codePointAndRatingBoundaries() throws Exception {
        String text = "💡".repeat(500);
        submit("owner","a".repeat(128),mapper.writeValueAsString(Map.of("expectedVersion",5,"rating",1,"comment",text)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evaluation.rating").value(1));
        assertThat(store.find(id).orElseThrow().comment()).isEqualTo(text);
        checkEffects(1);
    }

    @Test void optionalTextNormalizesAndReplays() throws Exception {
        String body = mapper.writeValueAsString(Map.of("expectedVersion",5,"rating",5));
        submit("owner","e",body).andExpect(status().isOk());
        submit("owner","e",VALID.replace("private text","")).andExpect(status().isOk());
        assertThat(store.find(id).orElseThrow().comment()).isNull();
        checkEffects(1);
    }

    @Test void replayVisibilityAndAuditAreScoped() throws Exception {
        String first = submit("owner","e",VALID).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(6)).andExpect(jsonPath("$.evaluation.comment").value("private text"))
                .andReturn().getResponse().getContentAsString();
        var replay = submit("owner","e",VALID.replace("  private text  ","private text"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(replay.getContentAsString()).isEqualTo(first);
        submit("owner","e",VALID.replace("private","new")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        submit("owner","new",VALID.replaceFirst(":5,",":6,")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_EVALUATED"));
        checkEffects(1);
        var entry = store.find(id).orElseThrow();
        assertThat(entry.reporterId()).isEqualTo(OWNER);
        assertThat(entry.assigneeId()).isEqualTo(WORKER);
        var detail = detail("","owner").andExpect(status().isOk())
                .andExpect(jsonPath("$.evaluation.comment").value("private text"))
                .andExpect(jsonPath("$.maintenanceSync").value("CONFIRMED"))
                .andExpect(jsonPath("$.history[0].action").value("EVALUATED"))
                .andExpect(jsonPath("$.history[0].actorId").value(OWNER.toString()))
                .andExpect(jsonPath("$.history[0].fromStatus").value("COMPLETED"))
                .andExpect(jsonPath("$.history[0].toStatus").value("COMPLETED"))
                .andReturn().getResponse();
        var snapshot = JSON.readTree(detail.getContentAsString());
        assertThat(snapshot.at("/history/0/occurredAt")).isEqualTo(snapshot.get("updatedAt"));
        assertThat(snapshot.at("/evaluation/createdAt")).isEqualTo(snapshot.get("updatedAt"));
        detail("/management","manager").andExpect(status().isOk())
                .andExpect(jsonPath("$.evaluation.comment").value("private text"));
        detail("/management","readOnly").andExpect(status().isOk()).andExpect(jsonPath("$.evaluation").doesNotExist());
        detail("/management","foreign").andExpect(status().isNotFound());
        detail("/management","managerWorker").andExpect(status().isOk())
                .andExpect(jsonPath("$.evaluation.rating").value(5))
                .andExpect(jsonPath("$.evaluation.comment").doesNotExist());
        var worker = detail("/repair","worker").andExpect(status().isOk())
                .andExpect(jsonPath("$.evaluation.rating").value(5)).andReturn().getResponse();
        assertThat(worker.getContentAsString()).doesNotContain("private text","comment");
        String payload = db.queryForObject("select payload from audit_outbox where work_order_id=?",String.class,id);
        assertThat(payload).contains("MAINTENANCE.EVALUATED",OWNER.toString(),DEPT.toString()).doesNotContain("private text");
    }

    @Test void concurrentRetries() throws Exception { race(true); }
    @Test void concurrentDifferentKeys() throws Exception { race(false); }
    void race(boolean sameKey) throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> responses = new ArrayList<>();
            for (String key : List.of("first",sameKey ? "first" : "second"))
                responses.add(pool.submit(() -> {
                    barrier.await(10,TimeUnit.SECONDS);
                    return submit("owner",key,VALID).andReturn().getResponse().getStatus();
                }));
            assertThat(List.of(responses.getFirst().get(20, TimeUnit.SECONDS),responses.getLast().get(20,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200,sameKey ? 200 : 409);
        }
        checkEffects(1);
    }

    @Test void finalInsertFailureRollsBackAndAllowsRetry() throws Exception {
        db.execute("""
                create function fail_evaluation() returns trigger language plpgsql as $$
                begin raise exception 'injected failure'; end $$
                """);
        db.execute("create trigger injected before insert on lifecycle_results for each row execute function fail_evaluation()");
        try {
            submit("owner","e",VALID).andExpect(status().isInternalServerError());
            checkEffects(0);
        } finally {
            db.execute("drop trigger injected on lifecycle_results");
            db.execute("drop function fail_evaluation()");
        }
        submit("owner","e",VALID).andExpect(status().isOk());
        checkEffects(1);
    }
}
