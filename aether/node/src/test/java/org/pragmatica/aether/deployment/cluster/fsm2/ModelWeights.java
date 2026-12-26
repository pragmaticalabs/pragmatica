// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.pragmatica.lang.Option;


/// The collections of [ClusterModel] by reflection, so that a new one cannot be missed: a field, or a component of a record a field holds
/// (directly or in an [Option]), whose type is a collection. A path names it: `outbox`, `membership.state.records`.
final class ModelWeights {
    private static final Set<Class<?>> COLLECTIONS = Set.of(PMap.class, PSet.class, Collection.class, Map.class);

    /// The accessors of a record class, looked up once: the values are walked after every tick, element by element, and
    /// `getRecordComponents` and `getAccessor` hand out fresh copies on every call.
    private static final ClassValue<List<Method>> ACCESSORS = new ClassValue<>() {
        @Override
        protected List<Method> computeValue(Class<?> type) {
            return Arrays.stream(type.getRecordComponents())
                         .map(ModelWeights::opened)
                         .toList();
        }
    };

    private ModelWeights() {}

    // -- by declared type ------------------------------------------------------------------------------------------
    static Set<String> paths(Class<?> model) {
        var paths = new TreeSet<String>();

        fields(model).forEach(field -> declared(field.getName(), field.getGenericType(), new HashSet<>(), paths));

        return paths;
    }

    private static void declared(String path, Type type, Set<Class<?>> open, Set<String> paths) {
        var raw = raw(type);

        if (isCollection(raw)) {
            paths.add(path);
        } else if (raw == Option.class && type instanceof ParameterizedType option) {
            declared(path, option.getActualTypeArguments() [0], open, paths);
        } else if (raw.isRecord() && open.add(raw)) {
            for (var component : raw.getRecordComponents()) {
                declared(path + "." + component.getName(), component.getGenericType(), open, paths);
            }

            open.remove(raw);
        }
    }

    // -- by value --------------------------------------------------------------------------------------------------
    /// The weight of every collection path present in `model`: its elements, and the elements of the collections those hold.
    static TreeMap<String, Integer> weights(Object model) {
        var weights = new TreeMap<String, Integer>();

        fields(model.getClass()).forEach(field -> measured(field.getName(), read(field, model), weights));

        return weights;
    }

    private static void measured(String path, Object value, TreeMap<String, Integer> weights) {
        if (isCollection(value.getClass())) {
            weights.put(path, weight(value));
        } else if (value instanceof Option<?> option) {
            option.onPresent(held -> measured(path, held, weights));
        } else if (value.getClass().isRecord()) {
            for (var accessor : ACCESSORS.get(value.getClass())) {
                measured(path + "." + accessor.getName(), read(accessor, value), weights);
            }
        }
    }

    private static int weight(Object value) {
        return switch (value) {
            case PMap<?, ?> map -> map.entries().stream().mapToInt(entry -> 1 + weight(entry.getValue())).sum();
            case PSet<?> set -> set.size();
            case Map<?, ?> map -> map.values().stream().mapToInt(held -> 1 + weight(held)).sum();
            case Map.Entry<?, ?> entry -> weight(entry.getValue());
            case Collection<?> held -> held.stream().mapToInt(element -> 1 + weight(element)).sum();
            case Option<?> option -> option.map(ModelWeights::weight).or(0);
            case Record held -> ACCESSORS.get(held.getClass()).stream().mapToInt(accessor -> weight(read(accessor, held))).sum();
            default -> 0;
        };
    }

    // -- reflection ------------------------------------------------------------------------------------------------
    private static List<Field> fields(Class<?> model) {
        return Arrays.stream(model.getDeclaredFields())
                     .filter(field -> !Modifier.isStatic(field.getModifiers()))
                     .toList();
    }

    private static boolean isCollection(Class<?> raw) {
        return COLLECTIONS.stream().anyMatch(kind -> kind.isAssignableFrom(raw));
    }

    private static Class<?> raw(Type type) {
        return switch (type) {
            case Class<?> plain -> plain;
            case ParameterizedType generic -> (Class<?>) generic.getRawType();
            default -> Object.class;
        };
    }

    private static Object read(Field field, Object owner) {
        try {
            return field.get(owner);
        } catch (IllegalAccessException e) {
            throw new AssertionError(field + " is not readable", e);
        }
    }

    private static Method opened(RecordComponent component) {
        var accessor = component.getAccessor();

        accessor.setAccessible(true);

        return accessor;
    }

    private static Object read(Method accessor, Object owner) {
        try {
            var value = accessor.invoke(owner);

            return value == null
                   ? ""
                   : value;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(accessor + " is not readable", e);
        }
    }
}
