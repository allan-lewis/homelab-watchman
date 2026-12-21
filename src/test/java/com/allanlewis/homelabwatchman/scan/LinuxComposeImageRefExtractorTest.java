package com.allanlewis.homelabwatchman.scan;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LinuxComposeImageRefExtractorTest {

    @TempDir
    Path repoRoot;

    private final LinuxComposeImageRefExtractor extractor = new LinuxComposeImageRefExtractor();

    private Path write(String relative, String content) throws IOException {
        Path file = repoRoot.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    @Test
    void extractsAQuotedPinnedRefFromAJinjaComposeTemplate() throws IOException {
        Path file = write("linux/ansible/roles/r/templates/homelab-metrics.compose.yaml.j2", """
                services:
                  homelab-metrics:
                    image: "docker.io/allanelewis/homelab-metrics:v2026.07.0@sha256:e19acc00c52741bfab0acba6248e4c56e75866c042f605d1bffb636a216dfa46"
                    container_name: "homelab-metrics"
                    ports:
                      - "{{ port }}:8080"
                """);

        assertThat(extractor.extract(repoRoot)).containsExactly(new CandidateDependency(
                "docker.io/allanelewis/homelab-metrics", file, "v2026.07.0",
                "sha256:e19acc00c52741bfab0acba6248e4c56e75866c042f605d1bffb636a216dfa46", Ecosystem.OCI_IMAGE));
    }

    @Test
    void extractsUnquotedAndUnpinnedRefsFromPlainYaml() throws IOException {
        Path file = write("linux/a/compose.yml", """
                services:
                  x:
                    image: ghcr.io/o/x:1.2.3  # comment
                  y:
                    image: 'lscr.io/o/y:4.5'
                """);

        List<CandidateDependency> found = extractor.extract(repoRoot);

        assertThat(found).containsExactly(
                new CandidateDependency("ghcr.io/o/x", file, "1.2.3", null, Ecosystem.OCI_IMAGE),
                new CandidateDependency("lscr.io/o/y", file, "4.5", null, Ecosystem.OCI_IMAGE));
    }

    @Test
    void ignoresTemplatedAndUntaggedRefsNonYamlFilesAndOtherTrees() throws IOException {
        write("linux/a/templated.yaml.j2", "    image: \"{{ metrics_image }}\"\n");
        write("linux/a/untagged.yaml", "    image: docker.io/o/z\n");
        write("linux/a/notes.md", "    image: docker.io/o/z:1.0\n");
        write("appliance/truenas/node-exporter.compose.yaml", "    image: prom/node-exporter:1.0.0\n");

        assertThat(extractor.extract(repoRoot)).isEmpty();
    }

    @Test
    void noLinuxTreeMeansNoCandidates() {
        assertThat(extractor.extract(repoRoot)).isEmpty();
    }
}
