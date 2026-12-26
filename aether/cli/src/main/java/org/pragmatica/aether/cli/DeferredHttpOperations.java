package org.pragmatica.aether.cli;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.nio.channels.UnresolvedAddressException;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.aether.cli.cluster.ApiKey;
import org.pragmatica.http.HttpClientError.ConnectionFailed;
import org.pragmatica.http.HttpClientError.Failure;
import org.pragmatica.http.HttpClientError.Timeout;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.http.JdkHttpOperations;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Lazy;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;


/// HTTP operations whose client is built by the first request: a run that sends nothing builds none. Every request of
/// the CLI passes here, so what an answer or a failure may show is settled here.
public record DeferredHttpOperations(Lazy<HttpOperations> delegate) implements HttpOperations {
    /// Everything up to the last `@` behind the scheme: an unencoded password may itself hold `@`, `/` or `?`.
    private static final Pattern USER_INFO = Pattern.compile("^((?:[A-Za-z][A-Za-z0-9+.-]*://)?).*@");

    private static final String MASKED = "***";
    private static final int CAUSE_DEPTH = 16;

    public static DeferredHttpOperations deferredHttpOperations(Supplier<HttpOperations> operations) {
        return new DeferredHttpOperations(Lazy.lazy(operations));
    }

    /// Ends the client `operations` built, if it built one. A client's selector thread waits inside a system call, and
    /// the JVM holds its own exit for 300 ms while any thread does (HotSpot `VM_Exit::wait_for_native_threads_to_exit`).
    @Contract
    public static void release(HttpOperations operations) {
        if (operations instanceof DeferredHttpOperations deferred && deferred.delegate.isComputed()) {
            release(deferred.delegate.get());
        }

        if (operations instanceof JdkHttpOperations jdk) {
            jdk.client().shutdownNow();
        }
    }

    @Override
    public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
        return delegate.get()
                       .send(request, handler)
                       .map(answer -> withoutKey(request, answer))
                       .mapError(cause -> naming(request.uri(),
                                                 cause));
    }

    /// The address without the `user:password@` in front of the host, as every output shows it.
    public static String withoutUserInfo(String address) {
        return USER_INFO.matcher(address).replaceFirst("$1");
    }

    /// A refusal can repeat the key it was sent; the answer is handed on without it.
    private static <T> HttpResult<T> withoutKey(HttpRequest request, HttpResult<T> answer) {
        return Option.from(request.headers().firstValue(ApiKey.HEADER))
                     .filter(_ -> !answer.isSuccess())
                     .map(key -> masked(answer, key))
                     .or(answer);
    }

    @SuppressWarnings("unchecked")
    private static <T> HttpResult<T> masked(HttpResult<T> answer, String key) {
        return answer.body() instanceof String text
               ? new HttpResult<>(answer.statusCode(), answer.headers(), (T) text.replace(key, MASKED))
               : answer;
    }

    /// The transport's failure text does not say which server it was; this puts the server, without user info, in
    /// front of the reason. The failure keeps its type, so the callers that decide by type decide as before.
    private static Cause naming(URI uri, Cause cause) {
        var server = uri.getScheme() + "://" + withoutUserInfo(Option.option(uri.getRawAuthority()).or(""));

        return switch (cause) {
            case ConnectionFailed failed -> namedConnection(server, failed);
            case Timeout timeout -> namedTimeout(server, timeout);
            case Failure failure -> Failure.failure(new IOException(server + ": " + reason(failure.cause()),
                                                                    failure.cause()));
            default -> cause;
        };
    }

    private static Cause namedConnection(String server, ConnectionFailed failed) {
        return failed.cause()
                     .map(thrown -> (Cause) ConnectionFailed.connectionFailed(server + ": " + reason(thrown),
                                                                              thrown))
                     .or(failed);
    }

    private static Cause namedTimeout(String server, Timeout timeout) {
        var text = "no answer from " + server;

        return timeout.duration()
                      .map(duration -> Timeout.timeout(text, duration))
                      .or(() -> Timeout.timeout(text));
    }

    private static String reason(Throwable failure) {
        return isUnresolvedHost(failure)
               ? "the host name cannot be resolved"
               : Option.option(failure.getMessage()).or(() -> failure instanceof ConnectException
                                                              ? "Connection refused"
                                                              : failure.getClass()
                                                                       .getSimpleName());
    }

    private static boolean isUnresolvedHost(Throwable failure) {
        return Stream.iterate(failure, Objects::nonNull, Throwable::getCause)
                     .limit(CAUSE_DEPTH)
                     .anyMatch(link -> link instanceof UnresolvedAddressException || link instanceof UnknownHostException);
    }
}
