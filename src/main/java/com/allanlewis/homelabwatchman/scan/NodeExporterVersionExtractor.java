package com.allanlewis.homelabwatchman.scan;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Reads the linux tree's Ansible {@code linux_services} role defaults for
 * {@code node_exporter_version: "X.Y.Z"}, which tracks
 * prometheus/node_exporter GitHub releases. The role downloads
 * {@code .../releases/download/v{{ node_exporter_version }}/...}, so the
 * pinned value is deliberately bare (no "v") - UpdatePlanner strips the
 * release tag's "v" to match, or the URL would become ".../vv1.13.1/...".
 *
 * The bare version string is far too generic to replace file-wide in a
 * defaults file, so the whole matched line is handed over as sourceText
 * and only that line is ever edited.
 *
 * Only the linux tree: NixOS hosts take node_exporter from nixpkgs
 * (nixos/modules/prometheus-node-exporter), which follows flake.lock, not
 * a pin this tool owns.
 */
@Component
public class NodeExporterVersionExtractor implements DependencyExtractor {

    static final String TARGET_FILE = "linux/ansible/roles/linux_services/defaults/main.yaml";
    static final String IDENTIFIER = "prometheus/node_exporter";

    private static final Pattern VERSION =
            Pattern.compile("(?m)^node_exporter_version:[ \\t]*([\"']?)([^\"'\\s#]+)\\1");

    @Override
    public List<CandidateDependency> extract(Path repoRoot) {
        Path file = repoRoot.resolve(TARGET_FILE);
        if (!Files.exists(file)) {
            return List.of();
        }

        String content;
        try {
            content = Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        Matcher matcher = VERSION.matcher(content);
        if (!matcher.find()) {
            return List.of();
        }

        return List.of(new CandidateDependency(
                IDENTIFIER, file, matcher.group(2), null, Ecosystem.GITHUB_RELEASE, matcher.group()));
    }
}
