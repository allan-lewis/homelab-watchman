package com.allanlewis.homelabwatchman.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.TriggerContext;
import org.springframework.scheduling.support.CronExpression;

/**
 * A cron schedule where each run lands at a random offset within
 * [-jitter, +jitter] of its cron time, so scans don't hit the registries
 * on the exact second everyone's top-of-the-hour jobs do - the likeliest
 * reason deneb's 06:00:00 UTC runs got 429s from ghcr.io/lscr.io while the
 * same scan run by hand mid-afternoon never did.
 *
 * Each run is anchored to its un-jittered cron time (lastBase), not to when
 * the previous run actually fired or finished, so offsets never accumulate
 * into drift, and an early (negative-offset) run can't cause the same cron
 * slot to be picked again. An offset landing in the past (first run right
 * after startup, or a previous run overrunning) is clamped to "now".
 */
public final class JitteredCronTrigger implements Trigger {

    private static final Logger log = LoggerFactory.getLogger(JitteredCronTrigger.class);

    private final CronExpression cron;
    private final Duration jitter;
    private final ZoneId zone;
    private final RandomGenerator random;

    private Instant lastBase;

    public JitteredCronTrigger(String cron, Duration jitter, ZoneId zone, RandomGenerator random) {
        if (jitter.isNegative()) {
            throw new IllegalArgumentException("jitter must not be negative: " + jitter);
        }
        this.cron = CronExpression.parse(cron);
        this.jitter = jitter;
        this.zone = zone;
        this.random = random;
    }

    @Override
    public synchronized Instant nextExecution(TriggerContext context) {
        Instant now = context.getClock().instant();
        Instant from = lastBase != null ? lastBase : now;

        var next = cron.next(from.atZone(zone));
        if (next == null) {
            return null;
        }
        Instant base = next.toInstant();
        lastBase = base;

        long jitterMillis = jitter.toMillis();
        long offset = jitterMillis == 0 ? 0 : random.nextLong(-jitterMillis, jitterMillis + 1);
        Instant at = base.plusMillis(offset);
        Instant scheduled = at.isBefore(now) ? now : at;
        log.info("Next scheduled scan at {} (cron time {}, offset {}s)", scheduled, base, offset / 1000);
        return scheduled;
    }
}
