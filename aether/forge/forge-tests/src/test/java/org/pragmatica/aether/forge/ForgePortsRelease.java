// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.stream.Stream;

import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestInstancePreDestroyCallback;


/// Closes the [ForgePorts] a test instance holds in its fields, when that instance ends: after each test, or after the
/// class under `PER_CLASS`, in both cases after the instance's own teardown. Registered for every forge test through
/// `META-INF/services` (extension auto-detection is on in `junit-platform.properties`).
public final class ForgePortsRelease implements TestInstancePreDestroyCallback {
    @Override
    public void preDestroyTestInstance(ExtensionContext context) {
        TestInstancePreDestroyCallback.preDestroyTestInstances(context, ForgePortsRelease::release);
    }

    static void release(Object instance) {
        Stream.<Class<?>> iterate(instance.getClass(),
                                  type -> type != null,
                                  Class::getSuperclass)
              .flatMap(type -> Stream.of(type.getDeclaredFields()))
              .filter(ForgePortsRelease::holdsPorts)
              .forEach(field -> close(field, instance));
    }

    private static boolean holdsPorts(Field field) {
        return field.getType() == ForgePorts.class && !Modifier.isStatic(field.getModifiers());
    }

    private static void close(Field field, Object instance) {
        field.setAccessible(true);
        try {
            if (field.get(instance) instanceof ForgePorts ports) {
                ports.close();
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("cannot release the ports held in " + field, e);
        }
    }
}
