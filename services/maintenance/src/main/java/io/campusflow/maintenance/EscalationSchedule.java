package io.campusflow.maintenance;

import io.campusflow.maintenance.EscalationPreparation.AuditIdentity;
import io.campusflow.maintenance.EscalationPreparation.Recipients;
import io.campusflow.maintenance.EscalationProcessor.Result;
import io.campusflow.maintenance.EscalationScan.Limits;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Dedicated fixed-delay worker. No production policy or adapters until review. */
@Component
@ConditionalOnProperty(name = "maintenance.escalation-enabled", havingValue = "true")
class EscalationSchedule implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(EscalationSchedule.class);

    record Policy(int pageSize, Duration interval, Duration retryDelay) {
        Policy {
            if (pageSize < 1 || pageSize > 500 || interval.toMillis() < 1
                    || retryDelay.isZero() || retryDelay.isNegative()) {
                throw new IllegalArgumentException("Invalid escalation schedule");
            }
        }
    }

    private final Worker worker;
    private ScheduledExecutorService timer;

    EscalationSchedule(EscalationScan scan, EscalationProcessor processor, Optional<Limits> limits,
                       Optional<Policy> policy, Optional<EscalationStore> store,
                       Optional<Recipients> recipients, Optional<AuditIdentity> identity) {
        worker = limits.isPresent() && policy.isPresent() && store.isPresent()
                && recipients.isPresent() && identity.isPresent()
                ? new Worker(scan, processor, limits.get(), policy.get()) : null;
    }

    @Override public void afterSingletonsInstantiated() {
        if (timer != null) return;
        if (worker == null) {
            log.warn("Escalation disabled: missing policy, stage limits, storage or D adapters");
            return;
        }
        var delay = worker.policy.interval().toMillis();
        timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("m3-escalation").factory());
        timer.scheduleWithFixedDelay(worker::tick, delay, delay, TimeUnit.MILLISECONDS);
    }

    boolean running() { return timer != null && !timer.isShutdown(); }

    @PreDestroy void stop() {
        if (timer == null) return;
        timer.shutdown();
        try {
            if (timer.awaitTermination(1, TimeUnit.SECONDS)) return;
            timer.shutdownNow();
            if (!timer.awaitTermination(4, TimeUnit.SECONDS)) log.warn("Escalation worker still stopping");
        } catch (InterruptedException e) {
            timer.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    record Report(Map<Result, Integer> results, int invalidHistory, int failed, boolean more) {}

    // One page per invocation. The only caller in production is the serial timer above.
    static final class Worker {
        private final EscalationScan scan;
        private final EscalationProcessor processor;
        private final Limits limits;
        private final Policy policy;
        private UUID after;

        Worker(EscalationScan scan, EscalationProcessor processor, Limits limits, Policy policy) {
            this.scan = scan;
            this.processor = processor;
            this.limits = limits;
            this.policy = policy;
        }

        void tick() {
            try {
                var report = nextPage();
                if (report.failed() > 0 || report.invalidHistory() > 0
                        || report.results().containsKey(Result.RETRY_PENDING)) {
                    log.warn("Escalation page needs attention: {}", report);
                } else {
                    log.debug("Escalation page: {}", report);
                }
            } catch (RuntimeException e) {
                // A failed periodic invocation would otherwise suppress all future ticks.
                log.warn("Escalation page failed, retaining cursor ({})", e.getClass().getSimpleName());
            }
        }

        Report nextPage() {
            var batch = scan.page(after, policy.pageSize(), limits);
            var results = new EnumMap<Result, Integer>(Result.class);
            int failed = 0;
            for (var candidate : batch.due()) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                try {
                    var result = processor.process(candidate, limits, policy.retryDelay());
                    results.merge(result, 1, Integer::sum);
                } catch (RuntimeException e) {
                    // No durable retry can be assumed here. Revisit on the next sweep.
                    failed++;
                }
            }
            after = batch.nextAfter();
            return new Report(Map.copyOf(results), batch.invalidHistory().size(), failed, after != null);
        }
    }
}
