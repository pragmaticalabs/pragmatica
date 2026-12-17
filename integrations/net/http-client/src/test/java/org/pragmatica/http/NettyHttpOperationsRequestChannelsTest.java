/*
 *  Copyright (c) 2025 Sergiy Yevtushenko.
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
 *
 */
package org.pragmatica.http;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.pragmatica.http.NettyHttpOperations.RequestChannels;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.testing.PollUntil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.http.HttpClientError.ConnectionFailed.connectionFailed;
import static org.pragmatica.http.NettyHttpOperations.requestChannels;
import static org.pragmatica.lang.Unit.unit;

/// The release point of one request ([RequestChannels]) in isolation: what the end-to-end `NettyHttpOperationsChannelCloseTest`
/// cannot reach deterministically. A stage's channel can open after the request's promise has already completed (a cancel
/// or a failure while a QUIC connect or a stream open is pending, on another thread); registration must then close the
/// channel at once, since nothing else will.
///
/// The promise's completion actions do not run on the completing thread, so every test first waits until the release has
/// run (a probe channel registered before completion is closed) and only then registers the late channel or reads the
/// close order: the late registration is then provably after the release, and the order list is complete.
class NettyHttpOperationsRequestChannelsTest {
    private static final Duration AWAIT = Duration.ofSeconds(5);

    /// The promise fails first, the stage registers its channel after the release ran: it is closed on registration.
    @Test
    void registrationAfterTheRequestFailed_closesTheChannelAtOnce() {
        var promise = Promise.<Unit>promise();
        var channels = requestChannels(promise);
        var probe = new EmbeddedChannel();

        channels.register(probe);
        promise.fail(connectionFailed("cancelled while the connect was pending"));
        awaitClosed(probe);

        var late = new EmbeddedChannel();

        channels.register(late);

        assertThat(late.isOpen()).as("a channel registered after the release is closed at once").isFalse();
    }

    /// The same for a request that completed with a success.
    @Test
    void registrationAfterTheRequestSucceeded_closesTheChannelAtOnce() {
        var promise = Promise.<Unit>promise();
        var channels = requestChannels(promise);
        var probe = new EmbeddedChannel();

        channels.register(probe);
        promise.succeed(unit());
        awaitClosed(probe);

        var late = new EmbeddedChannel();

        channels.register(late);

        assertThat(late.isOpen()).as("a channel registered after the release is closed at once").isFalse();
    }

    /// The common order: channels registered while the request is pending stay open until the promise completes, and
    /// are then closed in the reverse order of opening (stream, connection, datagram channel).
    @Test
    void completion_closesTheRegisteredChannels_inReverseOrderOfOpening() {
        var promise = Promise.<Unit>promise();
        var channels = requestChannels(promise);
        var closed = Collections.synchronizedList(new ArrayList<String>());
        var datagram = tracked("datagram", closed);
        var connection = tracked("connection", closed);
        var stream = tracked("stream", closed);

        channels.register(datagram);
        channels.register(connection);
        channels.register(stream);

        assertThat(List.of(datagram, connection, stream)).as("open while the request is pending").allMatch(Channel::isOpen);

        promise.succeed(unit());
        PollUntil.pollUntil(closed::size, count -> count == 3, AWAIT).assertMet("every close was recorded");

        assertThat(List.copyOf(closed)).containsExactly("stream", "connection", "datagram");
    }

    /// A probe registered before completion is closed by the release, so its closure means the release has run.
    private static void awaitClosed(Channel channel) {
        PollUntil.pollUntil(channel::isOpen, open -> !open, AWAIT).assertMet("the release closed the channel");
    }

    private static EmbeddedChannel tracked(String name, List<String> closed) {
        var channel = new EmbeddedChannel();

        channel.closeFuture().addListener(_ -> closed.add(name));

        return channel;
    }
}
