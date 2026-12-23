package com.allanlewis.homelabwatchman.resolve;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.apache.hc.core5.http.protocol.BasicHttpContext;
import org.junit.jupiter.api.Test;

class RegistryRetryStrategyTest {

    private final RegistryRetryStrategy strategy = new RegistryRetryStrategy();

    @Test
    void backsOffExponentiallyUpToTheCap() {
        assertThat(RegistryRetryStrategy.backoffMillis(1)).isEqualTo(2_000);
        assertThat(RegistryRetryStrategy.backoffMillis(2)).isEqualTo(4_000);
        assertThat(RegistryRetryStrategy.backoffMillis(3)).isEqualTo(8_000);
        assertThat(RegistryRetryStrategy.backoffMillis(4)).isEqualTo(16_000);
        assertThat(RegistryRetryStrategy.backoffMillis(5)).isEqualTo(30_000);
    }

    @Test
    void outlastsTheLongest429WindowSeenOnDeneb() {
        long total = 0;
        for (int i = 1; i <= RegistryRetryStrategy.MAX_RETRIES; i++) {
            total += RegistryRetryStrategy.backoffMillis(i);
        }
        assertThat(total).isGreaterThan(40_000);
    }

    @Test
    void retriesA429FiveTimesThenGivesUp() {
        BasicHttpResponse tooMany = new BasicHttpResponse(429);
        BasicHttpContext context = new BasicHttpContext();

        assertThat(strategy.retryRequest(tooMany, 1, context)).isTrue();
        assertThat(strategy.retryRequest(tooMany, 5, context)).isTrue();
        assertThat(strategy.retryRequest(tooMany, 6, context)).isFalse();
    }

    @Test
    void honorsRetryAfterButNeverWaitsLongerThanTheCap() {
        BasicHttpResponse shortWait = new BasicHttpResponse(429);
        shortWait.addHeader(HttpHeaders.RETRY_AFTER, "7");
        BasicHttpResponse longWait = new BasicHttpResponse(429);
        longWait.addHeader(HttpHeaders.RETRY_AFTER, "600");

        assertThat(strategy.getRetryInterval(shortWait, 1, new BasicHttpContext()).toMilliseconds()).isEqualTo(7_000);
        assertThat(strategy.getRetryInterval(longWait, 1, new BasicHttpContext()).toMilliseconds()).isEqualTo(30_000);
    }
}
