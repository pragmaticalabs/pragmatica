package org.pragmatica.dht;

import org.pragmatica.dht.storage.StorageEngine;
import org.pragmatica.lang.Unit;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/// Test [StorageEngine] that ignores [StorageEngine#closeToWrites] and delegates everything else: a leaving node that still takes
/// writes, as every node did before #3256. For the controls that must see a copy die on a leaving node.
sealed interface NeverClosedStorage {
    static StorageEngine neverClosed(StorageEngine delegate) {
        return (StorageEngine) Proxy.newProxyInstance(StorageEngine.class.getClassLoader(),
                                                      new Class<?>[]{StorageEngine.class},
                                                      (_, method, args) -> answer(delegate, method, args));
    }

    private static Object answer(StorageEngine delegate, Method method, Object[] args) throws Throwable {
        return switch (method.getName()) {
            case "closeToWrites" -> Unit.unit();
            case "closedToWrites" -> false;
            default -> invoke(delegate, method, args);
        };
    }

    private static Object invoke(StorageEngine delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    record unused() implements NeverClosedStorage {}
}
