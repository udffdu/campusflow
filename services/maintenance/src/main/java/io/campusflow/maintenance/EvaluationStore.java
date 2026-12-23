package io.campusflow.maintenance;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Local M3 persistence port. Implement only after schema review, using the caller's transaction. */
interface EvaluationStore {
    record Entry(UUID orderId, UUID reporterId, UUID assigneeId, int rating, String comment, Instant createdAt) {}

    Optional<Entry> find(UUID orderId);

    /** Must enforce one evaluation per order. Return false on a competing insert. */
    boolean insert(Entry entry);
}
