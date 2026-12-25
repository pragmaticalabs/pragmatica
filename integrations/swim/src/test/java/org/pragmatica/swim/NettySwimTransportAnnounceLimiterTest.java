/*
 *  Copyright (c) 2020-2026 Sergiy Yevtushenko.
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
package org.pragmatica.swim;

import java.net.InetAddress;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.swim.SwimClockStepTest.ManualTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// #4559: the idle eviction of the per-source ANNOUNCE limiters is measured on the injected time source.
class NettySwimTransportAnnounceLimiterTest {
    private static final long IDLE_EVICT_MS = Duration.ofMinutes(5).toMillis();

    private final ManualTime time = new ManualTime();
    private final NettySwimTransport transport = new NettySwimTransport(mock(Serializer.class),
                                                                        mock(Deserializer.class),
                                                                        GossipEncryptor.none(),
                                                                        Option.none(),
                                                                        time);

    @Test
    void idleLimiter_isEvictedOnlyWhenTheIdleTimePassed() throws Exception {
        transport.isAnnounceAllowed(InetAddress.getByName("10.0.0.1"));
        time.pass(IDLE_EVICT_MS);
        transport.isAnnounceAllowed(InetAddress.getByName("10.0.0.2"));
        assertThat(transport.announceLimiterCountForTest()).as("idle for exactly the limit: kept").isEqualTo(2);

        time.pass(1);
        transport.isAnnounceAllowed(InetAddress.getByName("10.0.0.2"));
        assertThat(transport.announceLimiterCountForTest()).as("idle past the limit: only the used one is left").isEqualTo(1);
    }
}
