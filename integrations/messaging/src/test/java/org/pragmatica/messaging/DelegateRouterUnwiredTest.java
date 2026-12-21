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
package org.pragmatica.messaging;

import org.junit.jupiter.api.Test;
import org.pragmatica.messaging.MessageRouter.DelegateRouter;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// #4280 tripwire: pins what `DelegateRouter.route` does before `replaceDelegate` — it throws an NPE on the
/// caller's thread. A caller holding a single-flight flag (MembershipDeltaProjector.drainLoop) is left wedged
/// by that throw. When the #4280 ruling changes pre-wiring semantics (drop, buffer or a named failure), this
/// test fails: replace it with an assertion of the ruled behaviour.
class DelegateRouterUnwiredTest {
    record Probe() implements Message.Local {}

    @Test
    void route_beforeReplaceDelegate_throwsNullPointerException() {
        var router = DelegateRouter.delegate();

        assertThatThrownBy(() -> router.route(new Probe()))
            .as("#4280 tripwire: an unwired DelegateRouter throws on route; update to the ruled semantics")
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("this.delegate");
    }
}
