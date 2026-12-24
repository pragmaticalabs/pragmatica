package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.blueprint.SecurityOverrides;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.TagMismatchException;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// #4397 added `ExpandedBlueprint.schemaRequired`. The codec is positional, so this pins what a record stored
/// without the field does under the new shape: it is refused, never read as some other value.
class StoredBlueprintLayoutTest {
    private static final SliceCodec CODEC = BackupFixtures.codec();

    /// `AppBlueprintValue` bytes written by the shape without `schemaRequired`: `registerOnly` false, empty attempt id.
    private static final String STORED_PLAIN =
        "c60cc307c207c001c301110b6f72672e6578616d706c65c201110a6f72646572732d617070c4010d000000010d000000020d0000000311001201c507c001c301110b6f72672e6578616d706c65c201110c6f72646572732d736c696365c4010d000000010d000000020d0000000311000d000000010d0000000106090001010101c7071200c607000611001400";

    /// The same record with `registerOnly` true and attempt id `a1`.
    private static final String STORED_REGISTER_ONLY =
        "c60cc307c207c001c301110b6f72672e6578616d706c65c201110a6f72646572732d617070c4010d000000010d000000020d0000000311001201c507c001c301110b6f72672e6578616d706c65c201110c6f72646572732d736c696365c4010d000000010d000000020d0000000311000d000000010d0000000106090001010101c7071200c6070005110261311400";

    @Test
    void read_recordWithoutSchemaRequired_isRefused() {
        assertRefused(STORED_PLAIN);
    }

    @Test
    void read_registerOnlyRecordWithoutSchemaRequired_isRefused() {
        assertRefused(STORED_REGISTER_ONLY);
    }

    @Test
    void roundTrip_keepsSchemaRequiredFalse() {
        assertRoundTrip(false);
    }

    @Test
    void roundTrip_keepsSchemaRequiredTrue() {
        assertRoundTrip(true);
    }

    private static void assertRefused(String stored) {
        var buffer = Unpooled.wrappedBuffer(ByteBufUtil.decodeHexDump(stored));

        assertThatThrownBy(() -> CODEC.read(buffer)).isInstanceOf(TagMismatchException.class)
                                                    .hasMessageContaining("registerOnly");
    }

    private static void assertRoundTrip(boolean schemaRequired) {
        var id = BlueprintId.blueprintId("org.example:orders-app:1.2.3").unwrap();
        var slice = ResolvedSlice.resolvedSlice(Artifact.artifact("org.example:orders-slice:1.2.3").unwrap(), 1, false)
                                 .unwrap();
        var stored = AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(id,
                                                                                             List.of(slice),
                                                                                             Option.none(),
                                                                                             SecurityOverrides.EMPTY,
                                                                                             schemaRequired), 1L);
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, stored);
        AppBlueprintValue restored = CODEC.read(buffer);

        assertThat(restored.blueprint().schemaRequired()).isEqualTo(schemaRequired);
    }
}
