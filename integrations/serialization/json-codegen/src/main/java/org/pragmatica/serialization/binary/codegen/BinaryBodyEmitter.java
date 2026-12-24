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
package org.pragmatica.serialization.binary.codegen;

import java.io.PrintWriter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.lang.Contract;


/// The one place that writes the statements of a generated binary codec body (#3920): the record writer and reader,
/// the enum writer and reader, and the dispatched (opaque) pair.
///
/// Both generators call it: the codec processor wraps the statements in the `writeBody`/`readBody` methods of a
/// standalone `XCodec` interface, the slice processor wraps them in the `TypeCodec` lambdas of the slice factory. The
/// wrapper differs (method versus lambda, simple versus fully-qualified type names, which the factory needs because of
/// JLS 6.5.5.2 shadowing); the statements do not, so the wire layout and the refusal of a mismatched frame are decided
/// here and nowhere else.
///
/// The layout: every primitive and `String` field is written behind its one-byte field tag, a codec-typed field behind
/// its compact codec tag, a dispatched field through `codec.write`. The reader checks the tag it is about to consume
/// (`SliceCodec.expectTag`) before it reads the value, so a frame whose field tag disagrees
/// with the declared field type is refused with `TagMismatchException`, never decoded as the wrong type (#1459).
///
/// Decoding the dispatched kinds stays a cast of whatever `codec.read` returns: the tag there names a codec, and any
/// codec may legitimately answer a polymorphic field, so a check needs a runtime helper this emitter does not own.
///
/// It keeps its `PrintWriter` and plain indent string on purpose (ruling C-3931-1(4), #3931): the `@Codec` processor
/// shares it and has no typed source writer, and the statements it writes name types only as the already-resolved
/// `typeRef` text its caller hands in. The slice processor's typed `SourceWriter` reaches it through the one escape,
/// `SourceWriter.withPrintWriter`, which hands over its own writer and the indentation of the current depth.
public final class BinaryBodyEmitter {
    private BinaryBodyEmitter() {}

    /// How a record component is written and read.
    public enum FieldKind {
        BYTE,
        SHORT,
        CHAR,
        INT,
        LONG,
        FLOAT,
        DOUBLE,
        BOOLEAN,
        STRING,
        /// A type with a generated companion codec: written behind its compact codec tag, read by its static body.
        CODEC_TYPE,
        /// Anything else: written and read through `codec.write` / `codec.read`.
        DISPATCHED;
        private static final Set<String> PRIMITIVES = Set.of("byte",
                                                             "short",
                                                             "char",
                                                             "int",
                                                             "long",
                                                             "float",
                                                             "double",
                                                             "boolean");
        /// Classify a field by its qualified source type name: the eight primitives and `java.lang.String` have an
        /// inline layout, everything else is dispatched. A caller that knows more (the codec processor sees
        /// companion codecs) builds the [Field] with that kind itself.
        public static FieldKind ofTypeName(String qualifiedTypeName) {
            if (PRIMITIVES.contains(qualifiedTypeName)) {
                return valueOf(qualifiedTypeName.toUpperCase(Locale.ROOT));
            }

            return "java.lang.String".equals(qualifiedTypeName)
                   ? STRING
                   : DISPATCHED;
        }
    }

    /// One record component: its accessor name, its kind, the companion codec reference for `CODEC_TYPE` (else
    /// null) and the type a dispatched value is cast to on read (else unused).
    public record Field(String name, FieldKind kind, String codecRef, String castType) {}

    /// The statements of a record writer. `valueVar` is the name of the record being written.
    @Contract
    public static void writeRecordBody(PrintWriter out, String indent, String valueVar, List<Field> fields) {
        for (var field : fields) {
            writeField(out, indent, valueVar + "." + field.name() + "()", field);
        }
    }

    /// The statements of a record reader, ending in the `return` of the rebuilt record. `typeRef` is the record's
    /// source name; it also names the field in a refusal (`Type.field`).
    @Contract
    public static void readRecordBody(PrintWriter out, String indent, String typeRef, List<Field> fields) {
        for (var field : fields) {
            readField(out, indent, typeRef + "." + field.name(), field);
        }

        var ctorArgs = fields.stream().map(Field::name).collect(Collectors.joining(", "));
        // `new` is deliberate (CTO ruling on #3019, 2026-11-11): the invariant ran in the producing side's factory and
        // this rebuilds a value from a trusted internal wire; decode-side re-validation needs a Result channel.
        out.println(indent + "return new " + typeRef + "(" + ctorArgs + ");");
    }

    /// The statement of an enum writer: the ordinal, compact.
    @Contract
    public static void writeEnumBody(PrintWriter out, String indent, String valueVar) {
        out.println(indent + "SliceCodec.writeCompact(buf, " + valueVar + ".ordinal());");
    }

    /// The statement of an enum reader: bounds-checked, never the raw `values()[readCompact(buf)]` index (#964). An
    /// enum that declares `UNKNOWN` as its last constant decodes an unknown ordinal to it; one that does not fails
    /// with a typed exception naming the enum and the ordinal.
    @Contract
    public static void readEnumBody(PrintWriter out, String indent, String typeRef, boolean hasUnknownSentinel) {
        var call = hasUnknownSentinel
                   ? "SliceCodec.readEnum(buf, " + typeRef + ".values(), " + typeRef + ".UNKNOWN)"
                   : "SliceCodec.readEnumOrFail(buf, " + typeRef + ".values(), " + typeRef + ".class)";

        out.println(indent + "return " + call + ";");
    }

    /// The statement of an opaque writer: the value goes through the registry's dispatch.
    @Contract
    public static void writeDispatchedBody(PrintWriter out, String indent, String valueVar) {
        out.println(indent + "codec.write(buf, " + valueVar + ");");
    }

    /// The statement of an opaque reader: whatever the registry decodes, cast to the declared type.
    @Contract
    public static void readDispatchedBody(PrintWriter out, String indent, String typeRef) {
        out.println(indent + "return (" + typeRef + ") codec.read(buf);");
    }

    private static void writeField(PrintWriter out, String indent, String accessor, Field field) {
        switch (field.kind()) {
            case BYTE -> writeTagged(out, indent, "TAG_BYTE", "writeByte", accessor);
            case SHORT -> writeTagged(out, indent, "TAG_SHORT", "writeShort", accessor);
            case CHAR -> writeTagged(out, indent, "TAG_CHAR", "writeChar", accessor);
            case INT -> writeTagged(out, indent, "TAG_INT", "writeInt", accessor);
            case LONG -> writeTagged(out, indent, "TAG_LONG", "writeLong", accessor);
            case FLOAT -> writeTagged(out, indent, "TAG_FLOAT", "writeFloat", accessor);
            case DOUBLE -> writeTagged(out, indent, "TAG_DOUBLE", "writeDouble", accessor);
            case BOOLEAN -> out.println(indent + "buf.writeByte(" + accessor + " ? SliceCodec.TAG_TRUE : SliceCodec.TAG_FALSE);");
            case STRING -> {
                out.println(indent + "buf.writeByte(SliceCodec.TAG_STRING);");
                out.println(indent + "SliceCodec.writeString(buf, " + accessor + ");");
            }
            case CODEC_TYPE -> {
                out.println(indent + "SliceCodec.writeCompact(buf, " + field.codecRef() + ".TAG);");
                out.println(indent + field.codecRef() + ".writeBody(codec, buf, " + accessor + ");");
            }
            case DISPATCHED -> out.println(indent + "codec.write(buf, " + accessor + ");");
        }
    }

    private static void writeTagged(PrintWriter out, String indent, String tag, String writeCall, String accessor) {
        out.println(indent + "buf.writeByte(SliceCodec." + tag + ");");
        out.println(indent + "buf." + writeCall + "(" + accessor + ");");
    }

    private static void readField(PrintWriter out, String indent, String subject, Field field) {
        var name = field.name();

        switch (field.kind()) {
            case BYTE -> readTagged(out, indent, "TAG_BYTE", "readByte()", subject, name);
            case SHORT -> readTagged(out, indent, "TAG_SHORT", "readShort()", subject, name);
            case CHAR -> readTagged(out, indent, "TAG_CHAR", "readChar()", subject, name);
            case INT -> readTagged(out, indent, "TAG_INT", "readInt()", subject, name);
            case LONG -> readTagged(out, indent, "TAG_LONG", "readLong()", subject, name);
            case FLOAT -> readTagged(out, indent, "TAG_FLOAT", "readFloat()", subject, name);
            case DOUBLE -> readTagged(out, indent, "TAG_DOUBLE", "readDouble()", subject, name);
            case BOOLEAN -> readBoolean(out, indent, subject, name);
            case STRING -> {
                out.println(indent + "SliceCodec.expectTag(buf, SliceCodec.TAG_STRING, \"" + subject + "\");");
                out.println(indent + "var " + name + " = SliceCodec.readString(buf);");
            }
            case CODEC_TYPE -> {
                out.println(indent + "SliceCodec.expectCompactTag(buf, " + field.codecRef() + ".TAG, \"" + subject + "\");");
                out.println(indent + "var " + name + " = " + field.codecRef() + ".readBody(codec, buf);");
            }
            case DISPATCHED -> out.println(indent + "var " + name + " = (" + field.castType() + ") codec.read(buf);");
        }
    }

    private static void readTagged(PrintWriter out,
                                   String indent,
                                   String tag,
                                   String readCall,
                                   String subject,
                                   String name) {
        out.println(indent + "SliceCodec.expectTag(buf, SliceCodec." + tag + ", \"" + subject + "\");");
        out.println(indent + "var " + name + " = buf." + readCall + ";");
    }

    /// A boolean has two tags, so it cannot go through a single-expectation check: peek at the byte, expect the
    /// tag it claims (TRUE, else FALSE), and let `expectTag` refuse anything that is neither. The peek keeps the
    /// refusal inside the existing `SliceCodec` surface (no new runtime method).
    private static void readBoolean(PrintWriter out, String indent, String subject, String name) {
        var peeked = name + "$tag";

        out.println(indent + "var " + peeked + " = buf.getByte(buf.readerIndex());");
        out.println(indent
                   + "SliceCodec.expectTag(buf, " + peeked
                   + " == SliceCodec.TAG_TRUE ? SliceCodec.TAG_TRUE : SliceCodec.TAG_FALSE, \"" + subject
                   + "\");");
        out.println(indent + "var " + name + " = " + peeked + " == SliceCodec.TAG_TRUE;");
    }
}
