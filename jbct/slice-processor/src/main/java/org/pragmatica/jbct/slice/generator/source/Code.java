// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator.source;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;


/// An immutable fragment of generated source: a template and its typed arguments.
///
/// Holes in the template, filled left to right:
///   - `$T` a [TypeRef], rendered through the writer's [ImportTracker] (simple name, or qualified on a collision);
///   - `$Q` a [TypeRef], rendered fully qualified and never imported (text that must not collide with a user type);
///   - `$L` literal text, copied as is;
///   - `$S` a Java string literal: the `String` argument escaped, in double quotes;
///   - `$C` a nested [Code];
///   - `$$` a dollar sign.
///
/// A `Code` is text only once a [SourceWriter] renders it, so the import registration of a `$T` happens at the
/// moment the fragment is written, in template order.
///
/// The hole kinds are fixed by the call-site text, never by data: a template whose holes disagree with its arguments
/// is an authoring defect of the emitter, reported at once by the factory (`IllegalArgumentException`), which is why
/// the factory answers a `Code` and not a `Result`.
public final class Code {
    private final String template;
    private final List<Object> args;

    private Code(String template, List<Object> args) {
        this.template = template;
        this.args = args;
    }

    /// A fragment from `template` and one argument per hole.
    public static Code of(String template, Object... args) {
        checkHoles(template, args);

        return new Code(template,
                        Collections.unmodifiableList(Arrays.asList(args.clone())));
    }

    /// A fragment that is the literal `text`.
    public static Code literal(String text) {
        return new Code("$L", List.of(text));
    }

    /// The fragments `parts` in order, `separator` between them.
    public static Code join(List<Code> parts, String separator) {
        var builder = new StringBuilder();

        for (int i = 0; i < parts.size(); i++) {
            builder.append(i == 0
                           ? "$C"
                           : escapeDollars(separator) + "$C");
        }

        return new Code(builder.toString(), List.copyOf(parts));
    }

    /// The text of a Java string literal's content for `input`: quote, backslash, newline, return and tab escaped.
    public static String escapeJavaString(String input) {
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

    String render(ImportTracker tracker) {
        var out = new StringBuilder();
        int argIndex = 0;

        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);

            if (c != '$') {
                out.append(c);
                continue;
            }

            char hole = template.charAt(++i);

            if (hole == '$') {
                out.append('$');
                continue;
            }

            out.append(renderHole(hole, args.get(argIndex++), tracker));
        }

        return out.toString();
    }

    private static String renderHole(char hole, Object arg, ImportTracker tracker) {
        return switch (hole) {
            case 'T' -> ((TypeRef) arg).render(tracker);
            case 'Q' -> ((TypeRef) arg).renderQualified();
            case 'S' -> "\"" + escapeJavaString((String) arg) + "\"";
            case 'C' -> ((Code) arg).render(tracker);
            default -> (String) arg;
        };
    }

    private static String escapeDollars(String text) {
        return text.replace("$", "$$");
    }

    private static void checkHoles(String template, Object[] args) {
        int argIndex = 0;

        for (int i = 0; i < template.length(); i++) {
            if (template.charAt(i) != '$') {
                continue;
            }

            if (i + 1 >= template.length()) {
                throw new IllegalArgumentException("Dangling '$' at the end of template: " + template);
            }

            char hole = template.charAt(++i);

            if (hole == '$') {
                continue;
            }

            if (argIndex >= args.length) {
                throw new IllegalArgumentException("Template has more holes than arguments: " + template);
            }

            checkArgument(hole, args[argIndex++], template);
        }

        if (argIndex != args.length) {
            throw new IllegalArgumentException("Template has fewer holes than arguments: " + template);
        }
    }

    private static void checkArgument(char hole, Object arg, String template) {
        var expected = switch (hole) {
            case 'T', 'Q' -> TypeRef.class;
            case 'L', 'S' -> String.class;
            case 'C' -> Code.class;
            default -> throw new IllegalArgumentException("Unknown hole $" + hole + " in template: " + template);
        };
        // `$S` of null is the empty string literal, as the escape has always answered for null.
        if (! (hole == 'S' && arg == null) && !expected.isInstance(arg)) {
            throw new IllegalArgumentException("Hole $" + hole
                                              + " needs " + expected.getSimpleName()
                                              + " in template: " + template);
        }
    }
}
