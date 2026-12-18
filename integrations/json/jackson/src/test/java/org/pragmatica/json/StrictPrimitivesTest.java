package org.pragmatica.json;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// An absent primitive creator property is refused like an explicit `null`, on every mapper the builder produces (#3752).
/// Jackson 3.2 changed the default to reading the zero; `StrictPrimitivesModule` restores the 3.1 refusal. Each test
/// names the property whose absence must be refused, so a primitive the module misses fails by name.
class StrictPrimitivesTest {
    record Fence(String source, int count, long expectedVersion, boolean dryRun) {}

    record Optionals(String name, Long wrapper) {}

    static final String FULL = "\"source\":\"eu\",\"count\":5,\"expectedVersion\":7,\"dryRun\":true";

    static JsonMapper plain() {
        return JsonMapper.jsonMapper().build();
    }

    static JsonMapper pragmatica() {
        return JsonMapper.jsonMapper().withPragmaticaTypes().build();
    }

    @Test
    void readString_decodes_whenEveryPrimitiveIsPresent() {
        var decoded = plain().readString("{" + FULL + "}", Fence.class);

        assertThat(decoded.isSuccess()).as(decoded.toString()).isTrue();
        assertThat(decoded.unwrap()).isEqualTo(new Fence("eu", 5, 7L, true));
    }

    @Test
    void readString_refuses_absentLong() {
        var decoded = plain().readString("{\"source\":\"eu\",\"count\":5,\"dryRun\":true}", Fence.class);

        assertThat(decoded.isFailure()).as("an absent long must not decode: " + decoded).isTrue();
    }

    @Test
    void readString_refuses_absentInt() {
        var decoded = plain().readString("{\"source\":\"eu\",\"expectedVersion\":7,\"dryRun\":true}", Fence.class);

        assertThat(decoded.isFailure()).as("an absent int must not decode: " + decoded).isTrue();
    }

    @Test
    void readString_refuses_absentBoolean() {
        var decoded = plain().readString("{\"source\":\"eu\",\"count\":5,\"expectedVersion\":7}", Fence.class);

        assertThat(decoded.isFailure()).as("an absent boolean must not decode: " + decoded).isTrue();
    }

    @Test
    void readString_refuses_nullLong() {
        var decoded = plain().readString("{\"source\":\"eu\",\"count\":5,\"expectedVersion\":null,\"dryRun\":true}",
                                         Fence.class);

        assertThat(decoded.isFailure()).as("a null long must not decode: " + decoded).isTrue();
    }

    @Test
    void readString_refusesAbsentLong_onTheMapperWithPragmaticaTypes() {
        var decoded = pragmatica().readString("{\"source\":\"eu\",\"count\":5,\"dryRun\":true}", Fence.class);

        assertThat(decoded.isFailure()).as("an absent long must not decode: " + decoded).isTrue();
    }

    @Test
    void readString_leavesAbsentWrapperAndString_asTheyWere() {
        var decoded = pragmatica().readString("{}", Optionals.class);

        assertThat(decoded.isSuccess()).as(decoded.toString()).isTrue();
        assertThat(decoded.unwrap().name()).isNull();
        assertThat(decoded.unwrap().wrapper()).isNull();
    }
}
