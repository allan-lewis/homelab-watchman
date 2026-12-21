package com.allanlewis.homelabwatchman.scan;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NodeExporterVersionExtractorTest {

    @TempDir
    Path repoRoot;

    private final NodeExporterVersionExtractor extractor = new NodeExporterVersionExtractor();

    @Test
    void readsTheBareVersionAndHandsOverTheWholeLineAsSourceText() throws IOException {
        // Same shape as the real allans-home-lab file, including the
        // double space and the templated uses further down.
        Path file = repoRoot.resolve(NodeExporterVersionExtractor.TARGET_FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                node_exporter_version:  "1.10.2"
                node_exporter_tmp_dir: "/tmp/node_exporter-{{ node_exporter_version }}"
                node_exporter_download_url: >-
                  https://github.com/prometheus/node_exporter/releases/download/v{{ node_exporter_version }}/node_exporter-{{ node_exporter_version }}.linux-amd64.tar.gz
                """);

        assertThat(extractor.extract(repoRoot)).containsExactly(new CandidateDependency(
                "prometheus/node_exporter", file, "1.10.2", null, Ecosystem.GITHUB_RELEASE,
                "node_exporter_version:  \"1.10.2\""));
    }

    @Test
    void missingFileMeansNoCandidates() {
        assertThat(extractor.extract(repoRoot)).isEmpty();
    }
}
