// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.serialization;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// The written format of one message type: one line for each fact its bytes depend on, over every type reachable from
/// it, and the fingerprint of those lines.
///
/// A record is written by position, so its component names do not reach the bytes: `lines` keep them, `fingerprint` leaves
/// them out, and a renamed component keeps the fingerprint. What the names are kept for is [#compatibleWith]: two
/// components of one type that exchange their names write the same bytes with another meaning.
///
/// The line factories below are the only definition of the lines. Type names are canonical and free of spaces before
/// `(`, of `:` and of annotations.
public record MessageFormat(String fingerprint, List<String> lines) {
    private static final String SHAPE = "SHAPE ";
    private static final String SHAPE_OPEN = " (";
    private static final Pattern COMPONENT_NAME = Pattern.compile("([^(),:<> ]+):");

    public MessageFormat {
        lines = List.copyOf(lines);
    }

    /// The format described by `namedLines`, in any order.
    public static MessageFormat messageFormat(Collection<String> namedLines) {
        var lines = namedLines.stream().distinct().sorted().toList();

        return new MessageFormat(hash(withoutNames(lines)), lines);
    }

    /// A format read back from where [#fingerprint] and [#text] were stored; nothing if either is missing.
    public static Option<MessageFormat> storedFormat(String fingerprint, String text) {
        return Option.all(present(fingerprint), present(text)).map(MessageFormat::parsed);
    }

    private static Option<String> present(String stored) {
        return Option.option(stored).filter(value -> !value.isBlank());
    }

    private static MessageFormat parsed(String fingerprint, String text) {
        return new MessageFormat(fingerprint,
                                 text.lines().toList());
    }

    /// The named lines as one text, the form [#storedFormat] reads.
    public String text() {
        return String.join("\n", lines);
    }

    /// The message type itself: `List<A>` and `A` reach the same types.
    public static String rootLine(String type) {
        return "ROOT " + type;
    }

    public static String tagLine(String type, int tag) {
        return "TAG " + type + " " + tag;
    }

    /// Constants in declaration order: an enum is written as its ordinal.
    public static String enumLine(String type, List<String> constants) {
        return "ENUM " + type
             + " " + IntStream.range(0,
                                     constants.size())
                              .mapToObj(ordinal -> constants.get(ordinal) + "=" + ordinal)
                              .collect(Collectors.joining(","));
    }

    /// Components in declaration order, each made by [#component].
    public static String shapeLine(String type, List<String> components) {
        return SHAPE + type + SHAPE_OPEN + String.join(",", components) + ")";
    }

    public static String component(String name, String type) {
        return name + ":" + type;
    }

    /// The variants of a sealed type. Their order is not written, so it does not count.
    public static String variantsLine(String type, List<String> variants) {
        return "VARIANTS " + type + " " + variants.stream()
                                                  .sorted()
                                                  .collect(Collectors.joining(","));
    }

    /// A type written by the codec of its supertype.
    public static String writtenAsLine(String type, String supertype) {
        return "AS " + type + " " + supertype;
    }

    /// Whether messages of this format and of each format in `recorded` can be read as one another. All of `recorded` must
    /// be given: after `(a,b)` became `(x,y)`, only the second entry shows that `(y,x)` is a swap.
    public Result<Unit> compatibleWith(Collection<MessageFormat> recorded) {
        return Option.from(recorded.stream().flatMap(this::mismatches).findFirst()).fold(Result::unitResult,
                                                                                         Cause::result);
    }

    private Stream<FormatMismatch> mismatches(MessageFormat recorded) {
        return fingerprint.equals(recorded.fingerprint)
               ? movedComponents(recorded)
               : Stream.of(changed(recorded));
    }

    private FormatMismatch changed(MessageFormat recorded) {
        var before = withoutNames(recorded.lines);
        var now = withoutNames(lines);

        return new FormatMismatch.Changed(before.stream().filter(line -> !now.contains(line)).toList(),
                                          now.stream().filter(line -> !before.contains(line)).toList());
    }

    private Stream<FormatMismatch> movedComponents(MessageFormat recorded) {
        var before = recorded.componentNames();

        return componentNames().entrySet()
                             .stream()
                             .flatMap(shape -> movedComponents(shape.getKey(),
                                                               before.getOrDefault(shape.getKey(),
                                                                                   List.of()),
                                                               shape.getValue()));
    }

    private static Stream<FormatMismatch> movedComponents(String type, List<String> before, List<String> now) {
        return now.stream()
                  .filter(before::contains)
                  .filter(name -> before.indexOf(name) != now.indexOf(name))
                  .map(name -> new FormatMismatch.ComponentMoved(type,
                                                                 name,
                                                                 before.indexOf(name),
                                                                 now.indexOf(name)));
    }

    private Map<String, List<String>> componentNames() {
        return lines.stream()
                    .filter(MessageFormat::isShape)
                    .collect(Collectors.toMap(MessageFormat::shapedType, MessageFormat::namesIn));
    }

    private static boolean isShape(String line) {
        return line.startsWith(SHAPE);
    }

    private static String shapedType(String line) {
        return line.substring(SHAPE.length(), line.indexOf(SHAPE_OPEN));
    }

    private static List<String> namesIn(String line) {
        return COMPONENT_NAME.matcher(line)
                             .results()
                             .map(match -> match.group(1))
                             .toList();
    }

    private static List<String> withoutNames(List<String> lines) {
        return lines.stream()
                    .map(MessageFormat::withoutNames)
                    .sorted()
                    .toList();
    }

    private static String withoutNames(String line) {
        return isShape(line)
               ? COMPONENT_NAME.matcher(line).replaceAll("")
               : line;
    }

    private static String hash(List<String> lines) {
        return Result.lift(() -> MessageDigest.getInstance("SHA-256"))
                     .map(digest -> digest.digest(String.join("\n", lines).getBytes(StandardCharsets.UTF_8)))
                     .map(HexFormat.of()::formatHex)
                     .getOrThrow("Every Java platform provides SHA-256");
    }

    /// Why two formats cannot be read as one another.
    public sealed interface FormatMismatch extends Cause {
        /// The bytes differ: the lines only the recorded format has, and the lines only the new one has.
        record Changed(List<String> recorded, List<String> found) implements FormatMismatch {
            @Override
            public String message() {
                return "Message format changed: recorded " + recorded + ", found " + found;
            }
        }

        /// The bytes are the same, but the value of `component` would be read as that of another one.
        record ComponentMoved(String type, String component, int recordedAt, int foundAt) implements FormatMismatch {
            @Override
            public String message() {
                return "Component '%s' of %s moved from position %d to %d".formatted(component,
                                                                                     type,
                                                                                     recordedAt,
                                                                                     foundAt);
            }
        }
    }
}
