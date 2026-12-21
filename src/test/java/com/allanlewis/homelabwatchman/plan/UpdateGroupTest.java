package com.allanlewis.homelabwatchman.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.scan.Ecosystem;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class UpdateGroupTest {

    private static final String ID = "docker.io/x/metrics";

    private static ProposedUpdate update(String file, UpdateKind kind, String oldText, String newText) {
        CandidateDependency candidate = new CandidateDependency(ID, Path.of(file), "v1", "sha256:old", Ecosystem.OCI_IMAGE);
        return new ProposedUpdate(candidate, kind, oldText, newText, null, null, "v2");
    }

    @Test
    void groupsByIdentifierPreservingFirstSeenOrder() {
        ProposedUpdate a = new ProposedUpdate(new CandidateDependency("a/a", Path.of("a.nix"), "1", null, Ecosystem.OCI_IMAGE),
                UpdateKind.VERSION_BUMP, "a/a:1", "a/a:2", null, null, "2");
        ProposedUpdate m1 = update("nixos/m.nix", UpdateKind.VERSION_BUMP, ID + ":v1", ID + ":v2");
        ProposedUpdate m2 = update("linux/m.yaml.j2", UpdateKind.VERSION_BUMP, ID + ":v1", ID + ":v2");

        List<UpdateGroup> groups = UpdateGroup.of(List.of(m1, a, m2));

        assertThat(groups).extracting(UpdateGroup::identifier).containsExactly(ID, "a/a");
        assertThat(groups.get(0).members()).containsExactly(m1, m2);
        assertThat(groups.get(0).files()).containsExactly(Path.of("linux/m.yaml.j2"), Path.of("nixos/m.nix"));
    }

    @Test
    void versionBumpWinsOverDigestRefreshAndIsThePrimary() {
        ProposedUpdate refresh = update("nixos/m.nix", UpdateKind.DIGEST_REFRESH, ID + ":v2@sha256:old", ID + ":v2@sha256:new");
        ProposedUpdate bump = update("linux/m.yaml.j2", UpdateKind.VERSION_BUMP, ID + ":v1@sha256:old", ID + ":v2@sha256:new");

        UpdateGroup group = UpdateGroup.of(List.of(refresh, bump)).get(0);

        assertThat(group.kind()).isEqualTo(UpdateKind.VERSION_BUMP);
        assertThat(group.primary()).isEqualTo(bump);
        group.requireSingleTarget();
    }

    @Test
    void identicalUpdatesCollapseToOneMember() {
        // twingate's duplicated container block in one file
        ProposedUpdate u = update("nixos/t.nix", UpdateKind.DIGEST_REFRESH, ID + ":v1@sha256:old", ID + ":v1@sha256:new");

        assertThat(UpdateGroup.of(List.of(u, u)).get(0).members()).containsExactly(u);
    }

    @Test
    void membersDisagreeingOnTheTargetFailValidation() {
        ProposedUpdate a = update("nixos/m.nix", UpdateKind.VERSION_BUMP, ID + ":v1", ID + ":v2");
        ProposedUpdate b = update("linux/m.yaml", UpdateKind.VERSION_BUMP, ID + ":v1-alpine", ID + ":v2-alpine");

        assertThatThrownBy(() -> UpdateGroup.of(List.of(a, b)).get(0).requireSingleTarget())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("disagree");
    }
}
