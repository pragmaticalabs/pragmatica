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

import java.util.regex.Pattern;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.NetUtil;


/// The one rule for the `Host` field of an HTTP/1.x request head (#2406), shared by every place a request is admitted
/// (aggregated, streamed, WebSocket upgrade), so no path serves what another refuses.
///
/// RFC 9112 §3.2: an HTTP/1.1 request that lacks `Host`, any request with more than one `Host` field line, and any
/// request whose `Host` value is invalid, is answered 400. The value is `uri-host [ ":" port ]` (RFC 3986 §3.2.2 and
/// §3.2.3): an IP-literal in brackets, or a `reg-name` (unreserved, percent-encoded or sub-delim characters, possibly
/// empty, which also covers an IPv4 address), then optionally `:` and any number of digits. An HTTP/1.0 request
/// without `Host` is admitted; one that carries it is held to the same rule. HTTP/3 `:authority` is another RFC
/// (9114 §4.3.1) and is not checked here.
sealed interface HostField {
    String SUB_DELIMS = "!$&'()*+,;=";
    String UNRESERVED_MARKS = "-._~";
    Pattern PERCENT_ESCAPE = Pattern.compile("%[0-9A-Fa-f]{2}");

    /// Whether the request head's `Host` field satisfies RFC 9112 §3.2.
    static boolean admits(HttpRequest head) {
        var values = head.headers().getAll(HttpHeaderNames.HOST);

        return switch (values.size()) {
            case 0 -> HttpVersion.HTTP_1_0.equals(head.protocolVersion());
            case 1 -> isAuthority(values.getFirst());
            default -> false;
        };
    }

    private static boolean isAuthority(String value) {
        return value.startsWith("[")
               ? isIpLiteralWithPort(value)
               : isRegNameWithPort(value);
    }

    private static boolean isIpLiteralWithPort(String value) {
        var close = value.indexOf(']');

        return close > 0
               && isIpLiteral(value.substring(1, close))
               && isPortSuffix(value.substring(close + 1));
    }

    private static boolean isRegNameWithPort(String value) {
        var colon = value.indexOf(':');

        return colon < 0
               ? isRegName(value)
               : isRegName(value.substring(0, colon)) && isPortSuffix(value.substring(colon));
    }

    /// Empty, or `:` and digits only (RFC 3986 §3.2.3: `port = *DIGIT`).
    private static boolean isPortSuffix(String suffix) {
        return suffix.isEmpty() || suffix.charAt(0) == ':' && suffix.chars()
                                                                    .skip(1)
                                                                    .allMatch(HostField::isDigit);
    }

    private static boolean isIpLiteral(String inner) {
        return isIpvFuture(inner) || isIpv6(inner);
    }

    /// RFC 3986 §3.2.2: `"v" 1*HEXDIG "." 1*( unreserved / sub-delims / ":" )`.
    private static boolean isIpvFuture(String inner) {
        var dot = inner.indexOf('.');

        return dot > 1
               && isIpvFutureMarker(inner.charAt(0))
               && isHexRun(inner.substring(1, dot))
               && isIpvFutureTail(inner.substring(dot + 1));
    }

    /// No zone id and no nesting: only hex digits, `:` and `.` reach Netty's address check.
    private static boolean isIpv6(String inner) {
        return inner.chars()
                    .allMatch(HostField::isIpv6Character) && NetUtil.isValidIpV6Address(inner);
    }

    private static boolean isIpvFutureMarker(char character) {
        return character == 'v' || character == 'V';
    }

    private static boolean isHexRun(String text) {
        return text.chars()
                   .allMatch(HostField::isHexDigit);
    }

    private static boolean isIpvFutureTail(String text) {
        return ! text.isEmpty() && text.chars()
                                       .allMatch(HostField::isIpvFutureCharacter);
    }

    /// Percent escapes removed, what is left must be unreserved or sub-delim characters only (a stray `%` is not).
    private static boolean isRegName(String text) {
        return PERCENT_ESCAPE.matcher(text)
                             .replaceAll("")
                             .chars()
                             .allMatch(HostField::isRegNameCharacter);
    }

    private static boolean isRegNameCharacter(int character) {
        return isUnreserved(character) || SUB_DELIMS.indexOf(character) >= 0;
    }

    private static boolean isIpvFutureCharacter(int character) {
        return isRegNameCharacter(character) || character == ':';
    }

    private static boolean isIpv6Character(int character) {
        return isHexDigit(character) || character == ':' || character == '.';
    }

    private static boolean isUnreserved(int character) {
        return isAsciiLetter(character) || isDigit(character) || UNRESERVED_MARKS.indexOf(character) >= 0;
    }

    private static boolean isAsciiLetter(int character) {
        return character >= 'a' && character <= 'z' || character >= 'A' && character <= 'Z';
    }

    private static boolean isHexDigit(int character) {
        return isDigit(character) || character >= 'a' && character <= 'f' || character >= 'A' && character <= 'F';
    }

    private static boolean isDigit(int character) {
        return character >= '0' && character <= '9';
    }

    record unused() implements HostField {}
}
