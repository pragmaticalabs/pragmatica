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

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.utils.Causes;


/// Error types for QUIC transport operations.
///
/// Pilot migration of the typed-error construction idiom (`core/docs/typed-error-construction.md`):
/// fixed-text failures are `General` constants; data-carrying failures are records with a trailing
/// `message` component built through their `FACTORY`; variants wrapping an underlying failure
/// implement [Cause.Wrapped], so the cause chain survives into `source()`.
public sealed interface QuicTransportError extends Cause {
    /// Fixed-message transport errors.
    enum General implements QuicTransportError {
        HELLO_TIMEOUT("Hello handshake timed out"),
        UNEXPECTED_MESSAGE("Expected Hello message but received different type"),
        SERVER_NOT_STARTED("QUIC server is not started"),
        /// #1456: the bind completed after stop() had already run. The just-bound channel was closed
        /// rather than published, so the start reports failure instead of arming a transport nobody
        /// owns. Terminal — retrying cannot un-stop a server; only a fresh start can.
        ///
        /// This message must never be the cause `EmberCluster.start()` surfaces from its abort path;
        /// the failure that TRIGGERED the abort must be. `EmberClusterSwimStartFailureTest` is what
        /// catches a violation — see `QuicClusterServerInstance.closeOrphanedChannel` for why the
        /// ordering holds and for the mutation that demonstrates the test's sensitivity.
        STOPPED_DURING_START("QUIC cluster server was stopped while its bind was still in flight") {
            @Override
            public boolean isTerminal() {
                return true;
            }
        },
        /// #1461: `stop()` ran before (or while) `startOnPort` ran. A stopped network stays stopped, so the late
        /// start refuses instead of arming a server, reconciler and keepalive that nothing will stop. Terminal.
        NETWORK_STOPPED("QUIC cluster network was stopped before its start could complete") {
            @Override
            public boolean isTerminal() {
                return true;
            }
        },
        /// #4705: `start()` after `stop()` on one server instance. A rotation or a restart builds a new instance. Terminal.
        START_AFTER_STOP("QUIC cluster server was stopped; an instance runs once") {
            @Override
            public boolean isTerminal() {
                return true;
            }
        },
        NO_TLS_CONFIGURATION("No TLS configuration provided. Set AETHER_INSECURE_DEV_MODE=true for development without TLS verification");
        private final String message;
        General(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// Failed to close a QUIC connection.
    record ConnectionCloseFailed(Cause origin, String message) implements QuicTransportError, Cause.Wrapped {
        static final Fn1<ConnectionCloseFailed, Cause> FACTORY = Causes.forOneValue("Failed to close QUIC connection: %s",
                                                                                    ConnectionCloseFailed::new);
    }

    /// Failed to bind the QUIC server to a UDP port.
    record BindFailed(int port, Cause origin, String message) implements QuicTransportError, Cause.Wrapped {
        static final Fn2<BindFailed, Integer, Cause> FACTORY = Causes.forTwoValues("Failed to bind QUIC server to port %s: %s",
                                                                                   BindFailed::new);
    }

    /// Failed to connect to a remote QUIC peer.
    record ConnectFailed(String address, Cause origin, String message) implements QuicTransportError, Cause.Wrapped {
        static final Fn2<ConnectFailed, String, Cause> FACTORY = Causes.forTwoValues("Failed to connect to QUIC peer at %s: %s",
                                                                                     ConnectFailed::new);
    }

    /// #1489: the QUIC connect failed in its TLS handshake (the netty-quic connect future fails with a
    /// `javax.net.ssl.SSLException`, e.g. `CERTIFICATE_VERIFY_FAILED` for a peer of another cluster). Kept apart
    /// from [ConnectFailed] (unreachable, refused, timed out) so `quic_handshake_failures_total` counts TLS
    /// failures only; `quic_dial_failures_total` counts every failed dial.
    record HandshakeFailed(String address, Cause origin, String message) implements QuicTransportError, Cause.Wrapped {
        static final Fn2<HandshakeFailed, String, Cause> FACTORY = Causes.forTwoValues("QUIC TLS handshake with %s failed: %s",
                                                                                       HandshakeFailed::new);
    }

    /// Peer address could not be resolved to an IP (e.g. stale/unknown DNS name).
    /// Clean, retryable dial failure — distinct from a Netty-level connect failure.
    record UnresolvedAddress(String address, String message) implements QuicTransportError {
        static final Fn1<UnresolvedAddress, String> FACTORY = Causes.forOneValue("Cannot connect to QUIC peer: address is unresolved or missing: %s",
                                                                                 UnresolvedAddress::new);
    }

    /// #4716: the acceptor decided not to keep the link and closed it with [QuicPeerConnection#REFUSED_CLOSE_CODE] before it
    /// answered the Hello. Nothing was written on the link, so the dialer still holds every frame. Kept apart from
    /// [ConnectFailed] because the acceptor is alive: the dialer redials without growing its backoff. Every other close
    /// before the Hello (a certificate refusal, an unavailable identity ledger) stays [ConnectFailed].
    record RefusedByAcceptor(String peer, String message) implements QuicTransportError {
        static final Fn1<RefusedByAcceptor, String> FACTORY = Causes.forOneValue("QUIC peer %s refused the link before answering the Hello",
                                                                                 RefusedByAcceptor::new);
    }

    /// #1578: a still-pending dial abandoned because the peer went CONNECTED over another link before this
    /// attempt's QUIC handshake completed. Not a failure of the peer — the dialer drops it quietly, never
    /// down the connect-failure path (which would evict and report a peer that is connected).
    record DialAbandoned(NodeId peer, String message) implements QuicTransportError {
        static final Fn1<DialAbandoned, NodeId> FACTORY = Causes.forOneValue("QUIC dial to %s abandoned: the peer is already connected over another link",
                                                                             DialAbandoned::new);
    }

    /// Dialer-side Hello identity verification failed (cluster-topology-overhaul spec, Wave 3):
    /// the Hello sender's claimed identity did not match the dialed identity. The connection is
    /// closed un-attached and the dial fails down the normal connect-failure path (backoff and
    /// eviction engage as for any failed dial). A misdirected dial (e.g. DNS re-resolution
    /// landing on whatever answers) can no longer attach under the wrong identity.
    ///
    /// The factory is hand-rolled, not a `forXValues` rung: the rendered form is `NodeId.id()`,
    /// not `NodeId.toString()`, and a `%s` template cannot express that. Custom value rendering
    /// is a second reason to hand-roll, alongside the spec's above-the-ceiling case.
    ///
    /// @param expected the NodeId the dial targeted
    /// @param actual   the NodeId the Hello response claimed
    /// @param address  the remote address the dial actually resolved to
    record IdentityMismatch(NodeId expected, NodeId actual, String address, String message) implements QuicTransportError {
        static IdentityMismatch identityMismatch(NodeId expected, NodeId actual, String address) {
            return new IdentityMismatch(expected,
                                        actual,
                                        address,
                                        "QUIC dialer Hello identity mismatch: dialed=" + expected.id()
                                       + " helloSender=" + actual.id()
                                       + " address=" + address
                                       + " — connection rejected");
        }
    }

    /// The Hello carried a boot token the [org.pragmatica.consensus.net.BootTokens] registry refused:
    /// a different process for a known NodeId (the NodeId is retired), or any process for an already
    /// retired NodeId (terminal removal, owner ruling session 28). Terminal — no retry can change it.
    ///
    /// @param peer      the NodeId the Hello claimed
    /// @param admission the registry's verdict (`CONFLICT` or `RETIRED`)
    record BootTokenRefused(NodeId peer, String admission, String message) implements QuicTransportError {
        static final Fn2<BootTokenRefused, NodeId, String> FACTORY = Causes.forTwoValues("QUIC Hello from %s refused by the boot-token gate: %s",
                                                                                         BootTokenRefused::new);

        @Override
        public boolean isTerminal() {
            return true;
        }
    }

    /// Failed to create a QUIC stream.
    record StreamCreationFailed(Cause origin, String message) implements QuicTransportError, Cause.Wrapped {
        static final Fn1<StreamCreationFailed, Cause> FACTORY = Causes.forOneValue("Failed to create QUIC stream: %s",
                                                                                   StreamCreationFailed::new);
    }

    /// Failed to rotate TLS certificates on the QUIC server.
    record CertificateRotationFailed(String detail, String message) implements QuicTransportError {
        static final Fn1<CertificateRotationFailed, String> FACTORY = Causes.forOneValue("Certificate rotation failed: %s",
                                                                                         CertificateRotationFailed::new);
    }
}
