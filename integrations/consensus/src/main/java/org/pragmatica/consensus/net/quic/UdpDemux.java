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
package org.pragmatica.consensus.net.quic;

/// The demux rule of the shared cluster UDP socket (#3899): one function of the datagram's FIRST byte, total over
/// 0x00-0xFF, so every datagram is routed exactly once.
///
/// GUARANTEE: a datagram reaches exactly one protocol, and a SWIM frame never reaches the QUIC codec nor a QUIC packet
/// SWIM. MECHANISM: RFC 9000 §17 sets the fixed bit (0x40) in the first byte of every QUIC packet this transport
/// exchanges (long and short headers alike; the grease_quic_bit extension that lets a peer clear it is not negotiated, and
/// quiche drops a packet with the bit clear). A set bit routes to [UdpRoute#QUIC] and nothing else. SWIM frames start
/// with the one-byte [#SWIM_TAG], which has the fixed bit CLEAR, so the two sets are disjoint by construction: the tag
/// cannot be mistaken for a QUIC first byte, and a QUIC first byte cannot equal the tag. A first byte with the bit clear and
/// not the tag is neither protocol and is routed to [UdpRoute#DROP]; an empty datagram has no first byte and is also
/// dropped.
///
/// The tag is not a secret and not an authenticator: SWIM frames stay AES-GCM encrypted behind it, and a forged tag buys
/// an attacker exactly what an unauthenticated datagram to the SWIM socket bought before.
public sealed interface UdpDemux {
    /// RFC 9000 §17 fixed bit: set in the first byte of every QUIC packet.
    int QUIC_FIXED_BIT = 0x40;
    /// First byte of every SWIM frame on the shared socket. Fixed bit clear (asserted by [#classify]'s totality test).
    int SWIM_TAG = 0x2A;

    /// Route by first byte. Total: every value 0x00-0xFF maps to exactly one [UdpRoute].
    static UdpRoute classify(byte first) {
        return (first & QUIC_FIXED_BIT) != 0
               ? UdpRoute.QUIC
               : swimOrDrop(first);
    }

    private static UdpRoute swimOrDrop(byte first) {
        return (first & 0xFF) == SWIM_TAG
               ? UdpRoute.SWIM
               : UdpRoute.DROP;
    }

    record unused() implements UdpDemux {}
}
