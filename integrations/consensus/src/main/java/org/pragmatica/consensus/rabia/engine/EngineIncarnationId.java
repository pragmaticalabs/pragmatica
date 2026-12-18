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
package org.pragmatica.consensus.rabia.engine;

/// The identity of one engine incarnation: one 128-bit UUIDv7, minted once by the bootstrapper
/// and carried as two longs. The spec states no invariant on its bits, so none is checked here.
public record EngineIncarnationId(long msb, long lsb) {
    public static EngineIncarnationId engineIncarnationId(long msb, long lsb) {
        return new EngineIncarnationId(msb, lsb);
    }
}
