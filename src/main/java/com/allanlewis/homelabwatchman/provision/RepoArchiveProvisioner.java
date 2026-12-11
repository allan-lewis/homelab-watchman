package com.allanlewis.homelabwatchman.provision;

import java.nio.file.Path;

/**
 * Materializes the base branch's current contents onto local disk for the
 * scan extractors to read, and cleans up afterward. Used by both the CLI
 * and the scheduled server run - neither depends on a pre-existing local
 * checkout, so both are immune to local checkout staleness, the same way
 * vcs already is via the GitHub API.
 */
public interface RepoArchiveProvisioner {

    Path provision();

    void cleanup(Path extractedRoot);
}
