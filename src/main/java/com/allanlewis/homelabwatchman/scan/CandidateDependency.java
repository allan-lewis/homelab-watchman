package com.allanlewis.homelabwatchman.scan;

import java.nio.file.Path;

/**
 * A dependency reference found in the target repository, before any
 * resolution against upstream has happened.
 *
 * sourceText is optional: the exact text in the file that holds the pinned
 * value (e.g. the whole {@code node_exporter_version:  "1.10.2"} line),
 * for extractors whose bare value is too generic to replace safely on its
 * own. When set, UpdatePlanner's GITHUB_RELEASE edit replaces this text
 * (with only the value swapped inside it) instead of every occurrence of
 * the bare version string in the file. Null means "the bare value is a
 * safe edit target", which is what every other extractor relies on.
 */
public record CandidateDependency(
        String identifier,
        Path file,
        String currentValue,
        String currentDigest,
        Ecosystem ecosystem,
        String sourceText
) {

    public CandidateDependency(
            String identifier, Path file, String currentValue, String currentDigest, Ecosystem ecosystem) {
        this(identifier, file, currentValue, currentDigest, ecosystem, null);
    }
}
