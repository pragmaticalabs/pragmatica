package org.pragmatica.jbct.lint.cst.rules;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.DiagnosticSeverity;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// JBCT-MIX-01 and JBCT-ARCH-02 are retired (#2527): one fixture for each form they flagged, each flagged by
/// JBCT-IO-01 or JBCT-IO-02. `java.util.concurrent`, `java.nio.charset`, names matched by their last segment only, unused
/// imports and test roots are deliberately no longer flagged.
class RetiredRuleCoverageTest {
    private static final String REFERENCE = "JBCT-IO-01";
    private static final String LIFT = "JBCT-IO-02";

    private static List<Diagnostic> findings(String ruleId, String source) {
        return IoFixtures.findings(ruleId, IoFixtures.rooted("com.acme"), source);
    }

    private static void flaggedAt(String ruleId, int line, String source) {
        var found = findings(ruleId, source);

        assertEquals(List.of(line), found.stream().map(Diagnostic::line).toList());
        assertEquals(DiagnosticSeverity.ERROR, found.getFirst().severity());
    }

    @Test
    void mix01_typeImport_isFlaggedByIo01() {
        flaggedAt(REFERENCE, 4, """
            package com.acme.domain;
            import java.io.File;
            class Orders {
                File file;
            }
            """);
    }

    @Test
    void mix01_wildcardImport_isFlaggedByIo01() {
        flaggedAt(REFERENCE, 2, """
            package com.acme.domain;
            import java.nio.file.*;
            class Orders {
            }
            """);
    }

    @Test
    void mix01_staticMethodImport_isFlaggedAtItsUnqualifiedCall() {
        flaggedAt(REFERENCE, 5, """
            package com.acme.domain;
            import static java.nio.file.Files.readString;
            class Orders {
                Object load() {
                    return readString(null);
                }
            }
            """);
    }

    @Test
    void mix01_staticConstantImport_isFlaggedAtItsUse() {
        flaggedAt(REFERENCE, 5, """
            package com.acme.domain;
            import static java.nio.file.StandardOpenOption.APPEND;
            class Orders {
                Object mode() {
                    return APPEND;
                }
            }
            """);
    }

    @Test
    void mix01_methodReference_isFlaggedByIo01() {
        flaggedAt(REFERENCE, 5, """
            package com.acme.domain;
            import java.nio.file.Files;
            class Orders {
                Object exists(java.util.stream.Stream<Object> paths) {
                    return paths.map(Files::exists);
                }
            }
            """);
    }

    @Test
    void mix01_fieldAccess_isFlaggedByIo01() {
        flaggedAt(REFERENCE, 5, """
            package com.acme.domain;
            import java.nio.file.StandardOpenOption;
            class Orders {
                Object mode() {
                    return StandardOpenOption.APPEND;
                }
            }
            """);
    }

    @Test
    void mix01_callWithExplicitTypeArgument_isFlaggedByIo01() {
        flaggedAt(REFERENCE, 5, """
            package com.acme.domain;
            import java.nio.file.Files;
            class Orders {
                Object load() {
                    return Files.<String>readString(null);
                }
            }
            """);
    }

    @Test
    void staticImport_usedInAnIoPackage_isClean() {
        assertTrue(findings(REFERENCE, """
            package com.acme.io;
            import static java.nio.file.Files.readString;
            class Orders {
                Object load() {
                    return readString(null);
                }
            }
            """).isEmpty());
    }

    @Test
    void arch02_lift_isFlaggedByIo02() {
        flaggedAt(LIFT, 5, """
            package com.acme.domain;
            import org.pragmatica.lang.Result;
            class Orders {
                Object parse(String raw) {
                    return Result.lift(() -> Integer.parseInt(raw));
                }
            }
            """);
    }

    @Test
    void arch02_numberedLift_isFlaggedByIo02() {
        flaggedAt(LIFT, 5, """
            package com.acme.domain;
            import org.pragmatica.lang.Result;
            class Orders {
                Object parse(String raw) {
                    return Result.lift1(Integer::parseInt, raw);
                }
            }
            """);
    }

    @Test
    void arch02_liftWithExplicitTypeArgument_isFlaggedByIo02() {
        flaggedAt(LIFT, 5, """
            package com.acme.domain;
            import org.pragmatica.lang.Result;
            class Orders {
                Object parse(String raw) {
                    return Result.<Integer>lift(() -> Integer.parseInt(raw));
                }
            }
            """);
    }

    @Test
    void arch02_staticallyImportedLift_isFlaggedByIo02() {
        flaggedAt(LIFT, 5, """
            package com.acme.domain;
            import static org.pragmatica.lang.Result.lift;
            class Orders {
                Object parse(String raw) {
                    return lift(() -> Integer.parseInt(raw));
                }
            }
            """);
    }

    /// A file outside `basePackage` has no `io` role, so it is judged as business code.
    @Test
    void mix01_fileOutsideBasePackage_isFlaggedByIo01() {
        flaggedAt(REFERENCE, 4, """
            package org.other.domain;
            import java.io.File;
            class Orders {
                File file;
            }
            """);
    }

    @Test
    void arch02_fileOutsideBasePackage_isFlaggedByIo02() {
        flaggedAt(LIFT, 5, """
            package org.other.domain;
            import org.pragmatica.lang.Result;
            class Orders {
                Object parse(String raw) {
                    return Result.lift(() -> Integer.parseInt(raw));
                }
            }
            """);
    }
}
