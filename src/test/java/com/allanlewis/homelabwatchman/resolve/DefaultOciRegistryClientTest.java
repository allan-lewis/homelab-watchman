package com.allanlewis.homelabwatchman.resolve;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/**
 * Drives the real auth-discovery -> token -> API call flow against a mocked
 * registry. The point is the failure path: a non-2xx from the registry
 * (ghcr.io's 429 rate limit being the real case, seen on every deneb
 * scheduled run) must throw, not come back as an empty result the planner
 * would read as "already up to date".
 */
class DefaultOciRegistryClientTest {

    private static final String REPO = "ghcr.io/linuxserver/sonarr";

    private MockRestServiceServer server;
    private DefaultOciRegistryClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new DefaultOciRegistryClient(builder.build());
    }

    private void expectAuth() {
        server.expect(requestTo("https://ghcr.io/v2/"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE,
                        "Bearer realm=\"https://ghcr.io/token\",service=\"ghcr.io\",scope=\"repository:user/image:pull\""));
        server.expect(requestTo("https://ghcr.io/token?service=ghcr.io&scope=repository:linuxserver/sonarr:pull"))
                .andRespond(withSuccess("{\"token\":\"t\"}", MediaType.APPLICATION_JSON));
    }

    @Test
    void resolveDigestThrowsOnRateLimitInsteadOfReturningEmpty() {
        expectAuth();
        server.expect(requestTo("https://ghcr.io/v2/linuxserver/sonarr/manifests/4.0.20"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThatThrownBy(() -> client.resolveDigest(REPO, "4.0.20"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("429");
        server.verify();
    }

    @Test
    void normalizeDigestThrowsOnRateLimitInsteadOfReturningEmpty() {
        expectAuth();
        server.expect(requestTo("https://ghcr.io/v2/linuxserver/sonarr/manifests/sha256:abc"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThatThrownBy(() -> client.normalizeDigest(REPO, "sha256:abc"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("429");
        server.verify();
    }

    @Test
    void listTagsThrowsOnRateLimitInsteadOfReturningNoTags() {
        expectAuth();
        server.expect(requestTo("https://ghcr.io/v2/linuxserver/sonarr/tags/list?n=1000"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThatThrownBy(() -> client.listTags(REPO))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("429");
        server.verify();
    }

    @Test
    void resolveDigestStillPicksTheAmd64ChildOnSuccess() {
        expectAuth();
        String index = """
                {"manifests":[
                  {"digest":"sha256:arm","platform":{"os":"linux","architecture":"arm64"}},
                  {"digest":"sha256:amd","platform":{"os":"linux","architecture":"amd64"}}
                ]}""";
        server.expect(requestTo("https://ghcr.io/v2/linuxserver/sonarr/manifests/4.0.20"))
                .andRespond(withSuccess(index, MediaType.valueOf("application/vnd.oci.image.index.v1+json"))
                        .header("Docker-Content-Digest", "sha256:index"));

        assertThat(client.resolveDigest(REPO, "4.0.20")).contains("sha256:amd");
        server.verify();
    }

    private static final String INDEX = """
            {"manifests":[{"digest":"sha256:amd","platform":{"os":"linux","architecture":"amd64"}}]}""";

    private void expectManifest(String reference) {
        server.expect(requestTo("https://ghcr.io/v2/linuxserver/sonarr/manifests/" + reference))
                .andRespond(withSuccess(INDEX, MediaType.valueOf("application/vnd.oci.image.index.v1+json")));
    }

    @Test
    void reusesTheAuthChallengeAndTokenAcrossLookupsForOneRepository() {
        // Before caching: /v2/ + token + call for EVERY lookup. Two
        // lookups on one repository now cost one probe and one token.
        expectAuth();
        expectManifest("4.0.20");
        expectManifest("sha256:abc");

        client.resolveDigest(REPO, "4.0.20");
        client.normalizeDigest(REPO, "sha256:abc");

        server.verify();
    }

    @Test
    void fetchesAFreshTokenOnceTheCachedOneExpiresButNeverReprobesAuth() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-22T06:00:00Z"));
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer timedServer = MockRestServiceServer.bindTo(builder).build();
        DefaultOciRegistryClient timedClient = new DefaultOciRegistryClient(builder.build(), clock);

        timedServer.expect(requestTo("https://ghcr.io/v2/"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE,
                        "Bearer realm=\"https://ghcr.io/token\",service=\"ghcr.io\""));
        timedServer.expect(requestTo("https://ghcr.io/token?service=ghcr.io&scope=repository:linuxserver/sonarr:pull"))
                .andRespond(withSuccess("{\"token\":\"t1\"}", MediaType.APPLICATION_JSON));
        timedServer.expect(requestTo("https://ghcr.io/v2/linuxserver/sonarr/manifests/1"))
                .andRespond(withSuccess(INDEX, MediaType.valueOf("application/vnd.oci.image.index.v1+json")));
        timedServer.expect(requestTo("https://ghcr.io/token?service=ghcr.io&scope=repository:linuxserver/sonarr:pull"))
                .andRespond(withSuccess("{\"token\":\"t2\"}", MediaType.APPLICATION_JSON));
        timedServer.expect(requestTo("https://ghcr.io/v2/linuxserver/sonarr/manifests/2"))
                .andRespond(withSuccess(INDEX, MediaType.valueOf("application/vnd.oci.image.index.v1+json")));

        timedClient.resolveDigest(REPO, "1");
        clock.advance(DefaultOciRegistryClient.DEFAULT_TOKEN_TTL.plusSeconds(1));
        timedClient.resolveDigest(REPO, "2");

        timedServer.verify();
    }

    @Test
    void aRateLimitedTokenExchangeThrowsInsteadOfReturningNoToken() {
        server.expect(requestTo("https://ghcr.io/v2/"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE,
                        "Bearer realm=\"https://ghcr.io/token\",service=\"ghcr.io\""));
        server.expect(requestTo("https://ghcr.io/token?service=ghcr.io&scope=repository:linuxserver/sonarr:pull"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThatThrownBy(() -> client.resolveDigest(REPO, "4.0.20"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("429");
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }
}
