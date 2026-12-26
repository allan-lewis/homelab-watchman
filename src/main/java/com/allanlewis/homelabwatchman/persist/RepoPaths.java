package com.allanlewis.homelabwatchman.persist;

import java.nio.file.Path;

/**
 * Persisted file paths are repository-relative ("nixos/profiles/x.nix"),
 * never the absolute path a candidate carries. Every scan extracts into a
 * fresh temp directory, so an absolute path is different on every run: as
 * a DependencyState key it never matched the previous run's row, and each
 * run added a duplicate row per dependency instead of updating one.
 */
final class RepoPaths {

    private RepoPaths() {
    }

    static String relative(Path repoRoot, Path file) {
        Path base = repoRoot.toAbsolutePath().normalize();
        Path absolute = file.toAbsolutePath().normalize();
        if (!absolute.startsWith(base)) {
            throw new IllegalArgumentException("File is outside the repository: " + file);
        }
        return base.relativize(absolute).toString();
    }
}
