package com.allanlewis.homelabwatchman.metrics;

import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.core.instrument.binder.system.UptimeMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Manual PrometheusMeterRegistry bean: we deliberately don't pull in
 * spring-boot-starter-actuator (which would auto-configure this, but also
 * brings a whole /actuator surface) - server mode serves the registry on
 * GET /api/metrics (api.MetricsController), and every run also writes it to
 * a textfile-collector file. See ScanMetricsRecorder.
 */
@Configuration
public class MetricsConfig {

    @Bean
    public PrometheusMeterRegistry prometheusMeterRegistry() {
        return new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    }

    /**
     * Standard jvm_* / process_* / system_* meters, server mode only: they
     * describe a long-lived process (memory, GC, restarts via
     * process_start_time_seconds), which a one-shot CLI run isn't. Returned
     * as a bean so its GC notification listener is closed on shutdown.
     */
    @Bean(destroyMethod = "close")
    @Profile("server")
    public JvmGcMetrics jvmMetrics(PrometheusMeterRegistry registry) {
        new ClassLoaderMetrics().bindTo(registry);
        new JvmMemoryMetrics().bindTo(registry);
        new JvmThreadMetrics().bindTo(registry);
        new ProcessorMetrics().bindTo(registry);
        new UptimeMetrics().bindTo(registry);
        JvmGcMetrics gc = new JvmGcMetrics();
        gc.bindTo(registry);
        return gc;
    }
}
