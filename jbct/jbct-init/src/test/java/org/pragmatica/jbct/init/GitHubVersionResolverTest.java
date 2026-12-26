package org.pragmatica.jbct.init;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Test;

import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;

class GitHubVersionResolverTest {
    private static final Cause NETWORK_DOWN = Causes.cause("network down (test stub)");

    @Test
    void selfDerivedVersion_returnsPomVersion_whenBuildResourceFiltered() {
        var resolver = GitHubVersionResolver.gitHubVersionResolver();

        assertThat(resolver.selfDerivedVersion()
                           .isPresent())
                  .isTrue();
        assertThat(resolver.selfDerivedVersion()
                           .or(""))
                  .matches("\\d+\\.\\d+\\.\\d+.*");
    }

    @Test
    void resolveMonorepoVersion_fallsBackToSelfDerived_whenGitHubFails() {
        var resolver = GitHubVersionResolver.gitHubVersionResolver(failingHttp(),
                                                                   new Properties(),
                                                                   Option.some("9.9.9-test"));

        var result = resolver.resolveMonorepoVersion();

        assertThat(result.isSuccess())
                  .isTrue();
        result.onSuccess(version -> assertThat(version).isEqualTo("9.9.9-test"));
    }

    @Test
    void resolveMonorepoVersion_failsWithActionableCause_whenAllSourcesUnavailable() {
        var resolver = GitHubVersionResolver.gitHubVersionResolver(failingHttp(),
                                                                   new Properties(),
                                                                   Option.none());

        var result = resolver.resolveMonorepoVersion();

        assertThat(result.isSuccess())
                  .isFalse();
        result.onFailure(cause -> assertThat(cause.message()).contains("--version")
                                                             .contains("jbct init"));
    }

    @Test
    void platformVersions_areOneRelease_whenTheOwnStableBuildIsNewerThanTheLatestRelease() {
        var resolver = GitHubVersionResolver.gitHubVersionResolver(failingHttp(),
                                                                   cacheWithLatestRelease("1.0.0-rc5"),
                                                                   Option.some("2.0.0"));

        assertThat(resolver.jbctVersion()).isEqualTo("2.0.0");
        assertThat(resolver.pragmaticaLiteVersion()).as("the core of a generated project is the generating jbct's release").isEqualTo("2.0.0");
        assertThat(resolver.aetherVersion()).isEqualTo("2.0.0");
    }

    @Test
    void platformVersions_areOneRelease_whenTheOwnBuildIsNotAStableRelease() {
        var resolver = GitHubVersionResolver.gitHubVersionResolver(failingHttp(),
                                                                   cacheWithLatestRelease("1.0.0-rc5"),
                                                                   Option.some("1.0.0-rc6"));

        assertThat(resolver.pragmaticaLiteVersion()).isEqualTo(resolver.jbctVersion());
        assertThat(resolver.aetherVersion()).isEqualTo(resolver.jbctVersion());
    }

    /// #2793: a `jbct` built from the rc6 sources scaffolded projects for rc4, the latest GitHub release.
    @Test
    void platformVersions_areTheOwnBuilds_whenTheLatestReleaseIsAnother() {
        for (var own : List.of("1.0.0-rc6", "1.0.0-rc6-SNAPSHOT", "1.0.0")) {
            var resolver = GitHubVersionResolver.gitHubVersionResolver(failingHttp(), cacheWithLatestRelease("1.0.1"), Option.some(own));

            assertThat(List.of(resolver.jbctVersion(), resolver.pragmaticaLiteVersion(), resolver.aetherVersion())).containsOnly(own);
        }
    }

    @Test
    void latestVersion_isTheLatestRelease_whenTheOwnBuildIsOlderOrNotStable() {
        for (var own : List.of("1.0.0-rc6", "1.0.0")) {
            var resolver = GitHubVersionResolver.gitHubVersionResolver(failingHttp(), cacheWithLatestRelease("1.0.1"), Option.some(own));

            assertThat(resolver.latestVersion()).isEqualTo("1.0.1");
        }
    }

    /// A version cache that holds `release` as the fresh latest GitHub release, so the resolver never asks the network (and never writes the user's cache file).
    private static Properties cacheWithLatestRelease(String release) {
        var cache = new Properties();

        cache.setProperty(GitHubVersionResolver.CACHE_KEY, release);
        cache.setProperty(GitHubVersionResolver.TIMESTAMP_KEY, String.valueOf(System.currentTimeMillis()));
        return cache;
    }

    // Stub whose only request path fails, simulating an offline / rate-limited GitHub API.
    private static HttpOperations failingHttp() {
        return new HttpOperations() {
            @Override
            public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
                return NETWORK_DOWN.promise();
            }
        };
    }
}
