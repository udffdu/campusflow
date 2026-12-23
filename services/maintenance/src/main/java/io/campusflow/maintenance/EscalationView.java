package io.campusflow.maintenance;

import io.campusflow.maintenance.EscalationScan.Limits;
import io.campusflow.maintenance.EscalationScan.Round;
import io.campusflow.maintenance.EscalationScan.Timing;
import io.campusflow.maintenance.EscalationStore.Entry;
import io.campusflow.maintenance.EscalationStore.Retry;
import java.util.*;
import org.springframework.stereotype.Component;

/** Read-only projection after management scope and dispatch permission checks. */
@Component
class EscalationView {
    // The eventual M3 store must read the complete order history in the caller's transaction.
    interface Records {
        List<Entry> entries(UUID orderId);
        Optional<Retry> pending(Round round);
    }

    private final EscalationScan scan;
    private final Optional<Limits> limits;
    private final Optional<Records> records;

    EscalationView(EscalationScan scan, Optional<Limits> limits, Optional<Records> records) {
        this.scan = scan;
        this.limits = limits;
        this.records = records;
    }

    void annotate(List<Map<String,Object>> orders, boolean detail) {
        var ids = orders.stream().map(o -> (UUID) o.get("id")).toList();
        var timings = scan.timings(ids, limits);
        for (var order : orders) {
            UUID id = (UUID) order.get("id");
            var timing = timings.get(id);
            var view = new LinkedHashMap<String,Object>();
            if ("COMPLETED".equals(order.get("status"))) {
                view.put("state", "CLOSED");
            } else if (timing == null) {
                view.put("state", "INVALID_HISTORY");
            } else {
                view.put("startedAt", timing.startedAt());
                if (timing.dueAt() == null) view.put("state", "UNCONFIGURED");
                else {
                    view.put("dueAt", timing.dueAt());
                    view.put("state", timing.overdue() ? "OVERDUE" : "ON_TIME");
                }
            }
            if (detail && records.isPresent()) addRecords(view, id, timing, records.get());
            order.put("escalation", view);
        }
    }

    private void addRecords(Map<String,Object> view, UUID id, Timing timing, Records source) {
        var entries = new ArrayList<>(source.entries(id));
        entries.sort(Comparator.comparing(Entry::occurredAt)
                .thenComparing(e -> e.candidate().round().entryId().toString()));
        var rows = new ArrayList<Map<String,Object>>();
        var rounds = new HashSet<Round>();
        for (var entry : entries) {
            var c = entry.candidate();
            var round = c.round();
            if (!id.equals(round.orderId()) || !rounds.add(round)) {
                throw new Failure(503, "ESCALATION_RECORDS_INVALID");
            }
            // Keep internal IDs, audit identities, recipients and failure details out of the browser.
            rows.add(Map.of("stage", round.status(), "dueAt", c.dueAt(), "occurredAt", entry.occurredAt(),
                    "current", timing != null && timing.round().equals(round)));
        }
        view.put("records", rows);
        if (timing != null && timing.overdue() && !rounds.contains(timing.round())) {
            source.pending(timing.round()).ifPresent(r -> view.put("retry",
                    Map.of("attempts", r.attempts(), "retryAt", r.retryAt())));
        }
    }
}
