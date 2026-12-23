package com.allanlewis.homelabwatchman.resolve;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Speaks the standard OCI Distribution HTTP API. One implementation covers
 * docker.io, ghcr.io, and lscr.io: all three (lscr.io is in fact a pure
 * proxy in front of ghcr.io - same auth realm) follow the same
 * WWW-Authenticate discovery -> token exchange -> API call flow, so no
 * per-registry special-casing is needed beyond resolving the host.
 *
 * URIs are built as plain strings, not RestClient's {host}/{repo} template
 * variables: repository paths legitimately contain literal "/" characters,
 * which template expansion would percent-encode and break.
 */
@Component
public class DefaultOciRegistryClient implements OciRegistryClient {

    private static final Pattern AUTH_HEADER = Pattern.compile("realm=\"([^\"]+)\",service=\"([^\"]+)\"");
    private static final Pattern NEXT_LINK = Pattern.compile("<([^>]+)>;\\s*rel=\"next\"");

    // Registries like ghcr.io paginate tags/list at 100 per page, in
    // registration order (not sorted) - a repo's newest tags can easily be
    // on page 3+. Safety cap, not an expected ceiling.
    private static final int MAX_PAGES = 50;

    private static final List<MediaType> MANIFEST_ACCEPT = List.of(
            MediaType.valueOf("application/vnd.oci.image.index.v1+json"),
            MediaType.valueOf("application/vnd.docker.distribution.manifest.list.v2+json"),
            MediaType.valueOf("application/vnd.docker.distribution.manifest.v2+json"),
            MediaType.valueOf("application/vnd.oci.image.manifest.v1+json"));

    // Anonymous pull tokens are typically valid for 300s (Docker Hub says
    // so via expires_in; ghcr.io doesn't say). Reuse one for well under
    // that, so a cached token never expires mid-request.
    static final Duration DEFAULT_TOKEN_TTL = Duration.ofSeconds(60);
    private static final Duration TOKEN_EXPIRY_MARGIN = Duration.ofSeconds(30);

    private final RestClient restClient;
    private final Clock clock;

    // Before these caches, every single lookup cost three requests: the
    // /v2/ auth-discovery probe, a token exchange, then the real call. A
    // full dry run measured 290 registry requests before caching, 185
    // after - the burst that tripped ghcr.io/lscr.io's 429s on deneb. The auth challenge is per registry host and never changes;
    // a pull token is per repository and short-lived.
    private final Map<String, AuthChallenge> challenges = new ConcurrentHashMap<>();
    private final Map<String, CachedToken> tokens = new ConcurrentHashMap<>();

    @Autowired
    public DefaultOciRegistryClient(MeterRegistry meterRegistry) {
        this(RestClient.builder()
                .requestFactory(new HttpComponentsClientHttpRequestFactory(HttpClients.custom()
                        .setRetryStrategy(new RegistryRetryStrategy(meterRegistry))
                        // Fires once per attempt, retries included, so 429s
                        // show up here even when a retry later succeeds.
                        .addResponseInterceptorLast((response, entity, context) ->
                                Counter.builder("homelab_watchman_registry_requests_total")
                                        .description("Registry HTTP requests by host and response status")
                                        .tag("host", RegistryRetryStrategy.hostOf(context))
                                        .tag("status", Integer.toString(response.getCode()))
                                        .register(meterRegistry)
                                        .increment())
                        .build()))
                .build(), Clock.systemUTC());
    }

    DefaultOciRegistryClient(RestClient restClient) {
        this(restClient, Clock.systemUTC());
    }

    DefaultOciRegistryClient(RestClient restClient, Clock clock) {
        this.restClient = restClient;
        this.clock = clock;
    }

    @Override
    public List<String> listTags(String repository) {
        Registry registry = Registry.parse(repository);
        String token = fetchToken(registry);

        List<String> allTags = new ArrayList<>();
        // Some repos (the Servarr apps, via arch-suffixed + nightly tags)
        // have tens of thousands of tags at the default page size of 100,
        // which silently ran past MAX_PAGES before reaching recent plain
        // version tags - GHCR's listing order isn't chronological. GHCR
        // (and lscr.io, which proxies it) honor a larger page size; falls
        // back to whatever a registry's own default is if ignored.
        String url = "https://" + registry.apiHost() + "/v2/" + registry.repositoryPath() + "/tags/list?n=1000";

        for (int page = 0; url != null && page < MAX_PAGES; page++) {
            String pageUrl = url;
            Page result = restClient.get()
                    .uri(pageUrl)
                    .headers(h -> h.setBearerAuth(token))
                    .exchange((request, response) -> {
                        requireSuccess(response.getStatusCode(), pageUrl);
                        return new Page(
                                response.bodyTo(TagsListResponse.class),
                                response.getHeaders().getFirst(HttpHeaders.LINK));
                    });

            if (result.body() != null && result.body().tags() != null) {
                allTags.addAll(result.body().tags());
            }

            url = nextPageUrl(registry.apiHost(), result.linkHeader());
        }

        return allTags;
    }

    private String nextPageUrl(String apiHost, String linkHeader) {
        if (linkHeader == null) {
            return null;
        }
        Matcher matcher = NEXT_LINK.matcher(linkHeader);
        if (!matcher.find()) {
            return null;
        }
        String next = matcher.group(1);
        return next.startsWith("http") ? next : "https://" + apiHost + next;
    }

    private record Page(TagsListResponse body, String linkHeader) {
    }

    @Override
    public Optional<String> resolveDigest(String repository, String tag) {
        return resolveAmd64Reference(repository, tag);
    }

    @Override
    public Optional<String> normalizeDigest(String repository, String digest) {
        return resolveAmd64Reference(repository, digest);
    }

    /**
     * The manifest endpoint accepts a tag or a digest interchangeably as
     * {reference} - same lookup either way, just a different starting
     * point (a tag resolves to whatever it currently points at; a digest
     * is already pinned, so this just normalizes it to its amd64 child if
     * it turns out to be an index).
     */
    private Optional<String> resolveAmd64Reference(String repository, String reference) {
        Registry registry = Registry.parse(repository);
        String token = fetchToken(registry);

        String url = "https://" + registry.apiHost() + "/v2/" + registry.repositoryPath() + "/manifests/" + reference;

        return restClient.get()
                .uri(url)
                .headers(h -> {
                    h.setBearerAuth(token);
                    h.setAccept(MANIFEST_ACCEPT);
                })
                .exchange((request, response) -> {
                    requireSuccess(response.getStatusCode(), url);
                    String indexDigest = response.getHeaders().getFirst("Docker-Content-Digest");
                    ManifestOrIndex body = response.bodyTo(ManifestOrIndex.class);
                    return Optional.of(amd64Digest(body).orElse(indexDigest));
                });
    }

    /**
     * Any non-2xx from a tags/manifest call must fail loudly, never come
     * back as "no tags" / "no digest". Both of those are indistinguishable
     * from "nothing newer exists" to UpdatePlanner, and a no-op in an
     * --apply run feeds the stale-PR sweep, which closes the open PR and
     * then blocks that same value forever as SKIPPED_REJECTED. Confirmed
     * live on the deneb server deployment: ghcr.io/lscr.io answered 429 on
     * every 06:00 UTC scheduled run, and real sonarr (#696) and radarr
     * (#701) digest-refresh PRs were closed "already up to date on main"
     * the morning after being opened, while main was still on the old
     * digest. Throwing here makes it a per-dependency planning FAILED
     * instead (see UpdatePlanner.plan / ScanService).
     */
    private static void requireSuccess(HttpStatusCode status, String url) {
        if (!status.is2xxSuccessful()) {
            throw new IllegalStateException("GET " + url + " returned " + status.value());
        }
    }

    /**
     * Multi-arch tags resolve to a top-level INDEX whose own digest churns
     * independently of whether the image content actually changed - e.g.
     * a provenance/SBOM attestation manifest for some other platform gets
     * regenerated, or the manifest list simply gets re-serialized, and the
     * index digest changes even though the linux/amd64 manifest (the only
     * one this homelab's x86 hosts ever actually run) is byte-identical.
     * Confirmed live: Renovate's own pinned digest for vaultwarden/server
     * and triliumnext/trilium exactly matched the linux/amd64 child
     * manifest's digest inside the index, not the index's own digest -
     * this homelab-watchman was comparing against the latter, which is
     * why it kept seeing "changes" Renovate correctly ignored. A plain
     * (non-index) manifest response has no "manifests" array at all, so
     * this is a no-op for single-arch images.
     */
    private Optional<String> amd64Digest(ManifestOrIndex body) {
        if (body == null || body.manifests() == null) {
            return Optional.empty();
        }
        return body.manifests().stream()
                .filter(m -> m.platform() != null
                        && "linux".equals(m.platform().os())
                        && "amd64".equals(m.platform().architecture()))
                .map(ManifestEntry::digest)
                .findFirst();
    }

    private record ManifestOrIndex(List<ManifestEntry> manifests) {
    }

    private record ManifestEntry(String digest, Platform platform) {
    }

    private record Platform(String os, String architecture) {
    }

    private String fetchToken(Registry registry) {
        String key = registry.apiHost() + "/" + registry.repositoryPath();
        Instant now = clock.instant();
        CachedToken cached = tokens.get(key);
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.token();
        }

        AuthChallenge challenge = challenges.computeIfAbsent(registry.apiHost(), host -> discoverAuth(registry));

        String url = challenge.realm() + "?service=" + challenge.service()
                + "&scope=repository:" + registry.repositoryPath() + ":pull";

        TokenResponse response = restClient.get().uri(url).exchange((request, resp) -> {
            requireSuccess(resp.getStatusCode(), url);
            return resp.bodyTo(TokenResponse.class);
        });

        if (response == null || response.token() == null) {
            throw new IllegalStateException("No token in response from " + challenge.realm());
        }

        tokens.put(key, new CachedToken(response.token(), now.plus(ttlFor(response))));
        return response.token();
    }

    private static Duration ttlFor(TokenResponse response) {
        if (response.expiresIn() == null || response.expiresIn() <= 0) {
            return DEFAULT_TOKEN_TTL;
        }
        // Never longer than the default, never past what the registry said
        // (minus a margin); a very short-lived token just isn't reused.
        Duration stated = Duration.ofSeconds(response.expiresIn()).minus(TOKEN_EXPIRY_MARGIN);
        if (stated.isNegative()) {
            return Duration.ZERO;
        }
        return stated.compareTo(DEFAULT_TOKEN_TTL) < 0 ? stated : DEFAULT_TOKEN_TTL;
    }

    private record CachedToken(String token, Instant expiresAt) {
    }

    private AuthChallenge discoverAuth(Registry registry) {
        String url = "https://" + registry.apiHost() + "/v2/";

        return restClient.get().uri(url).exchange((request, response) -> {
            String header = response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE);
            if (header == null) {
                throw new IllegalStateException("No WWW-Authenticate header from " + registry.apiHost());
            }
            Matcher matcher = AUTH_HEADER.matcher(header);
            if (!matcher.find()) {
                throw new IllegalStateException("Unparseable WWW-Authenticate header: " + header);
            }
            return new AuthChallenge(matcher.group(1), matcher.group(2));
        });
    }

    private record AuthChallenge(String realm, String service) {
    }

    private record TokenResponse(String token, @JsonProperty("expires_in") Integer expiresIn) {
    }

    private record TagsListResponse(String name, List<String> tags) {
    }

    private record Registry(String apiHost, String repositoryPath) {

        static Registry parse(String repository) {
            int firstSlash = repository.indexOf('/');
            String firstSegment = firstSlash == -1 ? repository : repository.substring(0, firstSlash);
            boolean hasHost = firstSegment.contains(".") || firstSegment.contains(":") || firstSegment.equals("localhost");

            if (!hasHost) {
                String path = repository.contains("/") ? repository : "library/" + repository;
                return new Registry("registry-1.docker.io", path);
            }

            String host = firstSegment.equals("docker.io") ? "registry-1.docker.io" : firstSegment;
            return new Registry(host, repository.substring(firstSlash + 1));
        }
    }
}
