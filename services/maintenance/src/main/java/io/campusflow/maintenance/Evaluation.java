package io.campusflow.maintenance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Evaluation {
    // JsonNode preserves numeric types. Jackson otherwise accepts e.g. 4.5 as 4.
    record Input(JsonNode expectedVersion, JsonNode rating, JsonNode comment) {}
    record Command(long expectedVersion, int rating, String comment) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Optional<EvaluationStore> storage;

    Evaluation(JdbcTemplate db, ObjectMapper json, Optional<EvaluationStore> storage) {
        this.db = db;
        this.json = json;
        this.storage = storage;
    }

    static Command validate(Input input, String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}"))
            throw new Failure(400, "INVALID_IDEMPOTENCY_KEY");
        if (input == null || input.expectedVersion() == null || !input.expectedVersion().isIntegralNumber()
                || !input.expectedVersion().canConvertToLong() || input.expectedVersion().longValue() < 1)
            throw new Failure(400, "INVALID_VERSION");
        var rating = input.rating();
        if (rating == null || !rating.isIntegralNumber() || !rating.canConvertToInt()
                || rating.intValue() < 1 || rating.intValue() > 5)
            throw new Failure(400, "INVALID_RATING");
        var text = input.comment();
        String comment = null;
        if (text != null && !text.isNull()) {
            if (!text.isTextual()) throw new Failure(400, "INVALID_COMMENT");
            String value = text.textValue().strip();
            if (value.codePointCount(0, value.length()) > 500 || value.indexOf(0) >= 0
                    || value.codePoints().anyMatch(c -> c >= 0xD800 && c <= 0xDFFF))
                throw new Failure(400, "INVALID_COMMENT");
            if (!value.isEmpty()) comment = value;
        }
        return new Command(input.expectedVersion().longValue(), rating.intValue(), comment);
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Cannot encode evaluation", e); }
    }

    @Transactional
    public String submit(UUID actor, UUID id, String key, Input input) {
        Command command = validate(input, key);
        // Serialize competing keys on the owned order. Never serve a replay before the ownership check.
        var rows = db.queryForList("""
                select assignee_id,department_id,status,version from work_orders
                where id=? and reporter_id=? for update
                """, id, actor);
        if (rows.isEmpty()) throw new Failure(404, "NOT_FOUND");
        var order = rows.getFirst();
        UUID assignee = (UUID) order.get("assignee_id");
        if (actor.equals(assignee)) throw new Failure(403, "SELF_EVALUATION_FORBIDDEN");
        if (!"COMPLETED".equals(order.get("status")) || assignee == null)
            throw new Failure(409, "EVALUATION_NOT_COMPLETED");

        // No storage or successful responses before schema approval.
        var store = storage.orElseThrow(() -> new Failure(503, "EVALUATION_STORAGE_NOT_READY"));
        String canonical = encode(command);
        var prior = db.queryForList("""
                select canonical_content,response_json from lifecycle_results
                where actor_id=? and action='EVALUATE' and work_order_id=? and idempotency_key=?
                """, actor, id, key);
        if (!prior.isEmpty()) {
            var saved = prior.getFirst();
            if (!canonical.equals(saved.get("canonical_content"))) throw new Failure(409, "IDEMPOTENCY_CONFLICT");
            if (saved.get("response_json") == null) throw new IllegalStateException("Incomplete evaluation result");
            return (String) saved.get("response_json");
        }
        if ((long) order.get("version") != command.expectedVersion()) throw new Failure(409, "EVALUATION_CONFLICT");

        if (store.find(id).isPresent()) throw new Failure(409, "ALREADY_EVALUATED");
        var now = WorkOrderHistory.transitionTime(db, id);
        var time = Timestamp.from(now);
        var entry = new EvaluationStore.Entry(id, actor, assignee, command.rating(), command.comment(), now);
        if (!store.insert(entry)) throw new Failure(409, "ALREADY_EVALUATED");
        int changed = db.update("""
                update work_orders set updated_at=?,version=version+1
                where id=? and reporter_id=? and status='COMPLETED' and version=?
                """, time, id, actor, command.expectedVersion());
        if (changed != 1) throw new Failure(409, "EVALUATION_CONFLICT");
        // History and audit are shared with other roles. Never copy the free text into either.
        db.update("""
                insert into work_order_history(id,work_order_id,actor_id,status,occurred_at,action,from_status,assignee_id)
                values(?,?,?,'COMPLETED',?,'EVALUATED','COMPLETED',?)
                """, UUID.randomUUID(), id, actor, time, assignee);
        UUID event = UUID.randomUUID();
        String payload = encode(Map.of("eventId", event, "actorId", actor, "departmentId", order.get("department_id"),
                "action", "MAINTENANCE.EVALUATED", "objectType", "WORK_ORDER", "objectId", id,
                "outcome", "SUCCESS", "occurredAt", now));
        db.update("insert into audit_outbox(event_id,work_order_id,payload,created_at) values(?,?,?,?)",
                event, id, payload, time);
        String response = encode(Map.of("id", id, "version", command.expectedVersion() + 1,
                "status", "COMPLETED", "updatedAt", now, "evaluation", EvaluationView.full(entry)));
        db.update("""
                insert into lifecycle_results(actor_id,action,work_order_id,idempotency_key,canonical_content,response_json)
                values(?,'EVALUATE',?,?,?,?)
                """, actor, id, key, canonical, response);
        return response;
    }
}
