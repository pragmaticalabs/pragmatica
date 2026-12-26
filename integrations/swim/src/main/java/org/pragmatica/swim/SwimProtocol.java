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
package org.pragmatica.swim;

import java.net.InetAddress;
import java.security.SecureRandom;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.JitterUtil;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.lang.utils.OwnerLifetime.Handle;
import org.pragmatica.lang.utils.TimeSource;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.Ack;
import org.pragmatica.swim.SwimMessage.AppGossip;
import org.pragmatica.swim.SwimMessage.Announce;
import org.pragmatica.swim.SwimMessage.IdentityRefused;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import org.pragmatica.swim.SwimMessage.PingReq;
import org.pragmatica.swim.SwimMessage.WhoAmI;
import org.pragmatica.swim.SwimMessage.WhoAmIReply;
import org.pragmatica.swim.SwimTransport.SwimMessageHandler;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import static org.pragmatica.consensus.topology.TransportObservation.ObservationSource.SWIM;
import static org.pragmatica.consensus.topology.TransportObservation.peerObservedFaulty;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.utility.warning.OperatorWarningCode.SWIM_KILL_GATE_HELD;
import static org.pragmatica.utility.warning.OperatorWarningCode.SWIM_MEMBER_ADDRESS_CONFLICT;
import static org.pragmatica.utility.warning.OperatorWarningCode.SWIM_MEMBER_IDENTITY_CONFLICT;


/// Core SWIM protocol implementation providing failure detection and membership dissemination.
///
/// The protocol operates in periodic ticks. Each tick:
/// 1. Select a round-robin non-self ALIVE/SUSPECT member
/// 2. Send Ping with piggybacked membership updates
/// 3. Wait probeTimeout for Ack
/// 4. If no Ack, send PingReq to indirectProbes random other members
/// 5. If still no Ack, mark SUSPECT
/// 6. After suspectTimeout, SUSPECT transitions to FAULTY
public final class SwimProtocol implements SwimMessageHandler {
    private static final Logger LOG = LoggerFactory.getLogger(SwimProtocol.class);
    /// Floor (millis) for transport-hint-shortened suspect window. Spec §11
    /// open question proposes 3s as the WAN-safe minimum.
    private static final long TRANSPORT_HINT_SUSPECT_FLOOR_MS = 3_000L;
    /// TTL multiplier (vs `suspectTimeout`) bounding tombstone-map growth for
    /// permanently-dead ids. Chosen generous (10x) so the tombstone always outlives
    /// gossip convergence — survivors stop re-gossiping a removed id well within this
    /// window. Legitimate rejoin does NOT depend on the TTL: an authoritative
    /// self-ANNOUNCE (`handleAnnounce`) or a strictly-higher incarnation clears the
    /// tombstone immediately. The TTL exists purely to reclaim map entries for ids
    /// that never come back.
    private static final long TOMBSTONE_TTL_MULTIPLIER = 10L;
    /// Bound of [#deathRecords]: one record of two longs per dead id, and ids that are never reaped (DOCKER, SSH)
    /// accumulate. Past the cap the oldest record is evicted with a warning; an evicted id falls back to the
    /// tombstone-only gate. `[guess: cap]` (#3028 design §3.1).
    private static final int DEATH_RECORD_CAP = 4096;
    /// Sequence of the unsolicited `Ack`s that answer an ANNOUNCE with the membership view (#1783).
    /// The probe sequence counter starts at 1, so no pending probe ever matches it.
    private static final long SYNC_ACK_SEQUENCE = 0L;
    private static final SecureRandom SEQUENCE_RANDOM = new SecureRandom();
    /// An unconfirmed source address is probed once per this window, however often it announces.
    private static final long ADDRESS_CANDIDATE_REPROBE_MS = 400L;
    /// An unconfirmed source address that has not answered within this window is forgotten.
    private static final long ADDRESS_CANDIDATE_TTL_MS = 10_000L;
    private static final int MAX_ADDRESS_CANDIDATES = 4096;
    private static final long ADDRESS_CONFLICT_REPORT_WINDOW_MS = 60_000L;
    private static final int MAX_ADDRESS_CONFLICT_KEYS = 1024;
    /// Most datagrams one ANNOUNCE reply may take (about 7 members each at the default budget); a larger
    /// view is covered by the ANNOUNCE retries, which reshuffle.
    private static final int SYNC_MAX_DATAGRAMS = 4;
    /// Application gossip is accepted at most this many datagrams per window, whatever the senders do. Each node
    /// sends one per probe round to one random peer, so a node expects about one per round; the margin absorbs
    /// the unevenness of random choice, and the excess is dropped and counted rather than queued.
    private static final long APP_GOSSIP_WINDOW_MS = 1_000L;
    private static final int APP_GOSSIP_MAX_PER_WINDOW = 8;

    private final SwimConfig config;
    private final SwimTransport transport;
    private final SwimMembershipListener listener;
    private final NodeId selfId;
    private final InetSocketAddress selfAddress;
    /// Phase gate for cold-boot FAULTY suppression (D.3, 2026-05-11):
    ///   `true`  — cluster is in `COLD_BOOT` (never had quorum); preserve the
    ///             `everSeenHealthy` per-peer cold-boot suppression — a never-healthy
    ///             peer transitions to `UnknownObserved`, not `FaultyObserved`.
    ///   `false` — cluster is in `NORMAL` or `RECOVERING`; ALWAYS emit `FaultyObserved`
    ///             on the FAULTY edge regardless of `everSeenHealthy`. The `RECOVERING`
    ///             branch is the critical fix for compose-restart: peers were Healthy
    ///             in the prior `NORMAL` period, so a post-restart kill must produce
    ///             `FaultyObserved` to drive the membership FSM's FAULTY ingestion, the
    ///             downstream departure handling, and the `NODE_LEFT` event.
    /// The default `() -> true` keeps the legacy cold-boot-suppression behavior for
    /// callers (notably unit tests) that don't wire a phase source.
    private final BooleanSupplier isBooting;
    /// Transport-connectivity veto for the never-HEALTHY join-grace bypass (gate RCA fix,
    /// 2026-06-11): consulted in [#emitFaultyOrUnknown] ONLY for a never-`everSeenHealthy`
    /// peer past its join grace. While the predicate reports a LIVE transport connection for
    /// the peer, the FAULTY verdict is DEFERRED (`UnknownObserved` keeps being emitted; the
    /// verdict is re-evaluated on every subsequent FAULTY edge and replayed on the tick once the link is gone
    /// ([#reevaluateTransportVetoedFaulty], #2077) — never latched): a peer with
    /// an open transport link is busy-but-alive (boot deploy-storm starves its first
    /// probe-ack), not a ghost. FAULTY for a never-healthy peer therefore requires
    /// co-confirmation: join-grace expired AND no live transport connection. This is one-way
    /// evidence — transport may VETO a death, it never promotes anyone toward ALIVE.
    /// Default `id -> false` (no transport view ⇒ never veto) preserves today's behavior
    /// byte-identically for tests and standalone use; the aether node wires the QUIC
    /// network's live `connectedPeers()` view.
    private final Predicate<NodeId> transportConnected;
    private final Map<NodeId, SwimMember> members = new ConcurrentHashMap<>();
    /// The ONE serial executor for every mutation of member, suspicion and sibling state (#3529). The tick,
    /// the probe-timeout callback, [#onMessage], the transport hints, seeding, scope changes, the retirement
    /// callback, the self-quorum report and the join announce all dispatch onto it, so the read-decide-write
    /// sequence of a transition (for example the suspect expiry: read the member, decide FAULTY, store it)
    /// can never interleave with another mutation. This replaces the per-site guards that each covered one
    /// window (membership-scope monitor, isolation-latch monitor, self-quorum monitor). The expiry keeps its
    /// suspicion-identity compare of #3526: a listener re-arms inside the same task. The maps stay concurrent
    /// only for readers outside the executor ([#members], [#currentHealth], [#healthOf] and the test probes).
    private final SerialExecutor stateExecutor;
    /// Count of member/suspicion writes that ran off [#stateExecutor] (#3529 confinement sensor). Always 0
    /// while every entry point dispatches; a test asserts it after exercising each entry point.
    private final AtomicLong offExecutorMutations = new AtomicLong();
    private volatile Predicate<NodeId> membershipEligibility = _ -> true;
    /// Where operator warnings go beyond the log (#1574). It is log-only until the node assembly binds
    /// it to its own node's cluster event aggregator.
    private volatile OperatorWarningSink operatorWarningSink = OperatorWarningSink.logOnly();

    /// Restrict retained gossip state. Scope removal is not a death verdict and emits no departure.
    public org.pragmatica.lang.Unit setMembershipEligibility(Predicate<NodeId> eligibility) {
        stateExecutor.execute(() -> applyMembershipEligibility(eligibility));

        return org.pragmatica.lang.Unit.unit();
    }

    private void applyMembershipEligibility(Predicate<NodeId> eligibility) {
        membershipEligibility = eligibility;
        pruneMembershipScope();
    }

    /// Record a member/suspicion write that runs off [#stateExecutor]. Never throws: the sensor must not turn a
    /// confinement slip into a production failure; it is loud in the log and counted for the test.
    private void requireConfined(String site) {
        if (stateExecutor.isConfined()) {
            return;
        }

        offExecutorMutations.incrementAndGet();
        LOG.error("SWIM state write off the serial executor (#3529) at {} on thread {}",
                  site,
                  Thread.currentThread().getName());
    }

    private boolean inMembershipScope(NodeId peer) {
        return selfId.equals(peer) || membershipEligibility.test(peer);
    }

    private boolean storeScopedMember(NodeId peer, SwimMember member) {
        requireConfined("storeScopedMember");
        if (!inMembershipScope(peer)) {
            return false;
        }

        members.put(peer, member);

        return true;
    }

    private void pruneMembershipScope() {
        requireConfined("pruneMembershipScope");
        members.keySet().removeIf(peer -> !inMembershipScope(peer));
        everSeenHealthy.removeIf(peer -> !inMembershipScope(peer));
        suspicions.keySet().removeIf(peer -> !inMembershipScope(peer));
        memberFirstSeenAt.keySet().removeIf(peer -> !inMembershipScope(peer));
        lastProbedAt.keySet().removeIf(peer -> !inMembershipScope(peer));
        faultyStampedAtMs.keySet().removeIf(peer -> !inMembershipScope(peer));
        lastEmittedHealth.keySet().removeIf(peer -> !inMembershipScope(peer));
        transportHints.keySet().removeIf(peer -> !inMembershipScope(peer));
        coldBootSuppressedFaulty.removeIf(peer -> !inMembershipScope(peer));
        sweptSuppressedDeaths.keySet().removeIf(peer -> !inMembershipScope(peer));
        transportVetoedFaulty.removeIf(peer -> !inMembershipScope(peer));
        refutedIdentities.removeIf(peer -> !inMembershipScope(peer));
        tombstones.keySet().removeIf(peer -> !inMembershipScope(peer));
        addressPins.keySet().removeIf(peer -> !inMembershipScope(peer));
        pendingProbes.values().removeIf(probe -> !inMembershipScope(probe.targetId()));
        pendingRelays.values().removeIf(relay -> !inMembershipScope(relay.targetId()));
        piggybackBuffer.retainMembers(this::inMembershipScope);
    }

    private final Map<Long, PendingProbe> pendingProbes = new ConcurrentHashMap<>();
    /// Effective address pins: the source address a member's ANNOUNCE arrived from AND answered a probe from.
    /// A pin outlives the member's removal and tombstone (a same-process heal comes back from the same address);
    /// it is dropped only with the member's scope. Same lifetime as the boot-token registry: in memory only.
    private final Map<NodeId, InetAddress> addressPins = new ConcurrentHashMap<>();

    /// ANNOUNCEs whose source address is not pinned yet, by the sequence of the probe sent to that address.
    private final Map<Long, AddressCandidate> addressCandidates = new ConcurrentHashMap<>();

    /// Last time an address conflict was reported, by `member@attemptedAddress`.
    private final Map<String, Long> addressConflictReportedAt = new ConcurrentHashMap<>();
    private final Map<Long, RelayInfo> pendingRelays = new ConcurrentHashMap<>();
    /// Wave-6 Lifeguard per-suspect suspicion state, created in [#beginSuspicion] and removed in
    /// [#endSuspicion]. The ONLY record of an active suspicion: it carries its own start stamp, so
    /// arming is one put and the expiry can end exactly the suspicion it expired (#3526). Holds the
    /// window bounds fixed at suspicion start (min = base
    /// `suspectTimeout`, max = base × the local LHM multiplier at that moment), the
    /// expected-confirmer count K, and the deduped accuser set driving the dogpile
    /// logarithmic shrink ([#dogpileWindowMs]). Missing entry (defensive) falls back
    /// to the base window in [#suspicionWindowMs].
    private final Map<NodeId, Suspicion> suspicions = new ConcurrentHashMap<>();
    /// Wave-6 Lifeguard Local Health Multiplier score (memberlist "awareness").
    /// Rises by 1 on local trouble where THIS node is the likely degraded party
    /// (own probe cycle timed out with no ack, [#handleProbeTimeout]; failed probe
    /// send, [#probeTarget]; a remote suspicion of self requiring refutation,
    /// [#handleSelfUpdate]) and decays by 1 on each verified probe-ack
    /// ([#acceptProbeAckIfFromTarget]); saturates in `[0, config.lhmMaxScore()]`.
    /// The suspicion window this node arms is stretched by
    /// `min(score + 1, lhmMaxScore)` — saturating at ×lhmMaxScore (×8 default), see
    /// [#lhmMultiplier]. Deliberately suspicion-window-only: probe cadence is NOT
    /// stretched, because the fixed-rate tick keeps genuine-kill detection latency
    /// predictable (rescheduling the shared fixed-rate future is not cheap and a
    /// stretched cadence would delay detection of real deaths by up to ×8).
    private final AtomicInteger lhmScore = new AtomicInteger(0);
    /// H8 FAULTY-residency stamp (Wave 6, cluster-topology-overhaul spec): [#nowMs]
    /// stamp of each member's most recent FAULTY edge, written on EVERY
    /// FAULTY-entry path ([#transitionToFaulty], [#notifyFaulty], [#applyNewFaultyMember]).
    /// AUTHORITATIVE residency clock for [#isFaultyAndExpired]: a FAULTY member stays
    /// resident (refutable) until `suspectTimeout × 3` has elapsed FROM THIS STAMP.
    /// Introduced as a Wave-1 diagnostic that confirmed H8 (the suspect start-stamp
    /// re-stamp written by the FAULTY transition was removed same-tick by
    /// `expireSuspectIfOverdue`, so members were swept 2–4 ms after their FAULTY edge
    /// instead of the designed 30 000 ms residency); promoted to the authoritative
    /// stamp by the Wave-6 H8 fix. Removed on ALIVE re-admit ([#notifyAlive],
    /// [#applyAliveFromAck]), at sweep ([#logFaultyResidency]), and in [#clearDeathMemory].
    private final Map<NodeId, Long> faultyStampedAtMs = new ConcurrentHashMap<>();
    /// Per-member first-sighting timestamp ([#nowMs]), stamped `putIfAbsent` when a
    /// member is first introduced ([#addSeedMember] / [#applyNewMember]). Drives the
    /// NORMAL-phase JOIN-GRACE window ([#withinJoinGrace]): a never-HEALTHY member still
    /// within `config.joinGrace()` of its first sighting is treated like a cold-boot
    /// never-HEALTHY peer (FAULTY edge → `UnknownObserved`, not tombstoned), giving the
    /// leader's round-robin probe cycle time to confirm a freshly-joined CTM replacement
    /// before it is FAULTY-evicted. `putIfAbsent` so a re-add during the window keeps the
    /// original first-sighting (first add wins) — the window is not arbitrarily extended.
    /// Cleared in [#clearDeathMemory] so a genuinely-re-joining swept member gets a fresh
    /// grace window. Parallel map (does NOT touch the `SwimMember` record/codec).
    private final Map<NodeId, Long> memberFirstSeenAt = new ConcurrentHashMap<>();
    private final PiggybackBuffer piggybackBuffer;
    /// Probe sequences start at an unpredictable per-process offset and then increase, so a process never reuses a
    /// sequence it drew before and two lives of one node do not draw alike. Never 0 ([#SYNC_ACK_SEQUENCE]); the offset
    /// leaves the upper half of the range for increments, so the counter cannot wrap.
    private final AtomicLong sequenceCounter = new AtomicLong(unpredictableSequenceStart());
    /// Durable, monotonic self-incarnation — the SWIM liveness epoch this node
    /// advertises for ITSELF. Seeded from the boot incarnation in [#announceJoin]
    /// and bumped strictly past any incoming suspicion in [#handleSelfUpdate].
    ///
    /// Invariant: a refutation is only authoritative if it carries an incarnation
    /// STRICTLY GREATER than the one the suspicion was raised at. Canonical SWIM
    /// orders (state, incarnation) lexically with FAULTY>SUSPECT>ALIVE at equal
    /// incarnation, so an `Alive(self, k)` can NEVER supersede a `Suspect(self, k)`
    /// at the same `k`. The previous reactive refutation re-sent the same value
    /// forever and was silently out-ordered, so a live-but-suspected node could be
    /// driven SUSPECT->FAULTY->evicted under loss/churn. Storing and strictly
    /// advancing this value makes every refutation win. `0` means "pre-announce":
    /// the proactive self-ALIVE advertisement ([#refreshSelfAlive]) is suppressed
    /// until [#announceJoin] seeds a real incarnation, so a bogus incarnation-0
    /// self is never gossiped.
    private final AtomicLong selfIncarnation = new AtomicLong(0);
    /// This process's random boot token, seeded by [#announceJoin]; `0` until then (and for callers
    /// that announce without one). Carried on every self-ANNOUNCE and self-ALIVE.
    private final AtomicLong selfBootToken = new AtomicLong(0);
    /// This node's own descriptor labels (role/source), taken from the `NodeInfo` given to [#announceJoin]
    /// and carried on every self update, so a peer that never saw our ANNOUNCE still learns them from
    /// steady-state gossip. Empty until the first announce.
    private volatile Map<String, String> selfLabels = Map.of();
    /// Piggyback byte budget for messages this node sends, from ITS OWN id length (see [PiggybackBuffer#piggybackBudgetFor]).
    private final int piggybackBudgetBytes;

    /// The one gossiped STATE label (#2936): a node's own [QuorumReport], present with the report's wire value
    /// (`lost` for a voter that cannot write, `observer` for a node passive by role) and absent for
    /// [QuorumReport#HELD]. Unlike the identity labels below it changes over a node's life, so it is ordered by the
    /// subject's incarnation: the subject bumps its incarnation on every change ([#reportSelfQuorum]) and a receiver
    /// takes it only from a STRICTLY newer update ([#withQuorumReport]).
    private static final String LABEL_QUORUM = "quorum";

    /// The only labels gossip carries: what core counting and the member descriptor read (`role`, `source`) plus `zone`,
    /// which feeds the anti-affinity placement hint (a decision, and a few bytes). Hostname, pool and instance type stay out.
    /// The full label map stays on ANNOUNCE and the QUIC Hello — an update with every label is several times
    /// larger and, at the default eight updates per message, would push EVERY probe past the datagram budget.
    private static final Set<String> GOSSIPED_LABEL_KEYS = Set.of(NodeInfo.LABEL_ROLE,
                                                                  NodeInfo.LABEL_SOURCE,
                                                                  NodeInfo.LABEL_ZONE,
                                                                  LABEL_QUORUM);

    /// Boot-token registry (owner ruling, session 28: terminal removal) — shared with the QUIC
    /// transport via [#setBootTokens] so both layers hold ONE view of which process owns a NodeId.
    /// Outlives membership residency on purpose: a partitioned-but-live process that returns with the
    /// SAME token heals exactly as before (higher incarnation supersedes); a DIFFERENT token for a
    /// known identity is a new process and retires the identity. Equality only, never ordered.
    private volatile BootTokens bootTokens = BootTokens.bootTokens(0L);
    /// Fix 1 (#336 at-risk self-refutation): [#nowMs] of the last evidence that peers can
    /// reach THIS node — an inbound `Ping` ([#handlePing]) or a verified `Ack` to a probe
    /// this node sent ([#acceptProbeAckIfFromTarget]). When it goes stale (≥ the at-risk
    /// window, `suspectTimeout / `[`SwimConfig#AT_RISK_WINDOW_DIVISOR`]) the node is "at risk"
    /// of a suspicion it will never hear (its inbound link is the same one a suspect-gossip
    /// would ride), and [#refreshSelfAlive] advances the self-incarnation to out-rank it.
    /// Seeded to construction time so a fresh node has a full at-risk window of grace before
    /// its first proactive bump.
    private final AtomicLong lastInboundReachabilityAt;
    /// Fix 1 (#336): [#nowMs] of the last at-risk self-incarnation advance, rate-limiting the
    /// proactive bump to at most once per at-risk window so a silently-isolated node does not
    /// flood incarnation churn (over-bumping would break anti-oscillation). Seeded to construction time, never `0`:
    /// [#nowMs] may be negative. The first bump is not delayed, as it waits for the same window
    /// since [#lastInboundReachabilityAt], which starts at the same time.
    private final AtomicLong lastAtRiskBumpAt;
    /// #3754: every task this protocol schedules (probe tick, probe timeouts, seed ANNOUNCE, join-announce loop) goes
    /// through this lifetime, and [#stop] ends it. A lifetime is created fresh per activation: [#start] swaps in a new
    /// one when the current one has ended, and every body receives the lifetime it was scheduled on, so a re-arm from
    /// inside a body cannot reach the next activation. A live lifetime from construction lets [#announceJoin] arm its
    /// loop before [#start], as it always could.
    private final AtomicReference<OwnerLifetime> lifetime;
    private final Supplier<OwnerLifetime> lifetimes;
    /// The one source of time in this class (#4559), read only through [#nowMs]. It is monotonic, so a step of the wall
    /// clock changes no duration here.
    private final TimeSource timeSource;
    private final AtomicReference<Option<Handle>> tickFuture = new AtomicReference<>(none());
    /// The join-announce loop's handle, retained so a re-announce can supersede it. [#stop] does not cancel it:
    /// ending the [#lifetime] does (#501, #3754).
    private final AtomicReference<Option<Handle>> announceFuture = new AtomicReference<>(none());
    /// Identity retained from [#announceJoin] for the isolated-and-alone ANNOUNCE ([#announceWhileAlone]).
    private volatile Option<AnnounceIdentity> announceIdentity = none();
    /// Every seed address this node was given, by [#announceJoin]'s `seeds` or by [#addSeedMember] (production registers
    /// its seeds only through the latter). Kept after a seed is swept from the member map: the isolated-and-alone ANNOUNCE
    /// ([#announceWhileAlone]) draws on it.
    private final Set<InetSocketAddress> seedAddresses = ConcurrentHashMap.newKeySet();

    /// #501, #3754: a protocol is stopped from [#stop] until the next [#start], which is exactly when its [#lifetime] has
    /// ended. Cancelling the announce handle was not on its own enough to tie the announce loop to [#stop], because two
    /// announces can still escape a stopped protocol: an [#announceJoin] that resolved this protocol before the stop and
    /// calls in after it (arming a loop no later `stop()` will ever see: the shape #501 was filed about), and a
    /// `runAnnounceAttempt` already executing, which a cancel does not interrupt. The ended lifetime is the code that
    /// REFUSES both: [#announceJoin] arms nothing on it, and [#runAnnounceAttempt] re-reads it BEFORE EACH SEED, so an
    /// attempt already in flight stops at the seed it has reached.
    ///
    /// A flag rather than holding [#lifecycleLock] across the attempt: `runAnnounceAttempt` sends to
    /// every seed, and `NettySwimTransport.resolveAndSend` falls back to SYNCHRONOUS DNS resolution
    /// for an unresolved seed host: under that lock an unresolvable seed would block `stop()` for the
    /// resolver timeout. The residual window is one send already past its check; it completes and
    /// never re-arms, because `runAnnounceAttempt` does not reschedule and the ended lifetime has
    /// cancelled the executor's re-arm.
    private boolean isStopped() {
        return lifetime.get()
                       .isEnded();
    }

    /// Per-member last-probe ORDINAL (a strictly-monotonic `probeOrdinal` value), keyed by
    /// `NodeId` so probe scheduling is identity-stable under churn. Stamped in [#probeTarget]
    /// the moment a probe is sent. [#selectNextProbeTarget] always picks the least-recently-
    /// probed probable member (a member ABSENT from this map — never probed — sorts first),
    /// which restores the "probe each member once per round" invariant that the prior
    /// free-running positional index broke when `members.values()` reshuffled order/size as a
    /// peer flapped (removed+re-added via gossip), starving a genuinely-dead peer of probes so
    /// it never entered SUSPECT (#94).
    ///
    /// Ordering uses [#probeOrdinal] (a monotonic counter), NOT a wall-clock timestamp:
    /// selections can occur many times within a single [#nowMs] tick
    /// (millisecond granularity is far coarser than the selection cadence), which would
    /// collapse the LRP order to the `NodeId` tie-break and re-introduce positional unfairness.
    /// The ordinal makes every probe strictly distinct, so the schedule rotates fairly.
    /// Cleared in [#clearDeathMemory] so a swept/rejoining id starts fresh (sorts first →
    /// probed immediately on re-add).
    private final Map<NodeId, Long> lastProbedAt = new ConcurrentHashMap<>();
    /// Strictly-monotonic probe ordinal source. Each probe sent ([#probeTarget]) claims the
    /// next value and stamps it into [#lastProbedAt], giving a granularity-free total order
    /// for least-recently-probed selection. See [#lastProbedAt].
    private final AtomicLong probeOrdinal = new AtomicLong(0);
    /// Latch set when this node receives the join ack (a sequence-[#SYNC_ACK_SEQUENCE] `Ack`) for an ANNOUNCE a seed
    /// ACCEPTED, i.e. after the seed pinned this node's address. Read by [#runAnnounceAttempt] on the scheduler thread
    /// to cancel the join-announce loop. An inbound Ping does not set it: the seed's address-candidate probe is an
    /// ordinary Ping, and if this node's Ack to it is lost the seed never accepts the ANNOUNCE, so the retries must
    /// go on until the join ack arrives. Volatile: written on the message thread, read on the scheduler thread.
    private volatile boolean joinAckReceived = false;
    /// Self-isolation latch (P2 isolation-era verdict expiry). Set `true` when a FAULTY
    /// edge leaves EVERY tracked peer FAULTY simultaneously — an all-peers-FAULTY signature
    /// is epistemically "I am cut off", not "the whole cluster died". While latched, the
    /// FAULTY verdicts accumulated during the isolation window sit in the dissemination
    /// backlog. On the first genuine reconnection evidence (a verified probe-ack from any
    /// peer, [#acceptAliveEvidence]) the latch clears and the isolation-era FAULTY backlog
    /// is expired ([#PiggybackBuffer.expireFaultyUpdates]) so a rejoining isolated node does
    /// NOT inject stale death verdicts into the healed cluster (the S06 partition-heal
    /// collapse root). Volatile: written/read across the probe (scheduler) and message threads.
    /// Every write runs on [#stateExecutor] (#1990, #3529), so the all-FAULTY check and the latch write
    /// cannot straddle a peer's revival.
    private volatile boolean selfIsolated = false;
    /// Incarnation-aware, TTL-bounded tombstones for ids that died and got cleaned up.
    /// Refuses third-party re-introduction of a dead id (gossip dissemination + bare
    /// channel re-seed) that would otherwise re-create it as SUSPECT and restart the
    /// SUSPECT<->FAULTY oscillation (#231).
    /// Phase-aware (02-chaos S01, 2026-06): in NORMAL/RECOVERING any FAULTY id is
    /// tombstoned, including a never-HEALTHY replacement killed in its JOINING window;
    /// in COLD_BOOT only PROVEN-HEALTHY ids are tombstoned, because a never-HEALTHY id may
    /// be a cold-boot seed that is simply slow to form and tombstoning it would break
    /// cluster formation (the reason an earlier non-gated tombstone attempt was reverted).
    /// The tombstone is cleared by an authoritative self-ANNOUNCE (partition-heal) and
    /// superseded by a strictly higher incarnation (genuine restart/refutation).
    private final Map<NodeId, Tombstone> tombstones = new ConcurrentHashMap<>();
    /// Death records (#3028 design §3.1): per dead id, the FAULTY incarnation and the boot token this node held for it,
    /// both snapshotted at the FAULTY edge ([#emitFaultyEdgePair]) and never re-read live. Unlike [#tombstones] a
    /// record is NOT bounded by the TTL sweep: it is cleared only by a refutation at a higher incarnation, by evidence
    /// from a different process (a different non-zero token), or by the id's retirement ([#onRetired]). It refuses a
    /// stale aliveness claim whatever the tombstone's age and whoever relays it ([#blockedByDeathRecord]). A record
    /// with token `0` (the token was unknown at the edge) could never produce a notice, so it would gate only while the
    /// id's tombstone lives, which is exactly the tombstone gate: such a record is therefore not written at all
    /// ([#recordDeath]). Memory only: a restarted holder falls back to the tombstone gate. Capped at
    /// [#DEATH_RECORD_CAP].
    private final Map<NodeId, DeathRecord> deathRecords = new ConcurrentHashMap<>();
    /// Per-peer "ever observed HEALTHY at least once" flag. Cold-boot suppression:
    /// a never-healthy peer is emitted as `UnknownObserved` instead of `FaultyObserved`
    /// (spec §4.2 "Behavior contract: Cold-boot mode").
    private final Set<NodeId> everSeenHealthy = ConcurrentHashMap.newKeySet();
    /// Never-HEALTHY peers whose FAULTY edge the cold-boot rule turned into `UnknownObserved` (#1830). The suppression defers a verdict; it must not
    /// drop it. Once [#isBooting] reports `false`, [#reevaluateColdBootSuppressedFaulty] replays the
    /// edge for a peer that is still FAULTY and still never-HEALTHY. Without the replay the peer sat
    /// FAULTY until the residency sweep, which (window now closed) tombstoned it, and the real
    /// FAULTY → Departed waited out the tombstone TTL and a fresh probe cycle — 3 min 40 s in run 7.
    private final Set<NodeId> coldBootSuppressedFaulty = ConcurrentHashMap.newKeySet();
    /// Deferred cold-boot deaths whose member was swept before the gate closed. The sweep ([#cleanupFaultyMembers]) comes
    /// 3 x suspectTimeout after the FAULTY edge, which can be before the convergence window ends; it clears the deferral
    /// with the rest of the death memory, and the verdict would be lost. It is kept here instead, and replayed when the gate
    /// closes unless the peer has come back meanwhile (#2173). The member itself is still swept: a slow seed stays re-addable.
    /// Mapped to the incarnation of the swept member.
    private final Map<NodeId, Long> sweptSuppressedDeaths = new ConcurrentHashMap<>();
    /// Retired identities whose death [#emitFaultyOrUnknown] has emitted (#2173). The pair is one-shot per identity, not
    /// per edge: the residency sweep clears [#lastEmittedHealth], the per-edge dedup, and a sweep racing a retirement on
    /// another thread can put back a swept deferral the retirement had just dropped. Never pruned, like the registry's
    /// retired set, of which it is a subset.
    private final Set<NodeId> retiredDeathEmitted = ConcurrentHashMap.newKeySet();
    /// Never-HEALTHY peers whose FAULTY edge the live-transport veto turned into `UnknownObserved` (#2077).
    /// The veto defers a verdict; it must not drop it. A member already FAULTY gets no
    /// further FAULTY edge, so [#reevaluateTransportVetoedFaulty] replays the edge on the tick once the link that
    /// vetoed it is gone. Without the replay the peer sat FAULTY until the residency sweep and its real departure
    /// waited out the tombstone TTL and a fresh probe cycle: 217 s against 79 s on the survivors that were not holding
    /// a deferral (bigboy repro-1).
    private final Set<NodeId> transportVetoedFaulty = ConcurrentHashMap.newKeySet();
    /// Peers whose identity a transport dial refuted (#1830): the dialed address answered with a
    /// different NodeId, so the seeded identity is not there. Consulted only by the cold-boot
    /// suppression, which shields never-HEALTHY peers alone — so a refutation cannot touch a peer
    /// SWIM has seen HEALTHY, and the live-transport veto in [#emitFaultyOrUnknown] still holds a
    /// connected one. Retracted when a link to the identity comes up (`PeerReachable`).
    private final Set<NodeId> refutedIdentities = ConcurrentHashMap.newKeySet();
    /// Per-peer last-emitted observation health, used to enforce edge-triggered
    /// emission (P5 idempotent edge transitions): same-state re-entries do NOT
    /// produce a new observation.
    private final Map<NodeId, SwimHealth> lastEmittedHealth = new ConcurrentHashMap<>();
    /// Per-peer transport-hint state. `PeerUnreachable` (a) shortens the suspect
    /// window for the peer to the [`#TRANSPORT_HINT_SUSPECT_FLOOR_MS`] floor once two nodes accuse it (#4798) and
    /// (b) INITIATES ALIVE->SUSPECT for a currently-ALIVE, ever-healthy peer
    /// ([#initiateTransportDrivenSuspicion]) so the high-confidence death signal is not
    /// wasted on a timer that may never start (#94). Hints are origin-aware (#1061): a
    /// `LINK_LOST` hint describes one transport link, so it counts only while
    /// [#transportConnected] reports that link down, and `PeerReachable` retracts it while the
    /// link is connected; a `PEER_UNRESPONSIVE` hint counts with the link connected, survives
    /// `PeerReachable`, and is retracted by a ClusterSync pong (`PeerResponsive`).
    /// A sign of life drops the hint, except for a link that is still down (#4798): that `LINK_LOST` stays as this
    /// node's own evidence and only stops shortening the window, until the link is lost again ([#afterSignOfLife]).
    /// Retracting transport's own stale link evidence is not reporting life: SWIM
    /// gossip/probe state is the sole authority on liveness/recovery, and nothing here moves a
    /// peer toward ALIVE. FAULTY still requires the window to expire WITHOUT refutation.
    private final Map<NodeId, TransportHintState> transportHints = new ConcurrentHashMap<>();
    private final List<Consumer<SwimObservation>> observationListeners = new CopyOnWriteArrayList<>();
    /// Application gossip channels by id ([GossipChannel]); consulted once per probe round and on arrival.
    private final Map<Integer, GossipChannel> gossipChannels = new ConcurrentHashMap<>();
    /// [#nowMs] at which the current app-gossip rate window opened. Seeded one window before construction, so the first
    /// datagram opens a window of its own.
    private final AtomicLong appGossipWindowStartMs;
    private final AtomicInteger appGossipInWindow = new AtomicInteger();
    private final AtomicLong appGossipSent = new AtomicLong();
    private final AtomicLong appGossipReceived = new AtomicLong();
    private final AtomicLong appGossipDropped = new AtomicLong();
    /// Cluster-wide `TransportObservation` emitters. SWIM-internal `SwimObservation`
    /// (see [#observationListeners]) is consumed by `SwimHealthDetector` and its
    /// listeners; the cluster-wide stream defined by
    /// `org.pragmatica.consensus.topology.TransportObservation` has different consumers
    /// (`LeaderManager`, `ClusterFsmRouter`, etc.) and is wired by the Aether layer to
    /// the cluster-wide message router. The dual emission is intentional: the two
    /// streams serve different audiences.
    private final List<TransportObservationEmitter> transportObservationEmitters = new CopyOnWriteArrayList<>();

    /// Adapter callback for forwarding SWIM-detected FAULTY observations to the
    /// cluster-wide `TransportObservation` stream owned by the consensus layer.
    /// Wired by the Aether node assembly (see `CoreSwimHealthDetector`) to the
    /// cluster `MessageRouter`. The FQCN is used here once, deliberately, to avoid
    /// the local-vs-cluster `TransportObservation` name collision in this module.
    @FunctionalInterface
    public interface TransportObservationEmitter extends Consumer<org.pragmatica.consensus.topology.TransportObservation> {}

    /// Serializes `start()` / `stop()` against each other so a `start()` racing
    /// concurrent `start()` cannot double-schedule, and a `start()` racing a
    /// `stop()` cannot leave the protocol running after `stop()` returns.
    /// The internal `getAndSet` / `compareAndSet` pattern remains inside the lock.
    private final Object lifecycleLock = new Object();

    /// Tracks a relayed PingReq: maps the relay's own sequence to the original requester info.
    /// `targetId` is the relayed-probe target — the only `from` an Ack answering this relay
    /// may legitimately carry (Wave-6 Ack.from() check, [#forwardAckIfFromTarget]).
    private record RelayInfo(long originalSequence,
                             NodeId requesterId,
                             InetSocketAddress requesterAddress,
                             NodeId targetId,
                             long createdAt) {}

    /// Wave-6 Lifeguard per-suspect suspicion state (see [#suspicions]). Window bounds are
    /// FIXED at suspicion start: `minWindowMs` = base `suspectTimeout`, `maxWindowMs` =
    /// base × the local LHM multiplier at that moment. `confirmers` is the deduped set of
    /// accuser NodeIds: this node once its own probe failed, and every other node whose own probe failed, as named
    /// by the gossip ([`SwimMessage.MembershipUpdate#accuser`]), whoever relayed it. It is empty while only a
    /// transport hint, or gossip that names nobody, speaks against the suspect (#4798). The first accuser does NOT
    /// count as a confirmation — C = `confirmers.size() - 1`, memberlist-style. `heldReported`: the operator
    /// was told that the verdict is held for want of evidence. `expectedConfirmers`
    /// is K, fixed at creation as `max(1, min(config.dogpileExpectedConfirmers(),
    /// trackedMembers - 1))`.
    private record Suspicion(long startedAtMs,
                             long minWindowMs,
                             long maxWindowMs,
                             int expectedConfirmers,
                             Set<NodeId> confirmers,
                             AtomicBoolean heldReported) {}

    /// The suspicions that made their peer unreachable for this node at the last tick ([#isUnreachableForMe]).
    /// Replaced whole, only by [#publishUnreachableForMe].
    private volatile Map<NodeId, Suspicion> unreachableForMe = Map.of();

    /// Death-record for a PROVEN-HEALTHY id that died and was cleaned up. `incarnation`
    /// is the incarnation at which the id was tombstoned; a strictly-higher incoming
    /// incarnation supersedes it. `createdAtMs` bounds map growth via the TTL sweep.
    private record Tombstone(long incarnation, long createdAtMs) {}

    /// What a node alone in the cluster needs to ask a seed for the view again (#3028 D4b): the identity of
    /// [#announceJoin]. The seed addresses are [#seedAddresses].
    private record AnnounceIdentity(NodeInfo self, String clusterName) {}

    /// A [#deathRecords] entry: the FAULTY incarnation and the non-zero boot token snapshotted at the FAULTY edge.
    /// `createdAtMs` orders eviction at the cap.
    private record DeathRecord(long incarnation, long bootToken, long createdAtMs) {
        /// A claim token of `0` is unknown (third-party gossip, a stray Ack), never different, so only the
        /// incarnation is compared; a non-zero token equal to the record's is the same process. A non-zero claim
        /// token that differs is another process and is not covered.
        boolean covers(long claimToken) {
            return claimToken == 0L || claimToken == bootToken;
        }

        /// A stale aliveness claim of the recorded process itself: its own token (never `0`, unlike [#covers]) at an
        /// incarnation the record does not lose to. Only such a claim earns a death notice (#3028 design §3.2).
        boolean answersWithNotice(long claimIncarnation, long claimToken) {
            return claimToken == bootToken && claimIncarnation <= incarnation;
        }
    }

    /// An ANNOUNCE held until its source address answers a probe.
    private record AddressCandidate(Announce announce, InetSocketAddress source, long issuedAt) {
        NodeId member() {
            return announce.nodeInfo()
                           .id();
        }
    }

    /// Package-private so the test protocol factory (in the test sources) can inject the executor (#3568): the one
    /// construction seam, the production factory passes the default executor.
    SwimProtocol(SwimConfig config,
                 SwimTransport transport,
                 SwimMembershipListener listener,
                 NodeId selfId,
                 InetSocketAddress selfAddress,
                 BooleanSupplier isBooting,
                 Predicate<NodeId> transportConnected,
                 SerialExecutor stateExecutor) {
        this(config,
             transport,
             listener,
             selfId,
             selfAddress,
             isBooting,
             transportConnected,
             stateExecutor,
             OwnerLifetime::ownerLifetime,
             TimeSource.system());
    }

    /// The scheduling seam, injected as the lifetime source (#3754): production passes the shared default, a test passes
    /// a supplier of lifetimes over a fake scheduler. `timeSource` is the time seam (#4559): production passes
    /// [TimeSource#system], a test passes one it advances by hand.
    SwimProtocol(SwimConfig config,
                 SwimTransport transport,
                 SwimMembershipListener listener,
                 NodeId selfId,
                 InetSocketAddress selfAddress,
                 BooleanSupplier isBooting,
                 Predicate<NodeId> transportConnected,
                 SerialExecutor stateExecutor,
                 Supplier<OwnerLifetime> lifetimes,
                 TimeSource timeSource) {
        this.timeSource = timeSource;
        var constructedAt = nowMs();

        this.lastInboundReachabilityAt = new AtomicLong(constructedAt);
        this.lastAtRiskBumpAt = new AtomicLong(constructedAt);
        this.appGossipWindowStartMs = new AtomicLong(constructedAt - APP_GOSSIP_WINDOW_MS);
        this.lifetimes = lifetimes;
        this.lifetime = new AtomicReference<>(lifetimes.get());
        this.stateExecutor = stateExecutor;
        this.config = config;
        this.transport = transport;
        this.listener = listener;
        this.selfId = selfId;
        this.selfAddress = selfAddress;
        this.piggybackBuffer = PiggybackBuffer.piggybackBuffer(config.maxPiggyback());
        this.piggybackBudgetBytes = PiggybackBuffer.piggybackBudgetFor(selfId);
        this.isBooting = isBooting;
        this.transportConnected = transportConnected;
        bootTokens.onRetired(this::onRetired);
    }

    /// Factory creating a SWIM protocol instance.
    /// Result wrapper retained for flatMap(SwimProtocol::start) composition.
    /// Backwards-compatible overload — preserves legacy per-peer `everSeenHealthy`
    /// cold-boot suppression for callers (notably tests) that do not wire a phase
    /// supplier.
    public static Result<SwimProtocol> swimProtocol(SwimConfig config,
                                                    SwimTransport transport,
                                                    SwimMembershipListener listener,
                                                    NodeId selfId,
                                                    InetSocketAddress selfAddress) {
        return swimProtocol(config, transport, listener, selfId, selfAddress, () -> true);
    }

    /// Phase-aware factory. `isBooting` is consulted in [#emitFaultyOrUnknown]: when
    /// the supplier returns `false` (cluster has reached NORMAL phase), the per-peer
    /// `everSeenHealthy` cold-boot gate is bypassed and `FaultyObserved` is emitted
    /// regardless. See audit Step 6 (2026-05-07). No transport-connectivity veto
    /// (`id -> false` — never veto), byte-identical to the pre-veto behavior; use the
    /// [#swimProtocol(SwimConfig,SwimTransport,SwimMembershipListener,NodeId,InetSocketAddress,BooleanSupplier,Predicate)]
    /// overload to wire one.
    public static Result<SwimProtocol> swimProtocol(SwimConfig config,
                                                    SwimTransport transport,
                                                    SwimMembershipListener listener,
                                                    NodeId selfId,
                                                    InetSocketAddress selfAddress,
                                                    BooleanSupplier isBooting) {
        return swimProtocol(config, transport, listener, selfId, selfAddress, isBooting, id -> false);
    }

    /// Full factory (gate RCA fix, 2026-06-11): phase supplier AND the
    /// transport-connectivity veto for the never-HEALTHY join-grace bypass (see the
    /// [#transportConnected] field doc). Production wiring supplies the QUIC network's
    /// live `connectedPeers()` view so a busy-but-alive joiner (open transport link,
    /// first probe-ack starved by the boot deploy-storm) is deferred instead of
    /// false-killed at grace expiry.
    public static Result<SwimProtocol> swimProtocol(SwimConfig config,
                                                    SwimTransport transport,
                                                    SwimMembershipListener listener,
                                                    NodeId selfId,
                                                    InetSocketAddress selfAddress,
                                                    BooleanSupplier isBooting,
                                                    Predicate<NodeId> transportConnected) {
        return Result.success(new SwimProtocol(config,
                                               transport,
                                               listener,
                                               selfId,
                                               selfAddress,
                                               isBooting,
                                               transportConnected,
                                               SerialExecutor.serialExecutor()));
    }

    /// Start the protocol: begin periodic probing on a lifetime that [#stop] ends.
    /// First tick delayed by startupDelay to allow all TCP connections to establish after quorum.
    ///
    /// #3754: a restart begins with no pending probe of the previous lifetime. The enforcer is this method: once the
    /// new activation is armed it queues [#sweepEndedLifetimeProbes] on the state executor. It is queued AFTER the
    /// lifecycle lock is released, because the executor of a quiescing test protocol waits for quiet and a drainer
    /// blocked on that lock would never let it; the sweep is still race-free there, since each pending probe names the
    /// lifetime that sent it and only an ended one is removed, so a probe of the new lifetime is never touched.
    public Result<SwimProtocol> start() {
        return arm().onSuccess(_ -> stateExecutor.execute(this::sweepEndedLifetimeProbes));
    }

    private Result<SwimProtocol> arm() {
        synchronized (lifecycleLock) {
            if (tickFuture.get().isPresent()) {
                return SwimError.General.PROTOCOL_ALREADY_RUNNING.result();
            }
            // #501, #3754: a restarted protocol may announce again; the lifetime is per stop/start cycle.
            var active = activeLifetime();
            // Light jitter (±20%) on the startup offset only — period is intentionally fixed to keep
            // failure-detection latency predictable. The jitter de-syncs simultaneous starts after a
            // shared quorum-formation event so probe traffic is not thundering-herd.
            var jitteredStartupMs = JitterUtil.applyJitter(config.startupDelay().millis(),
                                                           JitterUtil.LIGHT_MIN_FACTOR,
                                                           JitterUtil.LIGHT_MAX_FACTOR);
            var startup = TimeSpan.timeSpan(jitteredStartupMs).millis();

            tickFuture.set(option(active.scheduleAtFixedRate(this::dispatchTick, startup, config.period())));
            LOG.info("SWIM protocol started for node {} (first probe in {}ms; jittered from base {}ms)",
                     selfId.id(),
                     jitteredStartupMs,
                     config.startupDelay().millis());

            return Result.success(this);
        }
    }

    /// Stop the protocol.
    public Result<SwimProtocol> stop() {
        synchronized (lifecycleLock) {
            // #501, #3754: the lifetime ends BEFORE the running-check, or a protocol whose tick was never armed
            // (announceJoin without start(), or a join that raced a stop) returns PROTOCOL_NOT_RUNNING while its
            // announce loop runs on to the 60-attempt cap: 30 s of ANNOUNCE from a stopped node. Ending it cancels the
            // probe tick, every probe timeout, every seed ANNOUNCE and the announce loop alike.
            lifetime.get().end();
            if (!tickFuture.get().isPresent()) {
                return SwimError.General.PROTOCOL_NOT_RUNNING.result();
            }

            tickFuture.set(none());
            LOG.info("SWIM protocol stopped for node {}", selfId.id());

            return Result.success(this);
        }
    }

    /// Drop every pending probe sent under a lifetime that has ended. Its timeout was cancelled (or refused) by the end,
    /// so nothing else removes it, and [#noPendingProbeOf] would read it as a live probe of the peer and gate
    /// [#probeFlooredSuspect] for the whole new activation. Relay entries are not swept: they gate nothing and age out in
    /// [#expireSuspectMembers].
    private void sweepEndedLifetimeProbes() {
        requireConfined("sweepEndedLifetimeProbes");
        pendingProbes.values().removeIf(probe -> probe.lifetime()
                                                      .isEnded());
    }

    /// The live lifetime of this activation: the current one, or a fresh one when [#stop] ended it. Called with
    /// [#lifecycleLock] held, the only writer of the field.
    private OwnerLifetime activeLifetime() {
        return lifetime.updateAndGet(current -> current.isEnded()
                                                ? lifetimes.get()
                                                : current);
    }

    /// Add a seed member to the membership list.
    ///
    /// Resurrection guard (#231): a channel re-seed is NOT proof of reachability, so the
    /// member is introduced in the LOCAL-ONLY `OBSERVED` birth state (#336/#241) — known and
    /// probe-eligible, but NOT alive and NOT death-timer-armed. No suspicion is armed at birth
    /// (the prior born-SUSPECT-with-armed-timer evicted live joiners before the leader's probe
    /// could confirm them), and OBSERVED is never disseminated (no `addMemberUpdate`). The next
    /// tick probes it ([#isProbable] is true for OBSERVED); a real probe-ack (or a gossiped Alive)
    /// promotes it to ALIVE/HEALTHY, while a sustained probe-timeout past the join deadline
    /// escalates it to SUSPECT ([#markSuspect]). OBSERVED does NOT set `everSeenHealthy`
    /// and does NOT emit `HealthyObserved`, so a previously-dead id re-seeded onto the channel is
    /// never re-admitted as HEALTHY off a bare add.
    ///
    /// Cold-start is preserved: `notifyMemberJoined` (and its `MemberDiscovered` observation that
    /// feeds the QUIC dial set) still fires, and the first-sighting stamp lets the join-deadline
    /// escalation run if the seed never acks.
    @Contract
    public void addSeedMember(NodeId nodeId, InetSocketAddress address) {
        stateExecutor.execute(() -> seedMember(nodeId, address));
    }

    private void seedMember(NodeId nodeId, InetSocketAddress address) {
        requireConfined("seedMember");
        if (!inMembershipScope(nodeId) || selfId.equals(nodeId)) {
            return;
        }

        seedAddresses.add(address);
        // Mirror the ANNOUNCE guard (`if (!members.containsKey(...))`): only introduce
        // an UNKNOWN id. A re-seed of a member already tracked (notably a SUSPECT victim
        // whose suspect-window is counting down to FAULTY) must be a no-op — otherwise
        // each channel reconnect re-stamps the suspicion start, perpetually deferring the
        // FAULTY transition so `NODE_FAILED` never fires (#231 lingering-victim).
        if (members.containsKey(nodeId)) {
            return;
        }
        // Tombstone refusal (#231 oscillation): a bare channel re-seed is NOT proof the
        // node is alive — it carries no incarnation, so treat it as incarnation 0. A
        // dead-and-cleaned id that is still tombstoned must not be re-introduced as
        // OBSERVED (which would restart the SUSPECT<->FAULTY oscillation once it escalates).
        // A genuine rejoin arrives via self-ANNOUNCE (`handleAnnounce`), which clears the
        // tombstone.
        if (isTombstoned(nodeId, 0L) || isRetired(nodeId)) {
            return;
        }

        var member = SwimMember.swimMember(nodeId, MemberState.OBSERVED, 0, address);

        if (!storeScopedMember(nodeId, member)) {
            return;
        }

        memberFirstSeenAt.putIfAbsent(nodeId, nowMs());
        notifyMemberJoined(member);
    }

    /// Return an unmodifiable snapshot of the current membership.
    public Map<NodeId, SwimMember> members() {
        return Collections.unmodifiableMap(members);
    }

    /// Register a push-channel listener for [`SwimObservation`] edge transitions.
    /// Listeners are invoked once per actual edge — same-state re-emission is
    /// suppressed (P5 idempotent edge transitions, spec §4.2).
    @Contract
    public void addObservationListener(Consumer<SwimObservation> listener) {
        observationListeners.add(listener);
    }

    /// Register an emitter for the cluster-wide
    /// `org.pragmatica.consensus.topology.TransportObservation` stream. Invoked from
    /// [#emitFaultyOrUnknown] when SWIM transitions a peer to FAULTY (paired with the
    /// SWIM-internal `SwimObservation.FaultyObserved` delivered to `observationListeners`).
    /// Wired by the Aether node assembly to the cluster `MessageRouter`.
    @Contract
    public void addTransportObservationEmitter(TransportObservationEmitter emitter) {
        transportObservationEmitters.add(emitter);
    }

    /// Pull-channel current per-peer health. Snapshot semantics — modifications
    /// to SWIM state after this call are not reflected in the returned view.
    public HealthSnapshot currentHealth() {
        var view = new HashMap<NodeId, SwimHealth>();

        members.forEach((id, member) -> view.put(id, classify(id, member)));

        return HealthSnapshot.healthSnapshot(view);
    }

    /// Record a transport-level hint from Layer 0 (QUIC) or ClusterSync. Advisory only —
    /// SWIM remains authoritative and is the sole authority on liveness/recovery.
    /// `PeerUnreachable` (a) shortens this peer's suspect window to the
    /// [`#TRANSPORT_HINT_SUSPECT_FLOOR_MS`] floor once two nodes accuse it (#4798) and (b) initiates ALIVE->SUSPECT for a
    /// currently-ALIVE, ever-healthy peer (see [#applyUnreachableHint]). `PeerReachable`
    /// retracts the transport's own `LINK_LOST` hint while the link is connected
    /// ([#retractLinkLostHint]); `PeerResponsive` retracts ClusterSync's own `PEER_UNRESPONSIVE`
    /// hint on a pong ([#retractPeerUnresponsiveHint]). Neither touches SWIM state — SWIM
    /// gossip/probe-ack is the sole authority on liveness and recovery. Transport may
    /// accelerate DEATH suspicion, never report life: a peer driven SUSPECT this way still
    /// returns to ALIVE only if it refutes within the window.
    @Contract
    public void recordTransportHint(NodeId peer, TransportObservation hint) {
        stateExecutor.execute(() -> applyTransportHint(peer, hint));
    }

    private void applyTransportHint(NodeId peer, TransportObservation hint) {
        if (!inMembershipScope(peer) || selfId.equals(peer)) {
            return;
        }

        switch (hint) {
            case TransportObservation.PeerReachable _ -> applyReachableHint(peer);
            case TransportObservation.PeerResponsive _ -> retractPeerUnresponsiveHint(peer);
            case TransportObservation.PeerUnreachable unreachable -> applyUnreachableHint(peer, unreachable.origin());
            case TransportObservation.IdentityRefuted refuted -> applyIdentityRefutation(peer, refuted.claimant());
        }
    }

    /// A link to `peer` was established under its verified identity: retract the transport's own
    /// `LINK_LOST` hint ([#retractLinkLostHint]) and any identity refutation (#1830) — the identity
    /// answered, so the refutation no longer describes it.
    private void applyReachableHint(NodeId peer) {
        requireConfined("applyReachableHint");
        retractLinkLostHint(peer);
        refutedIdentities.remove(peer);
    }

    /// Apply a transport `IdentityRefuted` observation (#1830): a dial to `peer`'s address was answered
    /// by `claimant`. Only `peer` is refuted — `claimant` is a live node at that address and is never
    /// touched. The refutation lifts the cold-boot suppression for `peer` (which only ever shields a
    /// never-HEALTHY peer), and a FAULTY edge already suppressed is replayed now rather than at window
    /// close. The transport reports every refuted dial, so only a new refutation is a WARN; a repeat is a DEBUG (#1749).
    private void applyIdentityRefutation(NodeId peer, NodeId claimant) {
        requireConfined("applyIdentityRefutation");
        LOG.atLevel(refutedIdentities.add(peer)
                    ? Level.WARN
                    : Level.DEBUG).log("SWIM identity refutation (#1830): a dial to peer {} was answered by {} — a never-HEALTHY {} is no longer cold-boot suppressed",
                                       peer.id(),
                                       claimant.id(),
                                       peer.id());
        reevaluateSuppressedFaulty(peer);
        replaySweptDeath(peer);
    }

    /// Retract a `LINK_LOST` hint for `peer` when the transport reports the link re-established
    /// (#1061). The hint described the link that was lost; a completed handshake disproves it
    /// for the link that now exists. Retracted only while [#transportConnected] reports the link
    /// CONNECTED at this moment (#1061 R-d): a `PeerReachable` delivered late, after a newer
    /// eviction of the replacement link, must not erase that eviction's current hint. This is
    /// not reporting life: the member's SWIM state and suspicion clock are untouched, and only a
    /// probe-ack or a higher-incarnation ALIVE ends the suspicion. A `PEER_UNRESPONSIVE` hint is
    /// kept, since a reconnect says nothing about a peer that is connected but silent.
    private void retractLinkLostHint(NodeId peer) {
        option(transportHints.get(peer)).filter(state -> isRetractableLinkLoss(peer, state))
              .onPresent(_ -> clearLinkLostFlag(peer));
    }

    private boolean isRetractableLinkLoss(NodeId peer, TransportHintState state) {
        return state.linkLost() && transportConnected.test(peer);
    }

    private void clearLinkLostFlag(NodeId peer) {
        requireConfined("clearLinkLostFlag");
        transportHints.computeIfPresent(peer, SwimProtocol::withoutLinkLost);
        LOG.info("SWIM transport hint: link to {} re-established — LINK_LOST death hint retracted "
                + "(SWIM state unchanged); effective suspect window now {}ms",
                 peer.id(),
                 effectiveSuspicionWindowMs(peer,
                                            config.suspectTimeout().millis()));
    }

    @NullReturn
    private static TransportHintState withoutLinkLost(NodeId peer, TransportHintState state) {
        return state.peerUnresponsive()
               ? TransportHintState.transportHintState(TransportObservation.HintOrigin.PEER_UNRESPONSIVE)
               : null;
    }

    /// Retract a `PEER_UNRESPONSIVE` hint for `peer` when ClusterSync receives a pong from it
    /// (#1061 R-b). The hint was ClusterSync's evidence that the peer stopped answering its
    /// liveness exchange; a pong is contrary evidence of the same kind, so ClusterSync withdraws
    /// it. This is not reporting life: the member's SWIM state and suspicion clock are untouched,
    /// and the suspicion runs on its unfloored window unless another current hint applies. A
    /// `LINK_LOST` hint is kept — a pong over some link says nothing about a link that is down.
    private void retractPeerUnresponsiveHint(NodeId peer) {
        option(transportHints.get(peer)).filter(TransportHintState::peerUnresponsive)
              .onPresent(_ -> clearPeerUnresponsiveFlag(peer));
    }

    private void clearPeerUnresponsiveFlag(NodeId peer) {
        requireConfined("clearPeerUnresponsiveFlag");
        transportHints.computeIfPresent(peer, SwimProtocol::withoutPeerUnresponsive);
        LOG.info("SWIM transport hint: pong received from {} — PEER_UNRESPONSIVE death hint retracted "
                + "(SWIM state unchanged); effective suspect window now {}ms",
                 peer.id(),
                 effectiveSuspicionWindowMs(peer,
                                            config.suspectTimeout().millis()));
    }

    @NullReturn
    private static TransportHintState withoutPeerUnresponsive(NodeId peer, TransportHintState state) {
        return state.linkLost()
               ? state.withoutUnresponsive()
               : null;
    }

    /// What a sign of life of `peer` leaves of its hint (#4798): "link lost" is a fact about the link, so it stays while
    /// the link is down, marked as answered; everything else goes.
    private void answerTransportHint(NodeId peer) {
        requireConfined("answerTransportHint");
        var linkDown = !transportConnected.test(peer);

        transportHints.computeIfPresent(peer, (_, state) -> afterSignOfLife(state, linkDown));
    }

    @NullReturn
    private static TransportHintState afterSignOfLife(TransportHintState state, boolean linkDown) {
        return state.linkLost() && linkDown
               ? state.answered()
               : null;
    }

    /// Apply a transport `PeerUnreachable` hint. Two effects, both death-only (transport
    /// may report death, never life — the [#transportHints] field invariant is preserved):
    ///
    /// 1. Record the per-peer hint, tagged with its `origin`, so the suspect-window evaluation
    ///    ([#expiryWindowMs]) is floored to [`#TRANSPORT_HINT_SUSPECT_FLOOR_MS`] while the hint is
    ///    current and unanswered ([#hasShorteningTransportHint]) and two nodes accuse the peer. The hint itself
    ///    accuses nobody (#4798).
    /// 2. INITIATE suspicion NOW for a peer we have positive prior-liveness evidence on —
    ///    `everSeenHealthy` AND currently `ALIVE` ([#initiateTransportDrivenSuspicion]). The
    ///    high-confidence transport death signal (a previously-CONNECTED QUIC peer gone
    ///    silent) no longer merely biases a timer that may never start; it drives the same
    ///    ALIVE->SUSPECT transition SWIM's own probe-timeout uses ([#markSuspect]), so the
    ///    clock runs from now on and the peer expires to FAULTY within the ~3s floor once a second
    ///    node accuses it, unless it refutes (probe-ack / higher-incarnation Announce). Without this,
    ///    detection waited for SWIM's CPU-load-delayed probe cycle to independently enter
    ///    SUSPECT (>60s under churn, #94).
    ///
    /// The order matters: the bias (1) is recorded BEFORE suspicion is initiated (2) so
    /// [#beginSuspicion]'s window honors the floor from the first tick.
    private void applyUnreachableHint(NodeId peer, TransportObservation.HintOrigin origin) {
        requireConfined("applyUnreachableHint");
        transportHints.merge(peer, TransportHintState.transportHintState(origin), TransportHintState::combine);
        LOG.debug("SWIM transport hint: peer {} reported unreachable (origin {}); suspect window biased to {}ms floor while current",
                  peer.id(),
                  origin,
                  TRANSPORT_HINT_SUSPECT_FLOOR_MS);
        initiateTransportDrivenSuspicion(peer);
        probeFlooredSuspect(peer);
    }

    /// #2724: probe a hint-floored suspect now. The floor ([`#TRANSPORT_HINT_SUSPECT_FLOOR_MS`])
    /// is shorter than one round-robin interval ((N-1) x period), and the tick expires suspicions
    /// before it probes, so a hint landing just after the peer's probe would expire to FAULTY
    /// before the peer is probed again: a death verdict with no probe after the hint. A live
    /// peer's verified Ack to this probe ends the suspicion (probe-ack stays the sole ALIVE
    /// authority; the hint only schedules the probe). A dead peer's probe cycle (direct, then
    /// indirect: 2 x probeTimeout) times out inside the floor, so its verdict time is unchanged.
    /// Skipped while a probe of the peer is already pending, so repeated hints do not stack
    /// probes (or their Lifeguard LHM increments on timeout).
    private void probeFlooredSuspect(NodeId peer) {
        option(members.get(peer)).filter(member -> member.state() == MemberState.SUSPECT)
              .filter(_ -> hasShorteningTransportHint(peer))
              .filter(_ -> noPendingProbeOf(peer))
              .onPresent(member -> probeTarget(member,
                                               lifetime.get()));
    }

    private boolean noPendingProbeOf(NodeId peer) {
        return pendingProbes.values()
                            .stream()
                            .noneMatch(probe -> probe.targetId()
                                                     .equals(peer));
    }

    /// Initiate ALIVE->SUSPECT for `peer` on a transport `PeerUnreachable` hint, gated
    /// strictly on positive prior-liveness evidence: the peer must be currently tracked,
    /// have been observed HEALTHY at least once (`everSeenHealthy`), and be currently
    /// `ALIVE`. Reuses [#markSuspect] — the EXACT probe-timeout SUSPECT path — which
    /// itself re-filters on `state() == ALIVE`, so the transition is idempotent: an
    /// already-SUSPECT or FAULTY peer's suspicion clock is NEVER restarted, and there is
    /// no double-suspicion. A never-seen-healthy or UNKNOWN peer is NOT suspected (a
    /// never-connected node must not be false-killed); a tombstoned/removed id is not
    /// tracked as ALIVE here, so it is never resurrected to SUSPECT.
    private void initiateTransportDrivenSuspicion(NodeId peer) {
        if (!everSeenHealthy.contains(peer)) {
            return;
        }

        markSuspect(peer, none());
    }

    private SwimHealth classify(NodeId peer, SwimMember member) {
        if (!everSeenHealthy.contains(peer) && member.state() != MemberState.ALIVE) {
            return SwimHealth.UNKNOWN;
        }

        return switch (member.state()) {
            case ALIVE -> SwimHealth.HEALTHY;
            case SUSPECT -> SwimHealth.SUSPECTED;
            case FAULTY -> SwimHealth.FAULTY;
            // OBSERVED is a never-confirmed local birth state — it has not been observed
            // HEALTHY, so the early return above already classifies it UNKNOWN; this arm
            // keeps the switch exhaustive.
            case OBSERVED -> SwimHealth.UNKNOWN;
            // #964: a member state this node cannot name classifies as UNKNOWN health -- never
            // HEALTHY (which would keep a member the peer may have condemned) and never FAULTY
            // (which would condemn one on evidence this node cannot read).
            case UNKNOWN -> SwimHealth.UNKNOWN;
        };
    }

    // -- SwimMessageHandler --
    /// Dispatches onto [#stateExecutor] (#3529): handling runs serially with the tick and every other mutation.
    /// Uncontended, it runs on the calling thread before this returns; contended, the running drainer runs it.
    @Override
    @Contract
    public void onMessage(InetSocketAddress sender, SwimMessage message) {
        stateExecutor.execute(() -> handleMessage(sender, message));
    }

    private void handleMessage(InetSocketAddress sender, SwimMessage message) {
        LOG.trace("SWIM recv from {}: {}",
                  sender,
                  message.getClass().getSimpleName());
        switch (message) {
            case Ping ping -> handlePing(sender, ping);
            case Ack ack -> handleAck(sender, ack);
            case PingReq pingReq -> handlePingReq(sender, pingReq);
            case Announce announce -> handleAnnounce(sender, announce);
            case WhoAmI w -> handleWhoAmI(sender, w);
            case WhoAmIReply r -> handleWhoAmIReply(r);
            case IdentityRefused refused -> handleIdentityRefused(refused);
            case AppGossip gossip -> handleAppGossip(gossip);
        }
    }

    /// Registers `handler` on `channel`, replacing whatever was there. Takes effect from the next probe round.
    public Unit registerGossipChannel(int channel, GossipChannel handler) {
        gossipChannels.put(channel, handler);

        return Unit.unit();
    }

    /// What application gossip has done since this protocol was created: datagrams sent, delivered to a
    /// channel, and dropped (oversize payload, unknown sender or channel, over the rate).
    public AppGossipStats appGossipStats() {
        return AppGossipStats.appGossipStats(appGossipSent.get(), appGossipReceived.get(), appGossipDropped.get());
    }

    public record AppGossipStats(long sent, long received, long dropped) {
        public static AppGossipStats appGossipStats(long sent, long received, long dropped) {
            return new AppGossipStats(sent, received, dropped);
        }
    }

    private void handleAppGossip(AppGossip gossip) {
        requireConfined("handleAppGossip");
        if (isAcceptableAppGossip(gossip)) {
            appGossipReceived.incrementAndGet();
            gossipChannels.get(gossip.channel()).incoming(gossip.from(), gossip.payload());
        } else {
            appGossipDropped.incrementAndGet();
        }
    }

    /// `members` holds only in-scope nodes ([#storeScopedMember]), so membership is the whole sender check. The
    /// rate budget is spent last, so a datagram that would be dropped anyway -- unknown channel, a sender that is
    /// not a member -- cannot use it up.
    private boolean isAcceptableAppGossip(AppGossip gossip) {
        return gossipChannels.containsKey(gossip.channel())
               && members.containsKey(gossip.from())
               && withinAppGossipRate();
    }

    /// Now, in milliseconds of [#timeSource]. Only the difference of two readings means anything: the origin is arbitrary and
    /// may be negative, so `0` is not "long ago" and a stamp is seeded from here.
    private long nowMs() {
        return TimeUnit.NANOSECONDS.toMillis(timeSource.nanoTime());
    }

    private boolean withinAppGossipRate() {
        requireConfined("withinAppGossipRate");
        var now = nowMs();
        var windowStart = appGossipWindowStartMs.get();

        if (now - windowStart >= APP_GOSSIP_WINDOW_MS && appGossipWindowStartMs.compareAndSet(windowStart, now)) {
            appGossipInWindow.set(0);
        }

        return appGossipInWindow.incrementAndGet() <= APP_GOSSIP_MAX_PER_WINDOW;
    }

    /// A peer refused THIS process's ANNOUNCE: our NodeId belongs to a retired or different process
    /// (terminal removal). Hand it to the shared registry, whose self-refusal listener makes the node
    /// log ERROR and exit. A refusal about some other NodeId is not ours and is ignored.
    private void handleIdentityRefused(IdentityRefused refused) {
        if (!selfId.equals(refused.refused())) {
            return;
        }

        LOG.error("SWIM: peer {} refused this process's identity {}: {}",
                  refused.from().id(),
                  selfId.id(),
                  refused.reason());
        bootTokens.selfRefused(refused.reason());
    }

    // -- Internal tick --
    private void dispatchTick(OwnerLifetime lt) {
        stateExecutor.execute(() -> tick(lt));
    }

    // #3754: a tick dispatched before the stop runs here after it; the check on the executor is the second read of the
    // lifetime, immediately before every effect of the round (wire probes, suspicion events, gossip). The round runs as one
    // task on the serial executor, so nothing but the stop's own flag write can interleave with it.
    private void tick(OwnerLifetime lt) {
        if (lt.isEnded()) {
            return;
        }

        pruneMembershipScope();
        sweepAddressCandidates();
        refreshSelfAlive();
        expireSuspectMembers();
        reevaluateColdBootSuppressedFaulty();
        reevaluateTransportVetoedFaulty();
        cleanupFaultyMembers();
        probeRound(lt);
        sendAppGossip();
    }

    /// One probe per round: the least-recently-probed probable member, or, with none and the self-isolation latch set,
    /// one isolation ping ([#probeWhileIsolated]).
    private void probeRound(OwnerLifetime lt) {
        selectNextProbeTarget().onPresent(target -> probeTarget(target, lt)).onEmpty(() -> probeWhileIsolated(lt));
    }

    /// #3028 design §3.4 (S1) `[guess: design rule]`: a latched node probes nobody ([#isProbable] excludes FAULTY), so
    /// it sends one Ping per round to one FAULTY peer it still holds, least-recently-probed first (round-robin). A peer
    /// that holds this node dead answers with its death notice, which this node refutes; the peer then re-admits it,
    /// and the peer's own refuted claim re-admits the peer here, which clears the latch (a verified Ack alone does not
    /// while this node's death record for the peer refuses it). Peers already swept from the member map are not
    /// reached here ([#announceWhileAlone], D4b, covers them).
    private void probeWhileIsolated(OwnerLifetime lt) {
        if (!selfIsolated) {
            return;
        }

        selectIsolationProbeTarget().onPresent(this::sendIsolationPing).onEmpty(() -> announceWhileAlone(lt));
    }

    /// #3028 D4b: a latched node whose member map is empty (every peer swept) has no peer left to ping, so it asks ONE
    /// seed for the view again, after a random delay below one protocol period (`[guess: design rule]`: spreads
    /// simultaneous recoveries). The reply is merged like the join ANNOUNCE's. No retry state: the next round repeats
    /// while the node stays alone.
    private void announceWhileAlone(OwnerLifetime lt) {
        if (!members.isEmpty()) {
            return;
        }

        announceIdentity.onPresent(target -> scheduleSeedAnnounce(lt, target));
    }

    private void scheduleSeedAnnounce(OwnerLifetime lt, AnnounceIdentity target) {
        var seeds = List.copyOf(seedAddresses);

        if (seeds.isEmpty()) {
            return;
        }

        var seed = seeds.get(ThreadLocalRandom.current().nextInt(seeds.size()));
        var delayMs = ThreadLocalRandom.current().nextLong(Math.max(1L,
                                                                    config.period().millis()));

        lt.schedule(_ -> sendSeedAnnounce(target, seed),
                    TimeSpan.timeSpan(delayMs).millis());
    }

    // No second lifetime check: the body's first statement is the send, so the wrapper's own read of the lifetime is the
    // only window there is (#3754, no in-flight stretch for a check to narrow).
    private void sendSeedAnnounce(AnnounceIdentity target, InetSocketAddress seed) {
        transport.send(seed,
                       Announce.announce(target.self(), target.clusterName(), selfIncarnation.get(), selfBootToken.get()));
    }

    private Option<SwimMember> selectIsolationProbeTarget() {
        return Option.from(members.values()
                                  .stream()
                                  .filter(member -> member.state() == MemberState.FAULTY)
                                  .min(Comparator.comparingLong(this::lastProbedAtOf).thenComparing(member -> member.nodeId()
                                                                                                                    .id())));
    }

    /// The piggyback leads with this node's identity entry ([#ackPiggyback]), so the self-`Alive` claim a peer's death
    /// notice answers is always present, whatever the gossip buffer holds. No pending probe is registered (D4): a lost isolation ping is the expected outcome while isolated, so its
    /// timeout must neither raise the LHM score nor send PingReqs nor suspect the peer. Design-out: the send failure
    /// is absorbed at debug level because the next round retries another peer.
    private void sendIsolationPing(SwimMember target) {
        requireConfined("sendIsolationPing");
        var ping = Ping.ping(selfId, sequenceCounter.incrementAndGet(), ackPiggyback(0));

        lastProbedAt.put(target.nodeId(), probeOrdinal.incrementAndGet());
        transport.send(target.address(),
                       ping)
                 .onFailure(cause -> LOG.debug("SWIM isolation ping to {} failed: {}",
                                               target.nodeId().id(),
                                               cause.message()));
    }

    /// Once per probe round: each registered channel's payload goes to ONE random ALIVE member, in a datagram of its own.
    /// Not the probe target, which is chosen by least-recently-probed order: the choice here must not follow that
    /// order, or the same pair of nodes would keep exchanging payloads.
    @Contract
    void sendAppGossip() {
        requireConfined("sendAppGossip");
        randomAliveMember().onPresent(peer -> gossipChannels.forEach((channel, handler) -> offerAppGossip(peer,
                                                                                                          channel,
                                                                                                          handler)));
    }

    private Option<SwimMember> randomAliveMember() {
        var alive = members.values().stream().filter(member -> member.state() == MemberState.ALIVE).toList();

        return alive.isEmpty()
               ? none()
               : option(alive.get(ThreadLocalRandom.current().nextInt(alive.size())));
    }

    private void offerAppGossip(SwimMember peer, int channel, GossipChannel handler) {
        handler.outgoing(piggybackBudgetBytes).onPresent(payload -> sendAppGossip(peer, channel, payload));
    }

    /// A payload longer than the budget it was offered is a channel defect, not a reason to send a datagram that
    /// may not fit: it is dropped and counted. FER: a datagram that fails to send is absorbed (logged at debug) --
    /// application gossip is best effort, and the next probe round sends a fresh payload.
    private void sendAppGossip(SwimMember peer, int channel, byte[] payload) {
        requireConfined("sendAppGossip");
        if (payload.length > piggybackBudgetBytes) {
            appGossipDropped.incrementAndGet();
            LOG.debug("SWIM app gossip on channel {} dropped: {} bytes exceed the {} byte budget",
                      channel,
                      payload.length,
                      piggybackBudgetBytes);

            return;
        }

        appGossipSent.incrementAndGet();
        transport.send(peer.address(),
                       AppGossip.appGossip(selfId, channel, payload))
                 .onFailure(cause -> LOG.debug("SWIM app gossip to {} failed: {}",
                                               peer.nodeId().id(),
                                               cause.message()));
    }

    /// Proactively disseminate this node's own latest `Alive(selfId, selfIncarnation)`
    /// once per probe round (canonical SWIM self-dissemination). This propagates
    /// liveness BEFORE a remote suspect window can expire, rather than only reacting
    /// to an inbound suspicion in [#handleSelfUpdate] — closing the window in which a
    /// live-but-temporarily-silent node is driven SUSPECT->FAULTY under loss/churn.
    ///
    /// Injected at the probe tick (NOT per outgoing message): `PiggybackBuffer` does
    /// not dedup by nodeId, so a per-message add would accumulate. One add per round
    /// rides the next probe/ack/relay via the shared buffer and is bounded by the
    /// buffer's dissemination-count eviction; each round's entry supersedes the prior
    /// by carrying the same-or-higher incarnation.
    ///
    /// Suppressed while `selfIncarnation == 0` (pre-announce) so a bogus incarnation-0
    /// self is never advertised.
    @Contract
    private void refreshSelfAlive() {
        var incarnation = selfIncarnation.get();

        if (incarnation == 0) {
            return;
        }

        addMemberUpdate(MembershipUpdate.membershipUpdate(selfId,
                                                          MemberState.ALIVE,
                                                          refreshedSelfIncarnation(incarnation),
                                                          selfAddress,
                                                          selfBootToken.get(),
                                                          selfLabels));
    }

    /// Fix 1 (#336 PRIMARY): the incarnation this round's proactive self-ALIVE advertises.
    /// When the node is "at risk" — no inbound-reachability evidence for at least the at-risk
    /// window AND the previous at-risk bump is at least that old (rate-limit) — it advances
    /// the durable self-incarnation (atomic +1) so the broadcast `Alive(self, k+1)` STRICTLY
    /// out-ranks any in-flight `Suspect(self, k)` raised by a prober this node never heard
    /// from (the canonical-precedence dead-end the failing link created — proactive
    /// rebroadcast at the UNCHANGED incarnation could never clear it). Otherwise it returns
    /// the unchanged incarnation (today's rebroadcast behavior).
    private long refreshedSelfIncarnation(long currentIncarnation) {
        requireConfined("refreshedSelfIncarnation");
        var now = nowMs();

        if (!atRiskOfUnheardSuspicion(now) || !atRiskBumpDue(now)) {
            return currentIncarnation;
        }

        lastAtRiskBumpAt.set(now);
        var bumped = selfIncarnation.incrementAndGet();

        LOG.info("SWIM at-risk self-refutation (#336): no inbound reachability for >={}ms — advancing self-incarnation "
                + "{} -> {} and broadcasting Alive(self, {}) to out-rank any unheard Suspect(self, {})",
                 atRiskWindowMs(),
                 currentIncarnation,
                 bumped,
                 bumped,
                 currentIncarnation);

        return bumped;
    }

    /// Fix 1: true when no evidence that peers can reach this node has arrived within the
    /// at-risk window (`suspectTimeout / `[`SwimConfig#AT_RISK_WINDOW_DIVISOR`]).
    private boolean atRiskOfUnheardSuspicion(long now) {
        return now - lastInboundReachabilityAt.get() >= atRiskWindowMs();
    }

    /// Fix 1 rate-limit: at most one at-risk incarnation advance per at-risk window.
    private boolean atRiskBumpDue(long now) {
        return now - lastAtRiskBumpAt.get() >= atRiskWindowMs();
    }

    private long atRiskWindowMs() {
        return config.suspectTimeout()
                     .millis() / SwimConfig.AT_RISK_WINDOW_DIVISOR;
    }

    /// Fix 1: record evidence that peers can currently reach this node (an inbound Ping or a
    /// verified Ack to a probe we sent), resetting the at-risk clock.
    private void recordInboundReachability() {
        requireConfined("recordInboundReachability");
        lastInboundReachabilityAt.set(nowMs());
    }

    private void probeTarget(SwimMember target, OwnerLifetime lt) {
        requireConfined("probeTarget");
        var seq = sequenceCounter.incrementAndGet();
        var gossip = piggybackBuffer.peekUpdates(config.maxPiggyback(),
                                                 piggybackBudgetBytes,
                                                 reservedBytes(target.nodeId(), Option.none()));
        var ping = Ping.ping(selfId,
                             seq,
                             tellingSuspicion(target.nodeId(), gossip, 0, Option.none(), piggybackBudgetBytes));

        lastProbedAt.put(target.nodeId(), probeOrdinal.incrementAndGet());
        pendingProbes.put(seq,
                          PendingProbe.pendingProbe(target.nodeId(), nowMs(), false, lt));
        // A failed probe SEND is local trouble (Wave-6 Lifeguard): this node could not even
        // get the datagram out, so it is the likely degraded party.
        transport.send(target.address(),
                       ping)
                 .onFailure(cause -> lhmIncrement("probe send to " + target.nodeId()
                                                                           .id()
                                                 + " failed: " + cause.message()));
        scheduleProbeTimeout(seq, lt);
    }

    private void expireSuspectMembers() {
        requireConfined("expireSuspectMembers");
        expireSuspectMembers(nowMs());
    }

    private void expireSuspectMembers(long now) {
        requireConfined("expireSuspectMembers");
        suspicions.forEach((nodeId, suspicion) -> expireSuspectIfOverdue(nodeId, suspicion, now));
        // Clean up stale relays by age, not by pendingProbes presence
        var relayTimeoutMillis = config.probeTimeout().millis() * 3;

        pendingRelays.entrySet().removeIf(entry -> now - entry.getValue()
                                                              .createdAt() > relayTimeoutMillis);
        publishUnreachableForMe(now);
    }

    /// Re-read who is unreachable for this node and tell the listeners about each peer whose answer changed (#4798).
    /// It runs on the tick because the answer also changes by time alone, when a suspicion reaches the floor. After the
    /// expiry above, so a peer that has just become FAULTY has left the membership before it leaves this set.
    private void publishUnreachableForMe(long now) {
        requireConfined("publishUnreachableForMe");
        var before = unreachableForMe;
        var current = suspicions.entrySet()
                                .stream()
                                .filter(entry -> hasAgedOwnEvidence(entry.getKey(),
                                                                    entry.getValue(),
                                                                    now))
                                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));

        unreachableForMe = current;
        Stream.concat(before.keySet().stream(),
                      current.keySet().stream())
              .filter(peer -> before.containsKey(peer) != current.containsKey(peer))
              .forEach(this::reportUnreachableForMeChanged);
    }

    private boolean hasAgedOwnEvidence(NodeId peer, Suspicion suspicion, long now) {
        return now - suspicion.startedAtMs() >= TRANSPORT_HINT_SUSPECT_FLOOR_MS && hasOwnEvidence(peer, suspicion);
    }

    private void reportUnreachableForMeChanged(NodeId peer) {
        LOG.info("SWIM: peer {} is {} for this node (own probe and link); its member state is unchanged",
                 peer.id(),
                 unreachableForMe.containsKey(peer)
                 ? "unreachable"
                 : "no longer unreachable");
        deliverObservation(new SwimObservation.UnreachableForMeChanged(peer,
                                                                       option(members.get(peer)).map(SwimMember::incarnation)
                                                                             .or(0L)));
    }

    /// Remove FAULTY members after the H8 residency window to prevent unbounded growth.
    /// MAP-HYGIENE ONLY: member removal, tombstone, death-memory clear and the residency
    /// journal line — NO observation is emitted here. The death broadcast
    /// (`FaultyObserved` + `DepartedObserved`) fires at the FAULTY edge
    /// ([#emitFaultyAndDeparted]); the residency window between edge and sweep exists
    /// purely for SWIM-map refutability/tombstone correctness.
    private void cleanupFaultyMembers() {
        requireConfined("cleanupFaultyMembers");
        var now = nowMs();
        var cleanupThreshold = config.suspectTimeout().millis() * 3;
        var iterator = members.entrySet().iterator();

        while (iterator.hasNext()) {
            var entry = iterator.next();

            if (isFaultyAndExpired(entry, now, cleanupThreshold)) {
                logFaultyResidency(entry.getKey(), now, cleanupThreshold);
                iterator.remove();
                tombstoneIfWasHealthy(entry.getKey(),
                                      entry.getValue().incarnation(),
                                      now);
                keepDeferredDeath(entry.getKey(),
                                  entry.getValue().incarnation());
                clearDeathMemory(entry.getKey());
            }
        }

        sweepExpiredTombstones(now);
    }

    /// A swept member's cold-boot-deferred death outlives the sweep ([#sweptSuppressedDeaths]). MUST run BEFORE
    /// [#clearDeathMemory], which erases the live deferral and `everSeenHealthy`. A peer that proved itself HEALTHY
    /// after its edge was deferred has nothing kept, as [#replayIfStillSuppressed] has nothing replayed for it.
    private void keepDeferredDeath(NodeId peer, long incarnation) {
        requireConfined("keepDeferredDeath");
        // The latest sweep decides: a deferral kept by an earlier sweep is stale once the peer came back (#2171 verifier).
        sweptSuppressedDeaths.remove(peer);
        if (coldBootSuppressedFaulty.contains(peer) && !everSeenHealthy.contains(peer)) {
            sweptSuppressedDeaths.put(peer, incarnation);
        }
    }

    /// Wave-6 H8 journal line (residency decision logging, per the Wave-1 diagnostic
    /// pattern): on each FAULTY-member sweep, log the measured FAULTY-edge → sweep
    /// residency interval alongside the designed window (`suspectTimeout × 3`). The
    /// stamp read here ([#faultyStampedAtMs]) is the AUTHORITATIVE residency clock the
    /// sweep decision itself used ([#isFaultyAndExpired]), so the logged interval is
    /// the enforced one. MUST run BEFORE [#clearDeathMemory] (which also erases the
    /// stamp); the `remove` here makes the log emission once-per-sweep.
    private void logFaultyResidency(NodeId peer, long now, long designedResidencyMs) {
        requireConfined("logFaultyResidency");
        option(faultyStampedAtMs.remove(peer)).onPresent(stampedAt -> LOG.info("SWIM FAULTY-residency (Wave-6 H8): member {} swept {} ms after its FAULTY edge "
                                                                              + "(designed residency window {} ms)",
                                                                               peer.id(),
                                                                               now - stampedAt,
                                                                               designedResidencyMs));
    }

    /// Sweep-time tombstone backstop. The PRIMARY tombstone is set at the FAULTY edge
    /// ([#tombstoneOnFaultyEdge]) so a re-admit during the FAULTY->sweep window is
    /// refused. This sweep-time set is retained as a backstop for the rare path where a
    /// member reaches the sweep still FAULTY without having traversed an instrumented
    /// FAULTY edge (idempotent: re-stamping at the same incarnation is harmless).
    ///
    /// Same phase-aware gate as the FAULTY edge: tombstone when
    /// `(!isBooting AND !withinJoinGrace) OR everSeenHealthy.contains(peer)`. In
    /// NORMAL/RECOVERING a swept never-HEALTHY FAULTY id is tombstoned ONCE its join-grace
    /// has expired (02-chaos S01 backstop); within the grace window (a freshly-joined
    /// replacement not yet confirmed HEALTHY) it is NOT tombstoned so the leader's probe
    /// cycle can still confirm it. In COLD_BOOT only proven-healthy ids are tombstoned so a
    /// slow cold-boot seed is not refused (formation safety).
    /// MUST be called BEFORE `clearDeathMemory` (which erases `everSeenHealthy` and the
    /// first-sighting entry the grace check reads).
    private void tombstoneIfWasHealthy(NodeId peer, long incarnation, long now) {
        requireConfined("tombstoneIfWasHealthy");
        if ((isBooting.getAsBoolean() || withinJoinGrace(peer)) && !everSeenHealthy.contains(peer)) {
            return;
        }

        tombstones.put(peer, new Tombstone(incarnation, now));
    }

    /// PRIMARY tombstone set: stamp the death-record at the FAULTY EDGE (the moment a
    /// member transitions to FAULTY), not at sweep. This closes the FAULTY->sweep
    /// window during which the member is still resident in `members` and an incoming
    /// ALIVE/SUSPECT gossip (or a stray relayed Ack) would otherwise re-admit it via
    /// `applyExistingMember` / `markAliveIfNeeded`, re-firing `HealthyObserved` and
    /// restarting the SUSPECT<->FAULTY oscillation (#231).
    ///
    /// Phase-aware gate (02-chaos S01 never-HEALTHY oscillation, 2026-06; NORMAL-phase
    /// join-grace, 2026-06): a FAULTY id is tombstoned when
    /// `(!isBooting AND !withinJoinGrace) OR everSeenHealthy.contains(peer)`. Concretely:
    /// - In `NORMAL`/`RECOVERING` (`isBooting=false`) once the per-member join-grace has
    ///   expired: ALWAYS tombstone the FAULTY id, even one NEVER observed HEALTHY. This is
    ///   the fix for a replacement node killed inside its JOINING/SYNCING window: its stale
    ///   Hello re-completes, the bare re-seed re-adds it SUSPECT, it expires to FAULTY, gets
    ///   swept, re-adds again — a ~1 Hz SUSPECT<->FAULTY oscillation that republishes a
    ///   generation snapshot on every FAULTY edge so cluster `quiescence` never clears.
    ///   Tombstoning the FAULTY id in NORMAL phase makes every re-add gate refuse it.
    /// - WITHIN the NORMAL-phase join-grace window (a freshly-joined CTM replacement not yet
    ///   confirmed HEALTHY by the leader's round-robin probe): NOT tombstoned, so a premature
    ///   FAULTY before the leader can confirm it does not evict a live replacement. The
    ///   tombstone (and FAULTY emission) is merely DEFERRED to grace expiry.
    /// - In `COLD_BOOT` (`isBooting=true`): preserve the legacy `everSeenHealthy` gate —
    ///   a never-HEALTHY id is NOT tombstoned. A slow cold-boot seed is never-HEALTHY by
    ///   definition; tombstoning it would refuse its legitimate re-add and break cluster
    ///   formation (the invariant a prior non-gated tombstone attempt violated).
    ///
    /// Set ONLY on the FAULTY edge. A SUSPECT flap that later recovers to ALIVE (S04/S13
    /// transient) is never tombstoned because this is never invoked on the SUSPECT edge.
    /// Incarnation/TTL semantics are unchanged; the tombstone-CLEAR paths (self-ANNOUNCE,
    /// higher-incarnation supersede) are untouched, so legitimate rejoin still works.
    private void tombstoneOnFaultyEdge(NodeId peer, long incarnation) {
        requireConfined("tombstoneOnFaultyEdge");
        if ((isBooting.getAsBoolean() || withinJoinGrace(peer)) && !everSeenHealthy.contains(peer)) {
            return;
        }

        tombstones.put(peer, new Tombstone(incarnation, nowMs()));
        LOG.debug("SWIM tombstone set at FAULTY edge for id {} (incarnation {}, everSeenHealthy={})",
                  peer.id(),
                  incarnation,
                  everSeenHealthy.contains(peer));
    }

    /// Bound tombstone-map growth: drop tombstones older than the TTL. Legitimate
    /// rejoin is handled by self-ANNOUNCE clear / higher-incarnation supersede, so the
    /// TTL only reclaims entries for permanently-dead ids.
    private void sweepExpiredTombstones(long now) {
        requireConfined("sweepExpiredTombstones");
        var ttlMs = config.suspectTimeout().millis() * TOMBSTONE_TTL_MULTIPLIER;

        tombstones.entrySet().removeIf(entry -> now - entry.getValue()
                                                           .createdAtMs() > ttlMs);
    }

    /// Whether `id` is currently tombstoned against an incoming re-add at
    /// `incomingIncarnation`. Absent -> false. Present but `incomingIncarnation`
    /// strictly exceeds the tombstoned incarnation -> remove and return false
    /// (a genuine restart/refutation at a higher incarnation always wins). Otherwise
    /// -> true (refuse the re-add).
    private boolean isTombstoned(NodeId id, long incomingIncarnation) {
        return option(tombstones.get(id)).map(tombstone -> supersedeOrRefuse(id, tombstone, incomingIncarnation))
                     .or(false);
    }

    private boolean supersedeOrRefuse(NodeId id, Tombstone tombstone, long incomingIncarnation) {
        requireConfined("supersedeOrRefuse");
        if (incomingIncarnation > tombstone.incarnation()) {
            tombstones.remove(id);

            return false;
        }

        return true;
    }

    /// Whether an ALIVE-promotion (or re-admit) of `id` at `incomingIncarnation` must
    /// be refused because the id is tombstoned. Thin alias over [#isTombstoned] so the
    /// higher-incarnation supersede semantics are shared by EVERY ALIVE-promotion path
    /// (the `applyUpdate` isEmpty add-path, the `applyExistingMember` regression-toward-
    /// ALIVE path, and the `markAliveIfNeeded` Ack path). A strictly-higher incarnation
    /// still supersedes and re-admits (genuine restart / partition-heal).
    private boolean blockedByTombstone(NodeId id, long incomingIncarnation) {
        return isTombstoned(id, incomingIncarnation);
    }

    /// Admission gate of the death record (#3028 design §3.1, M1 (b)): refuse an aliveness claim `Alive(id, i)`
    /// carrying `claimToken` when a record exists, `record.incarnation >= i` and the record covers the token
    /// ([DeathRecord#covers]), whatever the tombstone's age. Any claim the record does not refuse clears it: a higher
    /// incarnation is a refutation (clear (a)), a different non-zero token is a new process (clear (b)).
    private boolean blockedByDeathRecord(NodeId id, long claimIncarnation, long claimToken) {
        return option(deathRecords.get(id)).map(record -> refuseOrClear(id, record, claimIncarnation, claimToken))
                     .or(false);
    }

    private boolean refuseOrClear(NodeId id, DeathRecord record, long claimIncarnation, long claimToken) {
        requireConfined("refuseOrClear");
        if (claimIncarnation <= record.incarnation() && record.covers(claimToken)) {
            return true;
        }

        deathRecords.remove(id, record);

        return false;
    }

    /// Write the death record at the FAULTY edge, snapshotting the boot token this node holds for `peer` now; it is
    /// never re-read live (M3). No record when the token is unknown (`0`): such a record could never notify, and
    /// would gate exactly as the tombstone does (D1b), so a token learned after the edge never turns into a
    /// permanent refusal. A retired id gets none: retirement is itself a clear.
    @Contract
    private void recordDeath(NodeId peer, long incarnation) {
        var token = bootTokenOf(peer);

        if (token == 0L || isRetired(peer)) {
            return;
        }

        putDeathRecord(peer, new DeathRecord(incarnation, token, nowMs()));
    }

    @Contract
    private void putDeathRecord(NodeId peer, DeathRecord record) {
        requireConfined("putDeathRecord");
        deathRecords.put(peer, record);
        if (deathRecords.size() > DEATH_RECORD_CAP) {
            deathRecords.entrySet()
                        .stream()
                        .min(Comparator.comparingLong(entry -> entry.getValue()
                                                                    .createdAtMs()))
                        .ifPresent(this::evictDeathRecord);
        }
    }

    @Contract
    private void evictDeathRecord(Map.Entry<NodeId, DeathRecord> eldest) {
        requireConfined("evictDeathRecord");
        deathRecords.remove(eldest.getKey(), eldest.getValue());
        LOG.warn("SWIM death-record cap {} reached: evicted the record of {} (incarnation {}); that id falls back to the tombstone gate",
                 DEATH_RECORD_CAP,
                 eldest.getKey().id(),
                 eldest.getValue().incarnation());
    }

    /// Wave-6 H8 fix: residency is measured from the FAULTY-edge stamp
    /// ([#faultyStampedAtMs], written on every FAULTY-entry path), NOT from
    /// the suspicion start-stamp — whose entry the suspicion-expiry tick removed in the very
    /// tick that fired the FAULTY edge, sending this method into its "no timestamp →
    /// remove" branch and sweeping the member 2–4 ms after its FAULTY edge (Wave-1
    /// confirmed) instead of honouring the designed `suspectTimeout × 3` window. A
    /// FAULTY member now stays resident (visible and refutable by a higher-incarnation
    /// ALIVE or self-ANNOUNCE) for the full designed window. A FAULTY member with no
    /// stamp (artificial state, e.g. test-injected) is swept immediately — the
    /// pre-fix backstop semantics.
    private boolean isFaultyAndExpired(Map.Entry<NodeId, SwimMember> entry, long now, long threshold) {
        var member = entry.getValue();

        if (member.state() != MemberState.FAULTY) {
            return false;
        }

        return option(faultyStampedAtMs.get(member.nodeId())).map(faultyAt -> now - faultyAt > threshold)
                     .or(true);
    }

    /// Erase all per-peer death-memory when a FAULTY member is removed from the
    /// membership. Without this, a subsequent re-add of the same id (channel
    /// re-seed via `addSeedMember`, or gossip `applyNewMember`) re-creates the
    /// member at incarnation-0 while `everSeenHealthy` still holds it "proven",
    /// so `classify` returns HEALTHY instantly and NTT re-admits the dead node —
    /// the #231 resurrection oscillation. Clearing the gate makes a re-added
    /// ALIVE member classify as UNKNOWN (cold-boot suppression) until it is
    /// re-proven by a real probe-ack.
    private void clearDeathMemory(NodeId peer) {
        requireConfined("clearDeathMemory");
        everSeenHealthy.remove(peer);
        suspicions.remove(peer);
        memberFirstSeenAt.remove(peer);
        lastProbedAt.remove(peer);
        // The link was lost to the process that is gone, not to a later one under the same id (#4798).
        transportHints.remove(peer);
        faultyStampedAtMs.remove(peer);
        coldBootSuppressedFaulty.remove(peer);
        transportVetoedFaulty.remove(peer);
        refutedIdentities.remove(peer);
        // Emission-free hygiene (formerly done by the sweep-time DepartedObserved
        // emission, which is gone — the pair fires at the FAULTY edge): drop the
        // last-emitted marker so a genuinely re-joining id re-fires fresh edges.
        lastEmittedHealth.remove(peer);
    }

    /// Whether `peer` is still within its per-member NORMAL-phase JOIN-GRACE window:
    /// it has a recorded first-sighting AND less than `config.joinGrace()` has elapsed
    /// since. A member with no first-sighting entry (should not happen) is NOT within
    /// grace — fail-safe to the pre-grace behavior. Used (together with
    /// `!everSeenHealthy.contains(peer)`) to extend the existing cold-boot FAULTY/tombstone
    /// suppression to a freshly-joined never-HEALTHY member in `NORMAL`/`RECOVERING` phase.
    /// Also exposed (via `CoreSwimHealthDetector.withinJoinGrace`) to the cluster-sync
    /// eviction guard so a within-grace peer — transiently SUSPECT during its first
    /// probe-ack window — is not app-level ping-timeout-evicted before SWIM can probe it.
    public boolean withinJoinGrace(NodeId peer) {
        var graceMs = config.joinGrace().millis();

        return option(memberFirstSeenAt.get(peer)).map(firstSeen -> nowMs() - firstSeen < graceMs)
                     .or(false);
    }

    /// Whether `peer`'s OBSERVED join deadline has passed — the complement of
    /// [#withinJoinGrace]. Gate for the OBSERVED->SUSPECT escalation in [#markSuspect]: an
    /// OBSERVED member is only armed for death once at least `config.joinGrace()` has elapsed
    /// since its first sighting. A member with no first-sighting entry is treated as PAST the
    /// deadline (fail-safe: an OBSERVED member must never sit in immortal limbo — both birth
    /// paths stamp the first-sighting, so this is purely defensive).
    private boolean pastJoinDeadline(NodeId peer) {
        return ! withinJoinGrace(peer);
    }

    // -- Wave-6 Lifeguard: suspicion lifecycle, LHM, dogpile --
    /// Arm (or re-arm) the suspicion of `suspect`: stamp the suspicion start and create
    /// the per-suspect dogpile state. The window bounds are FIXED here: min = base
    /// `suspectTimeout`, max = base × the local LHM multiplier at this moment — a node
    /// that suspects ITSELF slow arms longer windows (more conservative about declaring
    /// peers FAULTY); a healthy node (score 0) arms exactly the base window, so the
    /// genuine-kill detection budget is unchanged. Every decision journaled (Wave-1
    /// pattern).
    private void beginSuspicion(NodeId suspect, Option<NodeId> accuser) {
        var suspicion = newSuspicion(accuser);

        requireConfined("beginSuspicion");
        suspicions.put(suspect, suspicion);
        LOG.info("SWIM suspicion start (Wave-6 Lifeguard): suspect {} accused by {}; effective window {}ms "
                + "(dogpile {}ms, min {}ms, max {}ms, LHM score {}, multiplier x{}, K={})",
                 suspect.id(),
                 accuser.map(NodeId::id).or("nobody yet"),
                 effectiveSuspicionWindowMs(suspect,
                                            config.suspectTimeout().millis()),
                 dogpileWindowMs(suspicion),
                 suspicion.minWindowMs(),
                 suspicion.maxWindowMs(),
                 lhmScore.get(),
                 lhmMultiplier(),
                 suspicion.expectedConfirmers());
    }

    /// Disarm the suspicion of `suspect` (refuted, promoted ALIVE, expired to FAULTY,
    /// or swept): remove the suspicion with its start-stamp and dogpile state.
    private void endSuspicion(NodeId suspect) {
        requireConfined("endSuspicion");
        suspicions.remove(suspect);
    }

    private Suspicion newSuspicion(Option<NodeId> accuser) {
        var baseMs = config.suspectTimeout().millis();
        var expectedConfirmers = Math.max(1,
                                          Math.min(config.dogpileExpectedConfirmers(), members.size() - 1));
        var confirmers = ConcurrentHashMap.<NodeId> newKeySet();

        accuser.onPresent(confirmers::add);

        return new Suspicion(nowMs(),
                             baseMs,
                             baseMs * lhmMultiplier(),
                             expectedConfirmers,
                             confirmers,
                             new AtomicBoolean());
    }

    /// Record an independent dogpile confirmation of an ACTIVE suspicion of `suspect`
    /// by `accuser`. No active suspicion → no-op (the creating update arms it instead).
    /// Returns whether `accuser` is new to it.
    private boolean confirmSuspicion(NodeId suspect, NodeId accuser) {
        return option(suspicions.get(suspect)).map(suspicion -> recordConfirmer(suspect, suspicion, accuser))
                     .or(false);
    }

    private boolean recordConfirmer(NodeId suspect, Suspicion suspicion, NodeId accuser) {
        var windowBefore = dogpileWindowMs(suspicion);

        if (!suspicion.confirmers().add(accuser)) {
            return false;
        }

        LOG.info("SWIM dogpile confirmation (Wave-6 Lifeguard): suspect {} confirmed by {} (C={}, K={}); "
                + "suspicion window {}ms -> {}ms",
                 suspect.id(),
                 accuser.id(),
                 confirmationCount(suspicion),
                 suspicion.expectedConfirmers(),
                 windowBefore,
                 dogpileWindowMs(suspicion));

        return true;
    }

    private long scaledByClusterSize(long dogpileWindowMs) {
        return (long)(dogpileWindowMs * clusterSizeWindowMultiplier());
    }

    /// Fix 3 (#336 cluster-size suspect-window scaling): the canonical Lifeguard size term
    /// `max(1, ln(N + 1))`, N = live member count (ALIVE peers + self), clamped to
    /// [`SwimConfig#MAX_CLUSTER_SIZE_WINDOW_MULTIPLIER`]. As N grows the round-robin re-probe
    /// interval lengthens toward the fixed base suspect window; widening the window by this
    /// term keeps it several re-probe intervals wide, so a transient probe-ack miss on an
    /// established core no longer ripens to FAULTY as the cluster scales out. Pure function of
    /// N (and, via the dogpile window it multiplies, the LHM factor).
    private double clusterSizeWindowMultiplier() {
        var liveCount = 1 + members.values().stream().filter(member -> member.state() == MemberState.ALIVE).count();

        return Math.min(Math.max(1.0, Math.log(liveCount + 1.0)),
                        SwimConfig.MAX_CLUSTER_SIZE_WINDOW_MULTIPLIER);
    }

    /// Memberlist-style dogpile shrink: `max - (max-min) · log(C+1)/log(K+1)`, clamped
    /// at `min`. C = independent confirmations beyond the originating accuser. A lone
    /// accuser (C=0) keeps the full max window; K independent confirmers converge the
    /// window to min (= base). When max == min (local LHM score 0) the window is flat
    /// at base regardless of confirmations — by design, the stretch (and therefore the
    /// shrink) exists only when the local node suspects itself degraded.
    private static long dogpileWindowMs(Suspicion suspicion) {
        var confirmations = confirmationCount(suspicion);
        var range = suspicion.maxWindowMs() - suspicion.minWindowMs();

        if (range == 0 || confirmations == 0) {
            return suspicion.maxWindowMs();
        }

        var shrink = (long)(range * Math.log(confirmations + 1.0) / Math.log(suspicion.expectedConfirmers() + 1.0));

        return Math.max(suspicion.minWindowMs(), suspicion.maxWindowMs() - shrink);
    }

    /// Confirmations beyond the originating accuser (the originator does not count).
    private static int confirmationCount(Suspicion suspicion) {
        return Math.max(0,
                        suspicion.confirmers().size() - 1);
    }

    /// LHM window multiplier: `min(score + 1, lhmMaxScore)` — both the score AND the
    /// multiplier saturate at `lhmMaxScore` (default 8 → max stretch exactly ×8; score
    /// 7 and score 8 both yield ×8). Documented choice: the spec offered "score cap 8,
    /// multiplier = score+1" vs "score cap 7 for an exact ×8"; this saturating variant
    /// keeps the configured cap as BOTH bounds, tested in SwimProtocolWave6Test.
    private long lhmMultiplier() {
        return Math.min(lhmScore.get() + 1,
                        Math.max(1, config.lhmMaxScore()));
    }

    private void lhmIncrement(String cause) {
        requireConfined("lhmIncrement");
        var cap = Math.max(0, config.lhmMaxScore());
        var previous = lhmScore.getAndUpdate(score -> Math.min(score + 1, cap));

        if (previous < cap) {
            LOG.info("SWIM LHM (Wave-6 Lifeguard): local health score {} -> {} (cause: {})",
                     previous,
                     previous + 1,
                     cause);
        }
    }

    private void lhmDecrement(String cause) {
        requireConfined("lhmDecrement");
        var previous = lhmScore.getAndUpdate(score -> Math.max(score - 1, 0));

        if (previous > 0) {
            LOG.info("SWIM LHM (Wave-6 Lifeguard): local health score {} -> {} (cause: {})",
                     previous,
                     previous - 1,
                     cause);
        }
    }

    /// The ONE place that decides whether a suspect is dead (#4798). It runs every tick, so evidence that arrives
    /// after the window takes effect at the next tick. Until there is enough of it the member stays SUSPECT: it is
    /// probed on, told of the suspicion (#4797), and no FAULTY is stored or gossiped, because the others take a
    /// gossiped FAULTY for a decided one.
    private void expireSuspectIfOverdue(NodeId nodeId, Suspicion suspicion, long now) {
        if (now - suspicion.startedAtMs() < expiryWindowMs(nodeId, suspicion)) {
            return;
        }
        // No join-grace DEFER here anymore (#336/#241): a freshly seeded/announced never-HEALTHY
        // member is held in the OBSERVED birth state (no suspect-window, not death-timer-armed)
        // until its join deadline, so it never reaches this SUSPECT-expiry path within grace. By
        // the time a member IS SUSPECT, either it was ALIVE (genuine probe-timeout), or its join
        // deadline already passed (OBSERVED->SUSPECT escalation, [#markSuspect]), or it was gossiped
        // SUSPECT — all of which correctly proceed to the evidence check here.
        var suspect = option(members.get(nodeId)).filter(member -> member.state() == MemberState.SUSPECT);

        if (suspect.isPresent() && !hasDeathEvidence(nodeId, suspicion)) {
            reportHeldSuspicion(nodeId, suspicion);

            return;
        }

        suspect.onPresent(this::transitionToFaulty);
        endExpiredSuspicion(nodeId, suspicion);
    }

    /// Whether an expired suspicion is enough to call `peer` dead (#336, #4798):
    /// - [`SwimConfig#MIN_FAULTY_CONFIRMERS`] distinct accusers; or
    /// - this node's own failed probe while its transport holds current death evidence. That is ONE observer, so it
    ///   gets the full window ([#expiryWindowMs]). It is what lets the last two nodes, and a node that is itself cut
    ///   off, reach a verdict at all.
    ///
    /// One accuser with the link up is this node's lone say-so and decides nothing. A never-HEALTHY peer needs no
    /// second accuser: it may be a seed that never existed, and its own deferrals are in [#emitFaultyOrUnknown].
    private boolean hasDeathEvidence(NodeId peer, Suspicion suspicion) {
        return ! everSeenHealthy.contains(peer) || hasTwoAccusers(suspicion) || hasOwnEvidence(peer, suspicion);
    }

    private boolean hasOwnEvidence(NodeId peer, Suspicion suspicion) {
        return suspicion.confirmers()
                        .contains(selfId) && hasCurrentTransportDeathHint(peer);
    }

    private static boolean hasTwoAccusers(Suspicion suspicion) {
        return suspicion.confirmers()
                        .size() >= SwimConfig.MIN_FAULTY_CONFIRMERS;
    }

    /// Once per suspicion: the check repeats every tick.
    private void reportHeldSuspicion(NodeId peer, Suspicion suspicion) {
        if (!suspicion.heldReported().compareAndSet(false, true)) {
            return;
        }

        OperatorWarnings.raise(LOG,
                               operatorWarningSink,
                               SWIM_KILL_GATE_HELD,
                               peer.id(),
                               "SWIM co-confirmation kill-gate (#336): peer {} stays SUSPECT past its window — {} distinct accuser(s) < {}, "
                              + "and no failed probe of this node together with a lost link; probing on",
                               peer.id(),
                               suspicion.confirmers().size(),
                               SwimConfig.MIN_FAULTY_CONFIRMERS);
    }

    /// End `expired` only if it is still the active suspicion of `nodeId` (#3526). The FAULTY edge
    /// fired inside [#transitionToFaulty] is delivered to observers synchronously, on this thread and inside
    /// this task, so a listener can re-arm a NEW suspicion ([#beginSuspicion]) before this expiry returns; the
    /// serial executor (#3529) does not order that, because it is the same task. An unconditional
    /// [#endSuspicion] here erased that re-armed suspicion and left the member SUSPECT with no expiry, so it
    /// never reached FAULTY. Compared by identity: two suspicions may carry equal values.
    private void endExpiredSuspicion(NodeId nodeId, Suspicion expired) {
        requireConfined("endExpiredSuspicion");
        suspicions.computeIfPresent(nodeId,
                                    (_, current) -> current == expired
                                                    ? null
                                                    : current);
    }

    /// The window `suspicion` expires on: its dogpile window scaled by the cluster size
    /// ([#clusterSizeWindowMultiplier]). An unanswered transport death hint ([#hasShorteningTransportHint]) shortens it
    /// to the floor, but only a verdict two accusers already share: the hint comes from the same observer over the same
    /// link as its own probe, so it is no second witness (#4798). Spec §4.1, §11.
    private long expiryWindowMs(NodeId nodeId, Suspicion suspicion) {
        var windowMs = scaledByClusterSize(dogpileWindowMs(suspicion));

        return hasTwoAccusers(suspicion) && hasShorteningTransportHint(nodeId)
               ? Math.min(windowMs, TRANSPORT_HINT_SUSPECT_FLOOR_MS)
               : windowMs;
    }

    /// The window the active suspicion of `nodeId` expires on right now ([#expiryWindowMs]), or the one a new suspicion
    /// would start from. The journal lines log it, so the logged window is the one enforced (#1061).
    private long effectiveSuspicionWindowMs(NodeId nodeId, long baseSuspectTimeoutMillis) {
        return option(suspicions.get(nodeId)).map(suspicion -> expiryWindowMs(nodeId, suspicion))
                     .or(scaledByClusterSize(baseSuspectTimeoutMillis));
    }

    /// Whether the transport currently holds death evidence for `peer` (#1061). A
    /// `PEER_UNRESPONSIVE` hint counts as recorded: the link being connected does not
    /// contradict a peer that is connected but silent. A `LINK_LOST` hint counts only while
    /// [#transportConnected] reports no live link, because a connected link disproves the
    /// link-loss it described. Consulted at decision time, so a recorded link-loss hint whose
    /// reconnect event has not been delivered yet neither shortens a window nor counts as evidence while the link is up.
    /// The opposite ordering — a late reconnect event after a newer eviction — is handled at
    /// retraction, which requires the link to be connected ([#retractLinkLostHint]). A
    /// `PEER_UNRESPONSIVE` hint stops counting when a ClusterSync pong retracts it
    /// ([#retractPeerUnresponsiveHint]).
    private boolean hasCurrentTransportDeathHint(NodeId peer) {
        return option(transportHints.get(peer)).map(state -> isCurrentDeathEvidence(peer, state))
                     .or(false);
    }

    private boolean isCurrentDeathEvidence(NodeId peer, TransportHintState state) {
        return state.peerUnresponsive() || (state.linkLost() && !transportConnected.test(peer));
    }

    /// Whether the evidence of [#hasCurrentTransportDeathHint] may also shorten the window of `peer` (#4798). A lost link
    /// the peer has answered since may not: the peer lives without that link, so a short pause of it would be a death
    /// verdict for as long as the link is down.
    private boolean hasShorteningTransportHint(NodeId peer) {
        return hasCurrentTransportDeathHint(peer) && option(transportHints.get(peer)).filter(TransportHintState::shortensWindow)
                                                           .isPresent();
    }

    /// Runs on [#stateExecutor] (#3529): `member` is the state this transition decided on, and no other mutation
    /// can land between that read and the FAULTY store below.
    private void transitionToFaulty(SwimMember member) {
        requireConfined("transitionToFaulty");
        var faulty = member.withState(MemberState.FAULTY);

        if (!storeScopedMember(member.nodeId(), faulty)) {
            return;
        }
        // Wave-6 H8 fix: the FAULTY residency clock is THIS stamp (authoritative, read by
        // isFaultyAndExpired). The pre-fix suspect start-stamp re-stamp written here was
        // removed by expireSuspectIfOverdue in the same tick, defeating the designed
        // suspectTimeout×3 residency (Wave-1 measured 2–4 ms) — so it is gone.
        faultyStampedAtMs.put(member.nodeId(), nowMs());
        tombstoneOnFaultyEdge(member.nodeId(), faulty.incarnation());
        // FIRST-HAND: this node's OWN probe cycle expired (handleProbeTimeout → markSuspect →
        // suspect-window expiry → here). Direct local evidence — the death path proceeds unconditionally.
        listener.onMemberFaulty(faulty, true);
        addMemberUpdate(faulty);
        emitFaultyOrUnknown(member.nodeId(), faulty.incarnation());
        detectSelfIsolation();
        LOG.warn("Member {} marked FAULTY",
                 member.nodeId().id());
    }

    /// P2 isolation signature: latch self-isolation when EVERY tracked peer is FAULTY at the
    /// same time (requires ≥1 peer). All-peers-FAULTY is "I am cut off, not them" — the
    /// verdicts accumulated here are isolation-era and must not be gossiped into the cluster
    /// on rejoin (expired in [#acceptAliveEvidence] on the first reconnection evidence).
    private void detectSelfIsolation() {
        if (latchSelfIsolation(this::allPeersFaulty)) {
            LOG.warn("SWIM self-isolation detected: all {} tracked peers FAULTY simultaneously — "
                    + "treating as local isolation; isolation-era FAULTY verdicts will be expired on rejoin",
                     members.size());
        }
    }

    /// Check and latch on [#stateExecutor] (#1990, #3529). A revival stores ALIVE and THEN runs
    /// [#unlatchSelfIsolation], in one task; if this check runs first the later unlatch clears the latch, if the
    /// revival runs first this check, run later, sees the ALIVE — a stale latch (latch set while a peer is
    /// ALIVE) is impossible. Each FAULTY writer stores and THEN checks, so the last writer sees every
    /// earlier store: a missed latch (all FAULTY, latch clear) is impossible too. The check is a parameter
    /// so a test can hold the check-to-write window open ([#latchSelfIsolationForTest]).
    private boolean latchSelfIsolation(BooleanSupplier allPeersFaulty) {
        requireConfined("latchSelfIsolation");
        if (selfIsolated || members.isEmpty() || !allPeersFaulty.getAsBoolean()) {
            return false;
        }

        selfIsolated = true;

        return true;
    }

    private boolean allPeersFaulty() {
        return members.values()
                      .stream()
                      .allMatch(m -> m.state() == MemberState.FAULTY);
    }

    /// Least-recently-probed (LRP) selection: pick the probable member with the
    /// SMALLEST `lastProbedAt` value so every probable member is probed once per round
    /// regardless of `members.values()` iteration order/size shifting under churn (#94).
    /// A member ABSENT from `lastProbedAt` (never probed) is treated as `Long.MIN_VALUE`
    /// so it sorts first and is probed immediately. Ties broken deterministically by
    /// `NodeId` for stability (so a stable set rotates fairly rather than re-probing one
    /// member). Identity-keyed, so a flapping peer can no longer perturb the schedule of
    /// the others.
    private Option<SwimMember> selectNextProbeTarget() {
        return members.values()
                      .stream()
                      .filter(this::isProbable)
                      .min(Comparator.comparingLong(this::lastProbedAtOf).thenComparing(member -> member.nodeId()
                                                                                                        .id()))
                      .map(Option::option)
                      .orElseGet(Option::none);
    }

    /// Last-probe ordinal for `member`, or `Long.MIN_VALUE` if never probed (sorts
    /// first in [#selectNextProbeTarget] so a fresh/swept-and-readmitted member wins).
    private long lastProbedAtOf(SwimMember member) {
        return option(lastProbedAt.get(member.nodeId())).or(Long.MIN_VALUE);
    }

    private boolean isProbable(SwimMember member) {
        return member.state() == MemberState.ALIVE || member.state() == MemberState.SUSPECT || member.state() == MemberState.OBSERVED;
    }

    private void scheduleProbeTimeout(long seq, OwnerLifetime lt) {
        lt.schedule(l -> dispatchProbeTimeout(seq, l), config.probeTimeout());
    }

    private void dispatchProbeTimeout(long seq, OwnerLifetime lt) {
        stateExecutor.execute(() -> onProbeTimeout(seq, lt));
    }

    // #3754: a timeout dispatched before the stop runs here after it, and would send a PingReq (re-arming itself) or
    // raise a suspicion event. The check on the executor is the second read of the lifetime, immediately before both
    // effects: the handler is one task on the serial executor, so only the stop's own flag write can interleave with it.
    private void onProbeTimeout(long seq, OwnerLifetime lt) {
        option(pendingProbes.get(seq)).filter(_ -> !lt.isEnded()).onPresent(probe -> handleProbeTimeout(seq, probe, lt));
    }

    private void handleProbeTimeout(long seq, PendingProbe probe, OwnerLifetime lt) {
        requireConfined("handleProbeTimeout");
        if (probe.indirectSent()) {
            // Full probe cycle (direct + indirect) produced no ack: local trouble —
            // this node may itself be the degraded party (Wave-6 Lifeguard LHM).
            lhmIncrement("probe cycle for " + probe.targetId().id() + " timed out with no ack");
            accuse(probe.targetId());
            pendingProbes.remove(seq);

            return;
        }

        sendIndirectProbes(seq, probe, lt);
    }

    private void sendIndirectProbes(long seq, PendingProbe probe, OwnerLifetime lt) {
        requireConfined("sendIndirectProbes");
        pendingProbes.put(seq,
                          PendingProbe.pendingProbe(probe.targetId(), probe.startTime(), true, probe.lifetime()));
        var others = selectRandomOtherMembers(probe.targetId(), config.indirectProbes());
        var pingReq = PingReq.pingReq(selfId, probe.targetId(), seq);

        others.forEach(other -> transport.send(other.address(), pingReq));
        scheduleProbeTimeout(seq, lt);
    }

    private List<SwimMember> selectRandomOtherMembers(NodeId exclude, int count) {
        var candidates = new ArrayList<>(members.values()
                                                .stream()
                                                .filter(m -> !m.nodeId()
                                                               .equals(exclude) && isProbable(m))
                                                .toList());

        Collections.shuffle(candidates);

        return candidates.subList(0,
                                  Math.min(count, candidates.size()));
    }

    /// This node's own probe cycle of `nodeId` failed: suspect it, or, when it is suspected already (by gossip or on a
    /// transport hint), join the accusers and tell the others once (#4798).
    private void accuse(NodeId nodeId) {
        option(members.get(nodeId)).filter(member -> member.state() == MemberState.SUSPECT)
              .filter(_ -> confirmSuspicion(nodeId, selfId))
              .onPresent(this::addMemberUpdate);
        markSuspect(nodeId, some(selfId));
    }

    private void markSuspect(NodeId nodeId, Option<NodeId> accuser) {
        option(members.get(nodeId)).filter(this::isSuspectEscalation)
              .onPresent(member -> applySuspect(nodeId, member, accuser));
    }

    /// Whether a probe-cycle timeout should escalate `member` to SUSPECT. An ALIVE member
    /// always escalates (canonical SWIM probe-timeout). An OBSERVED member (freshly seeded/
    /// announced, never yet confirmed) escalates ONLY once its join deadline has passed
    /// ([#pastJoinDeadline]); before the deadline a probe-timeout leaves it OBSERVED so the
    /// next tick keeps probing — a slow-to-ack joiner is not prematurely armed for death
    /// (#336/#241). SUSPECT/FAULTY members are not re-escalated (idempotent: no clock restart).
    private boolean isSuspectEscalation(SwimMember member) {
        return member.state() == MemberState.ALIVE || (member.state() == MemberState.OBSERVED && pastJoinDeadline(member.nodeId()));
    }

    private void applySuspect(NodeId nodeId, SwimMember member, Option<NodeId> accuser) {
        var suspect = member.withState(MemberState.SUSPECT);

        if (!storeScopedMember(nodeId, suspect)) {
            return;
        }

        beginSuspicion(nodeId, accuser);
        listener.onMemberSuspect(suspect);
        addMemberUpdate(suspect);
        emitSuspect(nodeId, suspect.incarnation());
        LOG.warn("Member {} marked SUSPECT", nodeId.id());
    }

    // -- Message handlers --
    private void handlePing(InetSocketAddress sender, Ping ping) {
        recordInboundReachability();
        processPiggyback(ping.piggyback(), Option.none());
        var ack = Ack.ack(selfId, ping.sequence(), ackPiggybackWith(ping.from(), pingDeathNotice(ping)));

        transport.send(sender, ack);
    }

    /// Reflects the kernel-resolved source address back to a joining node. The seed echoes
    /// exactly the address it observed `sender` arrive from, so a node behind a container/VM
    /// hostname can learn the routable address peers actually see.
    private void handleWhoAmI(InetSocketAddress sender, WhoAmI w) {
        LOG.trace("SWIM WhoAmI from {}: reflecting observed source address {}",
                  w.from().id(),
                  sender);
        var reply = WhoAmIReply.whoAmIReply(sender);

        transport.send(sender, reply);
    }

    /// Defensive no-op: this SwimProtocol never initiates WhoAmI requests, so a reply has no
    /// pending request to satisfy. Replies are consumed by a transient client transport (later
    /// task); the case exists only to keep [#onMessage] exhaustive over the sealed message set.
    private void handleWhoAmIReply(WhoAmIReply r) {
        LOG.trace("SWIM unexpected WhoAmIReply (no pending request): {}", r.observedAddress());
    }

    private void handleAck(InetSocketAddress sender, Ack ack) {
        requireConfined("handleAck");
        if (ack.sequence() == SYNC_ACK_SEQUENCE) {
            joinAckReceived = true;
        }

        var answeredCandidate = confirmAddressCandidate(sender, ack);

        processPiggyback(gossipOf(ack, answeredCandidate), answeredProbeFrom(ack));
        processAckProbe(ack);
        forwardRelay(ack);
    }

    /// The gossip an Ack contributes. An Ack that only answered an unconfirmed ANNOUNCE source proves who answered; it
    /// is not liveness evidence for the member, which stays in its local birth state until a probe of its own is
    /// answered, exactly as before the confirmation existed. So the member's own entry is left out here.
    private static List<MembershipUpdate> gossipOf(Ack ack, boolean answeredCandidate) {
        return answeredCandidate
               ? ack.piggyback()
                    .stream()
                    .filter(update -> !update.nodeId()
                                             .equals(ack.from()))
                    .toList()
               : ack.piggyback();
    }

    /// Wave-6 Ack.from() check: an Ack only counts as a probe-ack when its sequence
    /// matches a pending probe AND its `from` matches that probe's target. An
    /// unsolicited Ack (no pending probe) is no longer alive-evidence for anyone —
    /// previously it unconditionally promoted `ack.from()` to ALIVE. The piggyback
    /// has already been processed by [#handleAck] (gossip flows regardless).
    private void processAckProbe(Ack ack) {
        option(pendingProbes.get(ack.sequence())).onPresent(probe -> acceptProbeAckIfFromTarget(ack, probe));
    }

    /// A mismatched ack (claimed `from` differs from the probed target) is NOT
    /// alive-evidence for the target and does NOT consume the pending probe — the
    /// timeout path still escalates (indirect probes / SUSPECT) normally. A verified
    /// ack is a healthy local round: the Lifeguard LHM score decays.
    private void acceptProbeAckIfFromTarget(Ack ack, PendingProbe probe) {
        requireConfined("acceptProbeAckIfFromTarget");
        if (!probe.targetId().equals(ack.from())) {
            LOG.warn("SWIM Ack.from mismatch (Wave-6): ack seq {} claims from {} but the probe targeted {} — "
                    + "ignored as alive-evidence",
                     ack.sequence(),
                     ack.from().id(),
                     probe.targetId().id());

            return;
        }

        pendingProbes.remove(ack.sequence());
        // Fix 1 (#336): a verified Ack round-trip proves peers can reach this node right now.
        recordInboundReachability();
        lhmDecrement("verified probe ack from " + ack.from().id());
        acceptAliveEvidence(ack.from());
    }

    /// Direct alive-evidence for `peer` from a VERIFIED probe-ack: promote to ALIVE if
    /// needed; even if already ALIVE, record ever-seen-healthy and emit HealthyObserved
    /// on the first such edge.
    ///
    /// P2 reconnection: a verified probe-ack is genuine proof this node is no longer isolated;
    /// the isolation latch clear + isolation-era FAULTY backlog expiry happen in
    /// [#recordHealthyAndEmit] (the single HEALTHY-edge chokepoint this routes through).
    /// A retired identity (boot-token conflict) is refused here, the single entry for probe-ack alive
    /// evidence: a same-address new process answering a probe must never revive the retired member.
    private void acceptAliveEvidence(NodeId peer) {
        if (!inMembershipScope(peer) || isRetired(peer)) {
            return;
        }

        markAliveIfNeeded(peer);
        option(members.get(peer)).filter(m -> m.state() == MemberState.ALIVE)
              .onPresent(m -> recordHealthyAndEmit(m.nodeId(),
                                                   m.incarnation()));
    }

    /// Clear the self-isolation latch on the first reconnection evidence and expire the
    /// isolation-era FAULTY backlog (P2). A no-op when not isolated.
    private void clearIsolationOnReconnect(NodeId peer) {
        if (!unlatchSelfIsolation()) {
            return;
        }

        var dropped = piggybackBuffer.expireFaultyUpdates();

        LOG.warn("SWIM rejoin after self-isolation (reconnection evidence from {}): expired {} isolation-era "
                + "FAULTY dissemination entries — not gossiping stale death verdicts into the healed cluster",
                 peer.id(),
                 dropped);
    }

    /// Clear the latch; `true` when it was set. Runs on [#stateExecutor] (#3529), the same executor as the
    /// detector's all-FAULTY check and latch write, so a revival cannot slip between them (#1990).
    private boolean unlatchSelfIsolation() {
        requireConfined("unlatchSelfIsolation");
        var wasIsolated = selfIsolated;

        selfIsolated = false;

        return wasIsolated;
    }

    private void forwardRelay(Ack ack) {
        option(pendingRelays.get(ack.sequence())).onPresent(relay -> forwardAckIfFromTarget(ack, relay));
    }

    /// Wave-6 Ack.from() check on the relay path: the ack answering a relayed probe
    /// must come from the relayed-probe target; a mismatch is neither forwarded nor
    /// counted as alive-evidence (and does not consume the pending relay). On a match
    /// the relayer itself pinged the target directly, so the ack is direct
    /// alive-evidence for the relayer too (pre-fix behavior, now verified).
    /// The requester is told of its own suspicion, if this node holds one ([#tellingSuspicion]). The forwarded Ack
    /// names the target as its sender, so the byte budget is that of the target's id.
    private void forwardAckIfFromTarget(Ack ack, RelayInfo relay) {
        requireConfined("forwardAckIfFromTarget");
        if (!relay.targetId().equals(ack.from())) {
            LOG.warn("SWIM Ack.from mismatch (Wave-6, relay): ack seq {} claims from {} but the relayed probe "
                    + "targeted {} — not forwarded, ignored as alive-evidence",
                     ack.sequence(),
                     ack.from().id(),
                     relay.targetId().id());

            return;
        }

        pendingRelays.remove(ack.sequence());
        acceptAliveEvidence(ack.from());
        var piggyback = tellingSuspicion(relay.requesterId(),
                                         ack.piggyback(),
                                         leadingIdentityCount(ack.piggyback(), ack.from()),
                                         Option.none(),
                                         PiggybackBuffer.piggybackBudgetFor(ack.from()));
        var forwardAck = Ack.ack(ack.from(), relay.originalSequence(), piggyback);

        transport.send(relay.requesterAddress(), forwardAck);
    }

    private void handlePingReq(InetSocketAddress requesterAddress, PingReq pingReq) {
        option(members.get(pingReq.target())).onPresent(target -> relayPingReq(requesterAddress, pingReq, target));
    }

    private void handleAnnounce(InetSocketAddress sender, Announce announce) {
        if (!inMembershipScope(announce.nodeInfo().id())) {
            return;
        }

        var expectedName = config.clusterName();
        // Cross-cluster ANNOUNCE gate. Both sides must CLAIM a name for the comparison to mean
        // anything: an empty expectation is "this node was not told its cluster", and an empty
        // announced name is "the sender did not tell us its cluster" — neither is evidence of a
        // mismatch, and treating them as one would reject honest peers.
        //
        // That asymmetry is what makes arming this upgrade-safe. During a mixed-version window a
        // named node accepts an unnamed peer's ANNOUNCE, and an unnamed node short-circuits on its
        // own empty expectation, so membership survives in both directions; the gate becomes
        // effective only once every node carries a name. Protection is absent during the window,
        // which is exactly the status quo — never a regression.
        //
        // Note this is the ONLY cross-cluster ANNOUNCE isolation: the transport's
        // `isAnnounceAllowed` is a per-source RATE LIMITER, not an allowlist. Accepting a foreign
        // ANNOUNCE clears tombstones and introduces the sender as an observed member, so the
        // realistic failure this catches is a stale or copy-pasted seed list pointing at another
        // cluster's addresses — the wire-level counterpart to `Main.verifyClusterLabelConsistency`.
        if (!expectedName.isEmpty() && !announce.clusterName().isEmpty() && !expectedName.equals(announce.clusterName())) {
            LOG.warn("ANNOUNCE from {} rejected: cluster name mismatch (got '{}', expected '{}')",
                     announce.nodeInfo().id().id(),
                     announce.clusterName(),
                     expectedName);

            return;
        }
        // Authoritative liveness: a node announcing ITSELF is proof it is alive.
        // Clear any tombstone UNCONDITIONALLY (whether or not the id is still resident):
        // with the FAULTY-edge tombstone, a killed-then-returning node is frequently
        // still present as FAULTY when its self-ANNOUNCE arrives, so the clear must not
        // be gated on absence. A dead node never self-announces, so this cannot reopen
        // the oscillation; this is what preserves partition-heal (suite 12 S06).
        // Boot-token gate (owner ruling, session 28): a different process for a known identity retires it —
        // the old process is treated as dead, the new one refused. A token this node has not seen proven
        // (unknown, or different from the recorded one) is NOT presented to the registry from the datagram
        // alone: the source is probed first and the token is admitted only when the answer carries it
        // ([#confirmAddressCandidate]). A recorded or zero token, and a retired identity, go straight to the registry.
        var id = announce.nodeInfo().id();
        var needsProof = announce.bootToken() != 0L && bootTokenOf(id) != announce.bootToken() && !isRetired(id);

        if (!needsProof && !admitsBootToken(id, announce.bootToken())) {
            refuseAnnounce(sender, id);

            return;
        }

        routeByAddressPin(sender, announce, needsProof);
    }

    /// A node's own identity: what a peer confirms an ANNOUNCE's boot token against. Empty while the node has no
    /// incarnation or no token yet.
    private List<MembershipUpdate> selfIdentity() {
        var incarnation = selfIncarnation.get();
        var token = selfBootToken.get();

        return incarnation == 0 || token == 0L
               ? List.of()
               : List.of(MembershipUpdate.membershipUpdate(selfId,
                                                           MemberState.ALIVE,
                                                           incarnation,
                                                           selfAddress,
                                                           token,
                                                           selfLabels));
    }

    /// The gossip of an Ack, with this node's own identity first. The identity is the current one, not the buffered
    /// self-ALIVE: a refutation is added at the end of the buffer, so an older entry may be peeked before it. A
    /// buffered self-ALIVE is left out, since the identity twice would not fit a datagram for a node with a long id.
    /// The identity is the one thing that is never dropped; its bytes and `reservedBytes` are kept free of gossip.
    private List<MembershipUpdate> ackPiggyback(int reservedBytes) {
        var identity = selfIdentity();
        var gossip = piggybackBuffer.peekUpdates(config.maxPiggyback(),
                                                 piggybackBudgetBytes,
                                                 reservedBytes + estimatedBytesOf(identity));
        var ordered = new ArrayList<>(identity);

        gossip.stream().filter(update -> identity.isEmpty() || !update.nodeId()
                                                                      .equals(selfId)).forEach(ordered::add);
        while (ordered.size() > Math.max(1, identity.size()) && estimatedBytesOf(ordered) > piggybackBudgetBytes || ordered.size() > config.maxPiggyback()) {
            ordered.removeLast();
        }

        return List.copyOf(ordered);
    }

    /// [#ackPiggyback] with a death notice appended after trimming (#3028 design §3.3): one entry beyond
    /// `maxPiggyback`, and trailing gossip trimmed again while the byte budget is exceeded, never the leading
    /// identity. So the notice never evicts the identity and survives `maxPiggyback = 1`. A suspicion of the
    /// `receiver` itself is told as well ([#tellingSuspicion]).
    private List<MembershipUpdate> ackPiggybackWith(NodeId receiver, Option<MembershipUpdate> notice) {
        var piggyback = ackPiggyback(reservedBytes(receiver, notice));

        return tellingSuspicion(receiver,
                                piggyback,
                                leadingIdentityCount(piggyback, selfId),
                                notice,
                                piggybackBudgetBytes);
    }

    /// The bytes [#tellingSuspicion] adds to a message to `receiver`; gossip peeked without them would be cut unsent.
    private int reservedBytes(NodeId receiver, Option<MembershipUpdate> extra) {
        return suspicionOf(receiver).map(PiggybackBuffer::estimatedBytes)
                          .or(0) + extra.map(PiggybackBuffer::estimatedBytes)
                                        .or(0);
    }

    /// `entries` plus `extra`, plus the suspicion this node holds of the `receiver`, if any (#4797): only the receiver
    /// can refute it, and a holder that learned it by gossip does not have it in its buffer. It goes beyond
    /// `maxPiggyback` ([#appendBeyondCap]). Its bytes are reserved before `extra` is added, so gossip gives way first,
    /// then `extra`, never the suspicion. The guarantee is per message sent: a holder that sends the suspect nothing
    /// inside the suspicion window still expires it.
    private List<MembershipUpdate> tellingSuspicion(NodeId receiver,
                                                    List<MembershipUpdate> entries,
                                                    int floor,
                                                    Option<MembershipUpdate> extra,
                                                    int budgetBytes) {
        var suspicion = suspicionOf(receiver);
        int reservedBytes = suspicion.map(PiggybackBuffer::estimatedBytes).or(0);
        var withExtra = extra.map(entry -> appendBeyondCap(entries, floor, budgetBytes - reservedBytes, entry))
                             .or(entries);

        return suspicion.map(entry -> appendBeyondCap(withExtra, floor, budgetBytes, entry))
                        .or(withExtra);
    }

    private Option<MembershipUpdate> suspicionOf(NodeId nodeId) {
        return option(members.get(nodeId)).filter(member -> member.state() == MemberState.SUSPECT)
                     .map(this::snapshotUpdate);
    }

    private static int leadingIdentityCount(List<MembershipUpdate> piggyback, NodeId sender) {
        return piggyback.isEmpty() || !piggyback.getFirst()
                                                .nodeId()
                                                .equals(sender)
               ? 0
               : 1;
    }

    /// Append `extra` past the `maxPiggyback` count: entries after the first `floor` are trimmed from the tail while
    /// the list with `extra` exceeds `budgetBytes`; `extra` itself is always sent.
    private static List<MembershipUpdate> appendBeyondCap(List<MembershipUpdate> entries,
                                                          int floor,
                                                          int budgetBytes,
                                                          MembershipUpdate extra) {
        var ordered = new ArrayList<>(entries);
        var extraBytes = PiggybackBuffer.estimatedBytes(extra);

        while (ordered.size() > floor && estimatedBytesOf(ordered) + extraBytes > budgetBytes) {
            ordered.removeLast();
        }

        ordered.add(extra);

        return List.copyOf(ordered);
    }

    /// The death notice a Ping earns (#3028 design §3.2): the pinger's own self-`Alive` is the claim compared with the
    /// record, and so is the entry for the requester a relayer names in `onBehalfOf` (D3, [#requesterIdentity]).
    /// Every other third-party `Alive` in the piggyback is gossip, already refused by the death-record gate, and earns
    /// no notice.
    private Option<MembershipUpdate> pingDeathNotice(Ping ping) {
        return Option.from(ping.piggyback()
                               .stream()
                               .filter(update -> isAnswerable(ping,
                                                              update.nodeId()))
                               .flatMap(update -> deathNoticeFor(update).stream())
                               .findFirst());
    }

    private static boolean isAnswerable(Ping ping, NodeId claimant) {
        return claimant.equals(ping.from()) || ping.onBehalfOf()
                                                   .filter(claimant::equals)
                                                   .isPresent();
    }

    /// `Faulty(X, record.incarnation, record.bootToken)` for an `Alive` claim the death record answers with a notice
    /// ([DeathRecord#answersWithNotice]). The claimant refutes it through [#handleSelfUpdate]: an equal incarnation
    /// bumps to `max + 1`.
    private Option<MembershipUpdate> deathNoticeFor(MembershipUpdate claim) {
        return option(deathRecords.get(claim.nodeId())).filter(_ -> claim.state() == MemberState.ALIVE)
                     .filter(record -> record.answersWithNotice(claim.incarnation(),
                                                                claim.bootToken()))
                     .map(record -> MembershipUpdate.membershipUpdate(claim.nodeId(),
                                                                      MemberState.FAULTY,
                                                                      record.incarnation(),
                                                                      claim.address(),
                                                                      record.bootToken(),
                                                                      claim.labels()));
    }

    private static int estimatedBytesOf(List<MembershipUpdate> updates) {
        return updates.stream()
                      .mapToInt(PiggybackBuffer::estimatedBytes)
                      .sum();
    }

    private static boolean provesToken(Ack ack, Announce announce) {
        return announce.bootToken() == 0L || ack.piggyback()
                                                .stream()
                                                .anyMatch(update -> update.nodeId()
                                                                          .equals(ack.from()) && update.bootToken() == announce.bootToken());
    }

    /// The pin is keyed by NodeId. That equals (NodeId, boot token): a token that differs from the recorded one is
    /// never admitted without the process answering with it, and a confirmed different token retires the identity
    /// (terminal removal), so no re-pin path exists. A new process therefore takes a new NodeId and is pinned afresh.
    ///
    /// A member's SWIM address is pinned to the process identity: the first address that both announced it and
    /// answered a probe as that member. An ANNOUNCE from the pinned address is accepted; from any other address
    /// it is refused outright; with no pin yet, or a token still to prove, it only earns the source address one probe.
    private void routeByAddressPin(InetSocketAddress sender, Announce announce, boolean needsProof) {
        var id = announce.nodeInfo().id();
        var source = sender.getAddress();

        if (source == null) {
            return;
        }

        var pinned = addressPins.get(id);

        if (pinned == null) {
            probeAddressCandidate(sender, announce);
        } else if (pinned.equals(source) && needsProof) {
            probeAddressCandidate(sender, announce);
        } else if (pinned.equals(source)) {
            acceptAnnounce(sender, announce, false);
        } else {
            reportAddressConflict(id, pinned, source, "an ANNOUNCE");
        }
    }

    private void probeAddressCandidate(InetSocketAddress sender, Announce announce) {
        requireConfined("probeAddressCandidate");
        var id = announce.nodeInfo().id();
        var now = nowMs();
        var alreadyProbed = addressCandidates.values()
                                             .stream()
                                             .anyMatch(candidate -> candidate.member()
                                                                             .equals(id)
                                                                    && candidate.source()
                                                                                .equals(sender)
                                                                    && now - candidate.issuedAt() < ADDRESS_CANDIDATE_REPROBE_MS);

        if (alreadyProbed) {
            return;
        }

        evictOldestCandidateIfFull();
        var sequence = sequenceCounter.incrementAndGet();

        addressCandidates.put(sequence, new AddressCandidate(announce, sender, now));
        transport.send(sender,
                       Ping.ping(selfId, sequence, List.of()));
    }

    private void evictOldestCandidateIfFull() {
        requireConfined("evictOldestCandidateIfFull");
        if (addressCandidates.size() < MAX_ADDRESS_CANDIDATES) {
            return;
        }

        addressCandidates.entrySet()
                         .stream()
                         .min(Comparator.comparingLong(entry -> entry.getValue()
                                                                     .issuedAt()))
                         .ifPresent(oldest -> addressCandidates.remove(oldest.getKey()));
    }

    private void sweepAddressCandidates() {
        sweepAddressCandidates(nowMs());
    }

    /// Test-only: one candidate sweep evaluated `aheadMs` from now.
    @Contract
    void sweepAddressCandidatesForTest(long aheadMs) {
        onStateExecutorForTest(() -> sweepAddressCandidates(nowMs() + aheadMs));
    }

    private void sweepAddressCandidates(long now) {
        addressCandidates.values()
                         .removeIf(candidate -> now - candidate.issuedAt() > ADDRESS_CANDIDATE_TTL_MS || !inMembershipScope(candidate.member()));
    }

    /// Confirmation proves identity, not health: it pins an address and admits a token, and it never marks the member alive.
    /// An ack that answers a probe sent to an unconfirmed source address pins that address — only when it names the
    /// announced member, carries the probe's sequence and arrives from the address the probe went to. Anything
    /// else leaves the candidate in place.
    private boolean confirmAddressCandidate(InetSocketAddress sender, Ack ack) {
        requireConfined("confirmAddressCandidate");
        var candidate = addressCandidates.get(ack.sequence());

        if (candidate == null || !answers(candidate, sender, ack) || !addressCandidates.remove(ack.sequence(), candidate)) {
            return false;
        }

        var id = ack.from();
        var announce = candidate.announce();

        if (!provesToken(ack, announce)) {
            reportIdentityConflict(id, sender.getAddress());

            return true;
        }

        if (!admitsBootToken(id, announce.bootToken())) {
            refuseAnnounce(candidate.source(), id);

            return true;
        }

        var pinned = addressPins.putIfAbsent(id, sender.getAddress());

        if (pinned == null || pinned.equals(sender.getAddress())) {
            acceptAnnounce(candidate.source(), announce, pinned == null);
        } else {
            reportAddressConflict(id, pinned, sender.getAddress(), "an ANNOUNCE");
        }

        return true;
    }

    private static boolean answers(AddressCandidate candidate, InetSocketAddress sender, Ack ack) {
        var announced = candidate.member();
        var probed = candidate.source().getAddress();

        return announced.equals(ack.from()) && probed.equals(sender.getAddress());
    }

    private boolean dueForReport(String key) {
        requireConfined("dueForReport");
        var now = nowMs();
        var last = addressConflictReportedAt.get(key);

        if (last != null && now - last < ADDRESS_CONFLICT_REPORT_WINDOW_MS) {
            return false;
        }

        if (addressConflictReportedAt.size() >= MAX_ADDRESS_CONFLICT_KEYS) {
            addressConflictReportedAt.clear();
        }

        addressConflictReportedAt.put(key, now);

        return true;
    }

    /// The address a gossiped update may give a member. A pinned member's address changes only through a confirmed
    /// ANNOUNCE, so gossip carrying another IP for it keeps the resident address (or, for a member being re-admitted,
    /// the pinned IP with the gossiped port) and raises the address-conflict warning, throttled like the ANNOUNCE case.
    /// An unresolved gossiped address cannot be compared and is not taken for a pinned member, without a warning.
    private InetSocketAddress addressUnderPin(MembershipUpdate update, Option<InetSocketAddress> resident) {
        var pinned = addressPins.get(update.nodeId());
        var gossiped = update.address();

        if (pinned == null) {
            return gossiped;
        }

        var gossipedIp = gossiped.getAddress();

        if (gossipedIp != null && gossipedIp.equals(pinned)) {
            return gossiped;
        }

        if (gossipedIp != null) {
            reportAddressConflict(update.nodeId(), pinned, gossipedIp, "gossip");
        }

        return resident.filter(address -> pinned.equals(address.getAddress()))
                       .fold(() -> new InetSocketAddress(pinned,
                                                         gossiped.getPort()),
                             address -> address);
    }

    private Unit reportAddressConflict(NodeId id, InetAddress pinned, InetAddress attempted, String carrier) {
        if (!dueForReport(id.id() + "@" + attempted.getHostAddress())) {
            LOG.debug("SWIM {} for {} from {} refused again: pinned to {}", carrier, id.id(), attempted, pinned);

            return Unit.unit();
        }

        return OperatorWarnings.raise(LOG,
                                      operatorWarningSink,
                                      SWIM_MEMBER_ADDRESS_CONFLICT,
                                      id.id(),
                                      "SWIM member {} is pinned to address {}; {} for it from {} was refused. "
                                     + "A replacement process takes a new NodeId; a live process whose address changed "
                                     + "must be replaced under a fresh NodeId",
                                      id.id(),
                                      pinned.getHostAddress(),
                                      carrier,
                                      attempted.getHostAddress());
    }

    private Unit reportIdentityConflict(NodeId id, InetAddress source) {
        if (!dueForReport("token:" + id.id() + "@" + source.getHostAddress())) {
            return Unit.unit();
        }

        return OperatorWarnings.raise(LOG,
                                      operatorWarningSink,
                                      SWIM_MEMBER_IDENTITY_CONFLICT,
                                      id.id(),
                                      "SWIM member {} was announced from {} with a process token its live process did not "
                                     + "answer with; the ANNOUNCE was ignored and nothing was retired",
                                      id.id(),
                                      source.getHostAddress());
    }

    /// The accepted ANNOUNCE: tombstone clear, introduction, dial hint and join ack, all addressed to `sender`, which
    /// is the pinned address. `firstPin` is the one moment an already-resident member (gossip- or seed-introduced)
    /// takes the confirmed address.
    private void acceptAnnounce(InetSocketAddress sender, Announce announce, boolean firstPin) {
        requireConfined("acceptAnnounce");
        tombstones.remove(announce.nodeInfo().id());
        if (!members.containsKey(announce.nodeInfo().id())) {
            // Direct liveness evidence: a self-ANNOUNCE datagram is a node speaking for ITSELF
            // (canonical SWIM positive liveness), NOT third-party gossip. Introduce it in the
            // LOCAL-ONLY `OBSERVED` birth state (#336/#241) — no suspect-timer armed at birth, so
            // it never races a later probe-ack toward FAULTY, yet not counted ALIVE/HEALTHY until a
            // real probe-ack confirms it (or a gossiped Alive arrives). Third-party gossip
            // (`applyUpdate`/`applyNewMember`) introduces an unknown ALIVE member ALIVE and an
            // unknown FAULTY member via its co-confirmation path, but an unknown SUSPECT is hearsay
            // and is ALSO born OBSERVED ([#applyNewSuspectMember]) — only our own probing escalates it.
            //
            // #231 invariant preserved: the OBSERVED introduction is routed THROUGH the
            // tombstone gate (`introduceAnnouncedObserved` -> `blockedByTombstone`), never
            // around it. A proven-dead id is therefore NOT revived by a bare ANNOUNCE at
            // an incarnation that does not strictly exceed the tombstone. (The
            // unconditional tombstone-CLEAR above is the partition-heal path and is what a
            // GENUINE returning node relies on; the gate here is the residual safety net.)
            //
            // FIX B — the SWIM probe address is taken from the ANNOUNCE SOURCE IP
            // (kernel-resolved, asymmetry-proof) rather than the gossiped hostname routed
            // through async DNS, falling back to the advertised address when no source IP
            // is available (cold-boot static seeds / NAT). `JoinAnnounced` (below) still
            // fires, so the QUIC reachability probe proceeds — formation is unaffected.
            introduceAnnouncedObserved(announce, swimProbeAddressFor(sender, announce.nodeInfo()));
        } else if (firstPin) {
            refreshProbeAddressIfChanged(announce.nodeInfo().id(),
                                         swimProbeAddressFor(sender, announce.nodeInfo()));
        }
        // Attach the dial-preferred QUIC address: the IP the ANNOUNCE datagram physically
        // arrived from (already-resolved by the OS) combined with the peer's advertised QUIC
        // port — NOT the SWIM source port. This lets the QUIC transport dial a concrete IP
        // instead of synchronously re-resolving the gossiped hostname (membership v2 §5).
        deliverObservation(new SwimObservation.JoinAnnounced(announce.nodeInfo()
                                                                     .withResolvedAddress(resolvedQuicAddress(sender,
                                                                                                              announce.nodeInfo())),
                                                             announce.clusterName(),
                                                             announce.incarnation()));
        replyWithMembershipSnapshot(sender,
                                    announce.nodeInfo().id(),
                                    announceDeathNotice(sender, announce));
    }

    /// Join ack: answer an accepted ANNOUNCE with this node's current view, so the joiner learns the
    /// cluster without depending on what the piggyback buffer still retains (#1783). An update is evicted
    /// after `maxDisseminations` peeks, and a member is only ever gossiped TO the peers its gossiper probes,
    /// so two nodes that join at different times can each miss the other's join gossip for good.
    ///
    /// The view rides as unsolicited `Ack`s (sequence [#SYNC_ACK_SEQUENCE], which no pending probe ever
    /// carries) — no new wire type. The receiver merges the pages through `processPiggyback`, i.e. the SAME
    /// `applyUpdate` precedence as gossip (boot-token gate, tombstone gate, incarnation and state ordering),
    /// so a stale entry can never resurrect a FAULTY or removed member. The joiner's own pings then carry
    /// its self-ALIVE to every member it just learned, which closes the other direction.
    /// Bounded: at most [#SYNC_MAX_DATAGRAMS] datagrams, each within the piggyback byte budget. The member
    /// order is shuffled per reply, so the ANNOUNCE retries (every 500ms until the join ack arrives) cover a view
    /// larger than one reply.
    ///
    /// A death notice (#3028 design §3.2, D1c) follows the pages as one more datagram, so an ANNOUNCE the death record
    /// refused still learns why. The refusal never goes through [#refuseAnnounce], whose `IdentityRefused` makes the
    /// receiver exit.
    @Contract
    private void replyWithMembershipSnapshot(InetSocketAddress sender,
                                             NodeId announcer,
                                             Option<MembershipUpdate> notice) {
        var pages = PiggybackBuffer.pack(snapshotFor(announcer),
                                         config.maxPiggyback(),
                                         piggybackBudgetBytes,
                                         SYNC_MAX_DATAGRAMS);

        if (pages.isEmpty()) {
            // The ack is also the joiner's stop signal: a view with nothing to tell must still answer.
            transport.send(sender,
                           Ack.ack(selfId,
                                   SYNC_ACK_SEQUENCE,
                                   notice.stream().toList()));

            return;
        }

        pages.forEach(page -> transport.send(sender, Ack.ack(selfId, SYNC_ACK_SEQUENCE, page)));
        notice.onPresent(entry -> transport.send(sender,
                                                 Ack.ack(selfId, SYNC_ACK_SEQUENCE, List.of(entry))));
    }

    /// The ANNOUNCE's incarnation and boot token are the claim compared with the death record (#3028 design §3.2).
    private Option<MembershipUpdate> announceDeathNotice(InetSocketAddress sender, Announce announce) {
        return deathNoticeFor(MembershipUpdate.membershipUpdate(announce.nodeInfo().id(),
                                                                MemberState.ALIVE,
                                                                announce.incarnation(),
                                                                sender,
                                                                announce.bootToken(),
                                                                announce.nodeInfo().labels()));
    }

    /// Live members worth telling a joiner about: ALIVE and SUSPECT (hearsay the joiner's own merge rules
    /// weigh). FAULTY is excluded — a joiner gains nothing from a death it cannot act on, and OBSERVED is
    /// local-only and never serialized ([#addMemberUpdate]).
    private List<MembershipUpdate> snapshotFor(NodeId announcer) {
        var view = members.values()
                          .stream()
                          .filter(member -> !member.nodeId()
                                                   .equals(announcer))
                          .filter(member -> member.state() == MemberState.ALIVE || member.state() == MemberState.SUSPECT)
                          .filter(member -> inMembershipScope(member.nodeId()))
                          .map(this::snapshotUpdate)
                          .collect(Collectors.toCollection(ArrayList::new));

        Collections.shuffle(view);

        return view;
    }

    private MembershipUpdate snapshotUpdate(SwimMember member) {
        return MembershipUpdate.membershipUpdate(member.nodeId(),
                                                 member.state(),
                                                 member.incarnation(),
                                                 member.address(),
                                                 bootTokenOf(member.nodeId()),
                                                 gossipLabels(member.labels()),
                                                 accuserOf(member));
    }

    /// Whose failed probe speaks against `member` (#4798): this node's own if it failed, else another one's, passed on
    /// under its name. Empty for a member nobody accuses, or one that only a transport hint speaks against.
    private Option<NodeId> accuserOf(SwimMember member) {
        return option(suspicions.get(member.nodeId())).filter(_ -> member.state() == MemberState.SUSPECT || member.state() == MemberState.FAULTY)
                     .map(Suspicion::confirmers)
                     .flatMap(this::ownElseAnyAccuser);
    }

    private Option<NodeId> ownElseAnyAccuser(Set<NodeId> accusers) {
        return accusers.contains(selfId)
               ? some(selfId)
               : Option.from(accusers.stream().findFirst());
    }

    /// Derive the dial-preferred QUIC address for an announcing peer: the ANNOUNCE source IP
    /// (resolved by the kernel) combined with the peer's advertised QUIC port. Falls back to
    /// the advertised address when the source IP is unavailable (defensive — never NPEs).
    private NodeAddress resolvedQuicAddress(InetSocketAddress sender, NodeInfo nodeInfo) {
        return Option.option(sender.getAddress())
                     .map(resolvedIp -> new NodeAddress(resolvedIp.getHostAddress(),
                                                        nodeInfo.address().port()))
                     .or(nodeInfo.address());
    }

    /// Derive the authoritative SWIM listen address for a peer from its `NodeInfo`.
    /// `NodeInfo.address()` carries the cluster's primary transport port (e.g. QUIC);
    /// SWIM listens on `port + swimPortOffset`. Applied uniformly at every site that
    /// learns a peer's address from a SWIM control message (ANNOUNCE/Ping/Ack).
    /// Defaults preserve legacy behavior (offset == 0).
    private InetSocketAddress swimAddressFor(NodeInfo nodeInfo) {
        return new InetSocketAddress(nodeInfo.address().host(),
                                     nodeInfo.address().port() + config.swimPortOffset());
    }

    /// FIX B — SWIM probe target for an announcing peer, derived from the ANNOUNCE
    /// SOURCE IP (resolved by the kernel) combined with the SWIM port. The SWIM port
    /// keeps the existing `swimPortOffset` derivation (`advertised QUIC port + offset`),
    /// identical to [#swimAddressFor], so the dial/probe port math stays consistent with
    /// [#dialInfoFor]'s inverse. The source IP is asymmetry-proof: it is the address the
    /// datagram physically arrived from, so the very next probe targets a proven-reachable
    /// IP rather than re-resolving the gossiped hostname through async DNS. Falls back to
    /// the advertised host when no source IP is available (cold-boot static seeds and
    /// NAT/non-Docker envs where source-IP != advertised host) — resolution is never
    /// mandatory.
    private InetSocketAddress swimProbeAddressFor(InetSocketAddress sender, NodeInfo nodeInfo) {
        var swimPort = nodeInfo.address().port() + config.swimPortOffset();

        return Option.option(sender.getAddress())
                     .map(resolvedIp -> new InetSocketAddress(resolvedIp.getHostAddress(),
                                                              swimPort))
                     .or(swimAddressFor(nodeInfo));
    }

    /// Introduce a self-announced member in the LOCAL-ONLY `OBSERVED` birth state (#336/#241),
    /// routed THROUGH the tombstone gate (#231): a proven-dead id whose tombstone the preceding
    /// unconditional clear did not remove — or one at an incarnation that does not strictly exceed
    /// the tombstone — is refused here too, never resurrected off a bare ANNOUNCE. On admission the
    /// member is recorded OBSERVED (no suspect-timer armed at birth), the first-sighting is stamped
    /// (so the join-deadline escalation runs if it never acks), and `notifyMemberJoined` fires (QUIC
    /// dial set + listener). Deliberately NOT counted ALIVE/HEALTHY yet: it does NOT set
    /// `everSeenHealthy`, does NOT emit `HealthyObserved`, and is NOT disseminated (`addMemberUpdate`
    /// drops OBSERVED) — a real probe-ack ([#markAliveIfNeeded]) or a gossiped Alive promotes it to
    /// ALIVE. Like the gossip-SUSPECT-of-unknown path ([#applyNewSuspectMember]), an unconfirmed
    /// member is born OBSERVED; an unknown ALIVE/FAULTY gossip is still honoured in its gossiped state.
    private void introduceAnnouncedObserved(Announce announce, InetSocketAddress probeAddress) {
        requireConfined("introduceAnnouncedObserved");
        if (blockedByDeathRecord(announce.nodeInfo().id(),
                                 announce.incarnation(),
                                 announce.bootToken()) || blockedByTombstone(announce.nodeInfo().id(),
                                                                             announce.incarnation())) {
            return;
        }

        var member = SwimMember.swimMember(announce.nodeInfo().id(),
                                           MemberState.OBSERVED,
                                           announce.incarnation(),
                                           probeAddress,
                                           announce.nodeInfo().labels());

        if (!storeScopedMember(member.nodeId(), member)) {
            return;
        }

        memberFirstSeenAt.putIfAbsent(member.nodeId(), nowMs());
        notifyMemberJoined(member);
    }

    /// A resident member (introduced by gossip or as a seed) takes the address its pin was just confirmed from.
    /// Called only at the moment of the first pin; once pinned, the address of a member never follows a later
    /// ANNOUNCE — an ANNOUNCE from another address is refused ([#routeByAddressPin]).
    private void refreshProbeAddressIfChanged(NodeId nodeId, InetSocketAddress freshProbeAddress) {
        Option.option(members.get(nodeId))
              .filter(member -> !member.address()
                                       .equals(freshProbeAddress))
              .onPresent(member -> adoptFreshProbeAddress(member, freshProbeAddress));
    }

    private void adoptFreshProbeAddress(SwimMember member, InetSocketAddress freshProbeAddress) {
        LOG.info("SWIM probe address for {} set {} -> {} (address pin confirmed)",
                 member.nodeId().id(),
                 member.address(),
                 freshProbeAddress);
        if (!storeScopedMember(member.nodeId(), member.withAddress(freshProbeAddress))) {
            return;
        }
    }

    /// Notify membership-join to BOTH the membership listener and the observation channel.
    /// The `MemberDiscovered` observation feeds the QUIC dial set so every SWIM-known peer
    /// (gossip-learned included), not only directly-announced ones, gets dialed into the mesh.
    @Contract
    private void notifyMemberJoined(SwimMember member) {
        listener.onMemberJoined(member);
        deliverObservation(new SwimObservation.MemberDiscovered(dialInfoFor(member), member.incarnation()));
    }

    /// Derive the peer's QUIC `NodeInfo` from its SWIM probe address: the QUIC port is the
    /// SWIM port minus `swimPortOffset` (inverse of [swimAddressFor]); prefer the kernel-resolved
    /// IP when present (DNS-free dial), else fall back to the address host string. The member's
    /// stored labels (role/source learned via ANNOUNCE) are hydrated into the reconstructed
    /// `NodeInfo`; an empty label map yields an address-only `NodeInfo` exactly as before. The quorum report (#2936)
    /// is state, not identity, and stays out: `NodeInfo` equality includes labels, so carrying it would make one peer
    /// two identities across a report change.
    private NodeInfo dialInfoFor(SwimMember member) {
        var swimAddr = member.address();
        var quicPort = swimAddr.getPort() - config.swimPortOffset();
        var host = Option.option(swimAddr.getAddress()).map(InetAddress::getHostAddress).or(swimAddr.getHostString());

        return NodeInfo.nodeInfo(member.nodeId(),
                                 new NodeAddress(host, quicPort),
                                 withQuorumReport(member.labels(), Map.of()));
    }

    /// Send ANNOUNCE to all seeds every 500ms until this node is acknowledged by a peer or 60 attempts are exhausted.
    ///
    /// Runs on the shared scheduler. Stops once this node is acknowledged by a peer (inbound probe) or after 60 attempts (30s).
    ///
    /// With no seeds the call only seeds this node's identity (incarnation, boot token, labels) and arms no
    /// loop: there is nobody to announce to, and a node that holds its announcement back until it is assigned
    /// (#1840) still answers probes under its real identity meanwhile.
    @Contract
    public void announceJoin(NodeInfo self, String clusterName, long incarnation, List<InetSocketAddress> seeds) {
        announceJoin(self, clusterName, incarnation, 0L, seeds);
    }

    /// As [#announceJoin(NodeInfo,String,long,List)], carrying this process's random `bootToken`
    /// on every ANNOUNCE and self-ALIVE, so peers can tell a same-process heal (same token, higher
    /// incarnation) from a different process reusing this NodeId (refused — terminal removal).
    @Contract
    public void announceJoin(NodeInfo self,
                             String clusterName,
                             long incarnation,
                             long bootToken,
                             List<InetSocketAddress> seeds) {
        stateExecutor.execute(() -> armAnnounce(self, clusterName, incarnation, bootToken, seeds));
    }

    private void armAnnounce(NodeInfo self,
                             String clusterName,
                             long incarnation,
                             long bootToken,
                             List<InetSocketAddress> seeds) {
        requireConfined("armAnnounce");
        // #501: arming is lifecycle state, so it is serialized against start()/stop() by the same
        // lock. Without it the announce loop can be installed after a concurrent stop() has already
        // read announceFuture, leaving a live loop no stop() can reach.
        synchronized (lifecycleLock) {
            if (isStopped()) {
                LOG.info("SWIM ANNOUNCE join refused for node {} — protocol is stopped",
                         self.id().id());

                return;
            }
            // Seed the durable self-incarnation from the boot incarnation BEFORE the
            // announce loop runs. Monotonic max so a re-announce (or a refutation that
            // already advanced the value) never regresses it.
            joinAckReceived = false;
            selfIncarnation.updateAndGet(cur -> Math.max(cur, incarnation));
            selfBootToken.compareAndSet(0L, bootToken);
            selfLabels = withQuorumReport(gossipLabels(self.labels()), selfLabels);
            announceIdentity = option(new AnnounceIdentity(self, clusterName));
            seedAddresses.addAll(seeds);
            if (seeds.isEmpty()) {
                return;
            }

            var attempts = new AtomicInteger(0);
            var future = new AtomicReference<Handle>();
            var task = lifetime.get()
                               .scheduleAtFixedRate(lt -> runAnnounceAttempt(self,
                                                                             clusterName,
                                                                             incarnation,
                                                                             seeds,
                                                                             attempts,
                                                                             future,
                                                                             lt),
                                                    TimeSpan.timeSpan(500).millis());

            future.set(task);
            // A re-announce supersedes the previous loop; stop() ends the lifetime that holds whichever is current.
            announceFuture.getAndSet(option(task)).onPresent(Handle::cancel);
        }
    }

    /// One more ANNOUNCE round to `targets`, answered like the join announce with their membership view
    /// (#1783, #1785) — without the join loop's "stop once probed" cut-off, which a node that has long been
    /// part of the cluster has already tripped.
    ///
    /// Why a member needs it: the reply is merged through this node's membership scope, so a member the
    /// scope did not yet cover when the join ack arrived was dropped, and gossip about it is a one-shot
    /// that is long evicted. When the scope later grows (the node learned the committed electorate), this
    /// is how the dropped members are asked for again (#1803). Nothing here is retried or scheduled; the
    /// caller decides when. Refused after [#stop], like the join loop.
    @Contract
    public void requestMembershipView(NodeInfo self, String clusterName, List<InetSocketAddress> targets) {
        var incarnation = selfIncarnation.get();
        var bootToken = selfBootToken.get();

        targets.stream()
               .takeWhile(_ -> !isStopped())
               .forEach(target -> transport.send(target,
                                                 Announce.announce(self, clusterName, incarnation, bootToken)));
    }

    /// A token that differs from the recorded one, presented by gossip (or a ping) rather than by the member's own
    /// answer to this node's probe: it can retire nothing, because only the member's own answer to a probe identifies its process.
    private boolean isUnprovenTokenConflict(MembershipUpdate update) {
        var known = bootTokenOf(update.nodeId());

        return update.bootToken() != 0L
               && known != 0L
               && known != update.bootToken()
               && !isRetired(update.nodeId());
    }

    /// Boot-token gate for evidence about `peer` (owner ruling, session 28). `0` carries no process
    /// identity and is admitted. The first non-zero token is recorded; an equal token is admitted
    /// (same process — heals exactly as before). A different token retires the identity: the
    /// resident process is treated as dead and the new one is refused, as is every later piece of
    /// evidence for a retired id. Every refusal is counted and logged.
    private boolean admitsBootToken(NodeId peer, long token) {
        return switch (bootTokens.admit(peer, token)) {
            case ADMITTED -> true;
            case CONFLICT -> refuseConflict(peer, token);
            case RETIRED -> refuseRetired(peer, token);
            // The registry cannot answer yet (#2429: ledger not loaded, not writable, node wiped): neither accepted nor a
            // refusal. The evidence is dropped and arrives again with the next probe or gossip round.
            case UNAVAILABLE -> false;
        };
    }

    /// Tell the refused announcer explicitly, so it exits instead of announcing forever.
    private void refuseAnnounce(InetSocketAddress sender, NodeId refused) {
        // A registry that cannot answer yet (#2429: ledger not loaded, node wiped) has not retired the NodeId: telling the
        // announcer its identity is retired would make a healthy process exit. Only a retirement is a refusal.
        if (!isRetired(refused)) {
            return;
        }
        // Write-ahead (#2429): the refusal is answered only once the retirement is durable in this node's ledger.
        bootTokens.retirementDurable(refused).onSuccess(_ -> sendIdentityRefused(sender, refused));
    }

    @Contract
    private void sendIdentityRefused(InetSocketAddress sender, NodeId refused) {
        transport.send(sender,
                       IdentityRefused.identityRefused(selfId,
                                                       refused,
                                                       "NodeId " + refused.id()
                                                      + " belongs to a retired process; start with a fresh identity"));
    }

    private boolean refuseRetired(NodeId peer, long token) {
        LOG.debug("SWIM refused evidence for {} carrying boot token {}: identity already retired by a boot-token conflict",
                  peer.id(),
                  token);

        return false;
    }

    private boolean refuseConflict(NodeId peer, long incoming) {
        LOG.warn("SWIM boot-token conflict for {}: known process token {}, new token {} — the known process is"
                + " treated as DEAD and the new process is REFUSED (terminal removal: recover with a fresh NodeId)",
                 peer.id(),
                 bootTokens.tokenOf(peer),
                 incoming);

        return false;
    }

    /// Retirement listener on the shared registry: whichever layer (SWIM or the QUIC handshake) saw
    /// the conflicting token, the resident process is treated as dead — FAULTY now, unless it already
    /// is — so a same-address new process answering probes can never keep the old member alive.
    private void onRetired(NodeId peer) {
        stateExecutor.execute(() -> applyRetirement(peer));
    }

    private void applyRetirement(NodeId peer) {
        requireConfined("applyRetirement");
        deathRecords.remove(peer);
        option(members.get(peer)).onPresent(this::declareRetiredDead);
    }

    /// A retirement is positive evidence of death: it follows only a boot-token conflict that the member's own answer to
    /// a probe (or a verified handshake) proved, never a partition heal, which keeps the process's token. So the death is
    /// emitted at once, past the cold-boot suppression, the transport veto and the co-confirmation gate (see
    /// [#emitFaultyOrUnknown]). A member already FAULTY gets no new edge, but its earlier edge may have been deferred
    /// before the retirement; the retirement replaces that deferral with the death.
    private void declareRetiredDead(SwimMember member) {
        if (member.state() != MemberState.FAULTY) {
            transitionToFaulty(member);

            return;
        }

        emitFaultyOrUnknown(member.nodeId(), member.incarnation());
    }

    private boolean isRetired(NodeId peer) {
        return bootTokens.isRetired(peer);
    }

    private long bootTokenOf(NodeId peer) {
        return bootTokens.tokenOf(peer);
    }

    /// A self-update about a previous process of this NodeId: it carries a token that is neither
    /// unknown nor this process's own.
    private boolean isAboutAnotherProcess(MembershipUpdate update) {
        return update.bootToken() != 0L
               && selfBootToken.get() != 0L
               && update.bootToken() != selfBootToken.get();
    }

    /// Count of evidence refused by the boot-token gate — observability for the terminal-removal rule.
    public long bootTokenRefusals() {
        return bootTokens.refusals();
    }

    /// Bind this protocol's operator warnings to the node's cluster event log (#1574). Until this is
    /// called, a warning is logged and nothing more.
    public Unit setOperatorWarningSink(OperatorWarningSink sink) {
        operatorWarningSink = sink;

        return Unit.unit();
    }

    /// Install the node's boot-token registry — the SAME instance the QUIC transport admits Hellos
    /// through — before any peer evidence arrives. The registry's own token is this process's.
    public Unit setBootTokens(BootTokens registry) {
        stateExecutor.execute(() -> installBootTokens(registry));

        return Unit.unit();
    }

    private void installBootTokens(BootTokens registry) {
        requireConfined("installBootTokens");
        bootTokens = registry;
        registry.onRetired(this::onRetired);
        selfBootToken.compareAndSet(0L, registry.self());
    }

    /// Whether `peer` was retired by a boot-token conflict (a different process reused its NodeId).
    public boolean isRetiredIdentity(NodeId peer) {
        return isRetired(peer);
    }

    /// Whether this node itself cannot reach `peer`: its own probe failed, its transport holds current death evidence
    /// and the suspicion is at least [`#TRANSPORT_HINT_SUSPECT_FLOOR_MS`] old (#4798). A statement about THIS node, for
    /// its own decision to stop: with one accuser `peer` stays SUSPECT and nothing is gossiped, so never use it to act
    /// on `peer`. It becomes true at a tick; an ack or the link coming back ends it at once, and the next tick reports
    /// that ([`SwimObservation.UnreachableForMeChanged`]).
    public boolean isUnreachableForMe(NodeId peer) {
        return option(unreachableForMe.get(peer)).filter(suspicion -> suspicions.get(peer) == suspicion)
                     .filter(_ -> hasCurrentTransportDeathHint(peer))
                     .isPresent();
    }

    /// Per-peer health view used by transport-side gates (e.g. `swimHealthGate`
    /// in `QuicClusterNetwork`). Reads the last edge-emitted health; if none has
    /// been emitted yet (startup window between `addSeedMember` and the first
    /// probe-ack edge), fall back to the live `members` map so an ALIVE seed is
    /// reported HEALTHY rather than UNKNOWN. Resolves the 1–2s startup window
    /// where the gate would otherwise reject all peers (P3).
    public SwimHealth healthOf(NodeId nodeId) {
        var emitted = lastEmittedHealth.get(nodeId);

        if (emitted != null) {
            return emitted;
        }

        return option(members.get(nodeId)).map(m -> m.state() == MemberState.ALIVE
                                                    ? SwimHealth.HEALTHY
                                                    : SwimHealth.UNKNOWN)
                     .or(SwimHealth.UNKNOWN);
    }

    private void runAnnounceAttempt(NodeInfo self,
                                    String clusterName,
                                    long incarnation,
                                    List<InetSocketAddress> seeds,
                                    AtomicInteger attempts,
                                    AtomicReference<Handle> future,
                                    OwnerLifetime lt) {
        if (joinAckReceived) {
            cancelAnnounce(future, self, "join acknowledged by seed");

            return;
        }

        var attempt = attempts.incrementAndGet();

        LOG.info("SWIM ANNOUNCE join attempt {}/60 for node {} to {} seeds",
                 attempt,
                 self.id().id(),
                 seeds.size());
        // #501: re-checked per seed, not once per attempt. cancel(false) does not interrupt an
        // attempt already inside its sends, and a seed whose host needs resolving can hold one there
        // for the resolver timeout — without this, a stop() during an attempt still announces this
        // node to every remaining seed.
        seeds.stream()
             .takeWhile(_ -> !lt.isEnded())
             .forEach(seed -> transport.send(seed,
                                             Announce.announce(self,
                                                               clusterName,
                                                               incarnation,
                                                               selfBootToken.get())));
        if (attempt >= 60) {
            cancelAnnounce(future, self, "max attempts reached");
        }
    }

    private void cancelAnnounce(AtomicReference<Handle> future, NodeInfo self, String reason) {
        option(future.getAndSet(null)).onPresent(Handle::cancel);
        LOG.info("SWIM ANNOUNCE join stopped for node {} ({})",
                 self.id().id(),
                 reason);
    }

    private void relayPingReq(InetSocketAddress requesterAddress, PingReq pingReq, SwimMember target) {
        requireConfined("relayPingReq");
        var relaySeq = sequenceCounter.incrementAndGet();

        pendingRelays.put(relaySeq,
                          new RelayInfo(pingReq.sequence(), pingReq.from(), requesterAddress, target.nodeId(), nowMs()));
        var requester = requesterIdentity(pingReq.from());
        var gossip = piggybackBuffer.peekUpdates(config.maxPiggyback(),
                                                 piggybackBudgetBytes,
                                                 reservedBytes(target.nodeId(), requester));
        var piggyback = tellingSuspicion(target.nodeId(), gossip, 0, requester, piggybackBudgetBytes);
        var ping = Ping.relayedPing(selfId, relaySeq, piggyback, pingReq.from());

        transport.send(target.address(), ping);
    }

    /// The relayed Ping carries the requester's identity entry as this node holds it (#3028 design §3.2, D3), so the
    /// target's death-record gate applies to it. Appended beyond `maxPiggyback` ([#tellingSuspicion]). The entry is
    /// third-party to the target (this node is the pinger); the Ping's `onBehalfOf` marks it so it earns a death notice ([#pingDeathNotice]).
    private Option<MembershipUpdate> requesterIdentity(NodeId requester) {
        return option(members.get(requester)).map(this::snapshotUpdate);
    }

    /// Promote to ALIVE at the member's OBSERVED incarnation (Wave-6 C4 fix).
    ///
    /// The pre-fix `withIncarnation(member.incarnation() + 1)` FABRICATED a third-party
    /// incarnation advance and gossiped `Alive(X, k+1)` for a REMOTE member — only X
    /// itself may advance X's incarnation. A probe/relay ack proves X is alive at the
    /// incarnation X advertises, nothing more. Consequence (canonical SWIM, accepted):
    /// a stale `Suspect(X, k)` piggyback CAN re-suspect X at the same incarnation; the
    /// refutation is X's OWN job — [#handleSelfUpdate] (`max(cur, incoming) + 1`) and
    /// the proactive [#refreshSelfAlive] round. Refutation ordering is preserved:
    /// `Suspect(X, k)` is refuted by X's own `Alive(X, k+1)`, never by a third party.
    ///
    /// Tombstone gate (#231): an Ack relayed for a FAULTY-resident tombstoned id is NOT
    /// proof of genuine liveness — it carries no incarnation for the target, so treat it
    /// as incarnation 0. A tombstoned id is therefore not flipped ALIVE off a stray Ack;
    /// a real return arrives via self-ANNOUNCE (clears the tombstone) or a higher
    /// incarnation (supersedes). A non-tombstoned member is promoted normally.
    private void markAliveIfNeeded(NodeId nodeId) {
        if (blockedByDeathRecord(nodeId, 0L, 0L) || blockedByTombstone(nodeId, 0L)) {
            return;
        }

        option(members.get(nodeId)).filter(member -> member.state() != MemberState.ALIVE)
              .onPresent(member -> applyAliveFromAck(nodeId, member));
    }

    private void applyAliveFromAck(NodeId nodeId, SwimMember member) {
        requireConfined("applyAliveFromAck");
        var alive = member.withState(MemberState.ALIVE);

        if (!storeScopedMember(nodeId, alive)) {
            return;
        }

        endSuspicion(nodeId);
        faultyStampedAtMs.remove(nodeId);
        addMemberUpdate(alive);
        recordHealthyAndEmit(nodeId, alive.incarnation());
    }

    /// The sender of an Ack that answers one of this node's own pending probes of that very node: the one speaker
    /// whose own token a datagram can prove. Everything else a datagram carries is hearsay.
    private Option<NodeId> answeredProbeFrom(Ack ack) {
        return option(pendingProbes.get(ack.sequence())).filter(probe -> probe.targetId()
                                                                              .equals(ack.from()))
                     .map(_ -> ack.from());
    }

    private void processPiggyback(List<MembershipUpdate> updates, Option<NodeId> provenSpeaker) {
        updates.forEach(update -> applyUpdate(update,
                                              provenSpeaker.filter(update.nodeId()::equals).isPresent()));
    }

    private void applyUpdate(MembershipUpdate update, boolean provenByAnswer) {
        if (!inMembershipScope(update.nodeId())) {
            return;
        }

        if (selfId.equals(update.nodeId())) {
            handleSelfUpdate(update);

            return;
        }

        if (!provenByAnswer && isUnprovenTokenConflict(update)) {
            LOG.debug("SWIM ignored a process token for {} that differs from the recorded one: not carried by its own answer",
                      update.nodeId().id());

            return;
        }

        if (!admitsBootToken(update.nodeId(), update.bootToken())) {
            return;
        }

        var existing = option(members.get(update.nodeId()));

        if (existing.isPresent()) {
            existing.onPresent(member -> applyExistingMember(member, update, witnessOf(update)));
        } else {
            // Tombstone refusal (#231 oscillation): third-party GOSSIP about an unknown
            // id is NOT proof it is alive — survivors still holding a dead id re-gossip
            // it. Refuse re-creation while tombstoned at this incarnation; a strictly
            // higher incarnation supersedes the tombstone (genuine restart). Gated at the
            // call site (not inside `applyNewMember`) so the authoritative self-ANNOUNCE
            // re-add path in `handleAnnounce` stays open.
            if (isAlivenessClaimBlocked(update) || isTombstoned(update.nodeId(), update.incarnation())) {
                return;
            }

            applyNewMember(update);
        }
    }

    /// The OTHER node whose own probe failed, as `update` names it (#4798). The sender is no witness: it may only relay.
    /// This node's own name coming back is none either: its own probe is recorded where it fails ([#accuse]), and an old
    /// echo must not revive an accusation it has dropped since.
    private Option<NodeId> witnessOf(MembershipUpdate update) {
        return update.accuser()
                     .filter(accuser -> !selfId.equals(accuser));
    }

    /// Refute a remote suspicion of SELF with a durable, monotonically-advancing
    /// incarnation. The bump is `max(stored, incoming) + 1`, so the refutation always
    /// carries an incarnation STRICTLY GREATER than both the stored self-incarnation
    /// and the incarnation the suspicion was raised at. This is the crux of the fix:
    /// an equal-incarnation `Alive(self, k)` can never supersede a `Suspect(self, k)`
    /// (FAULTY>SUSPECT>ALIVE at equal incarnation), so the prior reactive refutation
    /// re-broadcast the same value forever and was out-ordered — letting a live node
    /// be driven SUSPECT->FAULTY under loss. Storing the bumped value also makes the
    /// proactive self-ALIVE advertisement ([#refreshSelfAlive]) carry the advanced
    /// incarnation on subsequent rounds.
    ///
    /// Stale-suspicion gate (Wave-6 live-gate defect): refute — and count the LHM
    /// "missed refutation traffic" increment — ONLY when the incoming incarnation is
    /// `>=` the current self-incarnation, i.e. the suspicion actually challenges our
    /// CURRENT liveness claim. A suspicion at a LOWER incarnation is a stale
    /// re-broadcast already superseded by an earlier refutation; canonical SWIM
    /// precedence (`Alive(self, k+1)` outranks `Suspect(self, k)`) suppresses it
    /// cluster-wide without our help, so it is ignored entirely: no incarnation
    /// bump (which fed more gossip churn) and no LHM increment (which pinned a
    /// healthy idle node's score at the cap, one increment per replayed receipt).
    /// One genuine suspicion event => exactly one refutation + one LHM increment.
    private void handleSelfUpdate(MembershipUpdate update) {
        requireConfined("handleSelfUpdate");
        if (update.state() != MemberState.SUSPECT && update.state() != MemberState.FAULTY) {
            return;
        }

        if (isAboutAnotherProcess(update)) {
            LOG.warn("Ignoring {} about this node's id carrying boot token {} — a previous process with this"
                    + " NodeId, not this one (token {})",
                     update.state(),
                     update.bootToken(),
                     selfBootToken.get());

            return;
        }

        if (update.incarnation() < selfIncarnation.get()) {
            LOG.debug("Ignoring stale self-suspicion at incarnation {} (already refuted; current self-incarnation {})",
                      update.incarnation(),
                      selfIncarnation.get());

            return;
        }

        long bumped = selfIncarnation.updateAndGet(cur -> Math.max(cur, update.incarnation()) + 1);

        LOG.warn("Self suspected/faulted by remote node, refuting with incarnation {}", bumped);
        // Wave-6 Lifeguard: a GENUINE (non-stale, gate above) remote suspicion of SELF
        // means this node's liveness traffic was too slow to pre-empt it — local
        // trouble, LHM rises once per suspicion event.
        lhmIncrement("self suspected/faulted by a remote node (missed refutation traffic)");
        addMemberUpdate(MembershipUpdate.membershipUpdate(selfId,
                                                          MemberState.ALIVE,
                                                          bumped,
                                                          selfAddress,
                                                          selfBootToken.get(),
                                                          selfLabels));
    }

    /// The death-record gate for gossip introducing an unknown id: a FAULTY update is not an aliveness claim, so it
    /// neither meets the gate nor clears a record.
    private boolean isAlivenessClaimBlocked(MembershipUpdate update) {
        return update.state() != MemberState.FAULTY && blockedByDeathRecord(update.nodeId(),
                                                                            update.incarnation(),
                                                                            update.bootToken());
    }

    private void applyNewMember(MembershipUpdate update) {
        requireConfined("applyNewMember");
        // #964 S1: refuse BEFORE the put. The `case UNKNOWN` arm below runs AFTER `members.put`, so it
        // only skipped the listener notification — the member was still stored as UNKNOWN, never probed
        // (`isProbable` is an ALIVE/SUSPECT/OBSERVED allowlist) and never swept (`isFaultyAndExpired`
        // requires FAULTY). A brand-new id gossiped as UNKNOWN therefore became a permanent membership
        // zombie exactly as an existing one did. Admitting a member whose state this node cannot name
        // fabricates membership evidence; there is nothing to admit it AS.
        if (update.state() == MemberState.UNKNOWN) {
            LOG.warn("SWIM refusing to admit {} at incarnation {}: the update carries a member state this node"
                    + " cannot decode — the peer is running a newer MemberState (#964). The member is not added.",
                     update.nodeId().id(),
                     update.incarnation());

            return;
        }

        var member = SwimMember.swimMember(update.nodeId(),
                                           update.state(),
                                           update.incarnation(),
                                           addressUnderPin(update, Option.none()),
                                           update.labels());

        if (!storeScopedMember(update.nodeId(), member)) {
            return;
        }

        memberFirstSeenAt.putIfAbsent(update.nodeId(), nowMs());
        switch (update.state()) {
            case ALIVE -> applyNewAliveMember(member);
            case SUSPECT -> applyNewSuspectMember(member);
            case FAULTY -> applyNewFaultyMember(member, witnessOf(update));
            // Defensive: OBSERVED is a LOCAL-ONLY birth state and is never serialized
            // ([#addMemberUpdate] drops it), so a gossiped OBSERVED update is impossible.
            // Drop it rather than treat it as a real membership event.
            case OBSERVED -> LOG.warn("SWIM dropping gossiped OBSERVED update for {} — OBSERVED is a " + "local-only birth state and must never arrive on the wire",
                                      update.nodeId().id());
            // #964: unreachable — the guard at the top of this method returns before the put above.
            // Kept so the switch stays exhaustive and so the next MemberState constant is a compile
            // error here. NOTE for whoever reads the OBSERVED arm beside it: these arms run AFTER
            // `members.put`, so "drop" in that comment means "fire no listener", NOT "do not store".
            case UNKNOWN -> {}
        }
        // Re-broadcast based on the LOCAL stored state, NOT the raw wire update (#336/#241 wire-leak,
        // Finding B): a gossiped SUSPECT-of-unknown is birthed OBSERVED ([#applyNewSuspectMember]) and
        // the guarded [#addMemberUpdate(SwimMember)] overload drops OBSERVED, so an unconfirmed member
        // is never disseminated. FAULTY is not re-broadcast here (unchanged) — the FAULTY edge owns its
        // own co-confirmation/dissemination path.
        if (update.state() != MemberState.FAULTY) {
            rebroadcastStoredMember(update.nodeId());
        }
    }

    /// Re-broadcast a freshly-introduced member by its LOCAL stored state via the guarded
    /// [#addMemberUpdate(SwimMember)] overload (which drops OBSERVED), so a SUSPECT-wire-update
    /// birthed OBSERVED is NOT propagated. A no-op if the member is already gone.
    private void rebroadcastStoredMember(NodeId nodeId) {
        option(members.get(nodeId)).onPresent(this::addMemberUpdate);
    }

    private void applyNewAliveMember(SwimMember member) {
        notifyMemberJoined(member);
        recordHealthyAndEmit(member.nodeId(), member.incarnation());
    }

    /// A gossiped SUSPECT for a member we have NEVER seen is hearsay, not confirmation (#336/#241):
    /// introduce it in the LOCAL-ONLY OBSERVED birth state — identical lifecycle to a seeded/announced
    /// OBSERVED member (no `beginSuspicion`, no armed death-timer; the first-sighting was stamped by
    /// [#applyNewMember], so the join-deadline escalation still runs; probe-eligible). Our OWN
    /// probe-timeout past the join deadline ([#markSuspect]) decides, so a live-but-slow joiner is
    /// never killed on third-party hearsay within grace. The member is stored OBSERVED, so the
    /// re-broadcast in [#applyNewMember] drops it (the wire SUSPECT is NOT propagated). `notifyMemberJoined`
    /// fires (QUIC dial set + listener), exactly as for an ALIVE first-sight join.
    private void applyNewSuspectMember(SwimMember member) {
        var observed = member.withState(MemberState.OBSERVED);

        if (!storeScopedMember(observed.nodeId(), observed)) {
            return;
        }

        notifyMemberJoined(observed);
    }

    /// Wave-6 H8: a member first learned as FAULTY still gets the residency stamp so it
    /// stays resident (refutable) for the designed `suspectTimeout × 3` window instead
    /// of being swept on the next tick (it has no suspect timestamp by construction).
    ///
    /// P1 death-path co-confirmation (refined): a FAULTY verdict learned via gossip is SECOND-HAND.
    /// It is downgraded to SUSPECT ONLY when this node's OWN live transport link to the peer
    /// CONTRADICTS it (S06 poison case); ABSENT/DOWN local evidence accepts the verdict (an
    /// unknown/fresh peer or a genuinely-departed victim must NOT be kept artificially counted).
    private void applyNewFaultyMember(SwimMember member, Option<NodeId> accuser) {
        requireConfined("applyNewFaultyMember");
        if (isContradictedByLiveTransport(member.nodeId())) {
            downgradeContradictedFaulty(member, accuser, false);

            return;
        }

        faultyStampedAtMs.put(member.nodeId(), nowMs());
        listener.onMemberFaulty(member, false);
        emitFaultyOrUnknown(member.nodeId(), member.incarnation());
    }

    /// Enforce SWIM state priority at same incarnation: FAULTY > SUSPECT > ALIVE > OBSERVED.
    /// At equal incarnation, only allow state progression, not regression. A resident OBSERVED
    /// member is special-cased (see inline): a gossiped `Alive` promotes it, any other gossiped
    /// state is ignored (our own probe-timeout decides), #336/#241.
    private void applyExistingMember(SwimMember existing, MembershipUpdate update, Option<NodeId> accuser) {
        if (update.incarnation() < existing.incarnation()) {
            return;
        }
        // #964 S1: an undecodable state is rejected at EVERY incarnation, not merely at an equal one.
        //
        // The statePriority guard below is gated on `incarnation ==`, so a HIGHER-incarnation gossiped
        // UNKNOWN sailed past it and was stored. That left a membership zombie: `members` said UNKNOWN
        // while every listener still believed the prior state (no listener fires for UNKNOWN), while
        // `isProbable` is an ALIVE/SUSPECT/OBSERVED allowlist so the member was never probed again,
        // while `isFaultyAndExpired` requires FAULTY so it was never swept — and `detectSelfIsolation`
        // could never latch while one was resident. That is the #966 family, created by a robustness
        // fix, so it is refused here rather than ranked.
        //
        // Ranking cannot express this: priority answers "which of two states this node UNDERSTANDS
        // wins", and UNKNOWN is the absence of a state, not a weaker one. Matches `applyNewMember`,
        // which already drops an UNKNOWN update instead of storing it — the two paths now agree.
        if (update.state() == MemberState.UNKNOWN) {
            LOG.warn("SWIM dropping membership update for {} at incarnation {}: it carries a member state this"
                    + " node cannot decode — the peer is running a newer MemberState (#964). The last decodable"
                    + " state {} is kept.",
                     update.nodeId().id(),
                     update.incarnation(),
                     existing.state());

            return;
        }
        // OBSERVED is a not-yet-confirmed local placeholder: a gossiped Alive (propagated probe-ack
        // evidence) promotes it (falls through to the normal merge below); a gossiped SUSPECT/FAULTY is
        // NOT adopted — our own probe-timeout past the join deadline decides (A1 / #126 co-confirmation),
        // so a fresh joiner is never killed on third-party hearsay.
        if (existing.state() == MemberState.OBSERVED && update.state() != MemberState.ALIVE) {
            return;
        }
        // Wave-6 dogpile: any non-stale SUSPECT gossip about a peer is an independent
        // confirmation by the accuser it names (#4798) — recorded BEFORE the same-state dedup below,
        // because rebroadcasts at the same (state, incarnation) are exactly how
        // independent accusers reach this node. Deduped by NodeId inside the
        // suspicion; a no-op when no suspicion is active (the creating update arms
        // it in notifySuspect instead). Only at the incarnation held: a higher one starts
        // the suspicion anew below.
        if (update.state() == MemberState.SUSPECT && update.incarnation() == existing.incarnation()) {
            accuser.onPresent(witness -> confirmSuspicion(update.nodeId(), witness));
        }
        // Tombstone gate (#231 oscillation): refuse a regression TOWARD ALIVE for a
        // tombstoned id while it is still resident (the FAULTY->sweep window). Without
        // this, an ALIVE/SUSPECT gossip arriving before the sweep re-admits a dead
        // proven-healthy id via `notifyStateChange`->`notifyAlive`->`recordHealthyAndEmit`,
        // re-firing `HealthyObserved` and restarting the oscillation. Only re-admits are
        // blocked: FAULTY-progression updates are NOT (they must still advance the member
        // to FAULTY); a strictly-higher incarnation supersedes the tombstone and is
        // allowed (genuine restart). Self-ANNOUNCE clears the tombstone via a separate
        // path (`handleAnnounce`) and is unaffected.
        if (isReAdmitTowardAlive(existing, update) && (blockedByDeathRecord(update.nodeId(),
                                                                            update.incarnation(),
                                                                            update.bootToken()) || blockedByTombstone(update.nodeId(),
                                                                                                                      update.incarnation()))) {
            return;
        }
        // Labels are identity, not state: a resident member that has none yet adopts the labels this
        // update carries, even when the update is otherwise a same-state rebroadcast.
        var resident = adoptGossipedLabels(existing, update);
        // Same-state same-incarnation: gossip rebroadcast, not a state event.
        // Canonical SWIM: ignore. Otherwise repeated gossip would re-fire listener
        // notifications and reset suspect timers, preventing FAULTY transition.
        if (update.incarnation() == existing.incarnation() && update.state() == existing.state()) {
            return;
        }
        // Same incarnation: only accept if update state has higher or equal priority
        if (update.incarnation() == existing.incarnation() && statePriority(update.state()) < statePriority(existing.state())) {
            return;
        }

        var labels = update.incarnation() > existing.incarnation()
                     ? withQuorumReport(resident.labels(), update.labels())
                     : resident.labels();
        var updated = SwimMember.swimMember(update.nodeId(),
                                            update.state(),
                                            update.incarnation(),
                                            addressUnderPin(update,
                                                            Option.some(existing.address())),
                                            labels);

        if (!storeScopedMember(update.nodeId(), updated)) {
            return;
        }
        // #4643: an ALIVE above the held incarnation is news the member refuted something or raised itself for another
        // reason (a quorum report, an at-risk bump). Pass it on: two nodes that hold each other FAULTY do not probe each
        // other and hear it only through a third one. Every refusal is above this line, and a repeat of the stored value
        // ends there too: one relay per rise. Accepted limit: a node whose last sign of life is relayed after its end is
        // probed again, and unless it had acknowledged a drain (#4648) counted again, for one suspicion window.
        if (updated.state() == MemberState.ALIVE && updated.incarnation() > existing.incarnation()) {
            addMemberUpdate(updated);
        }
        // A suspect accused at a higher incarnation has refuted the older accusation in between, and this node missed it
        // (#4798). So the older accusers, this node included, and the time passed say nothing about the newer incarnation.
        if (existing.state() == MemberState.SUSPECT && updated.state() == MemberState.SUSPECT) {
            beginSuspicion(updated.nodeId(), accuser);
        }

        notifyStateChange(existing, updated, accuser);
        reemitHealthyOnQuorumReportChange(existing, resident, updated);
    }

    /// #2936: a quorum-report change carried by an ALIVE->ALIVE newer-incarnation update produces no state edge, so
    /// [#notifyStateChange] emits nothing and the membership layer would never re-read the report — a node it held in
    /// DEPARTING for reporting quorum loss would stay there after the report cleared. Re-emit `HealthyObserved` at the
    /// new incarnation (direct, not edge-deduped: the SWIM health is unchanged) so the report change reaches it.
    @Contract
    private void reemitHealthyOnQuorumReportChange(SwimMember existing, SwimMember resident, SwimMember updated) {
        if (existing.state() == MemberState.ALIVE && updated.state() == MemberState.ALIVE && reportsQuorumLoss(resident.labels()) != reportsQuorumLoss(updated.labels()) && inMembershipScope(updated.nodeId())) {
            deliverObservation(new SwimObservation.HealthyObserved(updated.nodeId(), updated.incarnation()));
        }
    }

    /// First-non-blank-wins label adoption from gossip: a resident member with NO labels takes the
    /// labels a `MembershipUpdate` carries; a member that already has labels keeps them (an
    /// ANNOUNCE-supplied or earlier-gossiped role is never overwritten by later hearsay). On adoption
    /// the newly known identity is re-emitted as `MemberDiscovered` so the membership layer learns the
    /// role now rather than at the next ALIVE edge; a FAULTY member is not re-emitted (it must not
    /// re-enter the QUIC dial set). Returns the resident member as stored after the call.
    private SwimMember adoptGossipedLabels(SwimMember existing, MembershipUpdate update) {
        if (!existing.labels().isEmpty() || update.labels().isEmpty()) {
            return existing;
        }

        var adopted = existing.withLabels(update.labels());

        if (!storeScopedMember(adopted.nodeId(), adopted)) {
            return existing;
        }

        if (adopted.state() != MemberState.FAULTY) {
            deliverObservation(new SwimObservation.MemberDiscovered(dialInfoFor(adopted), adopted.incarnation()));
        }

        return adopted;
    }

    /// A re-admit toward ALIVE: the resident member is currently FAULTY or SUSPECT and
    /// the update would promote it back to ALIVE. This is the only direction the
    /// tombstone blocks in `applyExistingMember`; FAULTY-progression is never blocked.
    private static boolean isReAdmitTowardAlive(SwimMember existing, MembershipUpdate update) {
        return update.state() == MemberState.ALIVE && existing.state() != MemberState.ALIVE;
    }

    /// State priority for SWIM at EQUAL incarnation: FAULTY(2) > SUSPECT(1) > ALIVE(0) > OBSERVED(-1);
    /// a same-incarnation update is rejected in [#applyExistingMember] only when it has a strictly
    /// LOWER priority than the resident state (no regression).
    ///
    /// OBSERVED is the WEAKEST/most-easily-superseded state (-1) — a LOCAL not-yet-confirmed
    /// placeholder, NOT sticky. At equal incarnation a gossiped `Alive`(0) outranks OBSERVED(-1) and
    /// is NOT rejected, so propagated probe-ack evidence promotes the member out of OBSERVED.
    /// Conversely a (malformed) gossiped OBSERVED(-1) is rejected against every real resident state,
    /// so it can never overwrite a healthy ALIVE/SUSPECT/FAULTY. OBSERVED is promoted to ALIVE by a
    /// real probe-ack ([#markAliveIfNeeded]) OR a gossiped `Alive`, and escalated out of OBSERVED only
    /// by the local join-deadline path ([#markSuspect]); a gossiped SUSPECT/FAULTY is explicitly
    /// ignored for an OBSERVED member in [#applyExistingMember] (#336/#241).
    private static int statePriority(MemberState state) {
        return switch (state) {
            case ALIVE -> 0;
            case SUSPECT -> 1;
            case FAULTY -> 2;
            case OBSERVED -> - 1;
            // #964: ranked WEAKEST as a backstop only. This arm does NOT keep an undecodable state out
            // of `members` — priority is consulted only at EQUAL incarnation, so a higher-incarnation
            // UNKNOWN bypassed it entirely and was stored (verified by probe, #964 S1). The rejection
            // that actually holds is the explicit UNKNOWN guard at the top of `applyExistingMember`;
            // this value merely makes the equal-incarnation case agree with it.
            case UNKNOWN -> - 2;
        };
    }

    private void notifyStateChange(SwimMember existing, SwimMember updated, Option<NodeId> accuser) {
        if (existing.state() == updated.state()) {
            return;
        }

        switch (updated.state()) {
            case ALIVE -> notifyAlive(updated);
            case SUSPECT -> notifySuspect(updated, accuser);
            case FAULTY -> notifyFaulty(existing, updated, accuser);
            // Defensive: OBSERVED never arrives on the wire, so a gossip-driven state change
            // INTO OBSERVED is impossible; no listener/observation fires for it.
            case OBSERVED -> { /* no-op: OBSERVED is a local-only birth state, never gossiped */ }
            // #964: no listener fires for a state this node cannot name. notifyFaulty is a
            // condemnation, and it must never be reached by a value that only failed to decode.
            case UNKNOWN -> { /* no-op: undecodable state carries no membership evidence */ }
        }
    }

    private void notifyAlive(SwimMember updated) {
        requireConfined("notifyAlive");
        // Wave-6 hygiene: the gossip-driven ALIVE re-admit refutes any active suspicion
        // and ends any FAULTY residency — disarm both so no stale timer/stamp lingers.
        endSuspicion(updated.nodeId());
        faultyStampedAtMs.remove(updated.nodeId());
        notifyMemberJoined(updated);
        recordHealthyAndEmit(updated.nodeId(), updated.incarnation());
    }

    private void notifySuspect(SwimMember updated, Option<NodeId> accuser) {
        beginSuspicion(updated.nodeId(), accuser);
        listener.onMemberSuspect(updated);
        emitSuspect(updated.nodeId(), updated.incarnation());
    }

    private void notifyFaulty(SwimMember existing, SwimMember updated, Option<NodeId> accuser) {
        requireConfined("notifyFaulty");
        // SECOND-HAND (gossip-disseminated) FAULTY edge. P1 death-path co-confirmation (refined):
        // downgrade to SUSPECT ONLY when this node's OWN live transport link to the peer
        // CONTRADICTS the verdict ("gossip says dead, my QUIC link is up" — the S06 poison case).
        // ABSENT/DOWN local evidence is NOT a contradiction: the gossiped FAULTY is accepted so a
        // real death is not kept artificially counted (auto-heal deficit-stall regression).
        if (isContradictedByLiveTransport(updated.nodeId())) {
            downgradeContradictedFaulty(updated, accuser, isSameSuspicion(existing, updated));

            return;
        }

        endSuspicion(updated.nodeId());
        // Wave-6 H8: the gossip-driven FAULTY edge stamps the residency clock too, so the member
        // stays resident (refutable) for the designed window instead of being swept on the next tick.
        faultyStampedAtMs.put(updated.nodeId(), nowMs());
        tombstoneOnFaultyEdge(updated.nodeId(), updated.incarnation());
        listener.onMemberFaulty(updated, false);
        emitFaultyOrUnknown(updated.nodeId(), updated.incarnation());
    }

    /// Live-transport CONTRADICTION of a SECOND-HAND FAULTY verdict (P1, refined). A gossiped
    /// FAULTY is downgraded to SUSPECT ONLY when this node has a LIVE transport connection to the
    /// peer RIGHT NOW — "gossip says dead, but my own QUIC link to it is up" — the exact S06 poison
    /// case (node-1 held live links to accused node-2/3 when a rejoining isolated minority gossiped
    /// their isolation-era FAULTY verdicts). [#transportConnected] is the QUIC network's live
    /// `connectedPeers()` view (default `id -> false` for standalone/tests ⇒ never contradicts).
    ///
    /// ABSENT or DOWN local evidence is NOT a contradiction: when this node has no live link to the
    /// peer (an unknown peer, a fresh joiner whose link hasn't formed, or a genuinely-departed
    /// docker-killed victim), the gossiped FAULTY is ACCEPTED — canonical SWIM dissemination is
    /// preserved, refutation handles any error, and a real death is NOT kept artificially counted
    /// (the auto-heal deficit-stall regression the prior accept-on-absent gate caused). This is why
    /// the predicate keys off POSITIVE live-transport reachability, not the (death-only)
    /// `transportHints` map, which cannot express "currently connected".
    private boolean isContradictedByLiveTransport(NodeId peer) {
        return transportConnected.test(peer);
    }

    /// Downgrade a live-transport-CONTRADICTED SECOND-HAND FAULTY to SUSPECT (P1). The member is
    /// kept SUSPECT — counted toward quorum, refutable by the next ALIVE gossip/probe-ack, and
    /// re-probed immediately so this node gathers its OWN evidence rather than terminalizing on
    /// hearsay that its live link contradicts. Emits `SuspectObserved` (not FaultyObserved/
    /// DepartedObserved), so the death-driving observation never fires and `MembershipFsm` stays at
    /// SUSPECT.
    ///
    /// The gossiped verdict adds the accuser it names and nothing else (#4798). `suspected`: this node suspects the
    /// member already at that incarnation. That suspicion goes on: a FAULTY is gossiped many times, and restarting it each
    /// time would drop the accusers and put this node's own verdict off.
    private void downgradeContradictedFaulty(SwimMember member, Option<NodeId> accuser, boolean suspected) {
        var suspect = member.withState(MemberState.SUSPECT);

        if (!storeScopedMember(member.nodeId(), suspect)) {
            return;
        }

        if (suspected) {
            accuser.onPresent(witness -> confirmSuspicion(member.nodeId(), witness));
        } else {
            beginSuspicion(member.nodeId(), accuser);
        }

        LOG.warn("SWIM second-hand FAULTY for {} CONTRADICTED by a live local transport connection — "
                + "downgrading to SUSPECT and re-probing (no death-path emission)",
                 member.nodeId().id());
        emitSuspect(member.nodeId(), suspect.incarnation());
        reProbe(member.nodeId());
    }

    private static boolean isSameSuspicion(SwimMember existing, SwimMember updated) {
        return existing.state() == MemberState.SUSPECT && existing.incarnation() == updated.incarnation();
    }

    /// Trigger an immediate local probe of `peer` (P1 re-probe). Resolves the current
    /// member descriptor and probes it now, off the periodic tick, so an uncorroborated
    /// second-hand FAULTY downgraded to SUSPECT gathers first-hand evidence promptly. A
    /// no-op if the member is no longer tracked.
    private void reProbe(NodeId peer) {
        option(members.get(peer)).onPresent(member -> probeTarget(member, lifetime.get()));
    }

    private void addMemberUpdate(SwimMember member) {
        // Wire-leak guard (#336/#241): OBSERVED is a LOCAL-ONLY birth state — a node must never
        // disseminate an unconfirmed member. BOTH addMemberUpdate overloads guard OBSERVED, so it
        // can never reach the piggyback-buffer serialization chokepoint regardless of caller.
        if (!inMembershipScope(member.nodeId()) || member.state() == MemberState.OBSERVED) {
            return;
        }

        piggybackBuffer.addUpdate(snapshotUpdate(member));
    }

    /// `labels` with its quorum report replaced by the one `source` carries (#2936): identity keys stay as they are,
    /// the [#LABEL_QUORUM] key follows `source` (kept when present there, dropped when absent).
    private static Map<String, String> withQuorumReport(Map<String, String> labels, Map<String, String> source) {
        var merged = new HashMap<>(labels);

        merged.remove(LABEL_QUORUM);
        Option.option(source.get(LABEL_QUORUM)).onPresent(report -> merged.put(LABEL_QUORUM, report));

        return Map.copyOf(merged);
    }

    /// Only a voter's quorum loss excludes: an `observer` report (passive by role) reads as no loss (#2936 ruling).
    private static boolean reportsQuorumLoss(Map<String, String> labels) {
        return QuorumReport.LOST.wireValue().equals(Option.option(labels.get(LABEL_QUORUM)));
    }

    private static Map<String, String> gossipLabels(Map<String, String> labels) {
        return labels.entrySet()
                     .stream()
                     .filter(label -> GOSSIPED_LABEL_KEYS.contains(label.getKey()))
                     .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private void addMemberUpdate(MembershipUpdate update) {
        // Wire-leak guard (#336/#241): the sibling overload of the OBSERVED drop. Today's callers
        // ([#refreshSelfAlive] / [#handleSelfUpdate]) only ever pass self-ALIVE updates, but guarding
        // here too makes the pair the single OBSERVED-proof serialization chokepoint (Finding B/C).
        if (!inMembershipScope(update.nodeId()) || update.state() == MemberState.OBSERVED) {
            return;
        }

        piggybackBuffer.addUpdate(update);
    }

    /// Pending probe tracking: which node is being probed, whether indirect probes were sent, and the lifetime whose
    /// timeout owns the entry (#3754: [#sweepEndedLifetimeProbes] removes the entries of an ended one).
    record PendingProbe(NodeId targetId, long startTime, boolean indirectSent, OwnerLifetime lifetime) {
        static PendingProbe pendingProbe(NodeId targetId,
                                         long startTime,
                                         boolean indirectSent,
                                         OwnerLifetime lifetime) {
            return new PendingProbe(targetId, startTime, indirectSent, lifetime);
        }
    }

    /// Per-peer transport-hint state, one flag per `TransportObservation.HintOrigin` so a
    /// `LINK_LOST` retraction never discards a `PEER_UNRESPONSIVE` hint (#1061). A current
    /// hint ([#hasCurrentTransportDeathHint]) is this node's own evidence; it also shortens this peer's
    /// suspect-window evaluation toward the [`#TRANSPORT_HINT_SUSPECT_FLOOR_MS`] floor, except a lost link that is
    /// `answeredSinceLoss`: the peer gave a sign of life after it (#4798). A new `LINK_LOST` clears that flag.
    record TransportHintState(boolean linkLost, boolean peerUnresponsive, boolean answeredSinceLoss) {
        static TransportHintState transportHintState(TransportObservation.HintOrigin origin) {
            return switch (origin) {
                case LINK_LOST -> new TransportHintState(true, false, false);
                case PEER_UNRESPONSIVE -> new TransportHintState(false, true, false);
            };
        }

        /// This state after the newer hint `other`.
        TransportHintState combine(TransportHintState other) {
            return new TransportHintState(linkLost || other.linkLost(),
                                          peerUnresponsive || other.peerUnresponsive(),
                                          answeredSinceLoss && !other.linkLost());
        }

        TransportHintState withoutUnresponsive() {
            return new TransportHintState(linkLost, false, answeredSinceLoss);
        }

        TransportHintState answered() {
            return new TransportHintState(linkLost, false, true);
        }

        boolean shortensWindow() {
            return peerUnresponsive || !answeredSinceLoss;
        }
    }

    // -- Observation emission (edge-triggered, P5 idempotent) --
    /// Mark a peer HEALTHY-observed and emit `HealthyObserved` (idempotent
    /// against same-state re-emission). Sets `everSeenHealthy` for the peer
    /// so future FAULTY transitions are no longer cold-boot suppressed.
    ///
    /// P2 reconnection seam: a peer observed HEALTHY again is genuine proof this node is no
    /// longer isolated (a returning peer's re-announcement / probe-ack / gossip-ALIVE refutation).
    /// If self-isolation was latched, clear it and expire the isolation-era FAULTY backlog.
    private void recordHealthyAndEmit(NodeId peer, long incarnation) {
        requireConfined("recordHealthyAndEmit");
        if (!inMembershipScope(peer)) {
            return;
        }

        everSeenHealthy.add(peer);
        // A healthy peer has no deferred FAULTY edge left to replay (#2077).
        transportVetoedFaulty.remove(peer);
        // SWIM's own healthy evidence supersedes any stale transport unreachable-bias.
        answerTransportHint(peer);
        clearIsolationOnReconnect(peer);
        emitObservationOnEdge(peer, SwimHealth.HEALTHY, () -> new SwimObservation.HealthyObserved(peer, incarnation));
    }

    /// Emit `SuspectObserved` on edge (idempotent against repeats).
    private void emitSuspect(NodeId peer, long incarnation) {
        emitObservationOnEdge(peer, SwimHealth.SUSPECTED, () -> new SwimObservation.SuspectObserved(peer, incarnation));
    }

    /// Emit FAULTY on edge (paired with `DepartedObserved` — see [#emitFaultyAndDeparted]).
    ///
    /// Phase-aware cold-boot suppression (D.3 three-phase model, 2026-05-11):
    /// - In `COLD_BOOT` phase (`isBooting=true`), preserve the per-peer
    ///   `everSeenHealthy` gate: a peer that has never been observed HEALTHY emits
    ///   `UnknownObserved` so noisy bootstrap-time SWIM transitions do not flood
    ///   the membership FSM with unactionable FAULTY edges. The verdict is deferred, not dropped:
    ///   it is replayed once the gate closes ([#reevaluateColdBootSuppressedFaulty], #1830), and a
    ///   peer whose identity a transport dial refuted ([#refutedIdentities]) is not shielded at all.
    /// - In `NORMAL` and `RECOVERING` phases (`isBooting=false`), emit
    ///   `FaultyObserved` regardless of `everSeenHealthy` — EXCEPT when the never-HEALTHY
    ///   peer still has a LIVE transport connection (gate RCA fix, 2026-06-11): then the
    ///   verdict is DEFERRED (`UnknownObserved`, re-evaluated on every subsequent FAULTY
    ///   edge and replayed on the tick once the link is gone, #2077 — never latched). FAULTY for a never-healthy peer requires co-confirmation:
    ///   no live transport connection — a busy-but-alive joiner whose first probe-ack is
    ///   starved by the boot deploy-storm must not be false-killed while its transport link
    ///   is provably up. The `RECOVERING` branch is the critical compose-restart fix: peers
    ///   were visible-and-Healthy in the prior `NORMAL` period (their `everSeenHealthy` flag
    ///   is preserved across protocol life), so a post-restart kill must produce a
    ///   cluster-visible `FaultyObserved`. This drives the membership FSM's FAULTY ingestion
    ///   (`MembershipFsm.onSwimFaulty` via the observation listener) and the downstream
    ///   `NODE_LEFT` / `NODE_FAILED` event that
    ///   integration tests depend on.
    ///
    /// The NORMAL-phase JOIN-GRACE suppression that previously lived here is GONE (#336/#241):
    /// a freshly seeded/announced never-HEALTHY member is now held in the OBSERVED birth state
    /// (no suspect-window, not death-timer-armed) until its join deadline, so by the time it
    /// reaches a FAULTY edge in NORMAL phase the grace is structurally already past. The
    /// transport-veto co-confirmation (kept below) remains the sole NORMAL-phase deferral for a
    /// never-healthy peer.
    ///
    /// The evidence for an EVER-HEALTHY peer's first-hand FAULTY is checked before the edge ([#hasDeathEvidence]); a
    /// gossiped one was checked by the node that decided it, and here by [#isContradictedByLiveTransport].
    private void emitFaultyOrUnknown(NodeId peer, long incarnation) {
        requireConfined("emitFaultyOrUnknown");
        if (isRetired(peer)) {
            coldBootSuppressedFaulty.remove(peer);
            sweptSuppressedDeaths.remove(peer);
            transportVetoedFaulty.remove(peer);
            emitRetiredDeathOnce(peer, incarnation);

            return;
        }

        var booting = isBooting.getAsBoolean();

        if (booting && !everSeenHealthy.contains(peer) && !refutedIdentities.contains(peer)) {
            logColdBootSuppression(peer);
            coldBootSuppressedFaulty.add(peer);
            emitObservationOnEdge(peer, SwimHealth.UNKNOWN, () -> new SwimObservation.UnknownObserved(peer, incarnation));

            return;
        }

        if (!everSeenHealthy.contains(peer) && transportConnected.test(peer)) {
            LOG.info("SWIM transport veto: never-HEALTHY peer {} has a LIVE transport connection — deferring FAULTY (emitting UNKNOWN, re-checked on the next FAULTY edge)",
                     peer.id());
            transportVetoedFaulty.add(peer);
            emitObservationOnEdge(peer, SwimHealth.UNKNOWN, () -> new SwimObservation.UnknownObserved(peer, incarnation));

            return;
        }

        if (!booting && !everSeenHealthy.contains(peer)) {
            LOG.warn("SWIM phase=NORMAL_OR_RECOVERING: emitting FaultyObserved for never-HEALTHY peer {} (no live transport connection, cold-boot suppression bypassed)",
                     peer.id());
        }

        emitFaultyAndDeparted(peer, incarnation);
        emitClusterFaulty(peer);
    }

    /// See [#retiredDeathEmitted]: whichever path reaches a retired identity first emits its death, and no path emits it twice.
    private void emitRetiredDeathOnce(NodeId peer, long incarnation) {
        requireConfined("emitRetiredDeathOnce");
        if (!retiredDeathEmitted.add(peer)) {
            return;
        }

        emitFaultyAndDeparted(peer, incarnation);
        emitClusterFaulty(peer);
    }

    /// Emit the FAULTY-edge pair: `FaultyObserved` immediately followed by
    /// `DepartedObserved`, once per actual edge (the shared per-key `compute` keeps
    /// the existing edge-dedup — a FAULTY re-entry emits neither).
    ///
    /// FAULTY IS confirmed death (canonical SWIM): the suspicion window — now
    /// LHM/dogpile-scaled — is the refutation time. The death broadcast therefore
    /// fires AT the FAULTY edge; the H8 residency window that follows exists for
    /// SWIM-map hygiene only (refutability + tombstone correctness), and the sweep
    /// ([#cleanupFaultyMembers]) no longer emits anything. Pre-fix, `DepartedObserved`
    /// was sweep-only, structurally delaying SWIM-driven cluster death (FSM
    /// Suspect→Departing via `SwimDeparted`) by `suspectTimeout × 3` (~30s) after
    /// FAULTY confirmation — measured live as NODE_FAILED at ~55–65s vs the 60s SLO.
    ///
    /// Intended semantic consequence: a member refuted AFTER its FAULTY edge (within
    /// residency) is re-admitted SWIM-side (`HealthyObserved` fires), but the cluster
    /// FSM death already broadcast here is not terminal: the same process, refuting the
    /// death notice (#3028 §3.1-§3.2), is re-admitted under its own identity, and its
    /// `HealthyObserved` edge drives the restore path.
    private void emitFaultyAndDeparted(NodeId peer, long incarnation) {
        requireConfined("emitFaultyAndDeparted");
        lastEmittedHealth.compute(peer, (_, prev) -> emitFaultyEdgePair(peer, prev, incarnation));
    }

    private SwimHealth emitFaultyEdgePair(NodeId peer, SwimHealth prev, long incarnation) {
        if (prev == SwimHealth.FAULTY) {
            return prev;
        }

        deliverObservation(new SwimObservation.FaultyObserved(peer, incarnation));
        deliverObservation(new SwimObservation.DepartedObserved(peer, incarnation));
        recordDeath(peer, incarnation);

        return SwimHealth.FAULTY;
    }

    /// Cold-boot FAULTY-suppression journal line: in COLD_BOOT phase a never-HEALTHY peer
    /// emits `UnknownObserved` instead of `FaultyObserved` so formation-time churn does not
    /// flood the membership FSM. (The former NORMAL-phase join-grace suppression branch is gone
    /// — that case is now handled before the FAULTY edge by the OBSERVED birth state, #336/#241.)
    private void logColdBootSuppression(NodeId peer) {
        LOG.info("SWIM cold-boot suppression (COLD_BOOT phase): peer {} never observed HEALTHY — emitting UNKNOWN instead of FAULTY",
                 peer.id());
    }

    /// Replay the FAULTY edges the cold-boot rule deferred, once the rule no longer applies (#1830).
    /// Runs on every tick BEFORE the residency sweep, so a suppressed peer whose window has closed is
    /// departed rather than swept-and-tombstoned. This bounds a never-HEALTHY phantom seed at the later
    /// of its first FAULTY edge and the close of the cold-boot window, instead of that plus the residency,
    /// the tombstone TTL and a fresh probe cycle. The formation safety the suppression exists for is
    /// kept: a peer that proved itself HEALTHY meanwhile has nothing replayed, and the replay goes
    /// through [#emitFaultyOrUnknown], so the live-transport veto still holds a connected peer.
    private void reevaluateColdBootSuppressedFaulty() {
        if ((coldBootSuppressedFaulty.isEmpty() && sweptSuppressedDeaths.isEmpty()) || isBooting.getAsBoolean()) {
            return;
        }

        coldBootSuppressedFaulty.forEach(this::reevaluateSuppressedFaulty);
        sweptSuppressedDeaths.keySet().forEach(this::replaySweptDeath);
    }

    /// One-shot, like [#reevaluateSuppressedFaulty], for a deferral whose member was swept. A peer that is a member again
    /// (it came back) is judged anew by the normal edges and has nothing to replay.
    private void replaySweptDeath(NodeId peer) {
        requireConfined("replaySweptDeath");
        option(sweptSuppressedDeaths.remove(peer)).filter(_ -> !members.containsKey(peer))
              .onPresent(incarnation -> replaySweptEdge(peer, incarnation));
    }

    private void replaySweptEdge(NodeId peer, long incarnation) {
        LOG.info("SWIM cold-boot suppression lifted (#2173): replaying the deferred FAULTY edge for swept never-HEALTHY peer {}",
                 peer.id());
        tombstoneOnFaultyEdge(peer, incarnation);
        emitFaultyOrUnknown(peer, incarnation);
    }

    /// One-shot: whoever removes the deferral (the tick or a refutation) replays it, whatever the
    /// outcome. A peer no longer FAULTY (refuted back to ALIVE, or swept) or since observed HEALTHY has
    /// nothing to replay.
    private void reevaluateSuppressedFaulty(NodeId peer) {
        requireConfined("reevaluateSuppressedFaulty");
        if (coldBootSuppressedFaulty.remove(peer)) {
            replayIfStillSuppressed(peer);
        }
    }

    private void replayIfStillSuppressed(NodeId peer) {
        option(members.get(peer)).filter(this::isNeverHealthyFaulty).onPresent(this::replayFaultyEdge);
    }

    private boolean isNeverHealthyFaulty(SwimMember member) {
        return member.state() == MemberState.FAULTY && !everSeenHealthy.contains(member.nodeId());
    }

    /// The deferred edge, taken now: residency restarts at the edge whose broadcast actually fires
    /// (H8), and the FAULTY-edge tombstone the suppression skipped is set.
    private void replayFaultyEdge(SwimMember member) {
        requireConfined("replayFaultyEdge");
        LOG.info("SWIM cold-boot suppression lifted (#1830): replaying the deferred FAULTY edge for never-HEALTHY peer {}",
                 member.nodeId().id());
        faultyStampedAtMs.put(member.nodeId(), nowMs());
        tombstoneOnFaultyEdge(member.nodeId(), member.incarnation());
        emitFaultyOrUnknown(member.nodeId(), member.incarnation());
    }

    /// Replay the FAULTY edges the live-transport veto deferred (#2077) once the vetoing link is gone. Runs on every
    /// tick BEFORE the residency sweep, like [#reevaluateColdBootSuppressedFaulty]. A peer whose link is still up keeps
    /// its deferral (the veto's safety is unchanged: a busy-but-alive joiner with a live link is not departed); a
    /// peer no longer FAULTY, or since observed HEALTHY, has nothing to replay.
    private void reevaluateTransportVetoedFaulty() {
        if (transportVetoedFaulty.isEmpty()) {
            return;
        }

        transportVetoedFaulty.forEach(this::reevaluateVetoedFaulty);
    }

    private void reevaluateVetoedFaulty(NodeId peer) {
        requireConfined("reevaluateVetoedFaulty");
        if (transportConnected.test(peer)) {
            return;
        }

        if (transportVetoedFaulty.remove(peer)) {
            replayIfStillVetoed(peer);
        }
    }

    private void replayIfStillVetoed(NodeId peer) {
        option(members.get(peer)).filter(this::isNeverHealthyFaulty).onPresent(this::replayVetoedFaultyEdge);
    }

    private void replayVetoedFaultyEdge(SwimMember member) {
        LOG.info("SWIM transport veto lifted (#2077): replaying the deferred FAULTY edge for never-HEALTHY peer {}",
                 member.nodeId().id());
        emitFaultyOrUnknown(member.nodeId(), member.incarnation());
    }

    /// Forward SWIM's FAULTY edge to the cluster-wide `TransportObservation` stream
    /// (`PeerObservedFaulty` with `ObservationSource.SWIM`). Independent of the
    /// SWIM-internal `SwimObservation` delivery — the two streams have different
    /// consumers and the dual emission is intentional. No-op if no emitter is wired.
    private void emitClusterFaulty(NodeId peer) {
        if (transportObservationEmitters.isEmpty()) {
            return;
        }

        var topology = aliveTopologySnapshot();
        var observation = peerObservedFaulty(peer, topology, SWIM);

        transportObservationEmitters.forEach(emitter -> safeEmitTransportObservation(emitter, observation));
    }

    private void safeEmitTransportObservation(TransportObservationEmitter emitter,
                                              org.pragmatica.consensus.topology.TransportObservation observation) {
        Result.lift(Causes::fromThrowable, () -> deliverTransportObservation(emitter, observation)).onFailure(cause -> LOG.warn("Cluster TransportObservation emitter threw: {}",
                                                                                                                                cause.message()));
    }

    private static Unit deliverTransportObservation(TransportObservationEmitter emitter,
                                                    org.pragmatica.consensus.topology.TransportObservation observation) {
        emitter.accept(observation);

        return Unit.unit();
    }

    /// Snapshot of currently-ALIVE peer ids plus self, sorted. Local view; matches
    /// the partial-view semantics of `TransportObservation` (each node emits its own
    /// observations independently).
    private List<NodeId> aliveTopologySnapshot() {
        return Stream.concat(Stream.of(selfId),
                             members.entrySet()
                                    .stream()
                                    .filter(entry -> entry.getValue()
                                                          .state() == MemberState.ALIVE)
                                    .map(Map.Entry::getKey))
                     .sorted(Comparator.comparing(NodeId::id))
                     .toList();
    }

    /// Edge-triggered emission: deliver the observation only if `target` differs
    /// from the previously-emitted health for `peer`. (`DepartedObserved` is emitted
    /// as part of the FAULTY-edge pair in [#emitFaultyAndDeparted], not through this
    /// method — the former sweep-time terminal emission is gone.)
    private void emitObservationOnEdge(NodeId peer, SwimHealth target, Supplier<SwimObservation> factory) {
        requireConfined("emitObservationOnEdge");
        if (!inMembershipScope(peer)) {
            return;
        }
        // `compute` serializes per-key against concurrent mutations, so two threads
        // racing the same (peer, target) edge cannot both observe `prev != target`
        // and both deliver. Delivering inside the lambda keeps the edge transition
        // and the listener fan-out atomic.
        lastEmittedHealth.compute(peer, (_, prev) -> emitIfEdge(prev, target, factory));
    }

    private SwimHealth emitIfEdge(SwimHealth prev, SwimHealth target, Supplier<SwimObservation> factory) {
        if (prev == target) {
            return prev;
        }

        deliverObservation(factory.get());

        return target;
    }

    private void deliverObservation(SwimObservation observation) {
        observationListeners.forEach(l -> safeDeliver(l, observation));
    }

    private void safeDeliver(Consumer<SwimObservation> consumer, SwimObservation observation) {
        Result.lift(Causes::fromThrowable, () -> deliverOne(consumer, observation)).onFailure(cause -> LOG.warn("SWIM observation listener threw: {}",
                                                                                                                cause.message()));
    }

    private static Unit deliverOne(Consumer<SwimObservation> consumer, SwimObservation observation) {
        consumer.accept(observation);

        return Unit.unit();
    }

    /// Test seam (#2077): whether a transport-vetoed FAULTY edge for `peer` is waiting to be replayed.
    boolean transportVetoedForTest(NodeId peer) {
        return transportVetoedFaulty.contains(peer);
    }

    /// Test-only accessor for the per-peer ever-seen-healthy flag. Use to
    /// validate cold-boot suppression invariants from unit tests.
    boolean everSeenHealthyForTest(NodeId peer) {
        return everSeenHealthy.contains(peer);
    }

    /// Test-only: number of FAULTY updates currently buffered for dissemination. Used by the P2
    /// isolation-era expiry tests to assert the backlog is purged on rejoin.
    int piggybackFaultyCountForTest() {
        return piggybackBuffer.faultyCount();
    }

    /// Test-only: whether the self-isolation latch (P2) is currently set.
    @Contract
    void joinAcknowledgedForTest() {
        onStateExecutorForTest(() -> joinAckReceived = true);
    }

    boolean selfIsolatedForTest() {
        return selfIsolated;
    }

    /// Test-only accessor for the per-peer suspect-timestamp map. Used by
    /// transport-hint tests to validate the timer-bias mechanism deterministically.
    Option<Long> suspectTimestampForTest(NodeId peer) {
        return option(suspicions.get(peer)).map(Suspicion::startedAtMs);
    }

    /// Test-only: one suspicion-expiry pass ([#expireSuspectMembers]) evaluated `aheadMs` from now, so a
    /// test can expire a suspicion without waiting for its window on the scheduler (#3526).
    @Contract
    void expireSuspectMembersForTest(long aheadMs) {
        onStateExecutorForTest(() -> expireSuspectMembers(nowMs() + aheadMs));
    }

    /// Test-only: one [#latchSelfIsolation] with `allPeersFaulty` as the check, run on [#stateExecutor] and
    /// waited for, so a test can hold the check-to-write window open (#1990) and read the outcome.
    boolean latchSelfIsolationForTest(BooleanSupplier allPeersFaulty) {
        return callForTest(() -> latchSelfIsolation(allPeersFaulty));
    }

    /// Test-only (#3529 confinement sensor): member/suspicion writes that ran off [#stateExecutor] so far.
    long offExecutorMutationsForTest() {
        return offExecutorMutations.get();
    }

    /// Test-only (#3529 sensor liveness): hand `message` straight to its handler OFF [#stateExecutor], so a test can
    /// prove the confinement sensor counts a write reached on that path. Never used to apply state in a test.
    @Contract
    void handleMessageOffExecutorForTest(InetSocketAddress sender, SwimMessage message) {
        handleMessage(sender, message);
    }

    /// Test-only (#3529): run `action` on [#stateExecutor], serially with the tick and every message, and wait
    /// for it ([SerialExecutor#call], the strict test-only wait). On a quiescing executor (every protocol the test
    /// factory builds, #3568) that includes the follow-up tasks the action's listeners queued, even when another
    /// thread was the drainer. Every state-writing test seam goes through it, so a test reads its own seam write on
    /// return even while the tick drains; a test also uses it to hold the executor (and so every mutation) at a
    /// chosen point. Never call it from inside a task (a listener callback).
    @Contract
    void onStateExecutorForTest(Runnable action) {
        callForTest(() -> runForTest(action));
    }

    /// The one waiting path of every test seam: run `action` as a task and return its value.
    private <T> T callForTest(Supplier<T> action) {
        return stateExecutor.call(action)
                            .unwrap();
    }

    private static Unit runForTest(Runnable action) {
        action.run();

        return Unit.unit();
    }

    /// Test-only accessor for the per-peer tombstone state. Used by the
    /// anti-oscillation regression tests to assert tombstone set/clear/supersede.
    boolean tombstonedForTest(NodeId peer) {
        return tombstones.containsKey(peer);
    }

    /// Test-only: the death record held for `peer`, as `{incarnation, bootToken}`.
    Option<long[]> deathRecordForTest(NodeId peer) {
        return option(deathRecords.get(peer)).map(record -> new long[]{record.incarnation(), record.bootToken()});
    }

    /// Test-only: write a death record through the capped write path, as created `ageMs` ago.
    @Contract
    void putDeathRecordForTest(NodeId peer, long incarnation, long bootToken, long ageMs) {
        onStateExecutorForTest(() -> putDeathRecord(peer, new DeathRecord(incarnation, bootToken, nowMs() - ageMs)));
    }

    /// Test-only: the number of death records held.
    int deathRecordCountForTest() {
        return deathRecords.size();
    }

    /// Test-only: distinct (member, attempted address) conflicts reported so far. Synchronous, unlike the
    /// operator-warning hand-off, so a test can assert that nothing was raised.
    int addressConflictsReportedForTest() {
        return addressConflictReportedAt.size();
    }

    /// Test-only: deliver `announce` from `sender` as if `sender` had already answered a probe as that member.
    /// For tests about what an accepted ANNOUNCE does; the pin mechanism itself is pinned by
    /// `SwimAnnounceSourcePinTest`, which never takes this shortcut.
    @Contract
    void announceFromPinnedSourceForTest(InetSocketAddress sender, Announce announce) {
        onStateExecutorForTest(() -> addressPins.put(announce.nodeInfo().id(),
                                                     sender.getAddress()));
        onMessage(sender, announce);
    }

    private static long unpredictableSequenceStart() {
        return 1L + SEQUENCE_RANDOM.nextLong(Long.MAX_VALUE / 2);
    }

    /// Test-only: unconfirmed ANNOUNCE source addresses still awaiting an answer to their probe.
    int addressCandidatesForTest() {
        return addressCandidates.size();
    }

    /// Test-only: the pinned address of a member, if any.
    Option<InetAddress> addressPinForTest(NodeId peer) {
        return option(addressPins.get(peer));
    }

    /// Test-only: the number of probes pending now, read on the state executor (#3763: the restart sweep keeps a probe of the
    /// current lifetime and drops one of an ended lifetime).
    int pendingProbeCountForTest() {
        return callForTest(pendingProbes::size);
    }

    /// Test-only: current Wave-6 Lifeguard local-health-multiplier score.
    int lhmScoreForTest() {
        return lhmScore.get();
    }

    /// Test-only: current effective (dogpile-shrunk) suspicion window for `peer`,
    /// empty when no suspicion is active. Used by the Wave-6 Lifeguard tests to
    /// assert LHM stretch / dogpile shrink deterministically without timing.
    Option<Long> suspicionWindowForTest(NodeId peer) {
        return option(suspicions.get(peer)).map(SwimProtocol::dogpileWindowMs);
    }

    /// Test-only: the window `peer`'s active suspicion expires on RIGHT NOW (dogpile and
    /// cluster-size scaling plus the current transport-hint floor), empty when no suspicion is
    /// active. The same computation the expiry check and the suspicion journal line use (#1061).
    Option<Long> effectiveSuspicionWindowForTest(NodeId peer) {
        return option(suspicions.get(peer)).map(_ -> effectiveSuspicionWindowMs(peer,
                                                                                config.suspectTimeout().millis()));
    }

    /// #2936: publish this node's own [QuorumReport] on its SWIM self-ALIVE. A change swaps the gossiped
    /// [#LABEL_QUORUM] label (any change, including `lost` <-> `observer`) and advances the durable self-incarnation (atomic +1), so the new `Alive(self, k+1)`
    /// out-ranks every relay of the old report and receivers adopt it ([#applyExistingMember] takes the report only
    /// from a strictly newer incarnation). An unchanged report is a no-op: no bump, no gossip. Before `announceJoin`
    /// seeds the incarnation the label is only stored, and the first self-ALIVE carries it.
    public Unit reportSelfQuorum(QuorumReport report) {
        stateExecutor.execute(() -> applySelfQuorumReport(report));

        return Unit.unit();
    }

    /// Runs on [#stateExecutor] (#3529), which makes the label swap and its incarnation bump one step.
    private void applySelfQuorumReport(QuorumReport report) {
        requireConfined("applySelfQuorumReport");
        var next = withQuorumReport(selfLabels,
                                    report.wireValue().map(value -> Map.of(LABEL_QUORUM, value)).or(Map.of()));

        if (next.equals(selfLabels)) {
            return;
        }

        selfLabels = next;
        advertiseQuorumReport(report);
    }

    @Contract
    private void advertiseQuorumReport(QuorumReport report) {
        requireConfined("advertiseQuorumReport");
        if (selfIncarnation.get() == 0) {
            return;
        }

        var bumped = selfIncarnation.incrementAndGet();

        LOG.info("SWIM self quorum report (#2936): quorum {} — advancing self-incarnation to {}", report, bumped);
        addMemberUpdate(MembershipUpdate.membershipUpdate(selfId,
                                                          MemberState.ALIVE,
                                                          bumped,
                                                          selfAddress,
                                                          selfBootToken.get(),
                                                          selfLabels));
    }

    /// #2936: whether `peer`'s latest gossiped self-report says it is a voter that cannot write to its quorum. `false`
    /// for an unknown peer, for a peer that never reported (an older node, a worker, a node that has not lost quorum)
    /// and for a peer that reports `observer` (passive by role: reachability alone decides its accessibility).
    public boolean reportsQuorumLoss(NodeId peer) {
        return Option.option(members.get(peer))
                     .map(member -> reportsQuorumLoss(member.labels()))
                     .or(false);
    }

    /// This node's current durable self-incarnation (boot-seeded monotonic generation;
    /// advanced on self-refutation). Single authority for `(NodeId, incarnation)` identity —
    /// consumed by SWIM membership AND the metrics readiness epoch. Returns 0 before
    /// `announceJoin` seeds it (pre-announce sentinel).
    public long selfIncarnation() {
        return selfIncarnation.get();
    }

    /// Test-only: one [#probeRound], including the isolation ping (#3028 §3.4).
    @Contract
    void probeRoundForTest() {
        onStateExecutorForTest(() -> probeRound(lifetime.get()));
    }

    /// Test-only: run one least-recently-probed selection-and-probe cycle (the
    /// `selectNextProbeTarget().onPresent(probeTarget)` half of [#tick], without the
    /// refresh/expire/cleanup housekeeping). Used by the probe-fairness regression tests
    /// to drive selection deterministically without scheduler timing. Returns the selected
    /// target (if any) so a test can assert which member was chosen.
    Option<SwimMember> probeOnceForTest() {
        return callForTest(this::probeOnce);
    }

    private Option<SwimMember> probeOnce() {
        var selected = selectNextProbeTarget();

        selected.onPresent(target -> probeTarget(target, lifetime.get()));

        return selected;
    }

    /// Test-only: introduce a member directly into the membership map in the given state,
    /// bypassing the seed/gossip/announce admission gates. Used by the probe-fairness
    /// regression tests to set up and churn a controlled membership set.
    @Contract
    void putMemberForTest(NodeId nodeId, InetSocketAddress address, MemberState state) {
        onStateExecutorForTest(() -> storeScopedMember(nodeId, SwimMember.swimMember(nodeId, state, 0, address)));
    }

    /// Test-only: remove a member directly from the membership map (and its probe
    /// schedule entry), simulating a gossip-driven removal. Used by the probe-fairness
    /// regression tests to churn a flapping member between selections.
    @Contract
    void removeMemberForTest(NodeId nodeId) {
        onStateExecutorForTest(() -> removeMember(nodeId));
    }

    private void removeMember(NodeId nodeId) {
        requireConfined("removeMember");
        members.remove(nodeId);
        lastProbedAt.remove(nodeId);
    }
}
