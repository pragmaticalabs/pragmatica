/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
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
package org.pragmatica.serialization;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;


public interface SliceCodec extends Serializer, Deserializer {
    default boolean canonicalCollections() {
        return false;
    }

    @Override
    default SliceCodec canonical() {
        return new CanonicalSliceCodec(this);
    }

    // --- Wire format tag constants ---
    int TAG_UNIT = 0;
    int TAG_NONE = 1;
    int TAG_SOME = 2;
    int TAG_SUCCESS = 3;
    int TAG_FAILURE = 4;
    int TAG_TRUE = 5;
    int TAG_FALSE = 6;
    int TAG_NULL = 7;
    int TAG_BYTE_ARRAY = 8;
    int TAG_SET = 9;
    int TAG_BYTE = 10;
    int TAG_SHORT = 11;
    int TAG_CHAR = 12;
    int TAG_INT = 13;
    int TAG_LONG = 14;
    int TAG_FLOAT = 15;
    int TAG_DOUBLE = 16;
    int TAG_STRING = 17;
    int TAG_ARRAY = 18;
    int TAG_TUPLE = 19;
    int TAG_MAP = 20;
    /// `java.time.Instant` and `java.math.BigDecimal` (#4140): framework value types in the SYSTEM range, reserved in
    /// `wire-tag-ranges.txt` (`190..191`). They sit outside `0..20` because that block is closed (`21..` is pinned in
    /// [SystemTags]); like the primitives they are registered by [FrameworkCodecs] from these constants and never
    /// appear in the [SystemTags] table.
    int TAG_INSTANT = 190;
    int TAG_BIG_DECIMAL = 191;
    // --- Tag space ---
    ///
    /// Tags are VLQ-encoded ([#writeCompact]), so the tag VALUE decides its wire cost:
    /// `0..127` is 1 byte, `128..16383` is 2, `16384..2097151` is 3. The split below spends that
    /// deliberately.
    ///
    /// **SYSTEM range `0..16383` — manually assigned in [SystemTags], never reused.** Framework and
    /// Aether protocol types live here: DHT lookups, SWIM gossip, Rabia rounds, KV commands. They are
    /// enumerable, framework-owned, and do not grow with user code, so hand-assignment is tractable and
    /// buys the cheap 1-2 byte encodings for the highest-frequency traffic in the system. A tag here is
    /// a WIRE CONTRACT: once assigned it is never renumbered and never reused for a different type,
    /// because two nodes disagreeing on a tag is undiagnosable corruption rather than a clean failure.
    /// [#systemCodec] refuses to build a system registry containing a type that was never pinned.
    ///
    /// **USER range `16384..2097151` — hash-derived from the FQCN.** Slice-generated codecs live
    /// here. They grow without bound as applications add types, so they cannot be hand-assigned, and
    /// a wide space is what keeps collisions negligible: at ~100 types the birthday probability is
    /// about 0.25%, where the old single 16256-slot space was already at ~27% — and that one bit us
    /// for real (`EntityCheckpointValue` landed on `HealthHintWire`'s tag 7612 and poisoned
    /// `NodeCodecs` static init, erroring 48 unrelated tests, invisibly to the owning module's own
    /// build).
    ///
    /// The two ranges are DISJOINT, so a slice type can never collide with a system type. Two
    /// different blueprints cannot collide either: [#sliceCodec] gives each slice its own registry
    /// layered over the shared system parent, so their types never meet. The only collision left
    /// possible is between types WITHIN one blueprint, which is why that is checked at assembly time.
    int SYSTEM_TAG_MAX = 16383;
    int TAG_SPACE_SIZE = 16384;
    int USER_TAG_BASE = 16384;
    int USER_TAG_LIMIT = 1 << 21;
    int USER_TAG_SPACE_SIZE = USER_TAG_LIMIT - USER_TAG_BASE;
    // --- Stream header ---
    int MAGIC = 0xAE01;
    int FORMAT_VERSION = 1;

    static void writeHeader(ByteBuf buf) {
        buf.writeShort(MAGIC);
        buf.writeByte(FORMAT_VERSION);
    }

    static void verifyHeader(ByteBuf buf) {
        int magic = buf.readShort() & 0xFFFF;

        if (magic != MAGIC) {
            throw new IllegalArgumentException("Invalid magic: " + Integer.toHexString(magic));
        }

        int version = buf.readByte() & 0xFF;

        if (version != FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported version: " + version);
        }
    }

    // --- Nested types ---
    @FunctionalInterface
    interface TypeWriter<T> {
        void writeBody(SliceCodec codec, ByteBuf buf, T value);
    }

    @FunctionalInterface
    interface TypeReader<T> {
        T readBody(SliceCodec codec, ByteBuf buf);
    }

    /// Maps a value to its wire tag. For most types, returns the constant tag.
    /// For variant types (e.g. Boolean -> TAG_TRUE/TAG_FALSE), returns a tag based on the value.
    @FunctionalInterface
    interface TagMapper<T> {
        int tagFor(T value);
    }

    record TypeCodec<T>(Class<T> type, int tag, TagMapper<T> tagMapper, TypeWriter<T> writer, TypeReader<T> reader) {
        /// Convenience constructor for types with a constant tag.
        public TypeCodec(Class<T> type, int tag, TypeWriter<T> writer, TypeReader<T> reader) {
            this(type, tag, _ -> tag, writer, reader);
        }
    }

    // --- VLQ encoding ---
    static void writeCompact(ByteBuf buf, int value) {
        while ((value & ~0x7F) != 0) {
            buf.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }

        buf.writeByte(value);
    }

    static int readCompact(ByteBuf buf) {
        int value = 0;
        int shift = 0;
        int b;

        do {
            b = buf.readByte() & 0xFF;
            value |= (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0);

        return value;
    }

    /// Reads a compact length or element count and refuses it, before anything is allocated, when it is below
    /// `minimum` or above the bytes left in the frame. Every byte of a string or byte string, and every element of a
    /// collection (which starts with its codec tag), takes at least one byte.
    static int readLength(ByteBuf buf, int minimum, String subject) {
        var length = readCompact(buf);

        if (length < minimum || length > buf.readableBytes()) {
            throw new IllegalArgumentException(subject
                                              + " " + length
                                              + " is not in [" + minimum
                                              + ", " + buf.readableBytes()
                                              + "] bytes left in the frame");
        }

        return length;
    }

    // --- Field tag checks for generated record readers ---
    /// Consumes the single-byte type tag a generated record writer put in front of a primitive or string field and
    /// refuses a frame whose tag is not the one the reader's shape expects (#1459).
    ///
    /// @throws TagMismatchException naming `subject` (`Type.field`), the expected tag and the tag found
    static void expectTag(ByteBuf buf, int expected, String subject) {
        var actual = buf.readByte();

        if (actual != expected) {
            throw new TagMismatchException(subject, expected, actual);
        }
    }

    /// Consumes the varint codec tag a generated record writer put in front of a codec-typed field and refuses a
    /// frame carrying any other codec's tag (#1459).
    ///
    /// @throws TagMismatchException naming `subject` (`Type.field`), the expected tag and the tag found
    static void expectCompactTag(ByteBuf buf, int expected, String subject) {
        var actual = readCompact(buf);

        if (actual != expected) {
            throw new TagMismatchException(subject, expected, actual);
        }
    }

    // --- Tag computation ---
    /// The wire tag for `className`: its hand-assigned [SystemTags] entry when it has one, otherwise a
    /// hash-derived tag in the USER range.
    ///
    /// Generated codecs call this at class-init, which is why the lookup lives HERE rather than in the
    /// generator: pinning a type becomes a one-line edit to one registry file, with no regenerated
    /// code, no churn across the `@Codec` annotations, and no envelope-version question.
    static int deterministicTag(String className) {
        var pinned = SystemTags.tagFor(className);

        return pinned == SystemTags.NOT_PINNED
               ? hashedTag(className)
               : pinned;
    }

    /// Hash-derived tag in the USER range for a slice-generated type.
    ///
    /// FNV-1a rather than `String.hashCode()`: our FQCNs share long prefixes
    /// (`org.pragmatica.aether.resource.entity.Entity…`), and `String.hashCode` clusters badly on
    /// exactly that shape, so it wasted a space that was already too small. FNV-1a avalanches, which
    /// gets the collision rate to the theoretical birthday bound instead of well above it.
    ///
    /// Separate from [#deterministicTag] so the hash's own properties stay testable: pinning a name in
    /// [SystemTags] must not silently turn a hash assertion into an assertion about the registry.
    static int hashedTag(String className) {
        long hash = 0xcbf29ce484222325L;

        for (var i = 0; i < className.length(); i++) {
            hash ^= className.charAt(i);
            hash *= 0x100000001b3L;
        }

        return USER_TAG_BASE + (int) Long.remainderUnsigned(hash, USER_TAG_SPACE_SIZE);
    }

    // --- String helpers ---
    /// The JDK's UTF-8 encoder is vectorized; measured about 2x faster than a `ByteBufUtil.utf8Bytes` length
    /// pass followed by `ByteBufUtil.writeUtf8`. The bytes equal Netty's for all well-formed text, and since
    /// Netty 4.2.21 for every text. Up to 4.2.20 they differed after an unpaired high surrogate followed by a non-ASCII
    /// char other than its low surrogate: Netty wrote `?` and then just the low byte of that next char (invalid UTF-8,
    /// and a following pair is destroyed); the JDK writes `?` and encodes the next char correctly. [SliceCodecTest] pins it.
    static void writeString(ByteBuf buf, String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);

        writeCompact(buf, bytes.length);
        buf.writeBytes(bytes);
    }

    static String readString(ByteBuf buf) {
        var len = readLength(buf, 0, "String length");
        var value = buf.toString(buf.readerIndex(), len, StandardCharsets.UTF_8);

        buf.skipBytes(len);

        return value;
    }

    // --- Enum body helpers for generated code ---
    ///
    /// Enums cross the wire as their `ordinal()`. The read this replaced was
    /// `Type.values()[readCompact(buf)]` — an UNCHECKED array index — so an ordinal from a peer whose
    /// copy of the enum has more constants threw `ArrayIndexOutOfBoundsException`. Both boundaries that
    /// see that throw CONTAIN it (`QuicLaneDataHandler.channelRead0` catches `Exception` and drops the
    /// message; `RabiaEngine.safeExecute` catches `RuntimeException` and abandons the round), so the
    /// node stayed up and discarded every message carrying the constant, permanently and with no signal
    /// naming the type. That is #964, and silence was the whole of it.
    ///
    /// Two forms, because the sentinel cannot be conjured. A Java enum can only represent "a value I
    /// cannot name" if it HAS a constant for it, so the answer differs by who owns the enum:
    ///
    /// - [#readEnum] — the enum declares a last constant `UNKNOWN`. An unrecognised ordinal decodes to
    ///   it, the rest of the message survives, and the handler decides what it means. Framework
    ///   `@Codec` enums are REQUIRED to be in this form by `CodecProcessor`, because they are the
    ///   cluster's own protocol and a node must keep parsing a message whose enum field it cannot read.
    /// - [#readEnumOrFail] — no sentinel. The ordinal is still bounds-checked, but the only honest
    ///   outcome is a typed failure naming the enum, the ordinal and the known count. The message is
    ///   dropped, as before — the difference is that it is now ATTRIBUTABLE.
    ///
    /// Neither form ever substitutes an existing constant. A default that reads as a legitimate value
    /// is worse than the crash it replaces: the crash is diagnosable, a substitution is not.
    static <E extends Enum<E>> E readEnum(ByteBuf buf, E[] values, E unknown) {
        var ordinal = readCompact(buf);

        return ordinal >= 0 && ordinal < values.length
               ? values[ordinal]
               : UnknownEnumOrdinals.reportAndFallBack(ordinal, values, unknown);
    }

    /// Bounds-checked ordinal read for an enum with no `UNKNOWN` sentinel — see [#readEnum].
    static <E extends Enum<E>> E readEnumOrFail(ByteBuf buf, E[] values, Class<E> enumType) {
        var ordinal = readCompact(buf);

        if (ordinal >= 0 && ordinal < values.length) {
            return values[ordinal];
        }

        throw new UnknownEnumOrdinalException(enumType.getName(), ordinal, values.length);
    }

    /// Unknown-ordinal decodes since JVM start, across every enum — the operator's "how much of our
    /// traffic is version-skewed" number. Unthrottled, unlike the log line.
    static long unknownEnumOrdinalCount() {
        return UnknownEnumOrdinals.occurrenceCount();
    }

    /// Distinct (enum, ordinal) pairs seen, capped — see `UnknownEnumOrdinals`.
    static int unknownEnumOrdinalDistinctCount() {
        return UnknownEnumOrdinals.distinctKeyCount();
    }

    // --- Body helpers for generated code ---
    @SuppressWarnings("unchecked")
    default <T> void writeBodyFor(ByteBuf buf, T value, Class<T> type) {
        var codec = (TypeCodec<T>) lookupByClass(type);

        codec.writer().writeBody(this, buf, value);
    }

    @SuppressWarnings("unchecked")
    default <T> T readBodyFor(ByteBuf buf, int tag) {
        var codec = (TypeCodec<T>) lookupByTag(tag);

        return codec.reader()
                    .readBody(this, buf);
    }

    // --- Internal lookup (package-private contract) ---
    TypeCodec<?> lookupByClass(Class<?> type);

    TypeCodec<?> lookupByTag(int tag);

    /// Every type registered in this registry, with the codec that claims it.
    ///
    /// The registry is the only authority on what a system type is — `SystemCodecPinningTest` already
    /// says so, having found that grepping `@Codec` gives a list both too long and, where it matters,
    /// too short. Until now nothing could ASK it. `WireAssignmentTripwireTest` (#964) needs the answer
    /// to derive the pinned set rather than hand-maintain one, because a hand-maintained list is
    /// silent about exactly the case a tripwire exists to catch: a type nobody remembered to add.
    Map<Class<?>, TypeCodec<?>> registeredTypes();

    // --- Factory methods ---
    static SliceCodec sliceCodec(List<TypeCodec<?>> codecs) {
        return sliceCodec(null, codecs);
    }

    static SliceCodec sliceCodec(SliceCodec parent, List<TypeCodec<?>> codecs) {
        var byClass = new HashMap<Class<?>, TypeCodec<?>>();
        var tagArray = new TypeCodec<?>[TAG_SPACE_SIZE];
        // USER-range tags are sparse across ~2M slots, so they get a map rather than an array: a flat
        // array covering that range would be ~16MB PER SLICE, and every slice builds its own registry.
        // The map holds only what a blueprint actually declares — tens of entries, not millions.
        var userTags = new HashMap<Integer, TypeCodec<?>>();

        if (parent instanceof CodecHolder holder) {
            byClass.putAll(holder.byClass());
            copyTagArray(holder.tagArray(), tagArray);
            userTags.putAll(holder.userTags());
        }

        for (var codec : codecs) {
            byClass.put(codec.type(), codec);
            validateAndSetTag(tagArray, userTags, codec);
        }

        return new CodecHolder(Map.copyOf(byClass), tagArray, Map.copyOf(userTags));
    }

    /// Build a codec registry and validate that all required types have registered codecs.
    /// Required types come from @CodecFor declarations — the processor generates the set,
    /// and this method verifies at startup that manual codecs were actually provided.
    static SliceCodec sliceCodec(SliceCodec parent, List<TypeCodec<?>> codecs, Set<Class<?>> requiredTypes) {
        var result = sliceCodec(parent, codecs);

        validateRequiredTypes(result, requiredTypes);

        return result;
    }

    /// Build the SYSTEM codec registry — the shared parent that every slice registry layers over.
    ///
    /// Identical to [#sliceCodec(SliceCodec, List, Set)] except that it refuses a type whose tag is not
    /// hand-assigned in [SystemTags]. That refusal is what makes the pinning obligation enforceable
    /// instead of aspirational, and it is why the system set never has to be recovered by grepping for
    /// `@Codec`: adding a framework codec without a pin fails the build and the message names the type.
    ///
    /// An unpinned framework type is wrong on two counts. It pays three wire bytes on the cluster's own
    /// highest-frequency traffic, and its identity becomes hostage to a rename or a change of hash
    /// function — for a value that two nodes must agree on to communicate at all.
    static SliceCodec systemCodec(SliceCodec parent, List<TypeCodec<?>> codecs, Set<Class<?>> requiredTypes) {
        var unpinned = codecs.stream()
                             .filter(codec -> codec.tag() > SYSTEM_TAG_MAX)
                             .map(codec -> codec.type()
                                                .getName()
                                                .replace('$', '.'))
                             .distinct()
                             .sorted()
                             .toList();

        if (!unpinned.isEmpty()) {
            throw new IllegalStateException("System types with no hand-assigned tag: " + String.join(", ", unpinned)
                                           + ". Every type in the system registry needs a pin in SystemTags"
                                           + " (system range is [0, " + SYSTEM_TAG_MAX
                                           + "]); these fell through to the hash"
                                           + " and landed in the user range. Add each to the block for its subsystem taking"
                                           + " the next free tag — never renumber or reuse an existing one.");
        }

        return sliceCodec(parent, codecs, requiredTypes);
    }

    /// Verify that every type on the required-codec checklist has a registered codec.
    /// Call this at startup after building the full codec registry.
    ///
    /// The checklist has two sources, so the message names neither: `@CodecFor` declarations, and
    /// type arguments the slice-processor derives from resource-qualified parameters (e.g. the state
    /// type of a `DurableEntity<K, S, C>`). An author who never wrote `@CodecFor` can still land here,
    /// so pointing them at that annotation would send them looking for something they do not have.
    static void validateRequiredTypes(SliceCodec codec, Set<Class<?>> requiredTypes) {
        var missing = requiredTypes.stream().filter(type -> !hasCodecFor(codec, type)).toList();

        if (!missing.isEmpty()) {
            throw new IllegalStateException("Required codecs are not registered: " + missing.stream()
                                                                                            .map(Class::getName)
                                                                                            .collect(Collectors.joining(", "))
                                           + ". A codec is generated automatically for a record or an enum;"
                                           + " any other type needs a manual codec registered for it.");
        }
    }

    /// True when a codec (exact or supertype-fallback) is registered for `type` — the QUERY form of
    /// [#lookupByClass], which throws on a miss. Public for the node's boot-time routed-type
    /// verification (the #492-class killer): a routed `Message.Wired` type without a codec must
    /// refuse boot, not vanish at the transport.
    default boolean hasCodecFor(Class<?> type) {
        return hasCodecFor(this, type);
    }

    private static boolean hasCodecFor(SliceCodec codec, Class<?> type) {
        try {
            codec.lookupByClass(type);

            return true;
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    private static void copyTagArray(TypeCodec<?>[] source, TypeCodec<?>[] target) {
        System.arraycopy(source, 0, target, 0, source.length);
    }

    private static void validateAndSetTag(TypeCodec<?>[] tagArray,
                                          Map<Integer, TypeCodec<?>> userTags,
                                          TypeCodec<?> codec) {
        int tag = codec.tag();

        if (tag < 0 || tag >= USER_TAG_LIMIT) {
            throw new IllegalArgumentException("Tag %d for %s is out of range [0, %d)".formatted(tag,
                                                                                                 codec.type().getName(),
                                                                                                 USER_TAG_LIMIT));
        }

        var existing = tag <= SYSTEM_TAG_MAX
                       ? tagArray[tag]
                       : userTags.get(tag);

        if (existing != null && !existing.type().equals(codec.type())) {
            throw new IllegalArgumentException("Tag collision: tag %d claimed by both %s and %s".formatted(tag,
                                                                                                           existing.type()
                                                                                                                   .getName(),
                                                                                                           codec.type()
                                                                                                                .getName()));
        }

        if (tag <= SYSTEM_TAG_MAX) {
            tagArray[tag] = codec;
        } else {
            userTags.put(tag, codec);
        }
    }
}

final class CodecHolder implements SliceCodec {
    private final Map<Class<?>, SliceCodec.TypeCodec<?>> byClass;
    private final SliceCodec.TypeCodec<?>[] tagArray;
    private final Map<Integer, SliceCodec.TypeCodec<?>> userTags;
    private final ConcurrentHashMap<Class<?>, SliceCodec.TypeCodec<?>> classCache;
    private volatile SliceCodec.TypeCodec<?> lastLookup;

    CodecHolder(Map<Class<?>, SliceCodec.TypeCodec<?>> byClass,
                SliceCodec.TypeCodec<?>[] tagArray,
                Map<Integer, SliceCodec.TypeCodec<?>> userTags) {
        this.byClass = byClass;
        this.tagArray = tagArray;
        this.userTags = userTags;
        this.classCache = new ConcurrentHashMap<>(byClass);
    }

    Map<Class<?>, SliceCodec.TypeCodec<?>> byClass() {
        return byClass;
    }

    @Override
    public Map<Class<?>, SliceCodec.TypeCodec<?>> registeredTypes() {
        return byClass;
    }

    SliceCodec.TypeCodec<?>[] tagArray() {
        return tagArray;
    }

    Map<Integer, SliceCodec.TypeCodec<?>> userTags() {
        return userTags;
    }

    @Override
    public SliceCodec.TypeCodec<?> lookupByClass(Class<?> type) {
        var cached = lastLookup;

        if (cached != null && cached.type() == type) {
            return cached;
        }

        var codec = classCache.get(type);

        if (codec != null) {
            lastLookup = codec;

            return codec;
        }
        // Supertype fallback -- handles collection implementations (e.g. ImmutableCollections$ListN -> List)
        codec = findBySupertype(type);
        lastLookup = codec;

        return codec;
    }

    /// Resolve a codec for a type with no exact registration by walking the registered supertypes.
    ///
    /// Resolution is deterministic and independent of `byClass` iteration order, so every node in a
    /// cluster (and every restart of the same node) reaches the same answer for the same type — the
    /// prior "first assignable entry wins" behaviour could cache a DIFFERENT codec per process and
    /// produce cross-node payloads that decode as the wrong type instead of failing (#529).
    ///
    /// The candidate set is reduced to the MOST SPECIFIC registered supertypes: a candidate survives
    /// only when no other candidate is a strict subtype of it. That alone resolves the documented
    /// case (`ImmutableCollections$ListN` -> `List`). When several mutually unrelated candidates
    /// remain, one documented tie-break applies: a class candidate beats interface candidates,
    /// which is well-founded because Java's single-inheritance class chain leaves at most one
    /// minimal class. Anything still ambiguous fails loudly naming the type and every competing
    /// candidate — an encoding decision is not a defaultable value.
    private SliceCodec.TypeCodec<?> findBySupertype(Class<?> type) {
        var minimal = mostSpecific(assignableCandidates(type));

        if (minimal.isEmpty()) {
            throw new IllegalArgumentException("No codec registered for class: " + type.getName());
        }

        var resolved = preferClassCandidate(minimal);

        if (resolved.size() > 1) {
            throw new IllegalArgumentException(ambiguousCandidates(type, resolved));
        }

        var codec = resolved.getFirst();

        classCache.put(type, codec);

        return codec;
    }

    /// Every registered codec whose type is a supertype of `type`, ordered by type name so that both
    /// the resolution and the ambiguity message are stable across processes.
    private List<SliceCodec.TypeCodec<?>> assignableCandidates(Class<?> type) {
        return byClass.values()
                      .stream()
                      .filter(codec -> codec.type()
                                            .isAssignableFrom(type))
                      .sorted(Comparator.comparing(codec -> codec.type()
                                                                 .getName()))
                      .toList();
    }

    private static List<SliceCodec.TypeCodec<?>> mostSpecific(List<SliceCodec.TypeCodec<?>> candidates) {
        return candidates.stream()
                         .filter(candidate -> isMinimal(candidate, candidates))
                         .toList();
    }

    private static boolean isMinimal(SliceCodec.TypeCodec<?> candidate, List<SliceCodec.TypeCodec<?>> candidates) {
        return candidates.stream()
                         .noneMatch(other -> isStrictSubtype(other.type(),
                                                             candidate.type()));
    }

    private static boolean isStrictSubtype(Class<?> subtype, Class<?> supertype) {
        return ! subtype.equals(supertype) && supertype.isAssignableFrom(subtype);
    }

    /// Documented tie-break for equally specific candidates: prefer the class over unrelated
    /// interfaces. Java's single-inheritance class chain is totally ordered, so at most one class
    /// candidate can be minimal; when none is, the candidates stay ambiguous.
    private static List<SliceCodec.TypeCodec<?>> preferClassCandidate(List<SliceCodec.TypeCodec<?>> minimal) {
        var classes = minimal.stream().filter(codec -> !codec.type()
                                                             .isInterface()).toList();

        return classes.size() == 1
               ? classes
               : minimal;
    }

    private static String ambiguousCandidates(Class<?> type, List<SliceCodec.TypeCodec<?>> candidates) {
        var names = candidates.stream().map(codec -> codec.type()
                                                          .getName()).collect(Collectors.joining(", "));

        return "Ambiguous codec resolution for class %s: equally specific registered supertypes [%s]. Register an explicit codec for %s.".formatted(type.getName(),
                                                                                                                                                    names,
                                                                                                                                                    type.getName());
    }

    @Override
    public SliceCodec.TypeCodec<?> lookupByTag(int tag) {
        // System tags keep the flat-array index — they carry the cluster's own protocol traffic and
        // are the hot path. User tags are sparse and take a map lookup.
        var codec = tag >= 0 && tag < tagArray.length
                    ? tagArray[tag]
                    : userTags.get(tag);

        if (codec == null) {
            // A DISTINCT type, not a bare IllegalArgumentException (#964): an unknown tag means the peer
            // sent a message type this node does not have — expected during a rolling upgrade — while a
            // failure on a tag this node DOES know means a corrupt frame or a codec bug. The lane
            // boundary previously merged the two into one generic "failed to deserialize" line, and the
            // two call for opposite operator actions.
            throw new UnknownTypeTagException(tag);
        }

        return codec;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> void write(ByteBuf byteBuf, T object) {
        if (object == null) {
            SliceCodec.writeCompact(byteBuf, SliceCodec.TAG_NULL);

            return;
        }

        var type = (Class<T>) object.getClass();
        var codec = (TypeCodec<T>) lookupByClass(type);

        SliceCodec.writeCompact(byteBuf,
                                codec.tagMapper().tagFor(object));
        codec.writer().writeBody(this, byteBuf, object);
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T read(ByteBuf byteBuf) {
        var tag = SliceCodec.readCompact(byteBuf);
        var codec = (TypeCodec<T>) lookupByTag(tag);

        return codec.reader()
                    .readBody(this, byteBuf);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }

        if (! (obj instanceof CodecHolder other)) {
            return false;
        }

        return byClass.equals(other.byClass) && Arrays.equals(tagArray, other.tagArray);
    }

    @Override
    public int hashCode() {
        return 31 * byClass.hashCode() + Arrays.hashCode(tagArray);
    }

    @Override
    public String toString() {
        return "CodecHolder[byClass=%s, tagCount=%d]".formatted(byClass.keySet(), classCache.size());
    }
}

/// Stateless view: generated writers recurse through this view, including collection fields.
record CanonicalSliceCodec(SliceCodec delegate) implements SliceCodec {
    @Override
    public Map<Class<?>, TypeCodec<?>> registeredTypes() {
        return delegate.registeredTypes();
    }

    @Override
    public boolean canonicalCollections() {
        return true;
    }

    @Override
    public SliceCodec canonical() {
        return this;
    }

    @Override
    public TypeCodec<?> lookupByClass(Class<?> type) {
        return delegate.lookupByClass(type);
    }

    @Override
    public TypeCodec<?> lookupByTag(int tag) {
        return delegate.lookupByTag(tag);
    }

    /// Serializer boundary: Java null has a dedicated wire tag and cannot be replaced by Option.
    @Override
    @org.pragmatica.lang.Contract
    @SuppressWarnings({"unchecked", "JBCT-RET-06"})
    public <T> void write(ByteBuf buffer, T value) {
        if (value == null) {
            SliceCodec.writeCompact(buffer, SliceCodec.TAG_NULL);

            return;
        }

        var codec = (TypeCodec<T>) lookupByClass(value.getClass());

        SliceCodec.writeCompact(buffer,
                                codec.tagMapper().tagFor(value));
        codec.writer().writeBody(this, buffer, value);
    }

    @Override
    public <T> T read(ByteBuf buffer) {
        return delegate.read(buffer);
    }
}
