package org.pragmatica.aether.cli.cluster;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;


/// #3942 — a declined confirmation is a cancelled command: exit 8, and nothing that changes the cluster is sent.
class ClusterDeclinedConfirmationTest {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final List<String> requests = new ArrayList<>();
    private PrintStream originalOut;
    private PrintStream originalErr;
    private InputStream originalIn;
    private HttpOperations originalHttp;
    private Option<String> originalEndpoint;

    @BeforeEach
    void declineEveryPrompt() {
        originalOut = System.out;
        originalErr = System.err;
        originalIn = System.in;
        originalHttp = ClusterHttpClient.HTTP_OPS_REF.get();
        originalEndpoint = endpointInForce();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        System.setIn(new ByteArrayInputStream("n\n".getBytes(StandardCharsets.UTF_8)));
        ClusterHttpClient.HTTP_OPS_REF.set(new RecordingHttp(requests));
        ClusterHttpClient.setEndpointOverride("http://declined.invalid:1");
    }

    @AfterEach
    void restore() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        System.setIn(originalIn);
        ClusterHttpClient.HTTP_OPS_REF.set(originalHttp);
        originalEndpoint.onPresent(ClusterHttpClient::setEndpointOverride)
                        .onEmpty(() -> ClusterHttpClient.ENDPOINT_OVERRIDE.set(null));
    }

    @Test
    void destroy_declined_exitsCancelled() {
        assertThat(execute("destroy", "--cluster", "declined-confirmation")).isEqualTo(ExitCode.CANCELLED);
        assertThat(requests).isEmpty();
    }

    @Test
    void scale_declined_exitsCancelled() {
        assertThat(execute("scale", "--count", "3")).isEqualTo(ExitCode.CANCELLED);
        assertThat(requests).isEmpty();
    }

    @Test
    void drain_declined_exitsCancelled() {
        assertThat(execute("drain", "node-1")).isEqualTo(ExitCode.CANCELLED);
        assertThat(requests).isEmpty();
    }

    /// The plan is asked for before the question, so that request and no other is sent.
    @Test
    void migrate_declined_exitsCancelled() {
        assertThat(execute("migrate", "--target", "aws", "--zone", "us-east-1a")).isEqualTo(ExitCode.CANCELLED);
        assertThat(requests).hasSize(1);
    }

    /// Run from the root command: a `cluster` command asks it for the endpoint the session was given.
    private static int execute(String... args) {
        return new CommandLine(new AetherCli()).execute(Stream.concat(Stream.of("cluster"), Arrays.stream(args))
                                                              .toArray(String[]::new));
    }

    private static Option<String> endpointInForce() {
        return Option.option(ClusterHttpClient.ENDPOINT_OVERRIDE.get());
    }

    private record RecordingHttp(List<String> requests) implements HttpOperations {
        @Override
        @SuppressWarnings("unchecked")
        public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
            requests.add(request.method() + " " + request.uri().getPath());

            return Promise.success(new HttpResult<>(200,
                                                    HttpHeaders.of(Map.of(), (a, b) -> true),
                                                    (T)"{}"));
        }
    }
}
