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

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.pragmatica.messaging.MessageRouter.DelegateRouter;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/// #4280 (ruling C-4280-FIX): `DelegateRouter.route` before `replaceDelegate` does not throw. Its initial delegate
/// drops the message and logs exactly one ERROR naming the message class. Before the fix the `delegate` field was null
/// and the route threw an NPE on the caller's thread, which wedged a sender holding a single-flight flag
/// (MembershipDeltaProjector.drainLoop).
class DelegateRouterUnwiredTest {
    record Probe() implements Message.Local {}

    @Test
    void route_beforeReplaceDelegate_dropsWithOneErrorLine() {
        var router = DelegateRouter.delegate();

        try (var capture = LogCapture.capture(DelegateRouter.class, Level.ERROR, false)) {
            assertThatCode(() -> router.route(new Probe()))
                .as("#4280: a route before wiring is a logged drop, never a throw")
                .doesNotThrowAnyException();
            assertThat(capture.messages(Level.ERROR))
                .as("#4280: exactly one ERROR naming the message class and the unwired router")
                .singleElement()
                .asString()
                .contains(Probe.class.getName())
                .contains("not wired yet");
        }
    }

    @Test
    void route_afterQuiesce_dropsSilently() {
        var router = DelegateRouter.delegate();
        router.quiesce();

        try (var capture = LogCapture.capture(DelegateRouter.class, Level.ERROR, false)) {
            assertThatCode(() -> router.route(new Probe()))
                .as("a quiesced router drops without a throw")
                .doesNotThrowAnyException();
            assertThat(capture.messages())
                .as("quiesce's NO_OP stays silent; only the unwired drop is loud")
                .isEmpty();
        }
    }
}
