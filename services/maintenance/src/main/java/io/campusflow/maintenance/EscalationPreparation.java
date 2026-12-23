package io.campusflow.maintenance;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** M3 ports only. No assumptions about D's URL, transport or service identity. */
@Component
class EscalationPreparation {
    record Scope(UUID departmentId, UUID roomId) {}

    // A future adapter must exhaust pagination and reject partial or unauthorized results.
    interface Recipients {
        Directory resolve(Scope scope);
    }
    record Directory(Scope scope, boolean complete, Set<UUID> authorizedIds) {}

    // Separate from recipients: no implicit use of the reporter, assignee or original dispatcher.
    interface AuditIdentity {
        UUID systemActor();
    }

    record Plan(EscalationScan.Candidate candidate, Set<UUID> recipients, UUID auditActor) {}

    private final EscalationScan scan;
    private final Optional<Recipients> recipients;
    private final Optional<AuditIdentity> auditIdentity;

    EscalationPreparation(EscalationScan scan, Optional<Recipients> recipients, Optional<AuditIdentity> auditIdentity) {
        this.scan = scan;
        this.recipients = recipients;
        this.auditIdentity = auditIdentity;
    }

    // Preparation never writes. A future transaction must lock and recheck before recording the round.
    Plan prepare(EscalationScan.Candidate candidate, EscalationScan.Limits limits) {
        requireCurrent(candidate, limits);
        var directory = recipients.orElseThrow(() -> new Failure(503, "D_ESCALATION_DIRECTORY_NOT_READY"));
        var identity = auditIdentity.orElseThrow(() -> new Failure(503, "D_ESCALATION_AUDIT_NOT_READY"));
        var scope = new Scope(candidate.departmentId(), candidate.roomId());
        var result = directory.resolve(scope);
        if (result == null || !scope.equals(result.scope()) || !result.complete() || result.authorizedIds() == null
                || result.authorizedIds().stream().anyMatch(java.util.Objects::isNull)) {
            throw new Failure(503, "D_ESCALATION_DIRECTORY_INVALID");
        }
        var ids = Set.copyOf(result.authorizedIds());
        if (ids.isEmpty()) throw new Failure(503, "D_ESCALATION_NO_RECIPIENT");
        UUID actor = identity.systemActor();
        if (actor == null) throw new Failure(503, "D_ESCALATION_AUDIT_NOT_READY");
        requireCurrent(candidate, limits);
        return new Plan(candidate, ids, actor);
    }

    private void requireCurrent(EscalationScan.Candidate candidate, EscalationScan.Limits limits) {
        if (!scan.stillDue(candidate, limits)) throw new Failure(409, "ESCALATION_STALE");
    }
}
