// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import java.util.Locale;


/// String and naming helpers shared by the slice factory generators.
final class NamingHelpers {
    private NamingHelpers() {}

    /// Escapes a string for safe embedding in Java string literals.
    static String escapeJavaString(String input) {
        if (input == null) {
            return "";
        }

        var sb = new StringBuilder(input.length());

        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);

            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }

        return sb.toString();
    }

    /// Converts first letter to lowercase following JBCT naming conventions.
    static String lowercaseFirst(String name) {
        if (name == null || name.isEmpty()) {
            return "";
        }

        int i = 0;

        while (i < name.length() && Character.isUpperCase(name.charAt(i))) {
            i++;
        }

        if (i == 0) {
            return name;
        }

        if (i == 1) {
            return Character.toLowerCase(name.charAt(0)) + name.substring(1);
        }

        if (i < name.length()) {
            return name.substring(0, i - 1)
                       .toLowerCase(Locale.ROOT) + name.substring(i - 1);
        }

        return name.toLowerCase(Locale.ROOT);
    }

    static String capitalize(String name) {
        if (name == null || name.isEmpty()) {
            return "";
        }

        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    /// Convert PascalCase to kebab-case.
    /// Examples: OrderService -> order-service, PlaceOrder -> place-order
    static String toKebabCase(String pascalCase) {
        if (pascalCase == null || pascalCase.isEmpty()) {
            return pascalCase;
        }

        var result = new StringBuilder();

        for (int i = 0; i < pascalCase.length(); i++) {
            char c = pascalCase.charAt(i);

            if (Character.isUpperCase(c)) {
                if (i > 0) {
                    result.append('-');
                }

                result.append(Character.toLowerCase(c));
            } else {
                result.append(c);
            }
        }

        return result.toString();
    }

    /// Compute the slice artifact coordinate string for resource cleanup.
    /// Format: "groupId:artifactId-kebab-case-slice-name"
    /// The slice's BASE coordinate — `groupId:artifactId-kebab(SliceName)`, two segments.
    ///
    /// NOT the runtime release identity, and deliberately not made into one (#892). The generated
    /// `stop()` passes this to `resources.releaseAll(...)`, but a deployed slice is identified by
    /// its `Artifact` — `groupId:artifactId:version`, three segments — and this processor has no
    /// version to emit: `SliceProcessor`'s `@SupportedOptions` carries `slice.groupId` and
    /// `slice.artifactId` only, and compile-time code cannot know the version a slice is deployed
    /// under in any case. EVERY generated `stop()` therefore carries a coordinate no registered
    /// scope can match — structurally, since this method emits exactly one colon and
    /// `Artifact.asString()` exactly two, and a Maven coordinate cannot contain a colon. No count
    /// is quoted: it is a function of which modules are built when it is taken.
    ///
    /// `SliceLoadingContext.SliceAwareResourceProvider.releaseAll` now substitutes the deployed
    /// `Artifact` string it already provisions under, so the argument emitted here is consulted
    /// only where that wrapper is absent — a context with no slice id, which provisions
    /// unattributed and releases nothing either way. Widening this to a versioned coordinate would
    /// restore exactly the two-independently-computed-strings shape that produced the defect.
    ///
    /// That warning is ENFORCED, not merely stated — a comment carries none of the verification of
    /// the code it sits in. A widened literal that agrees with the deployed artifact classifies as
    /// `EXACT` and is silent; one that has DRIFTED classifies as `FOREIGN` and is refused and logged
    /// at WARNING. Pinned by `SliceLoadingContextReleaseIdentityTest$AgreementClassification
    /// .between_isForeign_whenAWidenedGeneratorCoordinateHasDriftedFromTheDeployedVersion`.
    static String computeSliceArtifactCoordinate(ProcessingEnvironment processingEnv, String sliceName) {
        var options = processingEnv.getOptions();
        var groupId = options.getOrDefault("slice.groupId", "unknown");
        var artifactId = options.getOrDefault("slice.artifactId", "unknown");

        return groupId + ":" + artifactId + "-" + toKebabCase(sliceName);
    }

    /// Convert camelCase to snake_case for TOML key mapping.
    /// Examples: enableTls -> enable_tls, maxRetries -> max_retries
    static String camelToSnakeCase(String camelCase) {
        if (camelCase == null || camelCase.isEmpty()) {
            return "";
        }

        var sb = new StringBuilder();

        sb.append(Character.toLowerCase(camelCase.charAt(0)));
        for (int i = 1; i < camelCase.length(); i++) {
            char c = camelCase.charAt(i);

            if (Character.isUpperCase(c)) {
                sb.append('_');
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }

        return sb.toString();
    }
}
