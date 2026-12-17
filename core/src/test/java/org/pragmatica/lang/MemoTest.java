/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.lang;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 5, unit = TimeUnit.SECONDS)
class MemoTest {

    // Every reader task is collected and its Future is get()-ed, so an assertion or exception thrown on a reader thread
    // fails the calling test instead of being swallowed by a discarded Future.
    private static <V> List<V> readConcurrently(int threadCount, IntFunction<V> reader) {
        var gate = new CountDownLatch(1);
        var values = new ArrayList<V>();

        try (ExecutorService executor = Executors.newFixedThreadPool(threadCount)) {
            var futures = new ArrayList<Future<V>>();

            for (int i = 0; i < threadCount; i++) {
                int index = i;
                Callable<V> gated = () -> {
                    gate.await();
                    return reader.apply(index);
                };
                futures.add(executor.submit(gated));
            }

            gate.countDown();

            for (var future : futures) {
                values.add(future.get(2, TimeUnit.SECONDS));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            return fail("Concurrent reader failed", e);
        }
        return values;
    }

    @Nested
    class UnboundedMemo {

        @Test
        void get_cachesComputedValues() {
            var counter = new AtomicInteger(0);
            var memo = Memo.memo((Integer key) -> {
                counter.incrementAndGet();
                return key * 2;
            });

            assertEquals(10, memo.get(5));
            assertEquals(10, memo.get(5));
            assertEquals(10, memo.get(5));

            assertEquals(1, counter.get());
        }

        @Test
        void get_computesForDifferentKeys() {
            var counter = new AtomicInteger(0);
            var memo = Memo.memo((Integer key) -> {
                counter.incrementAndGet();
                return key * 2;
            });

            assertEquals(10, memo.get(5));
            assertEquals(20, memo.get(10));
            assertEquals(30, memo.get(15));

            assertEquals(3, counter.get());
        }

        @Test
        void hitCount_tracksHits() {
            var memo = Memo.memo((Integer key) -> key * 2);

            memo.get(5);
            assertEquals(0, memo.hitCount());
            assertEquals(1, memo.missCount());

            memo.get(5);
            assertEquals(1, memo.hitCount());
            assertEquals(1, memo.missCount());

            memo.get(5);
            assertEquals(2, memo.hitCount());
            assertEquals(1, memo.missCount());
        }

        @Test
        void missCount_tracksMisses() {
            var memo = Memo.memo((Integer key) -> key * 2);

            memo.get(1);
            memo.get(2);
            memo.get(3);

            assertEquals(0, memo.hitCount());
            assertEquals(3, memo.missCount());
        }

        @Test
        void size_returnsNumberOfCachedEntries() {
            var memo = Memo.memo((Integer key) -> key * 2);

            assertEquals(0, memo.size());

            memo.get(1);
            assertEquals(1, memo.size());

            memo.get(2);
            assertEquals(2, memo.size());

            memo.get(1);
            assertEquals(2, memo.size());
        }

        @Test
        void invalidate_removesEntry() {
            var counter = new AtomicInteger(0);
            var memo = Memo.memo((Integer key) -> {
                counter.incrementAndGet();
                return key * 2;
            });

            memo.get(5);
            assertEquals(1, counter.get());
            assertEquals(1, memo.size());

            memo.invalidate(5);
            assertEquals(0, memo.size());

            memo.get(5);
            assertEquals(2, counter.get());
        }

        @Test
        void invalidateAll_removesAllEntries() {
            var memo = Memo.memo((Integer key) -> key * 2);

            memo.get(1);
            memo.get(2);
            memo.get(3);
            assertEquals(3, memo.size());

            memo.invalidateAll();
            assertEquals(0, memo.size());
        }

        @Test
        void get_threadSafeUnderConcurrentAccess() {
            var threadCount = 100;
            var counter = new AtomicInteger(0);
            var memo = Memo.memo((Integer key) -> {
                counter.incrementAndGet();
                return key * 2;
            });

            var values = readConcurrently(threadCount, _ -> memo.get(5));

            assertEquals(Collections.nCopies(threadCount, 10), values);
            assertEquals(1, counter.get());
        }

        @Test
        void get_threadSafeWithMultipleKeys() {
            var threadCount = 100;
            var counter = new AtomicInteger(0);
            var memo = Memo.memo((Integer key) -> {
                counter.incrementAndGet();
                return key * 2;
            });

            var values = readConcurrently(threadCount, i -> memo.get(i % 10));

            assertEquals(IntStream.range(0, threadCount).map(i -> (i % 10) * 2).boxed().toList(), values);
            assertEquals(10, counter.get());
        }
    }

    @Nested
    class LruEviction {

        @Test
        void memo_rejectsNonPositiveMaxSize() {
            Memo.memo(k -> k, 0)
                .onSuccessRun(() -> fail("Should fail for maxSize 0"))
                .onFailure(cause -> assertEquals("maxSize must be positive", cause.message()));

            Memo.memo(k -> k, -1)
                .onSuccessRun(() -> fail("Should fail for maxSize -1"))
                .onFailure(cause -> assertEquals("maxSize must be positive", cause.message()));
        }

        @Test
        void get_evictsLeastRecentlyUsed() {
            Memo.memo((Integer key) -> key * 2, 3)
                .onFailureRun(() -> fail("Should succeed"))
                .onSuccess(memo -> {
                    memo.get(1);
                    memo.get(2);
                    memo.get(3);
                    assertEquals(3, memo.size());

                    memo.get(4);
                    assertEquals(3, memo.size());
                });
        }

        @Test
        void get_updatesAccessOrderOnHit() {
            var counter = new AtomicInteger(0);
            Memo.memo((Integer key) -> {
                counter.incrementAndGet();
                return key * 2;
            }, 3)
                .onFailureRun(() -> fail("Should succeed"))
                .onSuccess(memo -> {
                    // Add 1, 2, 3
                    memo.get(1);
                    memo.get(2);
                    memo.get(3);

                    // Touch 1 to make it recently used
                    memo.get(1);

                    // Add 4 - should evict 2 (oldest after 1 was touched)
                    memo.get(4);

                    // Key 1 should still be cached
                    assertEquals(2, memo.get(1));
                    assertEquals(4, counter.get()); // 1,2,3,4 computed

                    // Key 2 should have been evicted and needs recomputation
                    assertEquals(4, memo.get(2));
                    assertEquals(5, counter.get()); // 2 recomputed
                });
        }

        @Test
        void hitCount_tracksHits() {
            Memo.memo((Integer key) -> key * 2, 10)
                .onFailureRun(() -> fail("Should succeed"))
                .onSuccess(memo -> {
                    memo.get(5);
                    assertEquals(0, memo.hitCount());

                    memo.get(5);
                    assertEquals(1, memo.hitCount());

                    memo.get(5);
                    assertEquals(2, memo.hitCount());
                });
        }

        @Test
        void missCount_tracksMisses() {
            Memo.memo((Integer key) -> key * 2, 10)
                .onFailureRun(() -> fail("Should succeed"))
                .onSuccess(memo -> {
                    memo.get(1);
                    memo.get(2);
                    memo.get(3);

                    assertEquals(0, memo.hitCount());
                    assertEquals(3, memo.missCount());
                });
        }

        @Test
        void invalidate_removesEntry() {
            Memo.memo((Integer key) -> key * 2, 10)
                .onFailureRun(() -> fail("Should succeed"))
                .onSuccess(memo -> {
                    memo.get(5);
                    assertEquals(1, memo.size());

                    memo.invalidate(5);
                    assertEquals(0, memo.size());
                });
        }

        @Test
        void invalidateAll_removesAllEntries() {
            Memo.memo((Integer key) -> key * 2, 10)
                .onFailureRun(() -> fail("Should succeed"))
                .onSuccess(memo -> {
                    memo.get(1);
                    memo.get(2);
                    memo.get(3);
                    assertEquals(3, memo.size());

                    memo.invalidateAll();
                    assertEquals(0, memo.size());
                });
        }

        @Test
        void get_threadSafeUnderConcurrentAccess() {
            var threadCount = 100;
            var counter = new AtomicInteger(0);
            Memo.memo((Integer key) -> {
                counter.incrementAndGet();
                return key * 2;
            }, 50)
                .onFailureRun(() -> fail("Should succeed"))
                .onSuccess(memo -> {
                    var values = readConcurrently(threadCount, _ -> memo.get(5));

                    assertEquals(Collections.nCopies(threadCount, 10), values);
                    assertEquals(1, counter.get());
                });
        }

        @Test
        void get_threadSafeWithEviction() {
            var threadCount = 100;
            Memo.memo((Integer key) -> key * 2, 10)
                .onFailureRun(() -> fail("Should succeed"))
                .onSuccess(memo -> {
                    var values = readConcurrently(threadCount, memo::get);

                    assertEquals(IntStream.range(0, threadCount).map(i -> i * 2).boxed().toList(), values);
                    assertTrue(memo.size() <= 10);
                    assertEquals(100, memo.missCount());
                });
        }
    }

    @Nested
    class EdgeCases {

        @Test
        void invalidate_nonexistentKeyIsNoOp() {
            var memo = Memo.memo((Integer key) -> key * 2);

            memo.invalidate(999);
            assertEquals(0, memo.size());
        }

        @Test
        void invalidateAll_onEmptyCacheIsNoOp() {
            var memo = Memo.memo((Integer key) -> key * 2);

            memo.invalidateAll();
            assertEquals(0, memo.size());
        }
    }
}
