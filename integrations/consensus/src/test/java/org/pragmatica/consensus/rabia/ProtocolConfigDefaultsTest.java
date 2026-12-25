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
package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;

/// The shipped defaults, asserted on the constant: an environment variable overrides what `defaultConfig()` returns,
/// and the node module's tests set it.
class ProtocolConfigDefaultsTest {
    @Test
    void defaultSyncRetryInterval_isFiveSeconds() {
        assertThat(ProtocolConfig.DEFAULT_SYNC_RETRY_INTERVAL).isEqualTo(TimeSpan.timeSpan(5).seconds());
    }
}
