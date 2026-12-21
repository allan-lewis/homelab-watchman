package com.allanlewis.homelabwatchman.scan;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Scans YAML (and Jinja-templated YAML) under {@code linux/} for compose-
 * style image refs, {@code image: "registry/repo:tag@sha256:digest"} with
 * or without quotes - e.g. the homelab-metrics container the linux tree's
 * Ansible role deploys from
 * {@code linux/ansible/roles/linux_services/templates/homelab-metrics.compose.yaml.j2}.
 *
 * Deliberately scoped to {@code linux/} only, not repo-wide: other trees
 * (e.g. {@code appliance/}) aren't meant to be tracked by this tool.
 *
 * The identifier is taken exactly as written, the same as
 * NixImageRefExtractor, because ProposedUpdate.oldText must be an exact
 * substring of the file. allans-home-lab writes the full registry form
 * ({@code docker.io/...}) here too, so the same image pinned in a .nix file
 * and here shares one identifier - and so one PR, see UpdateGroup.
 *
 * Only pinned-looking refs match (a ":tag" is required); a templated
 * "{{ ... }}" value can't match because braces/spaces aren't allowed in
 * the ref.
 */
@Component
public class LinuxComposeImageRefExtractor implements DependencyExtractor {

    static final String SCAN_ROOT = "linux";

    private static final Pattern IMAGE_REF = Pattern.compile(
            "(?m)^\\s*-?\\s*image:\\s*([\"']?)([^:@\"'\\s{}]+(?:/[^:@\"'\\s{}]+)*):([^@\"'\\s{}]+)(?:@(sha256:[a-f0-9]+))?\\1\\s*(?:#.*)?$");

    @Override
    public List<CandidateDependency> extract(Path repoRoot) {
        Path root = repoRoot.resolve(SCAN_ROOT);
        if (!Files.isDirectory(root)) {
            return List.of();
        }

        List<CandidateDependency> found = new ArrayList<>();
        try (var paths = Files.walk(root)) {
            paths.filter(Files::isRegularFile)
                    .filter(LinuxComposeImageRefExtractor::isYaml)
                    .sorted()
                    .forEach(file -> found.addAll(extractFromFile(file)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return found;
    }

    static boolean isYaml(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".yaml") || name.endsWith(".yml")
                || name.endsWith(".yaml.j2") || name.endsWith(".yml.j2");
    }

    private List<CandidateDependency> extractFromFile(Path file) {
        String content;
        try {
            content = Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        List<CandidateDependency> matches = new ArrayList<>();
        Matcher matcher = IMAGE_REF.matcher(content);
        while (matcher.find()) {
            matches.add(new CandidateDependency(
                    matcher.group(2), file, matcher.group(3), matcher.group(4), Ecosystem.OCI_IMAGE));
        }
        return matches;
    }
}
