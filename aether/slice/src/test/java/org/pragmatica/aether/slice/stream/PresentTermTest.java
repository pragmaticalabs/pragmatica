// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.stream.PresentTerm.PresentTermError.IncarnationOutOfRange;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The term of an incarnation (#2981): `number * 2^32 + the first 32 bits of SHA-256 of the id`. The expected digests come from `shasum -a 256`
/// over the UTF-8 bytes of the id and the sums from integer arithmetic outside this code, so the vectors pin the encoding, the bytes taken, their
/// order and their sign.
class PresentTermTest {
    /// SHA-256 8eac53b3f14d71fe...: the first bit is set, so a signed reading of the low half gives another term.
    private static final String ID = "01ARZ3NDEKTSV4RRFFQ69G5FAV";
    /// SHA-256 1d3580381beb42f8...
    private static final String OTHER_ID = "01BX5ZZKBKACTAV9WEVGEMMVRZ";
    /// SHA-256 e092dc931e37c013... over the UTF-8 bytes.
    private static final String NON_ASCII_ID = "інкарнація";

    private KVStore<AetherKey, AetherValue> store;

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(),
                              new Serializer() {
                                  @Override
                                  public <T> void write(ByteBuf buffer, T value) {}
                              },
                              new Deserializer() {
                                  @Override
                                  public <T> T read(ByteBuf buffer) {
                                      return null;
                                  }
                              });
    }

    private static ClusterIncarnationValue incarnation(long number, String id) {
        return ClusterIncarnationValue.clusterIncarnationValue("lineage", number, id);
    }

    private static Result<Long> termOf(long number, String id) {
        return PresentTerm.termOf(incarnation(number, id));
    }

    private Result<Option<Long>> presentTermWith(ClusterIncarnationValue committed) {
        store.process(store.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(ClusterIncarnationKey.clusterIncarnationKey(), committed))));

        return PresentTerm.presentTerm(store);
    }

    @Test
    void term_matchesTheVectorsComputedOutsideThisCode() {
        assertThat(termOf(3L, ID)).isEqualTo(Result.success(15_278_560_179L));
        assertThat(termOf(1L, OTHER_ID)).isEqualTo(Result.success(4_785_012_792L));
        assertThat(termOf(5L, NON_ASCII_ID)).isEqualTo(Result.success(25_242_557_587L));
    }

    @Test
    void term_differs_forOneNumberAndTwoIds_andForOneIdAndTwoNumbers() {
        assertThat(termOf(3L, ID)).isNotEqualTo(termOf(3L, OTHER_ID));
        assertThat(termOf(3L, ID)).isNotEqualTo(termOf(4L, ID));
    }

    @Test
    void theHighestNumberThatFits_hasAPositiveTerm() {
        assertThat(termOf(2_147_483_647L, ID)).isEqualTo(Result.success(9_223_372_034_953_466_803L));
    }

    @Test
    void aNumberOutsideTheRange_isRefusedByName() {
        for (var number : List.of(2_147_483_648L, 4_294_967_297L, Long.MAX_VALUE, 0L, -1L)) {
            assertThat(termOf(number, ID)).isEqualTo(IncarnationOutOfRange.incarnationOutOfRange(number).result());
        }
    }

    @Test
    void presentTerm_isNone_whileNoIncarnationIsCommitted() {
        assertThat(PresentTerm.presentTerm(store)).isEqualTo(Result.success(Option.none()));
    }

    @Test
    void presentTerm_isTheTermOfTheCommittedIncarnation() {
        assertThat(presentTermWith(incarnation(3L, ID))).isEqualTo(Result.success(Option.some(15_278_560_179L)));
    }

    /// Refused is not none: a caller that waits for an incarnation must not wait for this one.
    @Test
    void presentTerm_isRefused_whenTheCommittedNumberDoesNotFit() {
        assertThat(presentTermWith(incarnation(2_147_483_648L, ID))).isEqualTo(IncarnationOutOfRange.incarnationOutOfRange(2_147_483_648L).result());
    }
}
