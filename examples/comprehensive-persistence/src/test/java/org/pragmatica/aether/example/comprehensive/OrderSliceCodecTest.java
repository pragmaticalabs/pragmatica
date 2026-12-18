package org.pragmatica.aether.example.comprehensive;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.resource.db.PgSqlConnector;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.aether.slice.ResourceProviderFacade;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.aether.example.comprehensive.OrderSliceFactory.RecentOrderTotalRequest;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The `OrderSlice` payload through the GENERATED codec (#4140): `recentOrderTotal(Instant, BigDecimal, Long)` carries
/// both types the framework registry had no codec for, so its first write overflowed the stack.
///
/// `FrameworkCodecs` now registers both (`FrameworkCodecsInstantBigDecimalTest` pins them), but the processor still
/// emits a self-dispatching `TypeCodec` for each into the slice registry, and a slice entry shadows its parent's. So
/// the generated path stays broken until the generator stops emitting codecs for types the runtime provides (#4120).
/// Until then the round trips below are `@Disabled` and [#generatedEntryStillSelfDispatches_untilTheGeneratorDefersToTheRuntime]
/// asserts today's behaviour; it goes red the moment #4120 lands.
class OrderSliceCodecTest {

    private static final Instant SINCE = Instant.parse("2026-04-20T10:00:00.123456789Z");
    private static final BigDecimal MIN_TOTAL = new BigDecimal("100.50");

    private static SliceCodec generatedCodec() {
        var slice = OrderSliceFactory.orderSliceSlice(SliceCreationContext.sliceCreationContext(null, stubResources()))
                                     .await()
                                     .unwrap();

        return slice.codec(FrameworkCodecs.frameworkCodecs());
    }

    /// Serialization never touches the database, so the connector the persistence factories wrap is never called.
    private static ResourceProviderFacade stubResources() {
        return new ResourceProviderFacade() {
            @Override
            public <T> Promise<T> provide(Class<T> resourceType, String configSection) {
                return Promise.success(resourceType.cast(Proxy.newProxyInstance(resourceType.getClassLoader(),
                                                                                new Class<?>[] {PgSqlConnector.class},
                                                                                (_, method, _) -> {
                                                                                    throw new UnsupportedOperationException(method.getName());
                                                                                })));
            }

            @Override
            public <T> Promise<T> provide(Class<T> resourceType, String configSection, ProvisioningContext context) {
                return provide(resourceType, configSection);
            }

            @Override
            public Promise<Unit> releaseAll(String sliceId) {
                return Promise.success(Unit.unit());
            }
        };
    }

    private static final String ENABLE_WHEN_4120_LANDS =
        "The generator no longer emits self-dispatching Instant/BigDecimal entries (#4120 landed). Delete this tripwire "
        + "and remove @Disabled from the two round-trip tests in OrderSliceCodecTest: they are the real assertions.";

    @Test void generatedEntryStillSelfDispatches_untilTheGeneratorDefersToTheRuntime() {
        var codec = generatedCodec();

        assertThatThrownBy(() -> codec.encode(SINCE)).as(ENABLE_WHEN_4120_LANDS)
                                                     .isInstanceOf(StackOverflowError.class);
    }

    @Disabled("Enable when #4120 lands: the generated slice entry for Instant shadows FrameworkCodecs' codec")
    @Test void recentOrderTotalRequest_roundTrips_throughTheGeneratedCodec() {
        var codec = generatedCodec();
        var request = new RecentOrderTotalRequest(SINCE, MIN_TOTAL, 42L);

        RecentOrderTotalRequest decoded = codec.decode(codec.encode(request));

        assertThat(decoded).isEqualTo(request);
        assertThat(decoded.minTotal().scale()).isEqualTo(2);
    }

    @Disabled("Enable when #4120 lands: the generated slice entry for BigDecimal shadows FrameworkCodecs' codec")
    @Test void recentOrderTotalResponse_roundTrips_throughTheGeneratedCodec() {
        var codec = generatedCodec();
        var total = new BigDecimal("1234567.8900");

        BigDecimal decoded = codec.decode(codec.encode(total));

        assertThat(decoded).isEqualTo(total);
        assertThat(decoded.scale()).isEqualTo(4);
    }
}
