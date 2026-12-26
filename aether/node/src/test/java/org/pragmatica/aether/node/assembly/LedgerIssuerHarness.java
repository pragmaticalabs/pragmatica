// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.UUID;
import java.util.function.Function;

import org.pragmatica.aether.api.routes.NodeLifecycleRoutes;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainSubject;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.statemachine.FsmObserver;

import io.netty.buffer.ByteBuf;

/// (Public so a test outside this package, `ManagementAssemblyDrainPortSeamTest`, can drive the same seam; the members it uses are public.)
/// #3413 P11a lane A: the one fixture of the issuer-path reds ([LedgerIssuerRedsTest]). A REAL `KVStore` with a committed leader, a REAL
/// `BootTokens`, a REAL `MembershipFsm` and a REAL `DrainCommandRegistry`, so a red reads the committed ledger and not a double of it.
///
/// **The one wiring seam is [#port()]** (with its twin [#topologyDrains()]): the drain channel over the `DrainLedgerWriter` built from
/// [#store], [#applier()], [#tokens] and [#registry], exactly as `AetherNode` wires it (#3413 P11a B3+B6). Every issuer reaches the store
/// through it, so the reds assert the committed ledger.
///
/// [#applier()] has the production type of the cluster apply seam (`ClusterSyncAssembly:81`), and runs a one-shot hook before the first
/// leader transaction on the ledger key reaches the store: that is how a red places a competing commit between the writer's read and its
/// commit (the EXPECTED refusal of r3:119-121).
public final class LedgerIssuerHarness {
    static final NodeId LEADER_ID = NodeId.nodeId("core-1").unwrap();
    static final NodeId A = NodeId.nodeId("core-2").unwrap();
    static final NodeId B = NodeId.nodeId("core-3").unwrap();
    static final NodeId C = NodeId.nodeId("core-4").unwrap();
    static final LeaderValue LEADER = new LeaderValue(LEADER_ID, 5L);
    /// The bound of every wait a test makes on an answer: a regression that never answers fails the wait with a message instead of hanging.
    static final TimeSpan BOUND = TimeSpan.timeSpan(30).seconds();

    final KVStore<StructuredKey, Object> store;
    final BootTokens tokens = BootTokens.bootTokens(99L);
    public final MembershipFsm fsm;
    public final DrainCommandRegistry registry = DrainCommandRegistry.drainCommandRegistry();
    /// The leader's reads the writer's ACCEPT carries as `Budget(voters, counted)` (NLR:893-922): three cores, all counted (applied to the state machine by [#roster()]).
    final Set<NodeId> voters = Set.of(A, B, C);
    Set<NodeId> counted = Set.of(A, B, C);
    private final List<Runnable> beforeLedgerCommit = new ArrayList<>();
    private int ledgerTransactions;
    private boolean drainsWired;
    private final DrainLedgerWriter writer;

    public LedgerIssuerHarness() {
        this(MembershipFsm.membershipFsm());
    }

    /// The fixture whose commanded drain lasts 200 ms at most ([MembershipFsm#drainWindow]), for a test whose manager's grace is a short provisioning timeout:
    /// the grace is never less than that window.
    static LedgerIssuerHarness withBriefDrainWindow() {
        return new LedgerIssuerHarness(MembershipFsm.membershipFsm(FsmObserver.noop(),
                                                                   System::currentTimeMillis,
                                                                   Long.MAX_VALUE,
                                                                   TimeSpan.timeSpan(15).seconds(),
                                                                   TimeSpan.timeSpan(100).millis(),
                                                                   TimeSpan.timeSpan(100).millis(),
                                                                   TimeSpan.timeSpan(10).minutes()));
    }

    /// The fixture over a membership state machine the test built (its own timeouts and edge listeners): the writer, the roster and the registry's subject all read it.
    public LedgerIssuerHarness(MembershipFsm fsm) {
        this.fsm = fsm;
        store = new KVStore<>(MessageRouter.mutable(),
                              new Serializer() {
                                  @Override
                                  public <T> void write(ByteBuf buffer, T value) {}
                              },
                              new Deserializer() {
                                  @Override
                                  public <T> T read(ByteBuf buffer) {
                                      return null;
                                  }
                              });
        process(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
        registry.bindSubject(DrainSubject.drainSubject(node -> Option.option(fsm.memberIncarnations().get(node)).or(0L)));
        writer = DrainLedgerWriter.drainLedgerWriter(this::ledger, () -> Option.some(LEADER), applier(), tokens, registry, membership());
        // G45.2: this writer is the leader's, so its manager's activation tenure is current; a DEAD edge is admitted to the reconciler by the tenure alone.
        writer.beginTenure();
    }

    /// The membership the writer projects the registry against (INV-P): this fixture's own state machine, the one the roster and the registry's subject read.
    Supplier<Option<MembershipFsm>> membership() {
        return () -> Option.some(fsm);
    }

    /// The one ledger writer of this fixture, for a test that builds a production assembly over it (the writer the assembly's issuers share).
    public DrainLedgerWriter writer() {
        return writer;
    }

    /// The topology manager's drain wiring (request, clear, release). A commanded drain is told to [#fsm], as production wires it, until the test takes
    /// a [TopologyDrains#sink] of its own.
    TopologyDrains topologyDrains() {
        var drains = TopologyDrains.topologyDrains(writer, roster());

        drains.sink(fsm::onDrainRequested);
        drainsWired = true;
        return drains;
    }

    /// The topology manager's drain wiring over `other`, a writer a test built over this fixture's ledger, tokens and registry.
    TopologyDrains topologyDrainsOver(DrainLedgerWriter other) {
        return TopologyDrains.topologyDrains(other, roster());
    }

    DrainRoster roster() {
        applyCounted();
        return DrainRoster.drainRoster(() -> voters, () -> Option.some(fsm), typedStore(), Option::none);
    }

    /// The roster reads the cores the membership state machine counts (B5), so the intended `counted` set is applied to the real
    /// `MembershipFsm` when the wiring seam is built: a healthy SWIM observation plus a `core` descriptor label, as production counts a core; a role a test already labelled is kept.
    private void applyCounted() {
        counted.forEach(this::countAsCore);
    }

    private void countAsCore(NodeId node) {
        fsm.onSwimHealthy(node, 1L);
        fsm.memberDescriptor(node)
           .filter(descriptor -> !descriptor.isCore() && !descriptor.isWorker())
           .onPresent(_ -> labelled(node, "core"));
    }

    /// The same store viewed with the key and value types the production roster reads it with (the erasure is the only difference).
    @SuppressWarnings("unchecked")
    private KVStore<AetherKey, AetherValue> typedStore() {
        return (KVStore<AetherKey, AetherValue>)(KVStore<?, ?>) store;
    }

    /// How many leader transactions on the ledger key reached [#applier()].
    int ledgerTransactions() {
        return ledgerTransactions;
    }

    /// The issuer channel under test: what the route and the topology manager both end in.
    /// The topology manager's wiring tells membership of its drains too, so it is there first, as in production.
    public NodeLifecycleRoutes.DrainPort port() {
        if (!drainsWired) {
            topologyDrains();
        }
        return DrainAssembly.drainPort(writer, roster());
    }

    /// The cluster apply seam over the real store, with the one-shot hook of [#beforeNextLedgerCommit].
    @SuppressWarnings("unchecked")
    Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier() {
        return commands -> {
            runHookIfLedgerTransaction(commands);
            return Promise.success(process((List<KVCommand<StructuredKey>>) (List<?>) commands));
        };
    }

    /// Runs `hook` once, immediately before the next ledger transaction reaches the store.
    void beforeNextLedgerCommit(Runnable hook) {
        beforeLedgerCommit.add(hook);
    }

    /// Joins this node to the membership view and records its process token, as a healthy SWIM observation does.
    public void admitted(NodeId node, long token) {
        tokens.admit(node, token);
        fsm.onSwimHealthy(node, 1L);
    }

    /// An operator's ACCEPT of `target` at the life membership holds for it, through the writer: the ledger step the production request path commits (the port's checks are not in play).
    public Promise<Unit> operatorAccept(NodeId target) {
        return writer.accept(target,
                             Origin.OPERATOR,
                             AcceptId.acceptId(UUID.randomUUID()),
                             writer.lifeOf(target),
                             TargetRole.WORKER,
                             () -> Budget.budget(voters, counted),
                             Floor::none);
    }

    /// The node's role label as its member descriptor announces it (what `MembershipFsm#memberDescriptor` reads).
    public void labelled(NodeId node, String role) {
        fsm.onMemberDescriptor(NodeInfo.nodeInfo(node, NodeAddress.nodeAddress("host-x", 6000).unwrap(), java.util.Map.of(NodeInfo.LABEL_ROLE, role)));
    }

    /// The committed activation role of the node (what the activation directive key holds).
    void directed(NodeId node, String role) {
        process(new KVCommand.Put<>(ActivationDirectiveKey.activationDirectiveKey(node),
                                    new ActivationDirectiveValue(role, "", "")));
    }

    public Option<DrainLedger> ledger() {
        return store.get(DrainLedgerKey.INSTANCE).map(DrainLedger.class::cast);
    }

    /// Test-only direct commit (a competing writer, or the set-up of a ledger): replaces `expected` by `next` as the leader.
    public boolean commit(Option<DrainLedger> expected, DrainLedger next) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(DrainLedgerKey.INSTANCE,
                                                                     expected.map(Object.class::cast),
                                                                     Option.option(next));
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(DrainLedgerKey.INSTANCE,
                                                                             "harness",
                                                                             LEADER,
                                                                             List.of(),
                                                                             List.of(mutation));

        return ((KVCommand.TransactionResult) process(command).getFirst()).accepted();
    }

    /// A new attempt's identity (G37): what the issuer mints once where its attempt begins and a test hands to [TopologyDrains#request].
    static AcceptId freshAttempt() {
        return AcceptId.acceptId(UUID.randomUUID());
    }

    public static OpenDrain open(NodeId target, long token, boolean started) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), token, Origin.OPERATOR, started, Option.none(), 0L);
    }

    /// An entry of the given origin: a withdrawal END ends only an entry of its issuer's origin (G27), so a clear needs the manager's.
    static OpenDrain openBy(NodeId target, long token, boolean started, Origin origin) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), token, origin, started, Option.none(), 0L);
    }

    public static DrainLedger ledgerOf(OpenDrain... queue) {
        return DrainLedger.drainLedger(List.of(queue), List.of());
    }

    public static List<NodeId> queueTargets(Option<DrainLedger> ledger) {
        return ledger.map(l -> l.queue().stream().map(OpenDrain::target).toList()).or(List.of());
    }

    private void runHookIfLedgerTransaction(List<KVCommand<AetherKey>> commands) {
        if (commands.stream().anyMatch(LedgerIssuerHarness::isLedgerTransaction)) {
            ledgerTransactions++;
            if (!beforeLedgerCommit.isEmpty()) {
                beforeLedgerCommit.removeFirst().run();
            }
        }
    }

    private static boolean isLedgerTransaction(KVCommand<AetherKey> command) {
        return command instanceof KVCommand.LeaderTransaction<AetherKey, ?> tx && tx.key() instanceof DrainLedgerKey;
    }

    @SuppressWarnings("unchecked")
    private List<Object> process(KVCommand<StructuredKey>... commands) {
        return process(List.of(commands));
    }

    private List<Object> process(List<KVCommand<StructuredKey>> commands) {
        return store.process(store.createBatch(commands));
    }
}
