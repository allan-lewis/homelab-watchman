package com.allanlewis.homelabwatchman.provision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Covers zip extraction in isolation from the network download, with a
 * canned in-memory archive shaped like GitHub's real zipball response (one
 * nested {repo}-{shortsha}/ top-level directory) - no WireMock needed for
 * this, and the real download+redirect logic is verified live instead (see
 * docs/architecture.md's provision section).
 */
class GitHubZipballArchiveProvisionerExtractTest {

    private final GitHubZipballArchiveProvisioner provisioner =
            new GitHubZipballArchiveProvisioner("token", "owner/repo", "main");

    @TempDir
    Path destinationDir;

    @Test
    void returnsTheSingleNestedTopLevelDirectory() throws IOException {
        byte[] zip = zipOf(
                "allans-home-lab-abc1234/file1.txt", "hello",
                "allans-home-lab-abc1234/subdir/file2.txt", "world");

        Path extracted = provisioner.extractZip(zip, destinationDir);

        assertThat(extracted).isEqualTo(destinationDir.resolve("allans-home-lab-abc1234"));
        assertThat(Files.readString(extracted.resolve("file1.txt"))).isEqualTo("hello");
        assertThat(Files.readString(extracted.resolve("subdir/file2.txt"))).isEqualTo("world");
    }

    @Test
    void throwsWhenTheArchiveHasNoTopLevelDirectory() throws IOException {
        byte[] zip = zipOf("loose-file.txt", "oops");

        assertThatThrownBy(() -> provisioner.extractZip(zip, destinationDir))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exactly one top-level directory");
    }

    @Test
    void throwsWhenTheArchiveHasMultipleTopLevelDirectories() throws IOException {
        byte[] zip = zipOf(
                "first/file.txt", "a",
                "second/file.txt", "b");

        assertThatThrownBy(() -> provisioner.extractZip(zip, destinationDir))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exactly one top-level directory");
    }

    @Test
    void rejectsAZipSlipEntry() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("repo-abc1234/../../escaped.txt"));
            zos.write("oops".getBytes());
            zos.closeEntry();
        }

        assertThatThrownBy(() -> provisioner.extractZip(baos.toByteArray(), destinationDir))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("escapes destination");
    }

    private byte[] zipOf(String... pathsAndContents) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (int i = 0; i < pathsAndContents.length; i += 2) {
                zos.putNextEntry(new ZipEntry(pathsAndContents[i]));
                zos.write(pathsAndContents[i + 1].getBytes());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }
}
