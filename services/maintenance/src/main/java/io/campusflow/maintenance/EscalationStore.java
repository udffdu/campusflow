package io.campusflow.maintenance;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import io.campusflow.maintenance.EscalationScan.Candidate;
import io.campusflow.maintenance.EscalationScan.Round;

/**
 * M3 persistence boundary. All calls run in the caller's transaction under the work order lock.
 * No production adapter until the escalation schema is reviewed.
 */
interface EscalationStore {
    record Entry(Candidate candidate, UUID auditEvent, UUID systemActor, Instant occurredAt,
                 Map<UUID, UUID> noticeByRecipient) {
        public Entry {
            noticeByRecipient = Map.copyOf(noticeByRecipient);
        }
    }

    record Retry(long attempts, String reason, Instant failedAt, Instant retryAt) {}

    boolean recorded(Round round);
    Optional<Retry> pending(Round round);

    /** Enforce round uniqueness and retire any pending retry on success. False means already recorded. */
    boolean insert(Entry entry);

    /** Keep the failure trace, never replace a successful round. No exception text or credentials. */
    void failed(Round round, Retry retry);
}
