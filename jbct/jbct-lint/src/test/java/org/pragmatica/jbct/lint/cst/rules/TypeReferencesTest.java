package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;

import org.pragmatica.jbct.lint.cst.TypeReference;
import org.pragmatica.jbct.parser.Java25Parser;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.jbct.parser.CstNodes.packageName;

/// The type references a cross-file rule resolves (#2528): a use in a body or signature, with the qualified names it can
/// denote, never an import line and never a name the file declares itself.
class TypeReferencesTest {
    private static List<TypeReference> referencesOf(String source) {
        return new Java25Parser().parse(source)
                                 .fold(cause -> fail("Parse failed: " + cause.message()),
                                       tree -> TypeReferences.typeReferencesOf(tree,
                                                                               packageName(tree)));
    }

    private static List<List<String>> candidates(String source) {
        return referencesOf(source).stream()
                                   .map(TypeReference::candidates)
                                   .toList();
    }

    @Test
    void simpleName_withoutImport_standsForTheTypeOfItsOwnPackage() {
        assertEquals(List.of(List.of("com.example.order.Refund")), candidates("""
            package com.example.order;
            class PlaceOrder {
                Refund refund;
            }
            """));
    }

    @Test
    void simpleName_withSingleTypeImport_standsForTheImportedType_only() {
        assertEquals(List.of(List.of("com.example.cancel.Refund")), candidates("""
            package com.example.order;
            import com.example.cancel.Refund;
            class PlaceOrder {
                Refund refund;
            }
            """));
    }

    @Test
    void simpleName_withOnDemandImport_standsForTheOwnPackageOrTheImportedPackage() {
        assertEquals(List.of(List.of("com.example.order.Refund", "com.example.cancel.Refund")), candidates("""
            package com.example.order;
            import com.example.cancel.*;
            class PlaceOrder {
                Refund refund;
            }
            """));
    }

    @Test
    void qualifiedName_standsForItself() {
        assertEquals(List.of(List.of("com.example.cancel.Refund")), candidates("""
            package com.example.order;
            class PlaceOrder {
                com.example.cancel.Refund refund;
            }
            """));
    }

    @Test
    void nestedName_startingWithAnImportedType_keepsTheRest() {
        assertEquals(List.of(List.of("com.example.cancel.Refund.Request")), candidates("""
            package com.example.order;
            import com.example.cancel.Refund;
            class PlaceOrder {
                Refund.Request request;
            }
            """));
    }

    @Test
    void genericArgument_isAReferenceOfItsOwn() {
        var found = candidates("""
            package com.example.order;
            import java.util.List;
            import com.example.cancel.Refund;
            class PlaceOrder {
                List<Refund> refunds;
            }
            """);

        assertTrue(found.contains(List.of("java.util.List")), () -> "" + found);
        assertTrue(found.contains(List.of("com.example.cancel.Refund")), () -> "" + found);
    }

    @Test
    void importLine_isNoReference() {
        assertEquals(List.of(), candidates("""
            package com.example.order;
            import com.example.cancel.Refund;
            import com.example.shared.*;
            class PlaceOrder {
            }
            """));
    }

    @Test
    void nameTheFileDeclares_primitiveAndVar_areNoReference() {
        assertEquals(List.of(), candidates("""
            package com.example.order;
            interface PlaceOrder {
                record Request(int count) {}
                Request execute(Request request);
                default void run() {
                    var local = 1;
                    PlaceOrder.Request again = null;
                }
            }
            """));
    }

    @Test
    void reference_carriesItsLineAndColumn() {
        var found = referencesOf("""
            package com.example.order;
            class PlaceOrder {
                Refund refund;
            }
            """);

        assertEquals(1, found.size());
        assertEquals(3, found.getFirst().line());
    }
}
