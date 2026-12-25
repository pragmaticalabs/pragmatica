package org.pragmatica.aether.cli;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.function.Supplier;

import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.http.JdkHttpOperations;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Lazy;
import org.pragmatica.lang.Promise;


/// HTTP operations whose client is built by the first request: a run that sends nothing builds none.
public record DeferredHttpOperations(Lazy<HttpOperations> delegate) implements HttpOperations {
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
                       .send(request, handler);
    }
}
