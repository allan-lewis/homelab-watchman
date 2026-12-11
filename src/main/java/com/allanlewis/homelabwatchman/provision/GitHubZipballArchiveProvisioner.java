package com.allanlewis.homelabwatchman.provision;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.client.RestClient;

/**
 * Downloads the base branch's current contents via GitHub's zipball archive
 * API and extracts them to an ephemeral temp directory - no git CLI, no
 * local checkout, matching vcs's existing GitHub-API-only approach. GitHub
 * documents this endpoint as a 302 to codeload.github.com; redirects are
 * followed by hand (not via the HTTP client's default policy) so the
 * Authorization header - required for a private repo - is explicitly
 * re-attached on the second hop rather than left to an implicit
 * cross-host redirect policy that may or may not preserve it.
 */
@Component
public class GitHubZipballArchiveProvisioner implements RepoArchiveProvisioner {

    private final RestClient restClient = RestClient.builder()
            .requestFactory(new JdkClientHttpRequestFactory(
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()))
            .build();

    private final String token;
    private final String owner;
    private final String repo;
    private final String baseBranch;

    public GitHubZipballArchiveProvisioner(
            @Value("${homelab.watchman.github.token}") String token,
            @Value("${homelab.watchman.github.repository}") String repository,
            @Value("${homelab.watchman.github.base-branch}") String baseBranch) {
        this.token = token;
        String[] parts = repository.split("/", 2);
        this.owner = parts[0];
        this.repo = parts[1];
        this.baseBranch = baseBranch;
    }

    @Override
    public Path provision() {
        try {
            Path tempDir = Files.createTempDirectory("homelab-watchman-scan-");
            byte[] zipBytes = fetch("https://api.github.com/repos/" + owner + "/" + repo + "/zipball/" + baseBranch, 0);
            return extractZip(zipBytes, tempDir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void cleanup(Path extractedRoot) {
        try {
            FileSystemUtils.deleteRecursively(extractedRoot.getParent());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private byte[] fetch(String url, int redirectCount) {
        if (redirectCount > 5) {
            throw new IllegalStateException("Too many redirects fetching " + url);
        }

        return restClient.get()
                .uri(url)
                .headers(this::authHeaders)
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    if (status.is3xxRedirection()) {
                        String location = response.getHeaders().getFirst(HttpHeaders.LOCATION);
                        if (location == null) {
                            throw new IllegalStateException(url + " redirected with no Location header");
                        }
                        return fetch(location, redirectCount + 1);
                    }
                    if (!status.is2xxSuccessful()) {
                        throw new IllegalStateException("GET " + url + " failed: " + status);
                    }
                    try (InputStream body = response.getBody()) {
                        return body.readAllBytes();
                    }
                });
    }

    private void authHeaders(HttpHeaders headers) {
        headers.setBearerAuth(token);
        headers.set("Accept", "application/vnd.github+json");
    }

    /**
     * Package-visible and pure (no network) so it's independently unit
     * testable with a canned in-memory zip. GitHub's zipball nests
     * everything under one top-level {repo}-{shortsha}/ directory - find
     * and return that single child, not destinationDir itself.
     */
    Path extractZip(byte[] zipBytes, Path destinationDir) {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                Path target = destinationDir.resolve(entry.getName()).normalize();
                if (!target.startsWith(destinationDir)) {
                    throw new IllegalStateException("Zip entry escapes destination: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zis, target, StandardCopyOption.REPLACE_EXISTING);
                }
                zis.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        List<Path> topLevelDirs;
        try (Stream<Path> children = Files.list(destinationDir)) {
            topLevelDirs = children.filter(Files::isDirectory).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        if (topLevelDirs.size() != 1) {
            throw new IllegalStateException(
                    "Expected exactly one top-level directory in the archive, found " + topLevelDirs.size());
        }
        return topLevelDirs.get(0);
    }
}
