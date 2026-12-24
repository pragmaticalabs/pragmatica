package org.pragmatica.aether.node;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import org.pragmatica.aether.invoke.InvocationMessage;
import org.pragmatica.aether.slice.blueprint.BlueprintArtifact;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.serialization.CodecFor;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.swim.SwimConfig;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #4459: `@CodecFor` promises that the node supplies a codec for each type it names. This compares every list with the
/// node's registry, and the list of declaring types with the sources, so neither a type nor a new list can be missed.
class CodecForRegistryTest {
    private static final List<Class<?>> DECLARING = List.of(NodeCodecs.class,
                                                            AetherKey.class,
                                                            AetherValue.class,
                                                            DrainSpec.class,
                                                            BlueprintArtifact.class,
                                                            InvocationMessage.class,
                                                            SwimConfig.class);

    private static final SliceCodec NODE = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

    @Test
    void codecFor_everyListedType_hasACodecOnANode() {
        var missing = DECLARING.stream()
                               .flatMap(site -> Arrays.stream(site.getAnnotation(CodecFor.class).value()))
                               .filter(type -> !hasNodeCodec(type))
                               .distinct()
                               .toList();

        assertThat(missing).isEmpty();
    }

    // A sealed interface is written by the class of the value, so it has a codec when every permitted subtype has one.
    private static boolean hasNodeCodec(Class<?> type) {
        return NODE.hasCodecFor(type) || type.isSealed() && Arrays.stream(type.getPermittedSubclasses()).allMatch(CodecForRegistryTest::hasNodeCodec);
    }

    @Test
    void codecFor_everyDeclaringSource_isComparedHere() throws IOException {
        var declared = new HashSet<String>();

        for (var root : List.of("../../aether", "../../integrations")) {
            try (var files = Files.walk(Path.of(root))) {
                for (var file : files.filter(CodecForRegistryTest::isMainSource).toList()) {
                    if (Files.readString(file).contains("\n@CodecFor(")) {
                        declared.add(file.getFileName().toString().replace(".java", ""));
                    }
                }
            }
        }

        assertThat(declared).containsExactlyInAnyOrderElementsOf(DECLARING.stream().map(Class::getSimpleName).toList());
    }

    private static boolean isMainSource(Path path) {
        var text = path.toString();

        return text.contains("/src/main/java/") && text.endsWith(".java");
    }
}
