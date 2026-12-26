package com.allanlewis.homelabwatchman.persist;

import static org.assertj.core.api.Assertions.assertThat;

import com.allanlewis.homelabwatchman.plan.UpdatePlanner;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.scan.Ecosystem;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;

/**
 * Real JPA/H2, like ScanRunOutcomeRepositoryTest: the bug this covers
 * (one new row per dependency per run, because the key was an absolute
 * temp-directory path) only shows up against a real repository lookup.
 */
@DataJpaTest
class DependencyStateWriterTest {

    @Autowired
    private DependencyStateRepository repository;

    // UpdatePlanner.describeCurrent() is pure; no resolver clients needed.
    private DependencyStateWriter writer() {
        return new DependencyStateWriter(repository, new UpdatePlanner(null, null, null));
    }

    @Test
    void repeatedScansFromDifferentTempDirectoriesUpdateOneRow() {
        Path runOne = Path.of("/tmp/homelab-watchman-scan-111/allan-lewis-allans-home-lab-aaaaaaa");
        Path runTwo = Path.of("/tmp/homelab-watchman-scan-222/allan-lewis-allans-home-lab-bbbbbbb");

        writer().save(runOne, List.of(candidate(runOne, "1.0.0")), Map.of(), Map.of());
        writer().save(runTwo, List.of(candidate(runTwo, "1.1.0")), Map.of(), Map.of());

        List<DependencyState> rows = repository.findAll();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getFile()).isEqualTo("nixos/profiles/foo/default.nix");
        assertThat(rows.get(0).getCurrentValue()).isEqualTo("1.1.0");
    }

    @Test
    void dropsLegacyRowsKeyedByAnAbsolutePath() {
        DependencyState legacy = new DependencyState();
        legacy.setIdentifier("example/foo");
        legacy.setFile("/tmp/homelab-watchman-scan-000/repo/nixos/profiles/foo/default.nix");
        legacy.setCurrentValue("0.9.0");
        repository.save(legacy);

        Path root = Path.of("/tmp/homelab-watchman-scan-333/repo");
        writer().save(root, List.of(candidate(root, "1.0.0")), Map.of(), Map.of());

        assertThat(repository.findAll())
                .extracting(DependencyState::getFile)
                .containsExactly("nixos/profiles/foo/default.nix");
    }

    @Test
    void keepsTheFullRepositoryPathWhenScanningASubdirectory() {
        Path root = Path.of("/tmp/homelab-watchman-scan-444/repo");
        CandidateDependency underInfra = new CandidateDependency(
                "example/foo", root.resolve("infra/nixos/profiles/foo/default.nix"), "1.0.0", null,
                Ecosystem.GITHUB_RELEASE);

        writer().save(root, List.of(underInfra), Map.of(), Map.of());

        assertThat(repository.findAll())
                .extracting(DependencyState::getFile)
                .containsExactly("infra/nixos/profiles/foo/default.nix");
    }

    private static CandidateDependency candidate(Path repoRoot, String version) {
        return new CandidateDependency(
                "example/foo", repoRoot.resolve("nixos/profiles/foo/default.nix"), version, null,
                Ecosystem.GITHUB_RELEASE);
    }
}
