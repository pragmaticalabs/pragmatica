/*
 *  Copyright (c) 2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.config.toml;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.IntStream;

import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// Immutable TOML document providing typed access to configuration values.
///
/// Values are accessed via fluent API that returns [Option] for nullable results:
/// <pre>{@code
/// document.getString("database", "host")     // Option<String>
/// document.getInt("server", "port")          // Option<Integer>
/// document.getBoolean("features", "enabled") // Option<Boolean>
/// document.getStringList("tags", "values")   // Option<List<String>>
/// }</pre>
///
/// Root-level properties use empty string as section:
/// <pre>{@code
/// document.getString("", "title")  // Root-level 'title' property
/// }</pre>
///
/// Array of tables (TOML `[[section]]` syntax) are accessed via:
/// <pre>{@code
/// document.getTableArray("products")  // Option<List<Map<String, Object>>>
/// }</pre>
///
/// The typed getters answer `Option`, and an absent key and a PRESENT key of the wrong TOML type
/// (`port = "80x"`, `enabled = "yes"`, `tags = "a"`) both read as empty — which is what lets every
/// `.or(default)` caller apply its default to a value the operator did write (#1455). The getters
/// keep their shape (they have ~80 `.or(default)` call sites), and instead RECORD each such read on
/// the document's [TypeMismatchLedger]; a parser checks [#requireNoTypeMismatches()] once after
/// its reads and fails the load naming every offending key, its found type and the expected one. The ledger is
/// read-side state, not content: it is fresh on every parsed, merged or [#with]-derived document and
/// excluded from [#equals] / [#hashCode].
///
/// @param sections            Map of section names to their key-value pairs
/// @param tableArrays         Map of array table names to list of table maps
/// @param typeMismatchLedger  Reads that found the key present with the wrong type (#1455)
public record TomlDocument(Map<String, Map<String, Object>> sections,
                           Map<String, List<Map<String, Object>>> tableArrays,
                           @ConfigKeyLive("#1455: not a config key: per-document read diagnostics, consumed via requireNoTypeMismatches()") TypeMismatchLedger typeMismatchLedger) {
    /// Empty document constant.
    public static final TomlDocument EMPTY = new TomlDocument(Map.of("", Map.of()),
                                                              Map.of());

    /// Canonical constructor ensuring immutable storage.
    public TomlDocument {
        sections = Map.copyOf(sections);
        tableArrays = Map.copyOf(tableArrays);
    }

    /// The constructor every producer uses: content only, with a fresh ledger.
    public TomlDocument(Map<String, Map<String, Object>> sections, Map<String, List<Map<String, Object>>> tableArrays) {
        this(sections, tableArrays, new TypeMismatchLedger());
    }

    /// One read that found `section.key` present but not of the type the reader asked for. `found` names the type of
    /// the value, never the value.
    public record TypeMismatch(String section, String key, String expected, String found) {
        public String describe() {
            return printedPath() + ": expected " + expected + ", got " + found;
        }

        /// Names the key in its printed form, as [#describe] does.
        @Override
        public String toString() {
            return "TypeMismatch[" + describe() + "]";
        }

        private String printedPath() {
            return PrintedKey.printedKey(UnreadNames.path(section, key));
        }

        /// The key the reader asked for and the type it expects, without the section and the value of the file.
        public String describeExpectation() {
            return key + ": expected " + expected;
        }
    }

    /// One name an accessor asked for: a key of a section ([#SECTION] as the index), a key of the `index`th table
    /// of an array, or an array as a whole ([#ARRAY]).
    record Read(String table, int index, String key) {
        static final int SECTION = -1;
        static final int ARRAY = -2;
    }

    /// A key or table of the document that no accessor asked for. `nearest` is the closest name that was asked
    /// for, written the same way as `name`.
    public record Unread(String table, String name, Option<String> nearest) {
        /// `table` is the table as written, so it is printed in its printed form; the other two already are.
        @Override
        public String toString() {
            return "Unread[table=" + PrintedKey.printedKey(table) + ", name=" + name + ", nearest=" + nearest + "]";
        }
    }

    /// Append-only, thread-safe (a document may be read from several threads); equality is by the
    /// recorded mismatches so two untouched ledgers compare equal.
    public static final class TypeMismatchLedger {
        private final ConcurrentLinkedQueue<TypeMismatch> mismatches = new ConcurrentLinkedQueue<>();
        private final Option<Set<Read>> reads;

        public TypeMismatchLedger() {
            this(Option.none());
        }

        private TypeMismatchLedger(Option<Set<Read>> reads) {
            this.reads = reads;
        }

        static TypeMismatchLedger recordingReads() {
            return new TypeMismatchLedger(Option.some(ConcurrentHashMap.newKeySet()));
        }

        /// The ledger of a changed copy: fresh mismatches, the same record of reads.
        TypeMismatchLedger derived() {
            return new TypeMismatchLedger(reads);
        }

        Unit read(String table, int index, String key) {
            reads.onPresent(names -> names.add(new Read(table, index, key)));

            return Unit.unit();
        }

        Set<Read> reads() {
            return reads.map(Set::copyOf)
                        .or(Set.of());
        }

        Unit record(String section, String key, String expected, Object raw) {
            mismatches.add(new TypeMismatch(section, key, expected, typeName(raw)));

            return Unit.unit();
        }

        private static String typeName(Object value) {
            return switch (value) {
                case Boolean _ -> "a boolean";
                case Long number when number != number.intValue() -> "an integer outside the 32-bit range";
                case Long _, Integer _ -> "an integer";
                case Number _ -> "a float";
                case List<?>_ -> "an array";
                case Map<?, ?>_ -> "a table";
                default -> "a string";
            };
        }

        public List<TypeMismatch> snapshot() {
            return List.copyOf(mismatches);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof TypeMismatchLedger that && snapshot().equals(that.snapshot());
        }

        @Override
        public int hashCode() {
            return snapshot().hashCode();
        }

        @Override
        public String toString() {
            return snapshot().toString();
        }
    }

    /// Every typed read so far that found its key present with the wrong type, in read order.
    public List<TypeMismatch> typeMismatches() {
        return typeMismatchLedger.snapshot();
    }

    /// The load-time gate (#1455): `this` when no typed read hit a wrong-typed value, otherwise
    /// [TomlError.TypeMismatches] naming every one. A parser calls it once, after its reads.
    public Result<TomlDocument> requireNoTypeMismatches() {
        var mismatches = typeMismatches();

        return mismatches.isEmpty()
               ? Result.success(this)
               : new TomlError.TypeMismatches(mismatches).result();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TomlDocument that
               && sections.equals(that.sections)
               && tableArrays.equals(that.tableArrays);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sections, tableArrays);
    }

    /// Compatibility constructor for documents without array tables.
    public TomlDocument(Map<String, Map<String, Object>> sections) {
        this(sections, Map.of());
    }

    /// This content with a ledger that also records what the accessors ask for, so [#unreadNames] can name what
    /// they never asked for. Copies made with [#with] add to the same record.
    public TomlDocument recordingReads() {
        return new TomlDocument(sections, tableArrays, TypeMismatchLedger.recordingReads());
    }

    /// Every key and table no accessor has asked for so far. Call it after the last read: a document that was not
    /// made by [#recordingReads] reports everything.
    public List<Unread> unreadNames() {
        return UnreadNames.unreadNames(this, typeMismatchLedger.reads());
    }

    /// Get a string value from the document.
    ///
    /// @param section the section name (empty string for root)
    /// @param key     the property key
    /// @return Option containing the string value, or empty if not found
    public Option<String> getString(String section, String key) {
        return getValue(section, key).map(Object::toString);
    }

    /// Get an integer value from the document.
    ///
    /// @param section the section name (empty string for root)
    /// @param key     the property key
    /// @return Option containing the integer value, or empty if not found or not an integer
    public Option<Integer> getInt(String section, String key) {
        return typed(section, key, "integer", this::toInt);
    }

    /// Get a long value from the document.
    ///
    /// @param section the section name (empty string for root)
    /// @param key     the property key
    /// @return Option containing the long value, or empty if not found or not a number
    public Option<Long> getLong(String section, String key) {
        return typed(section, key, "integer", this::toLong);
    }

    /// Get a double value from the document.
    ///
    /// @param section the section name (empty string for root)
    /// @param key     the property key
    /// @return Option containing the double value, or empty if not found or not a number
    public Option<Double> getDouble(String section, String key) {
        return typed(section, key, "float", this::toDouble);
    }

    /// Get a boolean value from the document.
    ///
    /// @param section the section name (empty string for root)
    /// @param key     the property key
    /// @return Option containing the boolean value, or empty if not found or not a boolean
    public Option<Boolean> getBoolean(String section, String key) {
        return typed(section, key, "boolean", this::toBoolean);
    }

    /// Get a string list from the document.
    ///
    /// @param section the section name (empty string for root)
    /// @param key     the property key
    /// @return Option containing the string list, or empty if not found or not a list
    public Option<List<String>> getStringList(String section, String key) {
        return typed(section, key, "array of strings", this::toStringList);
    }

    /// Get a value that must be parsed from its text (an enumeration token, a duration, a size).
    ///
    /// Absent is empty, silently. Present and accepted by `parser` is the parsed value. Present and
    /// rejected by `parser` is empty AND recorded as a mismatch (#1455), so the parser's
    /// [#requireNoTypeMismatches()] gate refuses the load naming section, key, found type and
    /// `expected` instead of letting the caller's default stand in for what was written.
    ///
    /// @param section  the section name (empty string for root)
    /// @param key      the property key
    /// @param expected what a valid value looks like, e.g. `one of: h1, h3, both`
    /// @param parser   text to value; empty for an unacceptable text
    public <T> Option<T> getParsed(String section, String key, String expected, Fn1<Option<T>, String> parser) {
        return typed(section,
                     key,
                     expected,
                     raw -> parser.apply(String.valueOf(raw)));
    }

    /// Get all keys in a section.
    ///
    /// @param section the section name (empty string for root)
    /// @return Set of keys in the section, or empty set if section not found
    public Set<String> keys(String section) {
        return Option.option(sections.get(section))
                     .map(Map::keySet)
                     .or(Set.of());
    }

    /// Get all section names in the document.
    ///
    /// @return Set of section names (includes empty string for root if it has properties)
    public Set<String> sectionNames() {
        return sections.keySet();
    }

    /// Check if a section exists.
    ///
    /// @param section the section name
    /// @return true if the section exists
    public boolean hasSection(String section) {
        return sections.containsKey(section);
    }

    /// Check if a key exists in a section.
    ///
    /// @param section the section name
    /// @param key     the property key
    /// @return true if the key exists in the section
    public boolean hasKey(String section, String key) {
        return Option.option(sections.get(section))
                     .map(m -> m.containsKey(key))
                     .or(false);
    }

    /// Get all key-value pairs from a section as strings.
    ///
    /// @param section the section name
    /// @return Map of key-value pairs, or empty map if section not found
    public Map<String, String> getSection(String section) {
        typeMismatchLedger.read(section, Read.SECTION, "");
        keys(section).forEach(key -> typeMismatchLedger.read(section, Read.SECTION, key));

        return Option.option(sections.get(section))
                     .map(this::toStringMap)
                     .or(Map.of());
    }

    /// Create a new document with an additional or updated value.
    ///
    /// @param section the section name
    /// @param key     the property key
    /// @param value   the value to set
    /// @return new TomlDocument with the value set
    public TomlDocument with(String section, String key, Object value) {
        var newSections = new LinkedHashMap<>(sections);
        var sectionMap = new LinkedHashMap<>(newSections.getOrDefault(section, Map.of()));

        sectionMap.put(key, value);
        newSections.put(section, sectionMap);

        return new TomlDocument(Map.copyOf(newSections), tableArrays, typeMismatchLedger.derived());
    }

    /// Get an array of tables by name.
    ///
    /// Each `[[name]]` occurrence in TOML creates a new table in the array.
    ///
    /// @param name the array table name
    /// @return Option containing list of table maps, or empty if not found
    public Option<List<Map<String, Object>>> getTableArray(String name) {
        typeMismatchLedger.read(name, Read.ARRAY, "");

        return Option.option(tableArrays.get(name)).map(tables -> recorded(name, tables));
    }

    /// `section.key` written as a list of inline tables, the other spelling of an array of tables. Empty when the
    /// value is absent or holds anything but tables.
    @SuppressWarnings("unchecked")
    public Option<List<Map<String, Object>>> getInlineTableArray(String section, String key) {
        return getValue(section, key).filter(value -> value instanceof List<?> list && list.stream()
                                                                                           .allMatch(Map.class::isInstance))
                       .map(value -> recorded(UnreadNames.path(section, key),
                                              (List<Map<String, Object>>) value));
    }

    private List<Map<String, Object>> recorded(String name, List<Map<String, Object>> tables) {
        return IntStream.range(0,
                               tables.size())
                        .<Map<String, Object>> mapToObj(index -> new RecordedTable(tables.get(index),
                                                                                   key -> typeMismatchLedger.read(name,
                                                                                                                  index,
                                                                                                                  key)))
                        .toList();
    }

    /// Check if an array of tables exists.
    ///
    /// @param name the array table name
    /// @return true if the array of tables exists
    public boolean hasTableArray(String name) {
        return tableArrays.containsKey(name);
    }

    /// Get all array table names in the document.
    ///
    /// @return Set of array table names
    public Set<String> tableArrayNames() {
        return tableArrays.keySet();
    }

    /// Get an inline table value as a map.
    ///
    /// @param section the section name (empty string for root)
    /// @param key     the property key
    /// @return Option containing the map, or empty if not found or not a map
    @SuppressWarnings("unchecked")
    public Option<Map<String, Object>> getInlineTable(String section, String key) {
        return getValue(section, key).flatMap(v -> v instanceof Map<?, ?> m
                                                   ? Option.some((Map<String, Object>) m)
                                                   : Option.none());
    }

    /// The value as the parser typed it, untyped and unrecorded — for a key that legitimately holds
    /// one of several shapes (a route is a string, an array or an inline table), where the caller
    /// dispatches on the shape rather than probing the typed getters, which would record every
    /// probe that missed as a type mismatch (#1455).
    public Option<Object> rawValue(String section, String key) {
        return getValue(section, key);
    }

    private Option<Object> getValue(String section, String key) {
        typeMismatchLedger.read(section, Read.SECTION, key);

        return Option.option(sections.get(section)).flatMap(m -> Option.option(m.get(key)));
    }

    /// Absent → empty, silently. Present and convertible → the value. Present and NOT convertible →
    /// empty, and the read is recorded so the load can refuse it (#1455).
    private <T> Option<T> typed(String section, String key, String expected, Fn1<Option<T>, Object> convert) {
        return getValue(section, key).flatMap(raw -> convertOrRecord(section, key, expected, raw, convert));
    }

    private <T> Option<T> convertOrRecord(String section,
                                          String key,
                                          String expected,
                                          Object raw,
                                          Fn1<Option<T>, Object> convert) {
        var converted = convert.apply(raw);

        if (converted.isEmpty()) {
            typeMismatchLedger.record(section, key, expected, raw);
        }

        return converted;
    }

    private Option<Integer> toInt(Object value) {
        if (value instanceof Integer i) {
            return Option.some(i);
        }

        if (value instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
            return Option.some(l.intValue());
        }

        if (value instanceof String s) {
            try {
                return Option.some(Integer.parseInt(s));
            } catch (NumberFormatException _) {
                return Option.none();
            }
        }

        return Option.none();
    }

    private Option<Long> toLong(Object value) {
        if (value instanceof Long l) {
            return Option.some(l);
        }

        if (value instanceof Integer i) {
            return Option.some(i.longValue());
        }

        if (value instanceof String s) {
            try {
                return Option.some(Long.parseLong(s));
            } catch (NumberFormatException _) {
                return Option.none();
            }
        }

        return Option.none();
    }

    private Option<Double> toDouble(Object value) {
        if (value instanceof Double d) {
            return Option.some(d);
        }

        if (value instanceof Long l) {
            return Option.some(l.doubleValue());
        }

        if (value instanceof Integer i) {
            return Option.some(i.doubleValue());
        }

        if (value instanceof String s) {
            try {
                return Option.some(Double.parseDouble(s));
            } catch (NumberFormatException _) {
                return Option.none();
            }
        }

        return Option.none();
    }

    private Option<Boolean> toBoolean(Object value) {
        if (value instanceof Boolean b) {
            return Option.some(b);
        }

        if (value instanceof String s) {
            if ("true".equalsIgnoreCase(s)) {
                return Option.some(true);
            }

            if ("false".equalsIgnoreCase(s)) {
                return Option.some(false);
            }
        }

        return Option.none();
    }

    private Option<List<String>> toStringList(Object value) {
        if (value instanceof List<?> list) {
            return Option.some(list.stream().map(Object::toString).toList());
        }

        return Option.none();
    }

    private Map<String, String> toStringMap(Map<String, Object> map) {
        var result = new LinkedHashMap<String, String>();

        map.forEach((k, v) -> result.put(k, v.toString()));

        return Collections.unmodifiableMap(result);
    }
}
