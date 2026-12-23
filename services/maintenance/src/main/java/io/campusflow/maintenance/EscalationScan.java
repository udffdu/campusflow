package io.campusflow.maintenance;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;

/** Read-only, internal inspection. No schedule or default SLA before business review. */
@Component
class EscalationScan {
    record Limits(Duration dispatch, Duration start, Duration repair, Duration acceptance) {
        Limits {
            for (var d : List.of(dispatch, start, repair, acceptance)) {
                if (d.isZero() || d.isNegative()) throw new IllegalArgumentException("Expected positive stage limits");
            }
        }
    }

    // A return to IN_PROGRESS has a new history id, even for the same assignee.
    record Round(UUID orderId, String status, UUID entryId) {}
    record Candidate(Round round, long version, UUID departmentId, UUID roomId, Instant startedAt, Instant dueAt) {}
    record Batch(List<Candidate> due, List<UUID> invalidHistory, UUID nextAfter) {}
    private final JdbcTemplate db;

    EscalationScan(JdbcTemplate db) { this.db = db; }

    // Page the orders first. An early or damaged order must not stop a scan of later pages.
    private static final String QUERY = """
            with batch as (
                select id, status, version, department_id, room_id, created_at, assigned_at
                from work_orders
                where status <> 'COMPLETED' and %s
                order by id limit ?
            ), latest as (
                select distinct on (h.work_order_id) h.work_order_id, h.id, h.action, h.from_status,
                       h.status, h.occurred_at
                from work_order_history h join batch b on b.id=h.work_order_id
                where h.from_status is distinct from h.status
                order by h.work_order_id, h.occurred_at desc, h.id desc
            )
            select b.*, h.id entry_id, h.action, h.from_status, h.status entered_status, h.occurred_at,
                   statement_timestamp() checked_at
            from batch b left join latest h on h.work_order_id=b.id order by b.id
            """;

    Batch page(UUID after, int size, Limits limits) {
        return inspect(after, null, size, limits);
    }

    boolean stillDue(Candidate expected, Limits limits) {
        return inspect(null, expected.round().orderId(), 1, limits).due().contains(expected);
    }

    private Batch inspect(UUID after, UUID only, int size, Limits limits) {
        Objects.requireNonNull(limits);
        if (size < 1 || size > 500) throw new IllegalArgumentException("Invalid scan size");
        var sql = QUERY.formatted("(cast(? as uuid) is null or id > ?) and (cast(? as uuid) is null or id = ?)");
        return db.query(sql, rs -> {
            var due = new ArrayList<Candidate>();
            var invalid = new ArrayList<UUID>();
            UUID last = null;
            int count = 0;
            while (rs.next()) {
                if (++count > size) return new Batch(List.copyOf(due), List.copyOf(invalid), last);
                last = rs.getObject("id", UUID.class);
                var stage = stageFor(rs);
                if (stage == null) {
                    invalid.add(last);
                    continue;
                }
                var limit = stage.limit(limits);
                var start = rs.getTimestamp("occurred_at").toInstant();
                var now = rs.getTimestamp("checked_at").toInstant();
                if (isDue(start, now, limit)) {
                    var round = new Round(last, rs.getString("status"), rs.getObject("entry_id", UUID.class));
                    due.add(new Candidate(round, rs.getLong("version"), rs.getObject("department_id", UUID.class),
                            rs.getObject("room_id", UUID.class), start, start.plus(limit)));
                }
            }
            return new Batch(List.copyOf(due), List.copyOf(invalid), null);
        }, after, after, only, only, size + 1);
    }

    record Timing(Round round, Instant startedAt, Instant dueAt, boolean overdue) {}

    // Only IDs from the already scoped management page, in the same read snapshot.
    Map<UUID,Timing> timings(List<UUID> ids, Optional<Limits> limits) {
        if (ids.isEmpty()) return Map.of();
        return db.query(QUERY.formatted("id = any(?)"), rs -> {
            Map<UUID,Timing> result = new HashMap<>();
            while (rs.next()) {
                var stage = stageFor(rs);
                if (stage == null) continue;
                var id = rs.getObject("id", UUID.class);
                var round = new Round(id, rs.getString("status"), rs.getObject("entry_id", UUID.class));
                var start = rs.getTimestamp("occurred_at").toInstant();
                var limit = limits.map(stage::limit).orElse(null);
                var now = rs.getTimestamp("checked_at").toInstant();
                result.put(id, new Timing(round, start, limit == null ? null : start.plus(limit),
                        limit != null && isDue(start, now, limit)));
            }
            return result;
        }, new SqlArrayValue("uuid", ids.toArray()), ids.size());
    }

    private enum Stage {
        DISPATCH, START, REPAIR, ACCEPTANCE;

        Duration limit(Limits limits) {
            return switch (this) {
                case DISPATCH -> limits.dispatch();
                case START -> limits.start();
                case REPAIR -> limits.repair();
                case ACCEPTANCE -> limits.acceptance();
            };
        }
    }

    static boolean isDue(Instant start, Instant now, Duration limit) {
        return Duration.between(start, now).compareTo(limit) >= 0;
    }

    // Check the latest transition, never fall back to an older round or an unrelated updated_at.
    private static Stage stageFor(ResultSet rs) throws SQLException {
        var status = rs.getString("status");
        if (!status.equals(rs.getString("entered_status"))) return null;
        var at = rs.getTimestamp("occurred_at");
        var from = rs.getString("from_status");
        var action = rs.getString("action");
        if (at.before(rs.getTimestamp("created_at"))) return null;
        if ("PENDING_DISPATCH".equals(status)) {
            return "CREATED".equals(action) && from == null && at.equals(rs.getTimestamp("created_at"))
                    ? Stage.DISPATCH : null;
        }
        var assigned = rs.getTimestamp("assigned_at");
        if (assigned == null || assigned.before(rs.getTimestamp("created_at")) || at.before(assigned)) return null;
        if ("ASSIGNED".equals(status)) {
            return "ASSIGNED".equals(action) && "PENDING_DISPATCH".equals(from) && at.equals(assigned)
                    ? Stage.START : null;
        }
        for (var transition : Lifecycle.Action.values()) {
            if (transition.history.equals(action) && transition.from.equals(from) && transition.to.equals(status)) {
                return switch (transition) {
                    case START, REJECT -> Stage.REPAIR;
                    case COMPLETE -> Stage.ACCEPTANCE;
                    case PASS -> null;
                };
            }
        }
        return null;
    }
}
