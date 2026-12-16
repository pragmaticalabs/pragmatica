// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator.source;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;


/// Tracks imports during two-phase code generation.
/// Resolves qualified names to simple names where possible, falling back to FQCN on collisions.
///
/// TRANSITIONAL (#3931): public only because emitters not yet converted to [SourceWriter] still call [#use] with a
/// qualified-name string. Converted emitters never touch it: a type reaches the output only as a [TypeRef] rendered
/// by the [SourceWriter]. A later lane makes this class package-private.
public final class ImportTracker {
    private final String currentPackage;
    private final Map<String, String> simpleToQualified = new LinkedHashMap<>();
    private final Set<String> conflicts = new LinkedHashSet<>();

    public ImportTracker(String currentPackage) {
        this.currentPackage = currentPackage;
    }

    public String use(String qualifiedName) {
        if (qualifiedName == null || qualifiedName.isEmpty()) {
            return qualifiedName;
        }
        // Handle generic types — only import the raw type
        var genericIdx = qualifiedName.indexOf('<');

        if (genericIdx > 0) {
            var rawType = qualifiedName.substring(0, genericIdx);
            var rest = qualifiedName.substring(genericIdx);

            return use(rawType) + rest;
        }
        // Handle array types
        if (qualifiedName.endsWith("[]")) {
            return use(qualifiedName.substring(0, qualifiedName.length() - 2)) + "[]";
        }
        // Primitives and no-package types
        if (!qualifiedName.contains(".")) {
            return qualifiedName;
        }

        var simpleName = extractSimpleName(qualifiedName);

        if (isJavaLang(qualifiedName)) {
            return simpleName;
        }

        if (isInCurrentPackage(qualifiedName)) {
            return simpleName;
        }

        var existing = simpleToQualified.get(simpleName);

        if (existing == null) {
            simpleToQualified.put(simpleName, qualifiedName);

            return simpleName;
        }

        if (existing.equals(qualifiedName)) {
            return simpleName;
        }

        conflicts.add(qualifiedName);

        return qualifiedName;
    }

    public List<String> imports() {
        return simpleToQualified.values()
                                .stream()
                                .filter(q -> !isInCurrentPackage(q) && !isJavaLang(q))
                                .sorted()
                                .toList();
    }

    private String extractSimpleName(String qualifiedName) {
        var lastDot = qualifiedName.lastIndexOf('.');

        return lastDot >= 0
               ? qualifiedName.substring(lastDot + 1)
               : qualifiedName;
    }

    private boolean isInCurrentPackage(String qualifiedName) {
        if (!qualifiedName.startsWith(currentPackage + ".")) {
            return false;
        }

        var remainder = qualifiedName.substring(currentPackage.length() + 1);

        return ! remainder.contains(".");
    }

    private boolean isJavaLang(String qualifiedName) {
        if (!qualifiedName.startsWith("java.lang.")) {
            return false;
        }

        var remainder = qualifiedName.substring("java.lang.".length());

        return ! remainder.contains(".");
    }
}
