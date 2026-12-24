// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.pragmatica.aether.node.NodeStopSequence.Threw;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;


/// #3923: a construction that ends without a value closes what it registered, in order, while the volume is still held, and then gives the
/// volume up. A built value keeps all of it.
class OpenedStorageTest {
    private static final String OTHER_HOLDER = "another-node";

    @TempDir
    private Path volume;

    private final List<String> closed = new ArrayList<>();
    private StorageIdentityLock lock;

    @BeforeEach
    void takeTheVolume() {
        lock = StorageIdentityLock.acquire(volume, "opened-storage-test").unwrap();
    }

    @Test
    void builtValue_keepsTheVolume_andClosesNothing() {
        var built = OpenedStorage.releasedUnlessBuilt(Option.some(lock),
                                                      Result::unitResult,
                                                      opened -> registered(opened, Result.success("node")));

        assertThat(built.unwrap()).isEqualTo("node");
        assertThat(closed).isEmpty();
        assertThat(isFree()).isFalse();
        lock.release();
    }

    @Test
    void failure_closesTheWritersAndThenTheStorages_whileTheVolumeIsHeld_thenGivesItUp() {
        var failed = OpenedStorage.releasedUnlessBuilt(Option.some(lock),
                                                       Result::unitResult,
                                                       opened -> registered(opened, Causes.cause("refused").<String> result()));

        assertThat(failed.isFailure()).isTrue();
        assertThat(closed).containsExactly("first writer, volume held", "second writer, volume held", "storage, volume held");
        assertThat(isFree()).isTrue();
    }

    @Test
    void refusedGate_givesTheVolumeUp_andBuildsNothing() {
        var failed = OpenedStorage.<String> releasedUnlessBuilt(Option.some(lock),
                                                                () -> Causes.cause("refused").result(),
                                                                _ -> fail("nothing is built after a refused gate"));

        assertThat(failed.isFailure()).isTrue();
        assertThat(isFree()).isTrue();
    }

    @Test
    void thrownException_isTheFailure_andGivesTheVolumeUp() {
        var failed = OpenedStorage.<String> releasedUnlessBuilt(Option.some(lock), Result::unitResult, opened -> {
            registered(opened, Result.success("unused"));
            throw new IllegalStateException("thrown while building");
        });

        failed.onSuccess(_ -> fail("a throw must be a failure"))
              .onFailure(cause -> assertThat(cause).isInstanceOf(Threw.class));
        assertThat(closed).hasSize(3);
        assertThat(isFree()).isTrue();
    }

    /// `Result.lift` rethrows a `VirtualMachineError`, so only the `finally` covers it.
    @Test
    void virtualMachineError_isRethrown_andGivesTheVolumeUp() {
        assertThatThrownBy(() -> OpenedStorage.<String> releasedUnlessBuilt(Option.some(lock), Result::unitResult, opened -> {
            registered(opened, Result.success("unused"));
            throw new StackOverflowError("thrown while building");
        })).isInstanceOf(StackOverflowError.class);

        assertThat(closed).hasSize(3);
        assertThat(isFree()).isTrue();
    }

    @Test
    void writerThatCannotBeClosed_keepsNeitherTheOthersNorTheVolume() {
        OpenedStorage.releasedUnlessBuilt(Option.some(lock), Result::unitResult, opened -> {
            opened.streamWriter(() -> {
                throw new IllegalStateException("cannot be closed");
            });

            return registered(opened, Causes.cause("refused").<String> result());
        });

        assertThat(closed).hasSize(3);
        assertThat(isFree()).isTrue();
    }

    /// The storage is registered first, as the assembly does, and is still closed last.
    private Result<String> registered(OpenedStorage opened, Result<String> outcome) {
        opened.storage(() -> close("storage"));
        opened.streamWriter(() -> close("first writer"));
        opened.streamWriter(() -> close("second writer"));

        return outcome;
    }

    private void close(String name) {
        closed.add(name + (isFree() ? ", volume free" : ", volume held"));
    }

    private boolean isFree() {
        return StorageIdentityLock.acquire(volume, OTHER_HOLDER)
                                  .onSuccess(StorageIdentityLock::release)
                                  .isSuccess();
    }
}
