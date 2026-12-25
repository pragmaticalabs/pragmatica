package org.pragmatica.aether.cli.cluster;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.cli.DeferredHttpOperations;
import org.pragmatica.http.JdkHttpOperations;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static org.assertj.core.api.Assertions.assertThat;


/// The HTTP client is built by the first request, not by the start of a run.
@Isolated
class ClusterHttpClientDeferredTest {
    @Test
    void aRunThatSendsNothing_buildsNoClient() {
        var transport = ClusterHttpClient.fromPristineConnection(ClusterHttpClient.HTTP_OPS_REF::get);

        assertThat(transport).isInstanceOfSatisfying(DeferredHttpOperations.class,
                                                     deferred -> assertThat(deferred.delegate().isComputed()).isFalse());
    }

    @Test
    void theClient_isBuiltByTheFirstRequestAndKept() {
        var built = new AtomicInteger();
        var operations = DeferredHttpOperations.deferredHttpOperations(() -> {
            built.incrementAndGet();

            return JdkHttpOperations.jdkHttpOperations();
        });
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:1/")).build();

        assertThat(built).hasValue(0);
        operations.sendString(request).await();
        operations.sendString(request).await();
        assertThat(built).hasValue(1);
    }

    @Test
    void theEndOfARun_endsTheClientItBuilt() throws InterruptedException {
        var client = ClusterHttpClient.fromPristineConnection(() -> {
            var transport = (DeferredHttpOperations) ClusterHttpClient.HTTP_OPS_REF.get();

            transport.sendString(HttpRequest.newBuilder(URI.create("http://127.0.0.1:1/")).build())
                     .await();

            return ((JdkHttpOperations) transport.delegate()
                                                 .get()).client();
        });

        assertThat(client.awaitTermination(Duration.ofSeconds(5))).isTrue();
    }
}
