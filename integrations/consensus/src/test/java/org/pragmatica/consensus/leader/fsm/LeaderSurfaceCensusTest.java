/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Member;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3846 L4a surface census: the three rows the new leader surface adds beside the authority census.
///
/// - the context declares no public static field (the defaults live in [LeaderElectionDefaults]);
/// - the new public types ([LeaderView], [LeaderInbound], [LeaderWiring], [LeaderRuntime]) never name the context in a
///   public or protected member, and hold it in private fields only;
/// - the events a caller outside the package may name are exactly the five that stay public.
///
/// Each row has a control: the same checker runs over a planted type and must report it.
class LeaderSurfaceCensusTest {
    private static final Set<Class<?>> NEW_PUBLIC_TYPES = Set.of(LeaderView.class,
                                                                 LeaderInbound.class,
                                                                 LeaderWiring.class,
                                                                 LeaderRuntime.class);

    private static final Set<String> PUBLIC_EVENTS = Set.of("LeaderCommitted",
                                                            "PassiveDirectory",
                                                            "VoterReadmitted",
                                                            "ConsensusReady",
                                                            "PeerRemovedFromView");

    /// Row 1 (ruling 1): no `public static` field on the context.
    @Test
    void context_declaresNoPublicStaticField() {
        assertThat(publicStaticFields(LeaderElectionContext.class)).as("public static fields of LeaderElectionContext")
                                                                   .isEmpty();
    }

    /// Row 1 control: the checker reports a planted public static field.
    @Test
    void context_publicStaticFieldChecker_reportsAPlantedField() {
        assertThat(publicStaticFields(PlantedPublicStatic.class)).containsExactly("LIMIT");
    }

    /// Row 2 (S4, S5): the new public types never expose the context.
    @Test
    void newPublicTypes_neverExposeTheContext() {
        var leaks = new TreeSet<String>();

        NEW_PUBLIC_TYPES.forEach(type -> leaks.addAll(contextLeaks(type)));
        assertThat(leaks).as("members of the new public types that name LeaderElectionContext outside private")
                         .isEmpty();
    }

    /// Row 2 control: the checker reports a planted public method that returns the context and a planted non-private field.
    @Test
    void newPublicTypes_leakChecker_reportsPlantedLeaks() {
        assertThat(contextLeaks(PlantedLeak.class)).containsExactlyInAnyOrder("PlantedLeak.leaked (field)",
                                                                              "PlantedLeak.context() (return)",
                                                                              "PlantedLeak.accept(1) (parameter)");
    }

    /// Row 3 (S8): the public events are exactly the five that callers outside the package name.
    @Test
    void events_publicSet_isExactlyTheFiveCallersNeed() {
        var publicNames = new TreeSet<String>();

        for (var type : LeaderElectionEvents.class.getDeclaredClasses()) {
            if (Modifier.isPublic(type.getModifiers())) {
                publicNames.add(type.getSimpleName());
            }
        }

        assertThat(publicNames).as("public event records")
                               .containsExactlyInAnyOrderElementsOf(PUBLIC_EVENTS);
    }

    private static List<String> publicStaticFields(Class<?> type) {
        var names = new ArrayList<String>();

        for (var field : type.getDeclaredFields()) {
            if (Modifier.isPublic(field.getModifiers()) && Modifier.isStatic(field.getModifiers())) {
                names.add(field.getName());
            }
        }

        return names;
    }

    private static List<String> contextLeaks(Class<?> type) {
        var leaks = new ArrayList<String>();
        var name = type.getSimpleName();

        for (var field : type.getDeclaredFields()) {
            if (!Modifier.isPrivate(field.getModifiers()) && mentionsContext(field.getGenericType())) {
                leaks.add(name + "." + field.getName() + " (field)");
            }
        }

        for (var method : type.getDeclaredMethods()) {
            if (exposed(method)) {
                addMethodLeaks(leaks, name, method.getName(), method.getGenericReturnType(), method.getGenericParameterTypes());
            }
        }

        for (var constructor : type.getDeclaredConstructors()) {
            if (exposed(constructor)) {
                addMethodLeaks(leaks, name, "<init>", Void.TYPE, constructor.getGenericParameterTypes());
            }
        }

        return leaks;
    }

    private static void addMethodLeaks(List<String> leaks, String owner, String member, Type returned, Type[] parameters) {
        if (mentionsContext(returned)) {
            leaks.add(owner + "." + member + "() (return)");
        }

        for (var i = 0; i < parameters.length; i++) {
            if (mentionsContext(parameters[i])) {
                leaks.add(owner + "." + member + "(" + (i + 1) + ") (parameter)");
            }
        }
    }

    /// Public or protected: the members a caller outside the package can reach. A package-private factory takes the context
    /// by design (only the package builds a view, a wiring or an inbound).
    private static boolean exposed(AccessibleObject object) {
        var modifiers = ((Member) object).getModifiers();

        return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
    }

    private static boolean mentionsContext(Type type) {
        if (type instanceof Class<?> cls) {
            return cls == LeaderElectionContext.class;
        }

        if (type instanceof ParameterizedType parameterized) {
            return mentionsContext(parameterized.getRawType()) || anyMentions(parameterized.getActualTypeArguments());
        }

        return false;
    }

    private static boolean anyMentions(Type[] types) {
        for (var type : types) {
            if (mentionsContext(type)) {
                return true;
            }
        }

        return false;
    }

    static final class PlantedPublicStatic {
        public static final int LIMIT = 4;
    }

    static final class PlantedLeak {
        final LeaderElectionContext leaked = null;

        public LeaderElectionContext context() {
            return leaked;
        }

        public void accept(LeaderElectionContext context) {}
    }
}
