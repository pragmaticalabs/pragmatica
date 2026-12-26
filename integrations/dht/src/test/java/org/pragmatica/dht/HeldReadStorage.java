package org.pragmatica.dht;

import org.pragmatica.dht.storage.StorageEngine;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.pragmatica.lang.Unit.unit;

/// Test [StorageEngine] over another one: its reads can be held (they are pending until [#release]) or made to fail, as a slow or a
/// failing disk would. Everything else is delegated at once.
final class HeldReadStorage {
    private static final Set<String> READS = Set.of("get", "getEntry", "exists", "entriesForPartition", "stampsForPartition");

    private final AtomicReference<Promise<Unit>> gate = new AtomicReference<>(Promise.success(unit()));
    private final StorageEngine engine;

    HeldReadStorage(StorageEngine delegate) {
        engine = (StorageEngine) Proxy.newProxyInstance(StorageEngine.class.getClassLoader(),
                                                        new Class<?>[]{StorageEngine.class},
                                                        (_, method, args) -> answer(delegate, method, args));
    }

    StorageEngine engine() {
        return engine;
    }

    void hold() {
        gate.set(Promise.promise());
    }

    void release() {
        gate.get().succeed(unit());
    }

    void failReads(Cause cause) {
        gate.set(cause.promise());
    }

    private Object answer(StorageEngine delegate, Method method, Object[] args) throws Throwable {
        var answer = invoke(delegate, method, args);

        return READS.contains(method.getName())
               ? gate.get().flatMap(_ -> (Promise<?>) answer)
               : answer;
    }

    private static Object invoke(StorageEngine delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
