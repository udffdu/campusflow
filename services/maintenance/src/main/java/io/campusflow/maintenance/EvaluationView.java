package io.campusflow.maintenance;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Called only after the underlying detail query has enforced ownership or management scope. */
@Component
class EvaluationView {
    record Full(int rating, String comment, Instant createdAt) {}
    private final Optional<EvaluationStore> storage;

    EvaluationView(Optional<EvaluationStore> storage) { this.storage = storage; }

    static Full full(EvaluationStore.Entry entry) {
        return new Full(entry.rating(), entry.comment(), entry.createdAt());
    }

    void annotate(Map<String,Object> detail, boolean ratingOnly) {
        if (!"COMPLETED".equals(detail.get("status"))) return;
        UUID id = (UUID) detail.get("id");
        storage.flatMap(store -> store.find(id)).ifPresent(entry -> {
            if (!id.equals(entry.orderId())) throw new IllegalStateException("Mismatched evaluation");
            detail.put("evaluation", ratingOnly ? Map.of("rating", entry.rating()) : full(entry));
        });
    }
}
