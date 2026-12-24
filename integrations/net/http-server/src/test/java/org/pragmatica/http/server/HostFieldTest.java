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

import java.util.List;

import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

/// The grammar edges of [HostField], below the wire: RFC 3986 §3.2.2 `uri-host` (IP-literal, IPv4, `reg-name`) and §3.2.3
/// `port`, with RFC 9112 §3.2's rule on the number of `Host` lines and the HTTP version.
class HostFieldTest {
    @Test
    void validAuthorities_areAdmitted() {
        var valid = List.of("example.com", "EXAMPLE.com:8080", "127.0.0.1", "127.0.0.1:80", "[::1]", "[2001:db8::1]:443",
                            "[::ffff:192.0.2.1]", "[::1]:", "[v1.fe80]", "a%20b", "h:", "", "under_score.host", "a-b.c~d");

        assertSoftly(softly -> valid.forEach(value -> softly.assertThat(admits(HttpVersion.HTTP_1_1, value))
                                                            .as("Host: '%s'", value)
                                                            .isTrue()));
    }

    @Test
    void invalidAuthorities_areRefused() {
        var invalid = List.of("a b", "a/b", "u@h", "h:port", "h:80:90", "[::1", "::1", "[::1]x", "[::1]:8x",
                              "[]", "[fe80::1%25eth0]", "[fe80::1%eth0]", "[[::1]]", "[v.x]", "[vz.x]", "[v1.]", "a%zz",
                              "a%2", "h:+80", "h:８０", "ü.example", "h?x", "h#x", "a\\b");

        assertSoftly(softly -> invalid.forEach(value -> softly.assertThat(admits(HttpVersion.HTTP_1_1, value))
                                                              .as("Host: '%s'", value)
                                                              .isFalse()));
    }

    @Test
    void noHostLine_isAdmitted_onlyForHttp10() {
        assertThat(HostField.admits(new DefaultHttpRequest(HttpVersion.HTTP_1_0, HttpMethod.GET, "/"))).isTrue();
        assertThat(HostField.admits(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/"))).isFalse();
    }

    @Test
    void anInvalidHost_isRefused_onHttp10Too() {
        assertThat(admits(HttpVersion.HTTP_1_0, "a b")).isFalse();
    }

    @Test
    void moreThanOneHostLine_isRefused_whateverTheValues() {
        var request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");

        request.headers().add(HttpHeaderNames.HOST, "a");
        request.headers().add("host", "a");

        assertThat(HostField.admits(request)).isFalse();
    }

    private static boolean admits(HttpVersion version, String host) {
        var request = new DefaultHttpRequest(version, HttpMethod.GET, "/");

        request.headers().set(HttpHeaderNames.HOST, host);

        return HostField.admits(request);
    }
}
