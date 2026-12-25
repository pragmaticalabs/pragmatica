package org.pragmatica.aether.cli;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.function.Supplier;

import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Lazy;
import org.pragmatica.lang.Promise;


/// HTTP operations whose client is built by the first request: a run that sends nothing builds none.
public record DeferredHttpOperations(Lazy<HttpOperations> delegate) implements HttpOperations {
    public static DeferredHttpOperations deferredHttpOperations(Supplier<HttpOperations> operations) {
        return new DeferredHttpOperations(Lazy.lazy(operations));
    }

    @Override
    public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
        return delegate.get()
                       .send(request, handler);
    }
}
