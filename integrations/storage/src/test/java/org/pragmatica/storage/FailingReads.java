package org.pragmatica.storage;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.lang.Cause;


/// A [ContentStore] over a fixture's instance whose reads of one block fail with a chosen cause: once (a transient fault, the
/// read after it succeeds) or on every read (a record that stays unreadable). Every other call reaches the real instance.
final class FailingReads {
    private static final String NAMESPACE = "alpha";

    private FailingReads() {}

    static ContentStore failingOnce(ContentFixture fixture, BlockId target, Cause cause) {
        return failing(fixture, target, cause, true);
    }

    static ContentStore failingAlways(ContentFixture fixture, BlockId target, Cause cause) {
        return failing(fixture, target, cause, false);
    }

    private static ContentStore failing(ContentFixture fixture, BlockId target, Cause cause, boolean once) {
        var pending = new AtomicReference<>(cause);
        var hooked = (StorageInstance) Proxy.newProxyInstance(StorageInstance.class.getClassLoader(),
                                                              new Class<?>[]{StorageInstance.class},
                                                              (_, method, args) -> invoke(fixture, pending, target, once, method, args));

        return ContentStore.contentStore(hooked,
                                         ContentStoreConfig.contentStoreConfig(ContentFixture.CHUNK,
                                                                               Compression.NONE,
                                                                               NAMESPACE,
                                                                               2,
                                                                               2)).unwrap();
    }

    private static Object invoke(ContentFixture fixture,
                                 AtomicReference<Cause> pending,
                                 BlockId target,
                                 boolean once,
                                 Method method,
                                 Object[] args) throws Throwable {
        var failure = isReadOf(target, method, args)
                      ? (once ? pending.getAndSet(null) : pending.get())
                      : null;

        return failure != null
               ? failure.promise()
               : delegate(fixture, method, args);
    }

    private static boolean isReadOf(BlockId target, Method method, Object[] args) {
        return method.getName().equals("get") && target.equals(args[0]);
    }

    private static Object delegate(ContentFixture fixture, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(fixture.storage, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
