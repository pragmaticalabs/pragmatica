package org.pragmatica.aether.example.comprehensive;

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

/// The `OrderSlice` payload through the GENERATED codec (#4140): `recentOrderTotal(Instant, BigDecimal, Long)` carries
/// both types the framework registry had no codec for, so its first write overflowed the stack.
///
/// `FrameworkCodecs` now registers both (`FrameworkCodecsInstantBigDecimalTest` pins them), and the processor emits no
/// slice entry for a type the runtime registers (#4120, C-4029-5b), so the slice registry resolves both through its
/// parent. A generated entry for either would shadow the parent's and dispatch back to itself.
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

    @Test void recentOrderTotalRequest_roundTrips_throughTheGeneratedCodec() {
        var codec = generatedCodec();
        var request = new RecentOrderTotalRequest(SINCE, MIN_TOTAL, 42L);

        RecentOrderTotalRequest decoded = codec.decode(codec.encode(request));

        assertThat(decoded).isEqualTo(request);
        assertThat(decoded.minTotal().scale()).isEqualTo(2);
    }

    @Test void recentOrderTotalResponse_roundTrips_throughTheGeneratedCodec() {
        var codec = generatedCodec();
        var total = new BigDecimal("1234567.8900");

        BigDecimal decoded = codec.decode(codec.encode(total));

        assertThat(decoded).isEqualTo(total);
        assertThat(decoded.scale()).isEqualTo(4);
    }
}
