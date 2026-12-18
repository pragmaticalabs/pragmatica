package org.pragmatica.jbct.lint.cst.anchor;

import java.util.List;

import org.pragmatica.jbct.lint.cst.anchor.Anchor.Kind;
import org.pragmatica.jbct.parser.Java25Parser;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// The one anchor recogniser (#2528, plan I1): `@UseCase` or `@Slice` through an import, an on-demand import or the
/// fully qualified name, never the simple name alone; one anchor per type; the abstract-method count; the body ranges
/// of the static factories of step interfaces nested in an anchored type.
class AnchorDetectorTest {
    private static List<Anchor> anchors(String source) {
        return new Java25Parser().parse(source)
                                 .fold(cause -> fail("Parse failed: " + cause.message()),
                                       tree -> AnchorDetector.anchorsOf(tree, source));
    }

    private static Anchor only(String source) {
        var found = anchors(source);

        assertEquals(1, found.size(), () -> "anchors: " + found);
        return found.getFirst();
    }

    @Test
    void useCase_byImport_isAnAnchor() {
        var anchor = only("""
            package com.example.register;
            import org.pragmatica.lang.UseCase;
            @UseCase
            interface Register {
                String execute(String in);
            }
            """);

        assertEquals("Register", anchor.typeName());
        assertEquals(Kind.USE_CASE, anchor.kind());
        assertEquals(1, anchor.methodCount());
    }

    @Test
    void useCase_byFullyQualifiedName_isAnAnchor() {
        assertEquals(Kind.USE_CASE, only("""
            package com.example.register;
            @org.pragmatica.lang.UseCase
            interface Register {
                String execute(String in);
            }
            """).kind());
    }

    @Test
    void useCase_byOnDemandImport_isAnAnchor() {
        assertEquals(Kind.USE_CASE, only("""
            package com.example.register;
            import org.pragmatica.lang.*;
            @UseCase
            interface Register {
                String execute(String in);
            }
            """).kind());
    }

    @Test
    void useCase_bySimpleNameWithoutImport_isNotAnAnchor() {
        assertTrue(anchors("""
            package com.example.register;
            @UseCase
            interface Register {
                String execute(String in);
            }
            """).isEmpty());
    }

    @Test
    void slice_byImport_isAnAnchor() {
        var anchor = only("""
            package com.example.register;
            import org.pragmatica.aether.slice.annotation.Slice;
            @Slice
            interface Register {
                String execute(String in);
            }
            """);

        assertEquals(Kind.SLICE, anchor.kind());
        assertEquals(1, anchor.methodCount());
    }

    @Test
    void slice_byOnDemandImport_isAnAnchor() {
        assertEquals(Kind.SLICE, only("""
            package com.example.register;
            import org.pragmatica.aether.slice.annotation.*;
            @Slice
            interface Register {
                String execute(String in);
            }
            """).kind());
    }

    @Test
    void slice_byFullyQualifiedName_isAnAnchor() {
        assertEquals(Kind.SLICE, only("""
            package com.example.register;
            @org.pragmatica.aether.slice.annotation.Slice
            interface Register {
                String execute(String in);
            }
            """).kind());
    }

    /// A `@Slice` of another library has the same simple name and is not the framework's.
    @Test
    void slice_ofAnotherLibrary_isNotAnAnchor() {
        assertTrue(anchors("""
            package com.example.register;
            import com.other.Slice;
            @Slice
            interface Register {
                String execute(String in);
            }
            """).isEmpty());
    }

    @Test
    void slice_ofAnotherLibrary_byFullyQualifiedName_isNotAnAnchor() {
        assertTrue(anchors("""
            package com.example.register;
            @com.other.Slice
            interface Register {
                String execute(String in);
            }
            """).isEmpty());
    }

    /// A single-type import of another `Slice` wins over an on-demand import of the framework package, as in Java.
    @Test
    void slice_singleImportOfAnotherLibrary_beatsOnDemandImportOfTheFramework() {
        assertTrue(anchors("""
            package com.example.register;
            import org.pragmatica.aether.slice.annotation.*;
            import com.other.Slice;
            @Slice
            interface Register {
                String execute(String in);
            }
            """).isEmpty());
    }

    @Test
    void slice_bySimpleNameWithoutImport_isNotAnAnchor() {
        assertTrue(anchors("""
            package com.example.register;
            @Slice
            interface Register {
                String execute(String in);
            }
            """).isEmpty());
    }

    @Test
    void staticImportOfTheAnnotationPackage_isNoImportOfTheType() {
        assertTrue(anchors("""
            package com.example.register;
            import static org.pragmatica.aether.slice.annotation.*;
            @Slice
            interface Register {
                String execute(String in);
            }
            """).isEmpty());
    }

    @Test
    void bothAnnotations_areOneAnchor_ofKindSlice() {
        var anchor = only("""
            package com.example.register;
            import org.pragmatica.aether.slice.annotation.Slice;
            import org.pragmatica.lang.UseCase;
            @UseCase
            @Slice
            interface Register {
                String execute(String in);
            }
            """);

        assertEquals(Kind.SLICE, anchor.kind());
    }

    @Test
    void typeWithOtherAnnotationsOnly_isNotAnAnchor() {
        assertTrue(anchors("""
            package com.example.register;
            @FunctionalInterface
            interface Register {
                String execute(String in);
            }
            """).isEmpty());
    }

    @Test
    void nestedTypeCarryingTheAnnotation_isAnAnchorOfItsOwn_notItsOuterType() {
        var anchor = only("""
            package com.example.register;
            import org.pragmatica.lang.UseCase;
            interface Outer {
                @UseCase
                interface Inner {
                    String execute(String in);
                }
            }
            """);

        assertEquals("Outer.Inner", anchor.typeName());
        assertEquals(5, anchor.line());
    }

    @Test
    void localTypeCarryingTheAnnotation_isNotAnAnchor() {
        assertTrue(anchors("""
            package com.example.register;
            import org.pragmatica.lang.UseCase;
            class Holder {
                void run() {
                    @UseCase
                    record Local(String name) {}
                }
            }
            """).isEmpty());
    }

    /// Two anchored types in one file are two anchors.
    @Test
    void twoAnchoredTypes_areTwoAnchors() {
        var found = anchors("""
            package com.example.register;
            import org.pragmatica.lang.UseCase;
            @UseCase
            interface First {
                String execute(String in);
            }
            @UseCase
            interface Second {
                String execute(String in);
            }
            """);

        assertEquals(List.of("First", "Second"),
                     found.stream()
                          .map(Anchor::typeName)
                          .toList());
    }

    @Test
    void slice_methodCount_isTheExactNumberOfAbstractMethods() {
        var single = only("""
            package com.example.register;
            import org.pragmatica.aether.slice.annotation.Slice;
            @Slice
            interface One {
                String execute(String in);
                default String twice(String in) { return in + in; }
                static One one() { return in -> in; }
            }
            """);
        var multi = only("""
            package com.example.register;
            import org.pragmatica.aether.slice.annotation.Slice;
            @Slice
            interface Many {
                String place(String in);
                String cancel(String in);
                String refund(String in);
                static Many many() { return null; }
            }
            """);

        assertEquals(1, single.methodCount());
        assertEquals(3, multi.methodCount());
    }

    /// The line is the declaration's own line, not the javadoc or the annotation above it.
    @Test
    void line_isTheTypeDeclarationLine() {
        assertEquals(6, only("""
            package com.example.register;
            import org.pragmatica.lang.UseCase;
            /// Registers.
            /// Twice documented.
            @UseCase
            interface Register {
                String execute(String in);
            }
            """).line());
    }

    @Test
    void stepFactoryBodies_arePerStaticFactoryOfStepInterfacesNestedInTheAnchoredType() {
        var anchor = only("""
            package com.example.register;
            import org.pragmatica.lang.UseCase;
            @UseCase
            interface Register {
                String execute(String in);
                interface Load {
                    String load(String id);
                    static Load load() {
                        return id -> id;
                    }
                }
                record Request(String id) {
                    static Request request(String id) {
                        return new Request(id);
                    }
                }
                static Register register() {
                    return in -> in;
                }
            }
            """);

        assertEquals(List.of(LineRange.lineRange(8, 10)), anchor.stepFactoryBodies());
        assertTrue(anchor.inStepFactory(9));
        assertFalse(anchor.inStepFactory(12));
        assertFalse(anchor.inStepFactory(18));
    }

    @Test
    void stepInterfaceOfAnUnanchoredType_contributesNoFactoryBody() {
        assertTrue(anchors("""
            package com.example.register;
            interface Register {
                interface Load {
                    String load(String id);
                    static Load load() {
                        return id -> id;
                    }
                }
            }
            """).isEmpty());
    }
}
