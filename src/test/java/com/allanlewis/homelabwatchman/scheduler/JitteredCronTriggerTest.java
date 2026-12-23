package com.allanlewis.homelabwatchman.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.support.SimpleTriggerContext;

class JitteredCronTriggerTest {

    private static final String EVERY_6H = "0 0 */6 * * *";
    private static final Duration JITTER = Duration.ofMinutes(5);

    /** Always returns the same offset, so tests can pin exact times. */
    private static RandomGenerator fixedOffset(Duration offset) {
        return new RandomGenerator() {
            @Override
            public long nextLong() {
                return offset.toMillis();
            }

            @Override
            public long nextLong(long origin, long bound) {
                return offset.toMillis();
            }
        };
    }

    private static SimpleTriggerContext at(String instant) {
        return new SimpleTriggerContext(Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @Test
    void landsWithinPlusOrMinusJitterOfEachCronTime() {
        Instant base = Instant.parse("2026-12-22T12:00:00Z");
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");

        for (int i = 0; i < 200; i++) {
            JitteredCronTrigger trigger = new JitteredCronTrigger(EVERY_6H, JITTER, ZoneOffset.UTC, random);
            assertThat(trigger.nextExecution(at("2026-12-22T09:30:00Z")))
                    .isBetween(base.minus(JITTER), base.plus(JITTER));
        }
    }

    @Test
    void anEarlyRunDoesNotPickTheSameCronSlotAgain() {
        JitteredCronTrigger trigger = new JitteredCronTrigger(EVERY_6H, JITTER, ZoneOffset.UTC, fixedOffset(Duration.ofMinutes(-4)));

        Instant first = trigger.nextExecution(at("2026-12-22T09:30:00Z"));
        // The scan ran at 11:56 and finished at 11:58 - still before the
        // 12:00 cron time it was jittered from.
        Instant second = trigger.nextExecution(at("2026-12-22T11:58:00Z"));

        assertThat(first).isEqualTo(Instant.parse("2026-12-22T11:56:00Z"));
        assertThat(second).isEqualTo(Instant.parse("2026-12-22T17:56:00Z"));
    }

    @Test
    void offsetsNeverAccumulateIntoDrift() {
        JitteredCronTrigger trigger = new JitteredCronTrigger(EVERY_6H, JITTER, ZoneOffset.UTC, fixedOffset(Duration.ofMinutes(4)));

        trigger.nextExecution(at("2026-12-22T09:30:00Z"));            // 12:04
        trigger.nextExecution(at("2026-12-22T12:05:00Z"));            // 18:04
        Instant third = trigger.nextExecution(at("2026-12-22T18:05:00Z"));

        assertThat(third).isEqualTo(Instant.parse("2026-12-23T00:04:00Z"));
    }

    @Test
    void anOffsetLandingInThePastIsClampedToNow() {
        JitteredCronTrigger trigger = new JitteredCronTrigger(EVERY_6H, JITTER, ZoneOffset.UTC, fixedOffset(Duration.ofMinutes(-5)));

        // Started at 11:58: the 12:00 slot's -5m offset would be 11:55.
        assertThat(trigger.nextExecution(at("2026-12-22T11:58:00Z"))).isEqualTo(Instant.parse("2026-12-22T11:58:00Z"));
    }

    @Test
    void zeroJitterIsAPlainCron() {
        JitteredCronTrigger trigger = new JitteredCronTrigger(EVERY_6H, Duration.ZERO, ZoneOffset.UTC, RandomGenerator.getDefault());

        assertThat(trigger.nextExecution(at("2026-12-22T09:30:00Z"))).isEqualTo(Instant.parse("2026-12-22T12:00:00Z"));
    }
}
