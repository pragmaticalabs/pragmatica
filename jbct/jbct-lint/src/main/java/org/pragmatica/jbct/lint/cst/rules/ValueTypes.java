package org.pragmatica.jbct.lint.cst.rules;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// Which declared types are data rather than something a step is called on (#2527): primitives, arrays, the JDK value
/// types, and the containers (`Option` included). A simple name the file declares, or imports from outside the JDK and
/// Pragmatica's `lang`, is a project's own type and is not one of them.
record ValueTypes(Set<String> foreign) {
    private static final Set<String> NAMES = Set.of("boolean",
                                                    "byte",
                                                    "short",
                                                    "char",
                                                    "int",
                                                    "long",
                                                    "float",
                                                    "double",
                                                    "Boolean",
                                                    "Byte",
                                                    "Short",
                                                    "Character",
                                                    "Integer",
                                                    "Long",
                                                    "Float",
                                                    "Double",
                                                    "Number",
                                                    "BigDecimal",
                                                    "BigInteger",
                                                    "String",
                                                    "CharSequence",
                                                    "UUID",
                                                    "URI",
                                                    "URL",
                                                    "Path",
                                                    "Locale",
                                                    "Currency",
                                                    "Instant",
                                                    "Duration",
                                                    "Period",
                                                    "LocalDate",
                                                    "LocalDateTime",
                                                    "LocalTime",
                                                    "OffsetDateTime",
                                                    "ZonedDateTime",
                                                    "ZoneId",
                                                    "ZoneOffset",
                                                    "Collection",
                                                    "List",
                                                    "Set",
                                                    "Map",
                                                    "Optional",
                                                    "Option");

    static ValueTypes valueTypes(Cursor root) {
        var imported = findAll(root, RuleKind.IMPORT_DECL).stream()
                              .map(node -> ArchSupport.importBody(text(node)))
                              .filter(name -> !name.startsWith("java.") && !name.startsWith("org.pragmatica.lang."))
                              .map(ValueTypes::simpleName);
        var declared = ImportedNames.typesOf(root).stream();

        return new ValueTypes(Stream.concat(imported, declared).collect(Collectors.toSet()));
    }

    /// Whether the declaration (a record component, a parameter, a field member) has a data type.
    boolean isDeclaredValue(Cursor declaration) {
        return findFirst(declaration, RuleKind.TYPE).filter(this::isValue)
                        .isPresent();
    }

    private boolean isValue(Cursor type) {
        var written = tokenText(type);
        var head = ArchSupport.typeHead(written);
        var simple = simpleName(head);

        return written.endsWith("]") || NAMES.contains(simple)
                                        && (head.startsWith("java.") || head.equals(simple) && !foreign.contains(simple));
    }

    private static String simpleName(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }
}
