package org.pragmatica.testlogging;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParallelScanTest {
    @Test
    void map_returnsEveryResultInTheOrderOfTheItems_notInCompletionOrder() {
        var items = IntStream.range(0, 200).boxed().toList();
        var lastDone = new CountDownLatch(1);
        var results = ParallelScan.map(items, item -> {
            // The first item finishes after the last one (given two threads), so completion order differs from item order.
            if (item == 0 && Runtime.getRuntime().availableProcessors() > 1) {
                awaitBriefly(lastDone);
            }
            if (item == 199) {
                lastDone.countDown();
            }

            return "r" + item;
        });

        assertThat(results).containsExactlyElementsOf(items.stream().map(item -> "r" + item).toList());
    }

    @Test
    void map_aFailingStep_failsTheCallWithItsOwnException() {
        var failure = new IllegalArgumentException("unreadable");

        assertThatThrownBy(() -> ParallelScan.map(IntStream.range(0, 10).boxed().toList(), item -> {
            if (item == 7) {
                throw failure;
            }

            return item;
        })).isSameAs(failure);
    }

    private static void awaitBriefly(CountDownLatch latch) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
