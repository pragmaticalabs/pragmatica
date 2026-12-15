package org.pragmatica.serialization.codec;

import javax.annotation.processing.Filer;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.pragmatica.serialization.binary.codegen.BinaryBodyEmitter;
import org.pragmatica.serialization.binary.codegen.BinaryBodyEmitter.Field;
import org.pragmatica.serialization.binary.codegen.BinaryBodyEmitter.FieldKind;


/// Generates per-type codec source files and module registries for @Codec-annotated types.
public class CodecClassGenerator {
    private static final String BODY_INDENT = "        ";

    private final Filer filer;
    private final Elements elements;
    private final Types types;

    private record ClassifiedField(RecordComponentElement component, FieldKind kind, String codecRef) {}

    /// Field whose type has no registered codec — detected at compile time to prevent runtime failures.
    record UnregisteredField(String fieldName, String typeName) {}

    /// Types with built-in codecs registered in FrameworkCodecs — safe for runtime dispatch.
    private static final Set<String> BUILTIN_CODEC_TYPES = Set.of("java.util.List",
                                                                  "java.util.Set",
                                                                  "java.util.Map",
                                                                  "org.pragmatica.lang.Option",
                                                                  "org.pragmatica.lang.Option.Some",
                                                                  "org.pragmatica.lang.Option.None",
                                                                  "org.pragmatica.lang.Result",
                                                                  "org.pragmatica.lang.Result.Success",
                                                                  "org.pragmatica.lang.Result.Failure",
                                                                  "org.pragmatica.lang.Unit",
                                                                  "java.lang.Boolean",
                                                                  "java.lang.Byte",
                                                                  "java.lang.Short",
                                                                  "java.lang.Character",
                                                                  "java.lang.Integer",
                                                                  "java.lang.Long",
                                                                  "java.lang.Float",
                                                                  "java.lang.Double",
                                                                  "java.lang.String");

    private final Set<String> knownCodecTypes = new HashSet<>();

    CodecClassGenerator(Filer filer, Elements elements, Types types) {
        this.filer = filer;
        this.elements = elements;
        this.types = types;
    }

    /// Register an external type declared via @CodecFor as having a known codec.
    void addKnownCodecType(String qualifiedName) {
        knownCodecTypes.add(qualifiedName);
    }

    /// Validates record fields and returns any fields with unregistered codec types.
    /// Fields with type variables (generics) are excluded — they are resolved at runtime by the container codec.
    List<UnregisteredField> validateRecordFields(TypeElement recordElement) {
        var packageName = elements.getPackageOf(recordElement).getQualifiedName().toString();
        var components = recordElement.getRecordComponents();
        var classified = classifyComponents(components, packageName);

        return classified.stream()
                         .filter(f -> f.kind() == FieldKind.DISPATCHED)
                         .filter(this::isUnsafeDispatch)
                         .map(f -> new UnregisteredField(f.component().getSimpleName().toString(),
                                                         f.component().asType().toString()))
                         .toList();
    }

    private boolean isUnsafeDispatch(ClassifiedField field) {
        var typeMirror = field.component().asType();

        if (containsTypeVariable(typeMirror)) {
            return false;
        }

        if (typeMirror instanceof DeclaredType declared) {
            var element = (TypeElement) declared.asElement();
            var qualifiedName = element.getQualifiedName().toString();

            if (BUILTIN_CODEC_TYPES.contains(qualifiedName)) {
                return false;
            }
            // Check if the raw type (or any supertype) has @Codec annotation
            if (element.getAnnotation(org.pragmatica.serialization.Codec.class) != null) {
                return false;
            }
            // Check if the type was declared via @CodecFor
            if (knownCodecTypes.contains(qualifiedName)) {
                return false;
            }

            return true;
        }
        // Array types: byte[] has built-in codec; other arrays are unsafe
        if (typeMirror instanceof javax.lang.model.type.ArrayType arrayType) {
            return arrayType.getComponentType()
                            .getKind() != TypeKind.BYTE;
        }

        return true;
    }

    boolean generateRecordCodec(TypeElement recordElement, int tag) {
        var packageName = elements.getPackageOf(recordElement).getQualifiedName().toString();
        var simpleName = recordElement.getSimpleName().toString();
        var typeRef = typeReference(recordElement, packageName);
        var nestedPrefix = nestedPrefix(recordElement, packageName);
        var codecName = nestedPrefix + simpleName + "Codec";
        var qualifiedName = packageName + "." + codecName;
        var qualifiedTypeName = recordElement.getQualifiedName().toString();
        var components = recordElement.getRecordComponents();
        var tagExpression = tagExpression(tag, qualifiedTypeName);
        var hasTypeVars = !recordElement.getTypeParameters().isEmpty();
        var classified = classifyComponents(components, packageName);
        var hasDispatch = classified.stream().anyMatch(f -> f.kind() == FieldKind.DISPATCHED);

        try {
            var sourceFile = filer.createSourceFile(qualifiedName, recordElement);

            try (var writer = new PrintWriter(sourceFile.openWriter())) {
                writePackageAndImports(writer, packageName);
                if (hasTypeVars || hasDispatch) {
                    writer.println("@SuppressWarnings({\"unchecked\", \"rawtypes\"})");
                }

                writer.println("public interface " + codecName + " {");
                writeTagConstant(writer, tagExpression);
                writeCodecField(writer, typeRef, codecName);
                writer.println();
                writeRecordWriteBody(writer, typeRef, classified);
                writer.println();
                writeRecordReadBody(writer, typeRef, classified);
                writer.println("}");
            }

            return true;
        } catch (IOException e) {
            return false;
        }
    }

    boolean generateEnumCodec(TypeElement enumElement, int tag) {
        var packageName = elements.getPackageOf(enumElement).getQualifiedName().toString();
        var simpleName = enumElement.getSimpleName().toString();
        var typeRef = typeReference(enumElement, packageName);
        var nestedPrefix = nestedPrefix(enumElement, packageName);
        var codecName = nestedPrefix + simpleName + "Codec";
        var qualifiedName = packageName + "." + codecName;
        var qualifiedTypeName = enumElement.getQualifiedName().toString();
        var tagExpression = tagExpression(tag, qualifiedTypeName);

        try {
            var sourceFile = filer.createSourceFile(qualifiedName, enumElement);

            try (var writer = new PrintWriter(sourceFile.openWriter())) {
                writePackageAndImports(writer, packageName);
                writer.println("public interface " + codecName + " {");
                writeTagConstant(writer, tagExpression);
                writeCodecField(writer, typeRef, codecName);
                writer.println();
                writeEnumWriteBody(writer, typeRef);
                writer.println();
                writeEnumReadBody(writer, typeRef);
                writer.println("}");
            }

            return true;
        } catch (IOException e) {
            return false;
        }
    }

    boolean generateRegistry(String packageName,
                             String registryName,
                             List<String> codecNames,
                             Set<String> requiredTypes) {
        var qualifiedName = packageName + "." + registryName;

        try {
            var sourceFile = filer.createSourceFile(qualifiedName);

            try (var writer = new PrintWriter(sourceFile.openWriter())) {
                writer.println("package " + packageName + ";");
                writer.println();
                writer.println("import java.util.List;");
                writer.println("import java.util.Set;");
                writer.println("import org.pragmatica.serialization.SliceCodec.TypeCodec;");
                writer.println();
                writer.println("public interface " + registryName + " {");
                writeCodecsList(writer, codecNames);
                writer.println();
                writeRequiredTypes(writer, requiredTypes);
                writer.println("}");
            }

            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /// Overload for backward compatibility — no required types.
    boolean generateRegistry(String packageName, String registryName, List<String> codecNames) {
        return generateRegistry(packageName, registryName, codecNames, Set.of());
    }

    private static void writeCodecsList(PrintWriter writer, List<String> codecNames) {
        writer.print("    List<TypeCodec<?>> CODECS = List.of(");
        for (int i = 0; i < codecNames.size(); i++) {
            if (i > 0) {
                writer.print(",");
            }

            writer.println();
            writer.print("        " + codecNames.get(i) + ".CODEC");
        }

        writer.println();
        writer.println("    );");
    }

    private static void writeRequiredTypes(PrintWriter writer, Set<String> requiredTypes) {
        if (requiredTypes.isEmpty()) {
            writer.println("    Set<Class<?>> REQUIRED_TYPES = Set.of();");

            return;
        }

        writer.print("    Set<Class<?>> REQUIRED_TYPES = Set.of(");
        var typeList = requiredTypes.stream().sorted().toList();

        for (int i = 0; i < typeList.size(); i++) {
            if (i > 0) {
                writer.print(",");
            }

            writer.println();
            writer.print("        " + typeList.get(i) + ".class");
        }

        writer.println();
        writer.println("    );");
    }

    // --- Field classification ---
    private List<ClassifiedField> classifyComponents(List<? extends RecordComponentElement> components,
                                                     String currentPackage) {
        return components.stream()
                         .map(c -> classifyField(c, currentPackage))
                         .toList();
    }

    private ClassifiedField classifyField(RecordComponentElement component, String currentPackage) {
        var typeMirror = component.asType();

        return switch (typeMirror.getKind()) {
            case BYTE -> new ClassifiedField(component, FieldKind.BYTE, null);
            case SHORT -> new ClassifiedField(component, FieldKind.SHORT, null);
            case CHAR -> new ClassifiedField(component, FieldKind.CHAR, null);
            case INT -> new ClassifiedField(component, FieldKind.INT, null);
            case LONG -> new ClassifiedField(component, FieldKind.LONG, null);
            case FLOAT -> new ClassifiedField(component, FieldKind.FLOAT, null);
            case DOUBLE -> new ClassifiedField(component, FieldKind.DOUBLE, null);
            case BOOLEAN -> new ClassifiedField(component, FieldKind.BOOLEAN, null);
            case DECLARED -> classifyDeclaredField(component, (DeclaredType) typeMirror, currentPackage);
            default -> new ClassifiedField(component, FieldKind.DISPATCHED, null);
        };
    }

    private ClassifiedField classifyDeclaredField(RecordComponentElement component,
                                                  DeclaredType declared,
                                                  String currentPackage) {
        if (containsTypeVariable(declared)) {
            return new ClassifiedField(component, FieldKind.DISPATCHED, null);
        }

        var element = (TypeElement) declared.asElement();
        var qualifiedName = element.getQualifiedName().toString();

        if ("java.lang.String".equals(qualifiedName)) {
            return new ClassifiedField(component, FieldKind.STRING, null);
        }
        // #1633: a @Codec sealed interface has no codec of its own, only its permitted subtypes do, so a
        // field of that type is written with its runtime subtype's tag and read back by that tag.
        if (element.getKind() == javax.lang.model.element.ElementKind.INTERFACE) {
            return new ClassifiedField(component, FieldKind.DISPATCHED, null);
        }
        // Check for @Codec annotation (same compilation round)
        if (hasCodecAnnotation(element)) {
            var codecFqn = computeCodecFqn(element);

            return new ClassifiedField(component, FieldKind.CODEC_TYPE, codecReference(codecFqn, currentPackage));
        }
        // Check for companion codec class (cross-module dependency)
        var codecFqn = computeCodecFqn(element);

        if (elements.getTypeElement(codecFqn) != null) {
            return new ClassifiedField(component, FieldKind.CODEC_TYPE, codecReference(codecFqn, currentPackage));
        }

        return new ClassifiedField(component, FieldKind.DISPATCHED, null);
    }

    private static boolean hasCodecAnnotation(TypeElement element) {
        for (var mirror : element.getAnnotationMirrors()) {
            if ("org.pragmatica.serialization.Codec".equals(mirror.getAnnotationType().toString())) {
                return true;
            }
        }

        return false;
    }

    private String computeCodecFqn(TypeElement element) {
        var packageName = elements.getPackageOf(element).getQualifiedName().toString();

        return packageName + "." + nestedPrefix(element, packageName) + element.getSimpleName() + "Codec";
    }

    private static String codecReference(String codecFqn, String currentPackage) {
        var prefix = currentPackage + ".";

        if (codecFqn.startsWith(prefix) && codecFqn.indexOf('.', prefix.length()) < 0) {
            return codecFqn.substring(prefix.length());
        }

        return codecFqn;
    }

    // --- Source generation helpers ---
    private static void writePackageAndImports(PrintWriter writer, String packageName) {
        writer.println("package " + packageName + ";");
        writer.println();
        writer.println("import io.netty.buffer.ByteBuf;");
        writer.println("import org.pragmatica.serialization.SliceCodec;");
        writer.println("import org.pragmatica.serialization.SliceCodec.TypeCodec;");
        writer.println();
    }

    private static void writeTagConstant(PrintWriter writer, String tagExpression) {
        writer.println("    int TAG = " + tagExpression + ";");
    }

    private static void writeCodecField(PrintWriter writer, String typeRef, String codecName) {
        writer.println("    TypeCodec<" + typeRef + "> CODEC = new TypeCodec<>(" + typeRef + ".class, TAG, _ -> TAG,");
        writer.println("        " + codecName + "::writeBody, " + codecName + "::readBody);");
    }

    // --- Record codec generation: the statements come from BinaryBodyEmitter (#3920), this wraps them in methods ---
    private static void writeRecordWriteBody(PrintWriter writer, String typeRef, List<ClassifiedField> fields) {
        writer.println("    static void writeBody(SliceCodec codec, ByteBuf buf, " + typeRef + " value) {");
        BinaryBodyEmitter.writeRecordBody(writer, BODY_INDENT, "value", emitterFields(fields));
        writer.println("    }");
    }

    private void writeRecordReadBody(PrintWriter writer, String typeRef, List<ClassifiedField> fields) {
        writer.println("    static " + typeRef + " readBody(SliceCodec codec, ByteBuf buf) {");
        BinaryBodyEmitter.readRecordBody(writer, BODY_INDENT, typeRef, emitterFields(fields));
        writer.println("    }");
    }

    private List<Field> emitterFields(List<ClassifiedField> fields) {
        return fields.stream()
                     .map(this::emitterField)
                     .toList();
    }

    private Field emitterField(ClassifiedField field) {
        var castType = field.kind() == FieldKind.DISPATCHED
                       ? erasedTypeName(field.component())
                       : null;

        return new Field(field.component().getSimpleName().toString(),
                         field.kind(),
                         field.codecRef(),
                         castType);
    }

    // --- Enum codec generation ---
    private static void writeEnumWriteBody(PrintWriter writer, String typeRef) {
        writer.println("    static void writeBody(SliceCodec codec, ByteBuf buf, " + typeRef + " value) {");
        BinaryBodyEmitter.writeEnumBody(writer, BODY_INDENT, "value");
        writer.println("    }");
    }

    /// Reads with the `UNKNOWN` sentinel: `CodecProcessor.validateEnumSentinel` has already refused to reach here for
    /// an enum that does not declare it as its LAST constant (#964), so the reference always compiles and the wire
    /// contract "an ordinal I do not know decodes to UNKNOWN" holds for every framework `@Codec` enum.
    private static void writeEnumReadBody(PrintWriter writer, String typeRef) {
        writer.println("    static " + typeRef + " readBody(SliceCodec codec, ByteBuf buf) {");
        BinaryBodyEmitter.readEnumBody(writer, BODY_INDENT, typeRef, true);
        writer.println("    }");
    }

    // --- Utility methods ---
    private static String tagExpression(int tag, String qualifiedTypeName) {
        if (tag >= 0) {
            return String.valueOf(tag);
        }

        return "SliceCodec.deterministicTag(\"" + qualifiedTypeName + "\")";
    }

    /// Returns the source-level type reference for use in generated code.
    /// For top-level types, returns simple name. For `Outer.Inner`, returns "Outer.Inner".
    private String typeReference(TypeElement element, String packageName) {
        var qualifiedName = element.getQualifiedName().toString();

        return qualifiedName.substring(packageName.length() + 1);
    }

    /// Returns a prefix for codec names of nested types.
    /// For top-level types, returns "". For `Outer.Inner`, returns "Outer_".
    private String nestedPrefix(TypeElement element, String packageName) {
        var qualifiedName = element.getQualifiedName().toString();
        var afterPackage = qualifiedName.substring(packageName.length() + 1);
        var lastDot = afterPackage.lastIndexOf('.');

        if (lastDot < 0) {
            return "";
        }

        return afterPackage.substring(0, lastDot)
                           .replace('.', '_') + "_";
    }

    /// Returns the erased type name for a record component, suitable for use in casts.
    /// If the component type contains type variables, returns the erasure.
    /// e.g., `List<Batch<C>>` → `java.util.List`, `Phase` → `org.pragmatica...Phase`
    private String erasedTypeName(RecordComponentElement component) {
        var type = component.asType();

        if (containsTypeVariable(type)) {
            return types.erasure(type)
                        .toString();
        }

        return type.toString();
    }

    /// Check if a type mirror contains any type variables (e.g., `C` in `List<C>`).
    private boolean containsTypeVariable(javax.lang.model.type.TypeMirror type) {
        if (type.getKind() == TypeKind.TYPEVAR) {
            return true;
        }

        if (type instanceof DeclaredType declared) {
            for (var arg : declared.getTypeArguments()) {
                if (containsTypeVariable(arg)) {
                    return true;
                }
            }
        }

        if (type instanceof javax.lang.model.type.ArrayType array) {
            return containsTypeVariable(array.getComponentType());
        }

        return false;
    }
}
