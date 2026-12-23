package io.campusflow.maintenance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.campusflow.maintenance.EscalationPreparation.Plan;
import io.campusflow.maintenance.EscalationScan.Candidate;
import io.campusflow.maintenance.EscalationScan.Limits;
import io.campusflow.maintenance.EscalationStore.Entry;
import io.campusflow.maintenance.EscalationStore.Retry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal single-round processor. No scheduler, public endpoint or delivery in this stage. */
@Service
class EscalationProcessor {
    enum Result { RECORDED, ALREADY_RECORDED, STALE, DEFERRED, RETRY_PENDING }

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final EscalationScan scan;
    private final EscalationPreparation preparation;
    private final Optional<EscalationStore> storage;

    EscalationProcessor(JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper json,
                        EscalationScan scan, EscalationPreparation preparation, Optional<EscalationStore> storage) {
        this.db = db;
        this.transaction = new TransactionTemplate(manager);
        this.json = json;
        this.scan = scan;
        this.preparation = preparation;
        this.storage = storage;
    }

    Result process(Candidate candidate, Limits limits, Duration retryDelay) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Escalation must start outside a transaction");
        }
        if (retryDelay.isNegative() || retryDelay.isZero()) throw new IllegalArgumentException("Invalid retry delay");
        var store = storage.orElseThrow(() -> new Failure(503, "ESCALATION_STORAGE_NOT_READY"));
        var skip = transaction.execute(tx -> check(store, candidate, limits));
        if (skip != null) return skip;

        // Never hold a database lock during recipient or system identity resolution.
        Plan plan;
        try {
            plan = preparation.prepare(candidate, limits);
        } catch (Failure error) {
            if ("ESCALATION_STALE".equals(error.code)) return Result.STALE;
            return retry(store, candidate, limits, retryDelay, reason(error));
        }

        try {
            return transaction.execute(tx -> {
                var result = check(store, candidate, limits);
                if (result != null) return result;
                return record(store, plan);
            });
        } catch (DataAccessException | TransactionException error) {
            // A separate transaction rechecks for an ambiguous commit before writing the failure.
            return retry(store, candidate, limits, retryDelay, "ESCALATION_TRANSACTION_FAILED");
        }
    }

    // null means eligible for the current transaction only. Lock before reading history or retry state.
    private Result check(EscalationStore store, Candidate c, Limits limits) {
        var id = c.round().orderId();
        if (db.queryForList("select id from work_orders where id=? for update", UUID.class, id).isEmpty()
                || !scan.stillDue(c, limits)) return Result.STALE;
        if (store.recorded(c.round())) return Result.ALREADY_RECORDED;
        var pending = store.pending(c.round());
        if (pending.isPresent() && now().isBefore(pending.get().retryAt())) return Result.DEFERRED;
        return null;
    }

    private Result record(EscalationStore store, Plan plan) {
        var c = plan.candidate();
        var order = c.round().orderId();
        var notices = new HashMap<UUID, UUID>();
        for (var person : plan.recipients()) notices.put(person, UUID.randomUUID());
        var entry = new Entry(c, UUID.randomUUID(), plan.auditActor(), now(), notices);
        if (!store.insert(entry)) return Result.ALREADY_RECORDED;

        db.update("insert into audit_outbox(event_id,work_order_id,payload,created_at) values(?,?,?,?)",
                entry.auditEvent(), order, audit(entry), Timestamp.from(entry.occurredAt()));
        entry.noticeByRecipient().forEach((person, event) ->
                WorkOrderNotices.queue(db, event, order, person, "维修工单超时，请查看处理"));
        return Result.RECORDED;
    }

    private String audit(Entry entry) {
        var c = entry.candidate();
        try {
            return json.writeValueAsString(Map.of(
                    "eventId", entry.auditEvent(), "actorId", entry.systemActor(), "departmentId", c.departmentId(),
                    "action", "MAINTENANCE.ESCALATED", "objectType", "WORK_ORDER", "objectId", c.round().orderId(),
                    "outcome", "SUCCESS", "occurredAt", entry.occurredAt()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize escalation audit", e);
        }
    }

    private Result retry(EscalationStore store, Candidate c, Limits limits, Duration delay, String reason) {
        return transaction.execute(tx -> {
            var result = check(store, c, limits);
            if (result != null) return result;
            long previous = store.pending(c.round()).map(Retry::attempts).orElse(0L);
            var failedAt = now();
            store.failed(c.round(), new Retry(Math.incrementExact(previous), reason, failedAt, failedAt.plus(delay)));
            return Result.RETRY_PENDING;
        });
    }

    private Instant now() {
        return db.queryForObject("select clock_timestamp()", Timestamp.class).toInstant();
    }

    private static String reason(Failure error) {
        return switch (error.code) {
            case "D_ESCALATION_DIRECTORY_NOT_READY", "D_ESCALATION_AUDIT_NOT_READY",
                 "D_ESCALATION_DIRECTORY_INVALID", "D_ESCALATION_NO_RECIPIENT",
                 "D_ACCESS_DENIED", "D_UNAVAILABLE" -> error.code;
            default -> "ESCALATION_PREPARATION_FAILED";
        };
    }
}
