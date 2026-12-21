package com.allanlewis.homelabwatchman.vcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.allanlewis.homelabwatchman.ai.PrText;
import com.allanlewis.homelabwatchman.plan.ProposedUpdate;
import com.allanlewis.homelabwatchman.plan.UpdateGroup;
import com.allanlewis.homelabwatchman.plan.UpdateKind;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.scan.Ecosystem;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Multi-file groups: one branch, one PR, one commit per lagging file. */
class GitHubPullRequestClientTest {

    private static final String ID = "docker.io/x/metrics";
    private static final String BRANCH = "watchman/version-bump/docker-io-x-metrics";
    private static final String OLD = ID + ":v1@sha256:old";
    private static final String NEW = ID + ":v2@sha256:new";

    private final GitHubApi api = mock(GitHubApi.class);
    private final GitHubPullRequestClient client = new GitHubPullRequestClient(api, "main");
    private final Path repoRoot = Path.of("/tmp/repo");

    private ProposedUpdate bump(String relative) {
        CandidateDependency c = new CandidateDependency(
                ID, repoRoot.resolve(relative), "v1", "sha256:old", Ecosystem.OCI_IMAGE);
        return new ProposedUpdate(c, UpdateKind.VERSION_BUMP, OLD, NEW, null, null, "v2");
    }

    private final ProposedUpdate nix = bump("nixos/m.nix");
    private final ProposedUpdate compose = bump("linux/m.compose.yaml.j2");
    private final UpdateGroup group = UpdateGroup.of(List.of(nix, compose)).get(0);

    private static GitHubApi.PullRequest pr(long number) {
        return new GitHubApi.PullRequest(number, "open", "t", "https://example/pr/" + number, null, new GitHubApi.PullRequest.Head(BRANCH));
    }

    @Test
    void applyEditsEveryLaggingFileOnOneBranchAndOpensOnePr() {
        when(api.getBranchSha("main")).thenReturn("base");
        when(api.findOpenPrByBranch(any())).thenReturn(Optional.empty());
        when(api.getFileContent("linux/m.compose.yaml.j2", BRANCH))
                .thenReturn(Optional.of(new GitHubApi.FileContent("image: \"" + OLD + "\"\n", "sha-c")));
        when(api.getFileContent("nixos/m.nix", BRANCH))
                .thenReturn(Optional.of(new GitHubApi.FileContent("image = \"" + OLD + "\";\n", "sha-n")));
        when(api.createPr(eq(BRANCH), eq("main"), any(), any())).thenReturn(pr(42));

        PrOutcome outcome = client.apply(repoRoot, group, new PrText("title", "body"));

        verify(api).createOrResetBranch(BRANCH, "base");
        verify(api).putFileContent("linux/m.compose.yaml.j2", BRANCH, "image: \"" + NEW + "\"\n", "sha-c", "title");
        verify(api).putFileContent("nixos/m.nix", BRANCH, "image = \"" + NEW + "\";\n", "sha-n", "title");
        verify(api).createPr(eq(BRANCH), eq("main"), any(), any());
        assertThat(outcome).isEqualTo(new PrOutcome(PrOutcome.Status.CREATED, "https://example/pr/42"));
    }

    @Test
    void anOpenPrMissingOneOfTheFilesIsUpdatedNotUnchanged() {
        when(api.findOpenPrByBranch(BRANCH)).thenReturn(Optional.of(pr(7)));
        when(api.getFileContent("nixos/m.nix", BRANCH))
                .thenReturn(Optional.of(new GitHubApi.FileContent("image = \"" + NEW + "\";\n", "a")));
        when(api.getFileContent("linux/m.compose.yaml.j2", BRANCH))
                .thenReturn(Optional.of(new GitHubApi.FileContent("image: \"" + OLD + "\"\n", "b")));

        assertThat(client.checkStatus(repoRoot, group).status()).isEqualTo(PrOutcome.Status.UPDATED);
    }

    @Test
    void anOpenPrCarryingEveryFileIsUnchanged() {
        when(api.findOpenPrByBranch(BRANCH)).thenReturn(Optional.of(pr(7)));
        when(api.getFileContent(any(), eq(BRANCH)))
                .thenReturn(Optional.of(new GitHubApi.FileContent("image: \"" + NEW + "\"\n", "a")));

        assertThat(client.checkStatus(repoRoot, group).status()).isEqualTo(PrOutcome.Status.UNCHANGED);
    }

    @Test
    void aFileWhoseContentDriftedFailsBeforeAnyPrIsOpened() {
        when(api.getBranchSha("main")).thenReturn("base");
        when(api.findOpenPrByBranch(any())).thenReturn(Optional.empty());
        when(api.getFileContent(any(), eq(BRANCH)))
                .thenReturn(Optional.of(new GitHubApi.FileContent("something else entirely", "x")));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> client.apply(repoRoot, group, new PrText("t", "b")))
                .isInstanceOf(IllegalStateException.class);
        verify(api, never()).createPr(any(), any(), any(), any());
        verify(api, never()).updatePr(anyLong(), any(), any());
    }

    @Test
    void aSourceTextEditLeavesOtherCopiesOfTheVersionStringAlone() {
        CandidateDependency c = new CandidateDependency("prometheus/node_exporter",
                repoRoot.resolve("linux/defaults/main.yaml"), "1.10.2", null, Ecosystem.GITHUB_RELEASE,
                "node_exporter_version:  \"1.10.2\"");
        ProposedUpdate u = new ProposedUpdate(c, UpdateKind.VERSION_BUMP,
                "node_exporter_version:  \"1.10.2\"", "node_exporter_version:  \"1.13.1\"", null, null, "1.13.1");
        String branch = "watchman/version-bump/prometheus-node-exporter";
        when(api.getBranchSha("main")).thenReturn("base");
        when(api.findOpenPrByBranch(any())).thenReturn(Optional.empty());
        when(api.getFileContent("linux/defaults/main.yaml", branch)).thenReturn(Optional.of(new GitHubApi.FileContent(
                "node_exporter_version:  \"1.10.2\"\nsome_other_tool_version: \"1.10.2\"\n", "s")));
        when(api.createPr(eq(branch), eq("main"), any(), any())).thenReturn(pr(50));

        client.apply(repoRoot, UpdateGroup.of(List.of(u)).getFirst(), new PrText("t", "b"));

        verify(api).putFileContent("linux/defaults/main.yaml", branch,
                "node_exporter_version:  \"1.13.1\"\nsome_other_tool_version: \"1.10.2\"\n", "s", "t");
    }
}
