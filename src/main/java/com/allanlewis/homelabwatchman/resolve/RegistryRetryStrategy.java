package com.allanlewis.homelabwatchman.resolve;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.apache.hc.client5.http.RouteInfo;
import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.TimeValue;

/**
 * Retry policy for OCI registry calls: retries 429 and 503 (the parent's
 * default retriable codes, idempotent requests only) up to MAX_RETRIES
 * times, honoring a Retry-After header when the registry sends one and
 * otherwise backing off exponentially (2s, 4s, 8s, 16s, 30s cap).
 *
 * Replaces HttpClient's default of ONE retry after 1 second. On deneb's
 * 06:00 UTC runs ghcr.io/lscr.io kept answering 429 for 20-40 seconds
 * after a burst - every request inside that window burned its single retry
 * one second later, still inside the window, and failed. The total backoff
 * here (~60s) is deliberately longer than the longest window seen.
 *
 * Each retry it decides on is counted as
 * homelab_watchman_registry_retries_total{host,status}.
 */
public class RegistryRetryStrategy extends DefaultHttpRequestRetryStrategy {

    static final int MAX_RETRIES = 5;
    static final Duration BASE_DELAY = Duration.ofSeconds(2);
    static final Duration MAX_DELAY = Duration.ofSeconds(30);

    private final MeterRegistry meterRegistry;

    public RegistryRetryStrategy() {
        this(new SimpleMeterRegistry());
    }

    public RegistryRetryStrategy(MeterRegistry meterRegistry) {
        super(MAX_RETRIES, TimeValue.of(BASE_DELAY));
        this.meterRegistry = meterRegistry;
    }

    @Override
    public boolean retryRequest(HttpResponse response, int execCount, HttpContext context) {
        boolean retry = super.retryRequest(response, execCount, context);
        if (retry) {
            Counter.builder("homelab_watchman_registry_retries_total")
                    .description("Registry requests retried after a 429/503")
                    .tag("host", hostOf(context))
                    .tag("status", Integer.toString(response.getCode()))
                    .register(meterRegistry)
                    .increment();
        }
        return retry;
    }

    /** The request's target host, or "unknown" - for metric labels only. */
    static String hostOf(HttpContext context) {
        RouteInfo route = context == null ? null : HttpClientContext.castOrCreate(context).getHttpRoute();
        return route == null || route.getTargetHost() == null ? "unknown" : route.getTargetHost().getHostName();
    }

    @Override
    public TimeValue getRetryInterval(HttpResponse response, int execCount, HttpContext context) {
        if (response.containsHeader(HttpHeaders.RETRY_AFTER)) {
            TimeValue retryAfter = super.getRetryInterval(response, execCount, context);
            return TimeValue.ofMilliseconds(Math.min(retryAfter.toMilliseconds(), MAX_DELAY.toMillis()));
        }
        return TimeValue.ofMilliseconds(backoffMillis(execCount));
    }

    /** execCount is 1 for the first retry decision (after the original attempt). */
    static long backoffMillis(int execCount) {
        long delay = BASE_DELAY.toMillis() << Math.min(Math.max(execCount - 1, 0), 10);
        return Math.min(delay, MAX_DELAY.toMillis());
    }
}
