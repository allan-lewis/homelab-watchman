package com.allanlewis.homelabwatchman.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.allanlewis.homelabwatchman.metrics.ScanMetricsRecorder;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@WebMvcTest(MetricsController.class)
@ActiveProfiles("server")
class MetricsControllerTest {

    @TestConfiguration
    static class Config {
        @Bean
        PrometheusMeterRegistry prometheusMeterRegistry() {
            return new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        }

        @Bean
        ScanMetricsRecorder scanMetricsRecorder(PrometheusMeterRegistry registry) {
            return new ScanMetricsRecorder(registry);
        }
    }

    @Autowired
    private MockMvcTester mvc;

    @Autowired
    private ScanMetricsRecorder recorder;

    // One test, not two: @WebMvcTest shares a context (and so a registry)
    // across test methods, so a separate "zero before any run" test would
    // see whatever another test recorded first.
    @Test
    void servesErrorsAtZeroBeforeAnyRunThenReflectsRecordedOnes() {
        var before = mvc.get().uri("/api/metrics").exchange();
        assertThat(before).hasStatusOk();
        assertThat(before.getResponse().getContentType()).startsWith("text/plain");
        assertThat(before).bodyText()
                .contains("homelab_watchman_errors_total{stage=\"resolve\"} 0.0")
                .contains("homelab_watchman_errors_total{stage=\"provision\"} 0.0")
                .contains("homelab_watchman_runs_total{outcome=\"failed\"} 0.0");

        recorder.recordError(ScanMetricsRecorder.STAGE_RESOLVE, 3);
        recorder.recordRunFailed(ScanMetricsRecorder.STAGE_PROVISION);

        assertThat(mvc.get().uri("/api/metrics").exchange()).bodyText()
                .contains("homelab_watchman_errors_total{stage=\"resolve\"} 3.0")
                .contains("homelab_watchman_errors_total{stage=\"provision\"} 1.0")
                .contains("homelab_watchman_runs_total{outcome=\"failed\"} 1.0");
    }
}
