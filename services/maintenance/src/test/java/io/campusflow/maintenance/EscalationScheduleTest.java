package io.campusflow.maintenance;

import static io.campusflow.maintenance.EscalationPreparation.*;
import static io.campusflow.maintenance.EscalationScan.*;
import static org.assertj.core.api.Assertions.*;

import io.campusflow.maintenance.EscalationSchedule.Policy;
import io.campusflow.maintenance.EscalationStore.Entry;
import io.campusflow.maintenance.EscalationStore.Retry;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class EscalationScheduleTest {
    private static final Duration DELAY = Duration.ofMillis(10);
    private static final Policy POLICY = new Policy(4, DELAY, Duration.ofMinutes(1));
    private static final Limits LIMITS = new Limits(DELAY, DELAY, DELAY, DELAY);

    // The timer tests only scan empty pages. The actual write path is exercised in EscalationProcessorTest.
    private final Recipients directory = scope -> { throw new AssertionError(); };
    private final AuditIdentity identity = () -> { throw new AssertionError(); };
    private final EscalationStore store = new EscalationStore() {
        public boolean recorded(Round r) { throw new AssertionError(); }
        public Optional<Retry> pending(Round r) { throw new AssertionError(); }
        public boolean insert(Entry entry) { throw new AssertionError(); }
        public void failed(Round round, Retry retry) { throw new AssertionError(); }
    };

    private ApplicationContextRunner context(EscalationScan scan, Class<?> missing) {
        var runner = new ApplicationContextRunner().withUserConfiguration(EscalationSchedule.class)
                .withBean(EscalationScan.class, () -> scan)
                .withBean(EscalationProcessor.class, () -> new EscalationProcessor(
                        null, new DataSourceTransactionManager(), null, scan,
                        new EscalationPreparation(scan, Optional.of(directory), Optional.of(identity)),
                        Optional.of(store)));
        if (missing != Recipients.class) runner = runner.withBean(Recipients.class, () -> directory);
        if (missing != AuditIdentity.class) runner = runner.withBean(AuditIdentity.class, () -> identity);
        if (missing != EscalationStore.class) runner = runner.withBean(EscalationStore.class, () -> store);
        if (missing != Policy.class) runner = runner.withBean(Policy.class, () -> POLICY);
        if (missing != Limits.class) runner = runner.withBean(Limits.class, () -> LIMITS);
        return runner;
    }

    @Test void defaultOffAndEachMissingPrerequisiteBlocksStart() {
        var scan = new EscalationScan(null) {
            @Override Batch page(UUID after, int size, Limits limits) { throw new AssertionError(); }
        };
        context(scan, null).run(ctx -> assertThat(ctx).doesNotHaveBean(EscalationSchedule.class));
        for (var missing : List.of(Recipients.class, AuditIdentity.class, EscalationStore.class,
                Policy.class, Limits.class)) {
            context(scan, missing).withPropertyValues("maintenance.escalation-enabled=true")
                    .run(ctx -> assertThat(ctx.getBean(EscalationSchedule.class).running())
                            .as("missing %s", missing).isFalse());
        }
    }

    @Test void timerResumesSamePageAfterFailureAndStopsWithContext() {
        var cursor = UUID.randomUUID();
        var seen = new CopyOnWriteArrayList<UUID>();
        var resumed = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var threads = ConcurrentHashMap.<Thread>newKeySet();
        var scan = new EscalationScan(null) {
            @Override Batch page(UUID after, int size, Limits limits) {
                assertThat(size).isEqualTo(POLICY.pageSize());
                assertThat(limits).isSameAs(LIMITS);
                threads.add(Thread.currentThread());
                seen.add(after);
                switch (seen.size()) {
                    case 1: return new Batch(List.of(), List.of(), cursor);
                    case 2: throw new IllegalStateException("temporary scan failure");
                    case 3: return new Batch(List.of(), List.of(), null);
                    default:
                        resumed.countDown();
                        try {
                            new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            stopped.countDown();
                        }
                        return new Batch(List.of(), List.of(), null);
                }
            }
        };
        context(scan, null).withPropertyValues("maintenance.escalation-enabled=true").run(ctx -> {
            var timer = ctx.getBean(EscalationSchedule.class);
            assertThat(timer.running()).isTrue();
            timer.afterSingletonsInstantiated();
            assertThat(resumed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(seen).containsExactly(null, cursor, cursor, null);
            assertThat(threads).hasSize(1);
        });
        assertThat(stopped.getCount()).isZero();
        assertThat(seen).hasSize(4);
    }

    @Test void rejectsInvalidPolicyBeforeScheduling() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Policy(0, DELAY, DELAY));
        assertThatIllegalArgumentException().isThrownBy(() -> new Policy(501, DELAY, DELAY));
        assertThatIllegalArgumentException().isThrownBy(() -> new Policy(1, Duration.ofNanos(1), DELAY));
        assertThatIllegalArgumentException().isThrownBy(() -> new Policy(1, DELAY, Duration.ZERO));
        assertThatIllegalArgumentException().isThrownBy(() -> new Policy(1, DELAY, DELAY.negated()));
    }
}
