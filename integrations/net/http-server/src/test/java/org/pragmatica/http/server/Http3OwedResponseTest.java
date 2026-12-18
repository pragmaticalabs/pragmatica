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
package org.pragmatica.http.server;

import java.util.concurrent.atomic.AtomicInteger;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.ChannelInputShutdownReadComplete;
import io.netty.handler.codec.http3.DefaultHttp3Headers;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import org.junit.jupiter.api.Test;
import org.pragmatica.http.HttpRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4072: a request stream owes a response from its HEADERS frame, and owes it until it is answered, reset, cancelled or
/// removed, whichever comes first, counted once. The count is what drives the connection's keepalive.
class Http3OwedResponseTest {
    private final AtomicInteger owedNow = new AtomicInteger();
    private final AtomicInteger lowest = new AtomicInteger();
    private boolean answer = true;

    private OwedResponses.Owed owe() {
        owedNow.incrementAndGet();

        return OwedResponses.Owed.once(this::answered);
    }

    private void answered() {
        lowest.accumulateAndGet(owedNow.decrementAndGet(), Math::min);
    }

    private void handle(HttpRequest request, ResponseWriter response) {
        if (answer) {
            response.okText("ok");
        }
    }

    private EmbeddedChannel channel(int limit) {
        return new EmbeddedChannel(new Http3Server.Http3RequestHandler(this::handle,
                                                                       RequestClassifier.aggregateAll(limit),
                                                                       timeSpan(60).seconds(),
                                                                       BodyRateLimit.bodyRateLimit(0,
                                                                                                   timeSpan(1).seconds(),
                                                                                                   timeSpan(1).seconds()),
                                                                       this::owe));
    }

    private static DefaultHttp3HeadersFrame requestHeaders() {
        var headers = new DefaultHttp3Headers();

        headers.method("GET");
        headers.path("/slow");

        return new DefaultHttp3HeadersFrame(headers);
    }

    private static void endInput(EmbeddedChannel channel) {
        channel.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
        channel.pipeline().fireUserEventTriggered(ChannelInputShutdownReadComplete.INSTANCE);
    }

    @Test
    void aStreamWithoutHeaders_owesNothing() {
        var channel = channel(1024);

        assertThat(owedNow).hasValue(0);
        channel.close();
        assertThat(owedNow).hasValue(0);
        channel.finishAndReleaseAll();
    }

    @Test
    void aStreamIsOwedFromItsHeaders_untilTheResponseCommits() {
        answer = false;
        var channel = channel(1024);

        channel.writeInbound(requestHeaders());
        endInput(channel);
        assertThat(owedNow).as("dispatched, not yet answered").hasValue(1);

        answer = true;
        var answered = channel(1024);

        answered.writeInbound(requestHeaders());
        endInput(answered);

        assertThat(owedNow).as("the second stream was answered, the first is still owed").hasValue(1);
        channel.finishAndReleaseAll();
        answered.finishAndReleaseAll();
    }

    @Test
    void aStreamCancelledBeforeItIsAnswered_isNoLongerOwed() {
        answer = false;
        var channel = channel(1024);

        channel.writeInbound(requestHeaders());
        endInput(channel);
        assertThat(owedNow).hasValue(1);

        channel.close();

        assertThat(owedNow).hasValue(0);
        channel.finishAndReleaseAll();
    }

    @Test
    void aRejectedStream_isAnsweredAndNoLongerOwed() {
        var channel = channel(1024);
        var oversized = new DefaultHttp3Headers();

        oversized.method("POST");
        oversized.path("/upload");
        oversized.setInt("content-length", 4096);
        channel.writeInbound(new DefaultHttp3HeadersFrame(oversized));

        assertThat(owedNow).hasValue(0);
        channel.finishAndReleaseAll();
    }

    @Test
    void anAnsweredStreamThatIsThenClosed_isReleasedOnce() {
        var channel = channel(1024);

        channel.writeInbound(requestHeaders());
        endInput(channel);
        assertThat(owedNow).hasValue(0);

        channel.close();

        assertThat(owedNow).hasValue(0);
        assertThat(lowest).as("the count never went below zero: one release per owed response").hasValue(0);
        channel.finishAndReleaseAll();
    }
}
