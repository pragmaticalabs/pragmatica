package org.pragmatica.lang.type;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/// The one predicate "class in an exported package of a JDK platform module" (#767, C-4029-2): a platform class is
/// never declared by the slice processor and always resolves in the closure gate.
class PlatformTypesTest {
    @ParameterizedTest
    @ValueSource(strings = {"java.lang.String",
                            "java.util.List",
                            "java.time.Instant",
                            "java.math.BigDecimal",
                            "java.time.Duration",
                            "java.util.Map.Entry",
                            "java.util.Map$Entry",
                            "java/time/Instant",
                            "java.math.BigDecimal[]"})
    void isPlatformClass_classInExportedPlatformPackage_isTrue(String className) {
        assertThat(PlatformTypes.isPlatformClass(className)).as(className).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"jdk.internal.misc.Unsafe",
                            "sun.nio.ch.DirectBuffer",
                            "org.example.app.shared.Money",
                            "org.example.app.shared.Money[]",
                            "java.Nowhere",
                            "javax_not_a_jdk.Thing",
                            "Money",
                            ""})
    void isPlatformClass_internalOrModuleClass_isFalse(String className) {
        assertThat(PlatformTypes.isPlatformClass(className)).as(className).isFalse();
    }
}
