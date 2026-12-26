package org.pragmatica.cluster.state.kvstore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.consensus.StateMachine;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.cluster.state.kvstore.KVCommand.Get;
import org.pragmatica.cluster.state.kvstore.KVCommand.Noop;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVCommand.Remove;
import org.pragmatica.cluster.state.kvstore.KVStoreLocalIO.Request.Find;
import org.pragmatica.cluster.state.kvstore.KVStoreLocalIO.Response.FoundEntries;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueGet;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.cluster.state.kvstore.NotificationDispatcher.DeliveryBatch;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.TerminalOperation;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.MessageReceiver;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.ULID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;


public class KVStore<K extends StructuredKey, V> implements StateMachine<KVCommand<K>> {
    private static final Logger log = LoggerFactory.getLogger(KVStore.class);

    private static final Cause NOT_A_PLAIN_EFFECT = Causes.cause("a replica entry may carry only Put and Remove effects");

    private static final Cause NOT_A_STORE_IMAGE = Causes.cause("The snapshot is neither a core image nor a plain map of the store");

    /// How often a burst of repeated refusals is summarised in the log.
    private static final long REFUSAL_SUMMARY_INTERVAL_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30);

    private final AtomicLong staleEpochRefusals = new AtomicLong();
    /// Bare `Put`s of a [FencedWriteOnly] key this replica dropped (#3885).
    private final AtomicLong fencedWriteOnlyDrops = new AtomicLong();

    /// The same drops over every store in the process: the test harness reads it after each test, outside the code under test.
    private static final AtomicLong PROCESS_FENCED_WRITE_ONLY_DROPS = new AtomicLong();

    /// Bare `Put`s this replica refused because the value is not of the type the [ValueTypedKey] declares (#4546).
    private final AtomicLong mistypedPutRefusals = new AtomicLong();

    private final ThrottledWarning mistypedPutWarning = ThrottledWarning.throttledWarning(log::warn,
                                                                                          System::nanoTime,
                                                                                          REFUSAL_SUMMARY_INTERVAL_NANOS,
                                                                                          "value-type write refusals");

    private final ThrottledWarning refusalWarning = ThrottledWarning.throttledWarning(log::warn,
                                                                                      System::nanoTime,
                                                                                      REFUSAL_SUMMARY_INTERVAL_NANOS,
                                                                                      "stale-epoch write refusals");

    /// Serializes writers and the append of their batches, so batches enter the delivery FIFO in commit order (design
    /// §3.1 step 3), without blocking read-only store captures. Inline delivery also runs under it.
    private final Object mutationLock = new Object();
    /// Told before a [#reset()] empties the store (#2981): registration appends.
    private final List<Runnable> resetListeners = new CopyOnWriteArrayList<>();
    /// The delivery side (design §3.1-§3.7): sequence numbers, the FIFO, the delivery loop, waits and the fence.
    private final NotificationDispatcher dispatcher;
    /// Monitor: the notifications of the batch being applied.
    private List<Message> batchNotifications = new ArrayList<>();
    /// Monitor: the `deliverySeq` of the batch being applied ([NotificationDispatcher#NO_SEQ] outside one, or once closed).
    private long currentSeq = NotificationDispatcher.NO_SEQ;
    private long committedRevision;
    /// Monitor: whether the content equals the state at `committedRevision` (#3274). Set by [#restoreCommittedSnapshot] (content and
    /// label in one mutation) and cleared by [#onPhaseAdopted] when it moves the label without content. [#reset()] and the apply path
    /// leave it: a reset image is revision 0, which a reader already refuses, and an applied slot moves content and label together. True
    /// at construction: the empty genesis store is exact at revision 0.
    private boolean exact = true;
    private final Map<K, V> storage = new ConcurrentHashMap<>();
    /// Monitor: per tracked key class, the keys of `storage` that are instances of it (D1 §3.1). Built from `storage` by [#trackKeyClass] and kept at
    /// every `storage` writer, all of which run under the monitor; read only by [#typedEntriesWhen].
    private final Map<Class<?>, Set<K>> keyClassIndex = new HashMap<>();
    /// Monitor: what refuses a late submission (#4334). Moved by the admitted writes of [#processCommands], replaced with `storage` by an
    /// install and a reset. A replica's plain effects leave it alone: the cores have decided them.
    private SubmissionStamps<K> stamps = SubmissionStamps.submissionStamps();
    /// Monitor: the stamp of the submission being applied; read only by the writes [#processCommands] makes.
    private ULID currentStamp = ULID.NIL;
    /// Monitor: the highest stamp this store has applied, received from a replica feed or installed (#4334); a replica snapshot carries it. Never
    /// goes down, a reset included: a value too high costs nothing, one too low lets a replica mint below a stamp the cores hold.
    private ULID highestStamp = ULID.NIL;
    private final Serializer serializer;
    private final Deserializer deserializer;
    private final MessageRouter router;
    /// The worker replica feed's commit ring, owned by this store and appended inside the same mutation as the apply. Takes only the tag
    /// as a parameter and never calls back into the store.
    private final CommitRing ring;
    private final ReplicaKeyFilter replicaFilter;
    private final IncarnationSource incarnation;
    /// The plain `Put`/`Remove` effects of the committed batch being applied; null outside a committed batch, so uncommitted writes record nothing.
    private List<KVCommand<?>> batchEffects;
    /// The DELIVERED view: what subscribers have been told, updated by the delivering thread for every delivered
    /// `ValuePut`/`ValueRemove`, replay bursts included, and by nothing else (design §3.7 "Delivered view", R2.4, R3 N5).
    /// The baseline of the DIFF-replay on a mid-life snapshot install (cluster-topology-overhaul §5.8, AMENDED
    /// 2026-06-11): only keys new/changed/vanished relative to it emit a notification, so a key put live and absent from
    /// a later snapshot gets its remove, and a cold boot followed by a mid-life install diffs against the booted view.
    private final Map<K, V> lastReplayedView = new ConcurrentHashMap<>();

    public KVStore(MessageRouter router, Serializer serializer, Deserializer deserializer) {
        this(router, serializer, deserializer, NotificationDelivery.inline());
    }

    /// A standalone store delivering as `delivery` says.
    public KVStore(MessageRouter router,
                   Serializer serializer,
                   Deserializer deserializer,
                   NotificationDelivery delivery) {
        this(router,
             serializer,
             deserializer,
             ReplicaKeyFilter.includeAll(),
             IncarnationSource.none(),
             CommitRing.DEFAULT_BUDGET_BYTES,
             delivery);
    }

    /// A store that feeds a worker replica: `replicaFilter` is the exclusion set of the ring and the replica snapshot, `incarnation` tells the
    /// store which committed value is the cluster incarnation, `ringBytes` bounds the commit ring. Values are estimated by the untuned
    /// [ValueSizeTable] and subscriber closes run on [CommitRing#asyncCloser()].
    public KVStore(MessageRouter router,
                   Serializer serializer,
                   Deserializer deserializer,
                   ReplicaKeyFilter replicaFilter,
                   IncarnationSource incarnation,
                   long ringBytes) {
        this(router, serializer, deserializer, replicaFilter, incarnation, ringBytes, NotificationDelivery.inline());
    }

    /// As above, delivering as `delivery` says: a node's store passes [NotificationDelivery#dispatched].
    public KVStore(MessageRouter router,
                   Serializer serializer,
                   Deserializer deserializer,
                   ReplicaKeyFilter replicaFilter,
                   IncarnationSource incarnation,
                   long ringBytes,
                   NotificationDelivery delivery) {
        this(router,
             serializer,
             deserializer,
             replicaFilter,
             incarnation,
             CommitRing.commitRing(ringBytes, ValueSizeTable.valueSizeTable()::estimate, CommitRing.asyncCloser()),
             delivery);
    }

    /// As above, with the ring's value-size table and the executor that runs a subscriber's transport close after the ring lock is released.
    /// The writer that decides a close holds `mutationLock` and the store monitor, so a close executor that runs the close on the calling
    /// thread lets a close listener that reads the KV create a ring-to-store edge; production passes [CommitRing#asyncCloser()].
    public KVStore(MessageRouter router,
                   Serializer serializer,
                   Deserializer deserializer,
                   ReplicaKeyFilter replicaFilter,
                   IncarnationSource incarnation,
                   long ringBytes,
                   ValueSizeTable valueSizes,
                   Executor ringCloser) {
        this(router,
             serializer,
             deserializer,
             replicaFilter,
             incarnation,
             CommitRing.commitRing(ringBytes, valueSizes::estimate, ringCloser));
    }

    /// Test seam: a store over a ring the caller built (a test build wraps the ring lock in a ranked lock, I-W13).
    KVStore(MessageRouter router,
            Serializer serializer,
            Deserializer deserializer,
            ReplicaKeyFilter replicaFilter,
            IncarnationSource incarnation,
            CommitRing ring) {
        this(router, serializer, deserializer, replicaFilter, incarnation, ring, NotificationDelivery.inline());
    }

    KVStore(MessageRouter router,
            Serializer serializer,
            Deserializer deserializer,
            ReplicaKeyFilter replicaFilter,
            IncarnationSource incarnation,
            CommitRing ring,
            NotificationDelivery delivery) {
        this.dispatcher = new NotificationDispatcher(this, router, delivery);
        this.router = router;
        this.serializer = serializer;
        this.deserializer = deserializer;
        this.replicaFilter = replicaFilter;
        this.incarnation = incarnation;
        this.ring = ring;
    }

    public CommitRing replicaRing() {
        return ring;
    }

    /// Capture this value and the corresponding view under the same store monitor.
    public synchronized long committedRevision() {
        return committedRevision;
    }

    /// True until every applied batch has been delivered (`enqueuedSeq != deliveredSeq`, read under the store monitor).
    /// Read this with committedRevision and snapshot under the same store monitor when capturing a projection maintained
    /// by subscribers: a holder of the monitor that reads `false` sees every applied batch delivered (design §3.7). Never
    /// acquire the mutation guard from that reader.
    public synchronized boolean hasPendingNotifications() {
        return dispatcher.hasPending();
    }

    /// The committed revision without the monitor, for the failure path's diagnostics only.
    long committedRevisionUnlocked() {
        return committedRevision;
    }

    @Override
    public <R> List<R> processCommitted(Batch<KVCommand<K>> batch, long nextSlot) {
        return mutate(() -> this.<R> commit(batch, nextSlot)
                                .fold(refusal -> refusedResults(batch, refusal),
                                      results -> results));
    }

    /// [#processCommitted] with the typed outcome (#4334): the results of the applied batch, or the [StaleSubmission] that refused all of it.
    /// The slot is consumed either way, so the revision and the ring advance alike on every replica.
    @Override
    public <R> Result<List<R>> applyCommitted(Batch<KVCommand<K>> batch, long nextSlot) {
        return mutate(() -> commit(batch, nextSlot));
    }

    private <R> Result<List<R>> commit(Batch<KVCommand<K>> batch, long nextSlot) {
        var before = readTag();
        var effects = new ArrayList<KVCommand<?>>();

        batchEffects = effects;
        Result<List<R>> outcome = processCommands(batch, nextSlot);
        // Advance-only, like the phase hook: a batch below the published revision never moves it back (never regress, I-W4).
        committedRevision = Math.max(committedRevision, nextSlot);
        recordBatch(before,
                    batch.id().id(),
                    nextSlot - 1,
                    nextSlot,
                    effects);

        return outcome;
    }

    /// The engine's phase frontier moved: every slot below `nextSlot` is complete, including a V0 or empty slot that never reached
    /// [#processCommitted]. Publishes the frontier as this store's revision (advance-only, idempotent with `processCommitted`) and extends the
    /// ring's open range. Takes only the store monitor and then the ring lock, never `mutationLock`: it emits no notification, and
    /// `mutationLock` is held while listeners run.
    @Override
    public synchronized Unit onPhaseCompleted(long nextSlot) {
        committedRevision = Math.max(committedRevision, nextSlot);
        ring.advance(readTag(), nextSlot);

        return Unit.unit();
    }

    /// The engine's restore path adopted `nextSlot` as its frontier (#3274): raises the label like [#onPhaseCompleted], and clears `exact`
    /// when that moves it, because the slots it passes were not applied to this content. An adoption at or below the label changes nothing.
    @Override
    public synchronized Unit onPhaseAdopted(long nextSlot) {
        exact = exact && nextSlot <= committedRevision;

        return onPhaseCompleted(nextSlot);
    }

    /// The entries whose keys match `filter`, with the committed revision and whether the content is exactly the state at that revision,
    /// all read under ONE store monitor hold, so the three are mutually consistent (#3274). The filter takes the key as `Object`: the storage
    /// holds keys of types outside `K` (the store is shared), and a `Predicate<K>` is invoked through a cast of every key to the erasure of `K`.
    public synchronized RevisionedSnapshot<K, V> snapshotWithRevision(Predicate<Object> filter) {
        var matching = storage.entrySet()
                              .stream()
                              .filter(entry -> filter.test(entry.getKey()))
                              .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));

        return RevisionedSnapshot.revisionedSnapshot(committedRevision, exact, matching);
    }

    /// A filtered copy of the store with its label: `revision` is the committed revision and `exact` says whether the content is the state
    /// at that revision (false after a restore adopted a frontier past the installed content).
    public record RevisionedSnapshot<K, V>(long revision, boolean exact, Map<K, V> entries) {
        public RevisionedSnapshot {
            entries = Map.copyOf(entries);
        }

        public static <K, V> RevisionedSnapshot<K, V> revisionedSnapshot(long revision,
                                                                         boolean exact,
                                                                         Map<K, V> entries) {
            return new RevisionedSnapshot<>(revision, exact, entries);
        }
    }

    /// The sixth storage writer, and the only write a replica makes besides a snapshot install: applies the plain `Put`/`Remove` effects of one
    /// ring entry raw, with no fence, no witness and no merge (the core already decided them), publishes the notifications with the old values,
    /// appends the entry to this store's own ring and sets the revision to `slot + 1`. An empty effect list (a range marker) only advances.
    /// Entries are network-decoded, so anything other than `Put` and `Remove` refuses the whole entry and changes nothing. An entry with
    /// `slot < committedRevision` was already applied and is skipped (I-W4): revision, values and ring stay as they are.
    @SuppressWarnings("unchecked")
    public Result<Unit> applyEffects(ReplicaEntry entry) {
        return entry.effects()
                    .stream()
                    .allMatch(effect -> effect instanceof Put<?, ?> || effect instanceof Remove<?>)
               ? mutate(() -> applyUnlessApplied(entry))
               : NOT_A_PLAIN_EFFECT.result();
    }

    /// The single enforcer of "never regress" (I-W4): every caller of `applyEffects`, the replica applier included, relies on this skip.
    private Result<Unit> applyUnlessApplied(ReplicaEntry entry) {
        entry.stamp().onPresent(this::noteStamp);

        return entry.slot() < committedRevision
               ? Result.unitResult()
               : applyPlainEffects(entry);
    }

    @SuppressWarnings("unchecked")
    private Result<Unit> applyPlainEffects(ReplicaEntry entry) {
        var before = readTag();
        var effects = new ArrayList<KVCommand<?>>();

        batchEffects = effects;
        entry.effects().forEach(effect -> applyPlainEffect((KVCommand<K>) effect));
        committedRevision = entry.slot() + 1;
        recordBatch(before, entry.batchId(), entry.slot(), entry.slot() + 1, effects);

        return Result.unitResult();
    }

    private void applyPlainEffect(KVCommand<K> effect) {
        switch (effect) {
            case Put<K, ?> put -> applyPlainPut(put);
            case Remove<K> remove -> applyPlainRemove(remove);
            default -> {}
        }
    }

    @SuppressWarnings("unchecked")
    private void applyPlainPut(Put<K, ?> put) {
        var stored = (V) put.value();
        var old = Option.option(storage.put(put.key(), stored));

        indexPut(put.key());
        dispatcher.recordWrite(put.key(), currentSeq);
        recordPut(put.key(), stored);
        publish(new ValuePut<>(new Put<>(put.key(), stored), old));
    }

    private void applyPlainRemove(Remove<K> remove) {
        var old = Option.option(storage.remove(remove.key()));

        indexRemove(remove.key());
        dispatcher.recordRemoval(remove.key(), currentSeq);
        recordRemove(remove.key());
        publish(new ValueRemove<>(new Remove<>(remove.key()), old));
    }

    /// A filtered image of the store taken under ONE store monitor: encoded map, tag, revision and anchor are mutually consistent.
    public synchronized Result<ReplicaSnapshot> captureReplicaSnapshot(ReplicaKeyFilter filter) {
        var filtered = new HashMap<K, V>();

        storage.forEach((key, value) -> {
            if (!filter.excludes(key)) {
                filtered.put(key, value);
            }
        });

        return Result.lift(Causes::fromThrowable,
                           () -> serializer.canonical()
                                           .encode(filtered))
                     .map(bytes -> new ReplicaSnapshot(bytes,
                                                       readTag(),
                                                       committedRevision,
                                                       ring.anchor(),
                                                       highestStamp));
    }

    /// The incarnation tag of the content this store holds now (#4334), [IncarnationTag#NONE] when it holds none. Read from the content, not from
    /// a replica's feed position: discarding the position keeps the content, and what is decided from it is still decided under its tag.
    public synchronized IncarnationTag incarnationTag() {
        return readTag();
    }

    /// The tag as storage holds it now: the store's own key lookup, so it is read under the store monitor by the writer, before the ring lock.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private IncarnationTag readTag() {
        return incarnation.read(key -> ((Map) storage).get(key));
    }

    private void recordPut(K key, V stored) {
        if (batchEffects != null) {
            batchEffects.add(new Put<>(key, stored));
        }
    }

    private void recordRemove(K key) {
        if (batchEffects != null) {
            batchEffects.add(new Remove<>(key));
        }
    }

    /// End of a committed batch (or an applied entry): a batch that touched an incarnation key, or changed the tag, clears the ring and is NOT
    /// delivered; otherwise the effects the replica filter lets through are appended, or the frontier just advances.
    private void recordBatch(IncarnationTag before,
                             String batchId,
                             long slot,
                             long nextSlot,
                             List<KVCommand<?>> effects) {
        var after = readTag();
        var touched = effects.stream().anyMatch(this::touchesIncarnation);

        batchEffects = null;
        if (touched || !after.equals(before)) {
            ring.invalidate(after, nextSlot);

            return;
        }

        ring.append(after,
                    slot,
                    batchId,
                    effects.stream().filter(effect -> !excludedEffect(effect)).toList(),
                    nextSlot);
    }

    private boolean touchesIncarnation(KVCommand<?> effect) {
        return incarnation.isIncarnationKey(keyOf(effect));
    }

    private boolean excludedEffect(KVCommand<?> effect) {
        return replicaFilter.excludes(keyOf(effect));
    }

    private static StructuredKey keyOf(KVCommand<?> effect) {
        return switch (effect) {
            case Put<?, ?> put -> put.key();
            case Remove<?> remove -> remove.key();
            default -> LeaderKey.INSTANCE;
        };
    }

    @Override
    public Result<Unit> restoreCommittedSnapshot(byte[] snapshot, long nextSlot) {
        return mutate(() -> installCommitted(snapshot, nextSlot));
    }

    /// [#restoreCommittedSnapshot] of a replica snapshot (#4334): its image carries no stamps, so the highest one its source knew comes beside it.
    public Result<Unit> restoreReplicaSnapshot(byte[] snapshot, long nextSlot, ULID highestStamp) {
        return mutate(() -> installCommitted(snapshot, nextSlot).onSuccess(_ -> noteStamp(highestStamp)));
    }

    private Result<Unit> installCommitted(byte[] snapshot, long nextSlot) {
        return restoreSilently(snapshot).onSuccess(_ -> labelInstalledContent(nextSlot))
                              .onSuccess(_ -> ring.invalidate(readTag(),
                                                              nextSlot));
    }

    private Unit noteStamp(ULID stamp) {
        if (stamp.compareTo(highestStamp) > 0) {
            highestStamp = stamp;
        }

        return Unit.unit();
    }

    /// Under the install's monitor hold: the content just installed is the state at `nextSlot`, so the label is exact (#3274).
    private Unit labelInstalledContent(long nextSlot) {
        committedRevision = nextSlot;
        exact = true;

        return Unit.unit();
    }

    private <T> T mutate(java.util.function.Supplier<T> mutation) {
        return mutate(mutation, false);
    }

    private record Applied<T>(T result, Option<DeliveryBatch> batch) {}

    /// The order of design §3.1: under the mutation guard, apply under the monitor (allocating the batch's `deliverySeq`
    /// and recording last-modified seqs there), release the monitor, append the batch, release the guard. An `Error`
    /// between the storage change and a completed append means a batch that can never be delivered (amendment 15): the
    /// store closes and the failure sink stops the node, and the `Throwable` still reaches the caller, so the engine
    /// never takes the batch as applied normally. Inline delivery keeps the pre-D1 behaviour: it just propagates.
    /// The rethrow is design-mandated (amendment 15): the applying thread must not return as if the batch applied.
    @SuppressWarnings("JBCT-EX-01")
    private <T> T mutate(java.util.function.Supplier<T> mutation, boolean replay) {
        synchronized (mutationLock) {
            try {
                var applied = applyUnderMonitor(mutation, replay);

                applied.batch().onPresent(dispatcher::append);

                return applied.result();
            } catch (Throwable t) {
                if (dispatcher.threaded()) {
                    dispatcher.fail("apply", t);
                }

                throw t;
            }
        }
    }

    private synchronized <T> Applied<T> applyUnderMonitor(java.util.function.Supplier<T> mutation, boolean replay) {
        currentSeq = dispatcher.allocate();
        batchNotifications = new ArrayList<>();
        try {
            var result = mutation.get();

            return new Applied<>(result, dispatcher.batch(currentSeq, committedRevision, batchNotifications, replay));
        } finally {
            currentSeq = NotificationDispatcher.NO_SEQ;
            batchNotifications = new ArrayList<>();
        }
    }

    private <T extends Message> void publish(T message) {
        batchNotifications.add(message);
    }

    @Override
    public <R> List<R> process(Batch<KVCommand<K>> batch) {
        return mutate(() -> {
            batchEffects = null;
            Result<List<R>> outcome = processCommands(batch, committedRevision);

            ring.invalidate(readTag(), committedRevision);

            return outcome.fold(refusal -> refusedResults(batch, refusal), results -> results);
        });
    }

    /// The one judging place of the submission stamp (#4334), for committed and uncommitted batches alike. The submission is judged as a
    /// whole, before its first mutation: one late command that would write refuses all of it. A late command its own fence refuses does not
    /// ([#isJudged]): it returns its ordinary refusal and the rest of the batch applies. A batch without commands writes nothing and needs no stamp.
    /// `revision` is what a refusal carries: the one after the batch's own slot, because `committedRevision` is still one batch behind here.
    private <R> Result<List<R>> processCommands(Batch<KVCommand<K>> batch, long revision) {
        return batch.commands()
                    .isEmpty()
               ? Result.success(List.of())
               : SubmissionStamps.stampOf(batch.id().id())
                                 .flatMap(own -> admitted(batch, own, revision))
                                 .map(own -> applyStamped(batch, own));
    }

    private Result<ULID> admitted(Batch<KVCommand<K>> batch, ULID own, long revision) {
        return staleSubmission(batch, own, revision).fold(() -> Result.success(own), StaleSubmission::result);
    }

    private Option<StaleSubmission> staleSubmission(Batch<KVCommand<K>> batch, ULID own, long revision) {
        var commands = batch.commands();

        return Option.from(IntStream.range(0,
                                           commands.size())
                                    .boxed()
                                    .flatMap(index -> staleCommand(commands, index, own, revision).stream())
                                    .reduce(StaleSubmission::joined));
    }

    /// The stamps are compared first, so the fences of a command that is not late are asked once, by its handler.
    private Option<StaleSubmission> staleCommand(List<KVCommand<K>> commands, int index, ULID own, long revision) {
        return Option.from(judgedKeys(commands.get(index)).flatMap(key -> staleKey(key, own, revision).stream())
                                     .reduce(StaleSubmission::joined)).filter(_ -> isJudged(commands, index));
    }

    /// Whether the stamp judges the command at `index`: it would write, or its answer can change before its turn, because an earlier command of
    /// the batch names a key it depends on. The fences are read before the first mutation, so only such a command can write although they
    /// refuse it here.
    private boolean isJudged(List<KVCommand<K>> commands, int index) {
        var command = commands.get(index);

        return wouldWrite(command) || dependsOnAny(command,
                                                   commands.subList(0, index).stream().flatMap(KVStore::writtenKeys));
    }

    /// Whether the fences of `command` admit it on the storage as it is now. Asks the checks and never the handlers, which count and report a
    /// refusal. A `Remove` is always judged; a `Get` and a `Noop` name no judged key.
    @SuppressWarnings("unchecked")
    private boolean wouldWrite(KVCommand<K> command) {
        return switch (command) {
            case Put<K, ?> put -> !(put.key() instanceof FencedWriteOnly) && putRefusal(put.key(), put.value()).isEmpty();
            case KVCommand.FencedWrite<K, ?> write -> fencedRefusal((KVCommand.FencedWrite<K, V>) write).isEmpty();
            case KVCommand.LeaderTransaction<K, ?> transaction -> refusalOf((KVCommand.LeaderTransaction<K, V>) transaction).isEmpty();
            default -> true;
        };
    }

    private static <K extends StructuredKey> boolean dependsOnAny(KVCommand<K> command, Stream<K> written) {
        var read = Stream.concat(writtenKeys(command).flatMap(KVStore::keyAndItsGuards),
                                 transactionReads(command))
                         .collect(Collectors.toSet());

        return written.anyMatch(read::contains);
    }

    /// A key and the other keys its fences read: the guard key of an [AssignmentGuarded] key, the holder key of a [HolderGuarded] one.
    private static Stream<Object> keyAndItsGuards(StructuredKey key) {
        var guard = key instanceof AssignmentGuarded guarded
                    ? Stream.of(guarded.guardKey())
                    : Stream.empty();
        var holder = key instanceof HolderGuarded guarded
                     ? guarded.holderKey().stream()
                     : Stream.empty();

        return Stream.concat(Stream.of(key), Stream.concat(guard, holder));
    }

    /// What a leader transaction reads besides its mutations: the committed leader and its witnesses.
    private static Stream<Object> transactionReads(KVCommand<?> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction
               ? Stream.concat(Stream.of(LeaderKey.INSTANCE),
                               transaction.guards().stream().map(KVCommand.ReadWitness::key))
               : Stream.empty();
    }

    private static <K extends StructuredKey> Stream<K> writtenKeys(KVCommand<K> command) {
        return switch (command) {
            case Put<K, ?> put -> Stream.of(put.key());
            case KVCommand.FencedWrite<K, ?> write -> write.puts().stream().map(Put::key);
            case KVCommand.LeaderTransaction<K, ?> transaction -> transaction.mutations().stream().map(KVCommand.Mutation::key);
            case Remove<K> remove -> Stream.of(remove.key());
            case Get<K> ignored -> Stream.empty();
            case Noop<K> ignored -> Stream.empty();
        };
    }

    private Option<StaleSubmission> staleKey(K key, ULID own, long revision) {
        return stamps.refusing(key,
                               storage.containsKey(key),
                               own)
                     .map(stamp -> StaleSubmission.staleSubmission(key, stamp, revision));
    }

    /// The keys whose stamp judges `command`: every key it writes, except a `Put` that merges into the present value ([#mergesInto]) or repeats
    /// a write-once one ([#repeatsWriteOnce]). A leader transaction stores its replacement as written, so it has no exception.
    private Stream<K> judgedKeys(KVCommand<K> command) {
        return switch (command) {
            case Put<K, ?> put -> judgedPutKeys(Stream.of(put));
            case KVCommand.FencedWrite<K, ?> write -> judgedPutKeys(write.puts().stream());
            default -> writtenKeys(command);
        };
    }

    private Stream<K> judgedPutKeys(Stream<? extends Put<K, ?>> puts) {
        return puts.filter(put -> !mergesInto(option(storage.get(put.key())),
                                              put.value()))
                   .filter(put -> !repeatsWriteOnce(put))
                   .map(Put::key);
    }

    /// A `Put` of the committed value of a [WriteOnceKey]: it changes no value, and the recorded stamp never goes down.
    private boolean repeatsWriteOnce(Put<K, ?> put) {
        return put.key() instanceof WriteOnceKey && put.value()
                                                       .equals(storage.get(put.key()));
    }

    @SuppressWarnings("unchecked")
    private <R> List<R> applyStamped(Batch<KVCommand<K>> batch, ULID own) {
        currentStamp = own;
        noteStamp(own);

        return batch.commands()
                    .stream()
                    .map(command -> (R) processCommand(command))
                    .toList();
    }

    /// What a refused batch returns through the untyped [StateMachine] signature: per command, what a write refused by an arm returns, never
    /// an accepted transaction. [#applyCommitted] carries the cause itself.
    @SuppressWarnings("unchecked")
    private <R> List<R> refusedResults(Batch<KVCommand<K>> batch, Cause refusal) {
        var key = refusal instanceof StaleSubmission stale
                  ? Option.<Object> some(stale.key())
                  : Option.<Object> none();

        return batch.commands()
                    .stream()
                    .map(command -> (R) refusedResult(command,
                                                      KVCommand.Refusal.refusal(KVCommand.RefusalKind.ARM, key)))
                    .toList();
    }

    private Object refusedResult(KVCommand<K> command, KVCommand.Refusal refusal) {
        return switch (command) {
            case KVCommand.FencedWrite<K, ?> write -> KVCommand.TransactionResult.transactionResult(write.transactionId(),
                                                                                                    Option.some(refusal));
            case KVCommand.LeaderTransaction<K, ?> transaction -> KVCommand.TransactionResult.transactionResult(transaction.transactionId(),
                                                                                                                Option.some(refusal));
            case Noop<K> ignored -> Option.none();
            case Get<K> get -> Option.option(storage.get(get.key()));
            case Put<K, ?> put -> Option.option(storage.get(put.key()));
            case Remove<K> remove -> Option.option(storage.get(remove.key()));
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object processCommand(KVCommand command) {
        return switch (command) {
            case Get<?> get -> handleGet((Get<K>) get);
            case Put<?, ?> put -> handleBarePut((Put<K, V>) put);
            case KVCommand.FencedWrite<?, ?> write -> handleFencedWrite((KVCommand.FencedWrite<K, V>) write);
            case KVCommand.LeaderTransaction<?, ?> transaction -> handleLeaderTransaction((KVCommand.LeaderTransaction<K, V>) transaction);
            case Remove<?> remove -> handleRemove((Remove<K>) remove);
            case Noop<?> ignored -> Option.none();
        };
    }

    /// A plain `Put`: dropped, with the stored value returned, when a special key refuses it ([#specialKey]) or its key is [FencedWriteOnly]
    /// (counted); otherwise judged by the fences ([#handlePut]).
    private Option<V> handleBarePut(Put<K, V> put) {
        if (put.key() instanceof FencedWriteOnly) {
            countFencedWriteOnlyDrop();

            return Option.option(storage.get(put.key()));
        }

        return specialKey(put.key(), put.value())
               ? Option.option(storage.get(put.key()))
               : handlePut(put);
    }

    private void countFencedWriteOnlyDrop() {
        fencedWriteOnlyDrops.incrementAndGet();
        PROCESS_FENCED_WRITE_ONLY_DROPS.incrementAndGet();
    }

    /// How many bare `Put`s of a [FencedWriteOnly] key this replica has dropped. A fenced write of such a key is admitted and not counted.
    public long fencedWriteOnlyDrops() {
        return fencedWriteOnlyDrops.get();
    }

    /// How many bare `Put`s of a [FencedWriteOnly] key every store in this process has dropped.
    public static long processFencedWriteOnlyDrops() {
        return PROCESS_FENCED_WRITE_ONLY_DROPS.get();
    }

    private Option<V> handleGet(Get<K> get) {
        var value = Option.option(storage.get(get.key()));

        publish(new ValueGet<>(get, value));

        return value;
    }

    /// All-or-nothing: the puts apply, in list order, only when none is refused. Notifications are published per put, in the same order, and
    /// delivery follows the batch, so no subscriber sees a partial write.
    private KVCommand.TransactionResult handleFencedWrite(KVCommand.FencedWrite<K, V> write) {
        var refusal = fencedRefusal(write);

        if (refusal.isEmpty()) {
            write.puts().forEach(this::applyPut);
        }

        return KVCommand.TransactionResult.transactionResult(write.transactionId(), refusal);
    }

    /// The first refusal of a fenced write: DISTINCT if any key repeats, else the first put in list order that [#putRefusal] refuses, naming its
    /// kind and key. Every put is judged against the storage before the command.
    private Option<KVCommand.Refusal> fencedRefusal(KVCommand.FencedWrite<K, V> write) {
        return firstRefusal(KVCommand.RefusalKind.DISTINCT,
                            repeatedKeys(write.puts().stream().map(Put::key).toList())).orElse(() -> firstPutRefusal(write.puts()));
    }

    private Option<KVCommand.Refusal> firstPutRefusal(List<Put<K, V>> puts) {
        return Option.from(puts.stream()
                               .flatMap(put -> putRefusal(put.key(),
                                                          put.value()).map(kind -> KVCommand.Refusal.refusal(kind,
                                                                                                             Option.some(put.key())))
                                                         .stream())
                               .findFirst());
    }

    /// Validate the complete read/write set before changing storage. Notifications run only after
    /// every change is visible, so a subscriber cannot act on a partially committed reservation.
    private KVCommand.TransactionResult handleLeaderTransaction(KVCommand.LeaderTransaction<K, V> transaction) {
        var refusal = refusalOf(transaction);

        if (refusal.isEmpty()) {
            transaction.mutations().forEach(this::applyMutation);
            transaction.mutations().forEach(this::notifyMutation);
        }

        return KVCommand.TransactionResult.transactionResult(transaction.transactionId(), refusal);
    }

    /// The first failing check of a transaction, in the applier's order (#3303): LEADER (the transaction's leader is
    /// not the committed one), WITNESS (the first read witness unequal to its committed value), EXPECTED (the first
    /// mutation whose expected value is not the committed one), DISTINCT (the first key a mutation repeats), ARM (the
    /// first mutation a committed-state fence refuses, see [#armAdmits], or a [RetiredWithUnit] key's unit fence, see [#unitAdmits]). Empty exactly when the transaction is
    /// accepted. EXPECTED is checked before DISTINCT, so a stale read is reported as the transient refusal it is. Reads
    /// only committed storage and the command, so every replica classifies a transaction identically.
    private Option<KVCommand.Refusal> refusalOf(KVCommand.LeaderTransaction<K, V> transaction) {
        var mutations = transaction.mutations();

        return leaderRefusal(transaction).orElse(() -> firstRefusal(KVCommand.RefusalKind.WITNESS,
                                                                    unequalWitnessKeys(transaction.guards())))
                            .orElse(() -> firstRefusal(KVCommand.RefusalKind.EXPECTED,
                                                       keysWhere(mutations,
                                                                 mutation -> !matchesExpected(mutation))))
                            .orElse(() -> firstRefusal(KVCommand.RefusalKind.DISTINCT,
                                                       repeatedKeys(mutations.stream()
                                                                             .map(KVCommand.Mutation::key)
                                                                             .toList())))
                            .orElse(() -> firstRefusal(KVCommand.RefusalKind.ARM,
                                                       keysWhere(mutations,
                                                                 mutation -> !armAdmits(transaction, mutation) || !unitAdmits(transaction,
                                                                                                                              mutation))));
    }

    private Option<KVCommand.Refusal> leaderRefusal(KVCommand.LeaderTransaction<K, V> transaction) {
        return transaction.leader()
                          .equals(storage.get(LeaderKey.INSTANCE))
               ? Option.none()
               : Option.some(KVCommand.Refusal.refusal(KVCommand.RefusalKind.LEADER, Option.none()));
    }

    private static Option<KVCommand.Refusal> firstRefusal(KVCommand.RefusalKind kind,
                                                          List<? extends StructuredKey> keys) {
        return Option.from(keys.stream().findFirst()).map(key -> KVCommand.Refusal.refusal(kind, Option.some(key)));
    }

    private List<K> keysWhere(List<KVCommand.Mutation<K, V>> mutations, Predicate<KVCommand.Mutation<K, V>> failing) {
        return mutations.stream()
                        .filter(failing)
                        .map(KVCommand.Mutation::key)
                        .toList();
    }

    private List<K> unequalWitnessKeys(List<KVCommand.ReadWitness<K>> guards) {
        return guards.stream()
                     .filter(witness -> !matchesWitness(witness))
                     .map(KVCommand.ReadWitness::key)
                     .toList();
    }

    /// Keys, in order, that an earlier entry of the same command already names.
    private static <K extends StructuredKey> List<K> repeatedKeys(List<K> keys) {
        return IntStream.range(0,
                               keys.size())
                        .filter(index -> repeatsEarlierKey(keys, index))
                        .mapToObj(keys::get)
                        .toList();
    }

    private static <K extends StructuredKey> boolean repeatsEarlierKey(List<K> keys, int index) {
        return keys.subList(0, index)
                   .contains(keys.get(index));
    }

    private boolean matchesWitness(KVCommand.ReadWitness<K> witness) {
        return witness.expected()
                      .equals(Option.option(storage.get(witness.key())));
    }

    private boolean matchesExpected(KVCommand.Mutation<K, V> mutation) {
        return mutation.expected()
                       .equals(Option.option(storage.get(mutation.key())));
    }

    /// The unit fence of a [RetiredWithUnit] key (#3860, #3828): ONE table over every mutation of such a key, read from the command and committed
    /// storage only (see [RetiredWithUnit]). A removal is admitted when the transaction covers each unit mate (see [#coversMate]); a put is admitted
    /// only as the issue, expected absent and beside a present put of the key's issue mate; a replacement never. Any other key is admitted without a look.
    private boolean unitAdmits(KVCommand.LeaderTransaction<K, V> transaction, KVCommand.Mutation<K, V> mutation) {
        return switch (mutation.key()) {
            case RetiredWithUnit member -> mutation.replacement().fold(() -> retiresWithItsUnit(transaction, member),
                                                                       _ -> issuesWithItsMate(transaction,
                                                                                              mutation,
                                                                                              member));
            default -> true;
        };
    }

    private boolean retiresWithItsUnit(KVCommand.LeaderTransaction<K, V> transaction, RetiredWithUnit member) {
        return member.unitMates()
                     .stream()
                     .allMatch(mate -> coversMate(transaction, mate));
    }

    private boolean issuesWithItsMate(KVCommand.LeaderTransaction<K, V> transaction,
                                      KVCommand.Mutation<K, V> mutation,
                                      RetiredWithUnit member) {
        return mutation.expected()
                       .isEmpty() && member.issueMate()
                                           .fold(() -> false,
                                                 mate -> putsPresent(transaction, mate));
    }

    /// A mate is covered when the transaction removes it, or witnesses it absent (a witness the applier already compared to committed storage).
    private boolean coversMate(KVCommand.LeaderTransaction<K, V> transaction, StructuredKey mate) {
        return removes(transaction, mate) || witnessesAbsent(transaction, mate);
    }

    private boolean removes(KVCommand.LeaderTransaction<K, V> transaction, StructuredKey key) {
        return transaction.mutations()
                          .stream()
                          .anyMatch(mutation -> mutation.key()
                                                        .equals(key) && mutation.replacement()
                                                                                .isEmpty());
    }

    private boolean putsPresent(KVCommand.LeaderTransaction<K, V> transaction, StructuredKey key) {
        return transaction.mutations()
                          .stream()
                          .anyMatch(mutation -> mutation.key()
                                                        .equals(key) && mutation.replacement()
                                                                                .isPresent());
    }

    private boolean witnessesAbsent(KVCommand.LeaderTransaction<K, V> transaction, StructuredKey key) {
        return transaction.guards()
                          .stream()
                          .anyMatch(witness -> witness.key()
                                                      .equals(key) && witness.expected()
                                                                             .isEmpty());
    }

    /// The committed-state fences a mutation must pass once its expected value matches: no write to the [LeaderKey]; a
    /// removal never of a [RestoreAuthorityKey] cell, an [OwnerFenced] value, or a fenced value [#staleRemove] refuses
    /// (a [LeaderAuthorized] value or a [LeaderAuthorizedKey] key excepted: a leader transaction may delete them), nor of a committed
    /// [WriteOnceKey] value ([#removesWriteOnce]), nor of a [PresenceGuarded] key whose required key stays ([#keepsRequiredKey]); a replacement never of a
    /// [PresenceGuarded] key whose required key goes ([#removesRequiredKey]), else as [#replacementAdmits] says.
    private boolean armAdmits(KVCommand.LeaderTransaction<K, V> transaction, KVCommand.Mutation<K, V> mutation) {
        return ! (mutation.key() instanceof LeaderKey)
               && mutation.replacement()
                          .fold(() -> !(mutation.key() instanceof RestoreAuthorityKey)
                                      && !(storage.get(mutation.key()) instanceof OwnerFenced<?, ?>)
                                      && !removalBarred(mutation.key())
                                      && !removesWriteOnce(mutation.key())
                                      && !keepsRequiredKey(transaction,
                                                           mutation.key())
                                      && leaderMayRemove(mutation),
                                value -> !removesRequiredKey(transaction,
                                                             mutation.key()) && replacementAdmits(transaction,
                                                                                                  mutation,
                                                                                                  value));
    }

    /// A replacement is admitted unless [#staleWrite] refuses it. One that [#restores] a backed-up value is judged by every arm but the step rule
    /// ([#skipsAnIllegalStep]), whose place [TransitionFenced#restoreRefusal] takes.
    private boolean replacementAdmits(KVCommand.LeaderTransaction<K, V> transaction,
                                      KVCommand.Mutation<K, V> mutation,
                                      V value) {
        return restores(transaction, mutation, value)
               ? standingKind(mutation.key(), value).isEmpty()
               : !staleWrite(mutation.key(), value);
    }

    /// #2981: the restore's write of a backed-up [TransitionFenced] value: into an absent key (the expected value, already compared to committed
    /// storage, is none), by a transaction that witnesses the admitting restore decision, of a value that is a legal state of its type.
    private boolean restores(KVCommand.LeaderTransaction<K, V> transaction,
                             KVCommand.Mutation<K, V> mutation,
                             V value) {
        return value instanceof TransitionFenced restored
               && mutation.expected()
                          .isEmpty()
               && witnessesRestore(transaction)
               && restored.restoreRefusal()
                          .isEmpty();
    }

    /// Whether the transaction witnesses a [RestoreAuthorityKey] cell whose committed decision admits restore writes. The WITNESS check has already
    /// compared the witness to committed storage, so a transaction holding a replaced decision does not get here.
    private boolean witnessesRestore(KVCommand.LeaderTransaction<K, V> transaction) {
        return transaction.guards()
                          .stream()
                          .map(KVCommand.ReadWitness::key)
                          .anyMatch(this::admitsRestoreWrites);
    }

    private boolean admitsRestoreWrites(K key) {
        return key instanceof RestoreAuthorityKey
               && storage.get(key) instanceof RestoreAuthority authority
               && authority.admitsUnits();
    }

    /// #4228 O-1219-ENC-A (C-D6MODE-1 Q2): the removal of a committed [WriteOnceKey] value, bare or in a leader transaction; see that type.
    /// Snapshot install and the storage reset are not removals and stay outside it.
    private boolean removesWriteOnce(K key) {
        return key instanceof WriteOnceKey && storage.get(key) != null;
    }

    /// #3413 P5c (G32): the removal of a [TransitionFenced] value its own [TransitionFenced#admitsRemoval] bars; see that type.
    private boolean removalBarred(K key) {
        return storage.get(key) instanceof TransitionFenced committed && !committed.admitsRemoval();
    }

    /// A leader transaction's removal of a key that no [OwnerFenced] value or [RestoreAuthorityKey] bars: admitted for a [LeaderAuthorized] value or a
    /// [LeaderAuthorizedKey] key (de-authorizing means deleting through an authorized transaction), else unless [#staleRemove] refuses it.
    private boolean leaderMayRemove(KVCommand.Mutation<K, V> mutation) {
        return storage.get(mutation.key()) instanceof LeaderAuthorized || mutation.key() instanceof LeaderAuthorizedKey || !staleRemove(new Remove<>(mutation.key(),
                                                                                                                                                     mutation.expected()
                                                                                                                                                             .map(value -> (Object) value)));
    }

    private void applyMutation(KVCommand.Mutation<K, V> mutation) {
        mutation.replacement().fold(() -> removeRecorded(mutation.key()), value -> putRecorded(mutation.key(), value));
    }

    private V putRecorded(K key, V value) {
        var old = storage.put(key, value);

        indexPut(key);
        dispatcher.recordWrite(key, currentSeq);
        recordPut(key, value);
        stamps.written(key, currentStamp);

        return old;
    }

    private V removeRecorded(K key) {
        var old = storage.remove(key);

        indexRemove(key);
        dispatcher.recordRemoval(key, currentSeq);
        recordRemove(key);
        stamps.removed(key, currentStamp);

        return old;
    }

    private void notifyMutation(KVCommand.Mutation<K, V> mutation) {
        mutation.replacement()
                .fold(() -> {
                          publish(new ValueRemove<>(new Remove<>(mutation.key()),
                                                    mutation.expected()));

                          return org.pragmatica.lang.Unit.unit();
                      },
                      value -> {
                          publish(new ValuePut<>(new Put<>(mutation.key(),
                                                           value),
                                                 mutation.expected()));

                          return org.pragmatica.lang.Unit.unit();
                      });
    }

    private Option<V> handlePut(Put<K, V> put) {
        if (staleWrite(put.key(), put.value())) {
            reportStaleEpochRefusal(put.key(), put.value());
            reportMistypedPutRefusal(put.key(), put.value());

            return Option.option(storage.get(put.key()));
        }

        return applyPut(put);
    }

    /// Store and publish an admitted put: the merged value is recorded and one [ValuePut] is published.
    private Option<V> applyPut(Put<K, V> put) {
        var stored = merged(put.key(), put.value());
        var oldValue = Option.option(putRecorded(put.key(), stored));

        publish(new ValuePut<>(stored == put.value()
                               ? put
                               : new Put<>(put.key(), stored),
                               oldValue));

        return oldValue;
    }

    /// Grow-only merge (#1778): a [GrowOnlyMergeable] value written over a committed value of the same class
    /// is merged into it, so concurrent writers fold instead of overwriting one another. Anything else is
    /// stored as written. Reads only committed storage and the incoming value, like every arm above.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private V merged(K key, V incoming) {
        var committed = storage.get(key);

        return mergesInto(option(committed), incoming)
               ? (V)((GrowOnlyMergeable) incoming).mergeInto((GrowOnlyMergeable) committed)
               : incoming;
    }

    /// Whether a `Put` of `incoming` merges into `committed` instead of replacing it. The stamp rule exempts these puts (#4334), beside the
    /// ones of [#repeatsWriteOnce]: a late merge loses nothing, and a present value of the same class is what makes it a merge.
    private static boolean mergesInto(Option<?> committed, Object incoming) {
        return incoming instanceof GrowOnlyMergeable<?> && committed.filter(present -> present.getClass() == incoming.getClass())
                                                                    .isPresent();
    }

    /// The committed-state fence, shared by [#handlePut] and [#handleRemove] (#345 piece 1a, #379):
    /// a mutation (a `Put` value or a `Remove` witness) is rejected when it is either a stale-epoch write
    /// to any [EpochBearing] value (ownership fence, and the H4 leader fence through [LeaderValue]), a non-successor write to a [VersionFenced] value (lost-update fence,
    /// RFC-0018 #570), a regressive write to a [MonotonicFenced] value (running-max fence,
    /// #700), a same-scope regressive or older-scope write to a [ScopedMonotonic] value (scoped advance-only fence, #1961), a write to an [AssignmentGuarded] key by anything but its committed assignee (#1271), or a write that would erase a committed
    /// [LeaderAuthorized] or [OwnerFenced] marker (fence-drop arms), or a write that would change the committed non-empty community of a [CommunityFenced] value (#1840), or a write that would replace the committed life of an [IncarnationFenced] value (#1278), or a release of a [HolderFenced] hold by anyone but its committed holder, or a holder-bound write to a [HolderGuarded] key made after that holder was superseded (#1155), or a write to a [RestoreAuthorityKey] key that is not a [RestoreAuthority] admitting the committed value, or a `RestoreAuthority` value written anywhere else (#3303), or a different value over a committed [WriteOnceKey] value (#4228), or a write to a [PresenceGuarded] key whose required key is absent (#2981), or a value of another type under a [ValueTypedKey] (#2981). All arms are pure functions of the committed storage content and the
    /// incoming value alone, so every replica decides identically inside the consensus applier.
    /// Snapshot restore ([#restoreSnapshot]) intentionally bypasses all fences: a restored snapshot
    /// is the authoritative committed state, not a competing write.
    private boolean staleWrite(K key, Object incoming) {
        return staleKind(key, incoming).isPresent();
    }

    /// The one admission rule of a put (#3885), shared by the plain `Put`, the fenced write and [#armAdmits]: the FIRST arm that refuses, in
    /// one fixed order, as a kind: SPECIAL (a special key), GUARD, EPOCH, SCOPE, then ARM (every other fence). Empty when every arm admits.
    /// The arms are pure predicates over committed storage and the incoming value, ORed, so the order decides only the reported kind.
    private Option<KVCommand.RefusalKind> putRefusal(K key, Object incoming) {
        return specialKey(key, incoming)
               ? Option.some(KVCommand.RefusalKind.SPECIAL)
               : staleKind(key, incoming);
    }

    /// Rows 2 to 5 of [#putRefusal]: what [#staleWrite] refuses. The step rule is last, so [#replacementAdmits] can judge a write without it.
    private Option<KVCommand.RefusalKind> staleKind(K key, Object incoming) {
        return standingKind(key, incoming).orElse(() -> kindWhen(skipsAnIllegalStep(key, incoming),
                                                                 KVCommand.RefusalKind.ARM));
    }

    /// [#staleKind] without the step rule of [TransitionFenced] ([#skipsAnIllegalStep]).
    private Option<KVCommand.RefusalKind> standingKind(K key, Object incoming) {
        return kindWhen(unassignedWrite(key, incoming),
                        KVCommand.RefusalKind.GUARD).orElse(() -> kindWhen(staleEpochWrite(key, incoming),
                                                                           KVCommand.RefusalKind.EPOCH))
                       .orElse(() -> kindWhen(regressiveScopedWrite(key, incoming),
                                              KVCommand.RefusalKind.SCOPE))
                       .orElse(() -> kindWhen(otherArmRefuses(key, incoming),
                                              KVCommand.RefusalKind.ARM));
    }

    private static Option<KVCommand.RefusalKind> kindWhen(boolean refuses, KVCommand.RefusalKind kind) {
        return refuses
               ? Option.some(kind)
               : Option.none();
    }

    /// The arms of [#staleWrite] that have no kind of their own, except [#skipsAnIllegalStep], which [#staleKind] asks last.
    private boolean otherArmRefuses(K key, Object incoming) {
        return dropsOwnerFence(key, incoming) || dropsLeaderAuthorization(key, incoming) || staleSuccessorWrite(key,
                                                                                                                incoming) || regressiveWatermarkWrite(key,
                                                                                                                                                      incoming) || reassignsCommunity(key,
                                                                                                                                                                                      incoming) || reincarnates(key,
                                                                                                                                                                                                                incoming) || releasesUnheld(key,
                                                                                                                                                                                                                                            incoming) || writesUnheld(key,
                                                                                                                                                                                                                                                                      incoming) || homelessRestoreAuthority(key,
                                                                                                                                                                                                                                                                                                            incoming) || unadmittedRestoreAuthority(key,
                                                                                                                                                                                                                                                                                                                                                    incoming) || rewritesWriteOnce(key,
                                                                                                                                                                                                                                                                                                                                                                                   incoming) || lacksRequiredKey(key) || mistypesValue(key,
                                                                                                                                                                                                                                                                                                                                                                                                                                       incoming);
    }

    /// Row 1 of [#putRefusal]: a [LeaderAuthorized] incoming or committed value, a [RestoreAuthorityKey], [LeaderAuthorizedKey] or [RetiredWithUnit] key. A plain
    /// `Put` of such a key is dropped, a fenced write of it is refused SPECIAL.
    private boolean specialKey(K key, Object incoming) {
        return incoming instanceof LeaderAuthorized || storage.get(key) instanceof LeaderAuthorized || key instanceof RestoreAuthorityKey || key instanceof LeaderAuthorizedKey || key instanceof RetiredWithUnit;
    }

    /// #4228 O-1219-ENC-A (I1): a value written over a DIFFERENT committed value of a [WriteOnceKey]; an identical re-put is admitted. See that
    /// type. Reached by the bare `Put`, the fenced write and a leader transaction's mutation alike, kind ARM (C-D6MODE-1 Q1).
    private boolean rewritesWriteOnce(K key, Object incoming) {
        var committed = storage.get(key);

        return key instanceof WriteOnceKey
               && committed != null
               && !committed.equals(incoming);
    }

    /// #3303 F-HOME: a [RestoreAuthority] value written to any key but a [RestoreAuthorityKey] one; see that type.
    private boolean homelessRestoreAuthority(K key, Object incoming) {
        return ! (key instanceof RestoreAuthorityKey) && incoming instanceof RestoreAuthority;
    }

    /// #3303 row 12: a write to a [RestoreAuthorityKey] key of anything but a [RestoreAuthority] that admits the committed
    /// value. The arm is keyed by the key, not by the value's marker, so the cell holds exactly one kind of value.
    private boolean unadmittedRestoreAuthority(K key, Object incoming) {
        return key instanceof RestoreAuthorityKey
               && !(incoming instanceof RestoreAuthority authority && admitsCommitted(authority, storage.get(key)));
    }

    /// The committed side of row 12: an empty cell is offered as none, a committed [RestoreAuthority] as itself. A committed
    /// value that is NOT a `RestoreAuthority` admits nothing (fail closed; CTO ruling 2026-11-20): only a snapshot install,
    /// which bypasses the fence, can place one there, and the store cannot tell what it would mean.
    private static boolean admitsCommitted(RestoreAuthority incoming, Object committed) {
        return switch (committed) {
            case null -> incoming.admitsAfter(Option.none());
            case RestoreAuthority authority -> incoming.admitsAfter(Option.some(authority));
            default -> false;
        };
    }

    /// #1155: a release of a [HolderFenced] hold by anyone but the holder of the committed hold; see that type.
    private boolean releasesUnheld(K key, Object incoming) {
        return incoming instanceof HolderFenced in
               && in.fenceReleases()
               && !heldBy(storage.get(key), in.fenceHolder());
    }

    /// #1155: a write bound to a holder, to a [HolderGuarded] key, while that holder is no longer the committed one; see that type.
    private boolean writesUnheld(K key, Object incoming) {
        return key instanceof HolderGuarded guarded
               && incoming instanceof HolderBound bound
               && guarded.holderKey()
                         .flatMap(holderKey -> bound.boundHolder()
                                                    .map(token -> !heldBy(storage.get(holderKey),
                                                                          token)))
                         .or(false);
    }

    private static boolean heldBy(Object committed, String token) {
        return committed instanceof HolderFenced stored && stored.fenceHolder()
                                                                 .equals(token);
    }

    /// #3413 P5c (G10, G32, G36): a [TransitionFenced] write that is no legal step from the committed value, or from none; see that type.
    private boolean skipsAnIllegalStep(K key, Object incoming) {
        return incoming instanceof TransitionFenced in && !in.admitsFrom(Option.<Object> option(storage.get(key)));
    }

    /// #2981: a write to a [PresenceGuarded] key while nothing is committed under the key it requires; see that type.
    private boolean lacksRequiredKey(K key) {
        return key instanceof PresenceGuarded guarded && Option.option(storage.get(guarded.requiredKey())).isEmpty();
    }

    /// #2981: a bare removal of a [PresenceGuarded] key while a value is committed under the key it requires; see that type.
    private boolean holdsRequiredKey(K key) {
        return key instanceof PresenceGuarded guarded && Option.option(storage.get(guarded.requiredKey())).isPresent();
    }

    /// #2981: [#holdsRequiredKey] for a leader transaction, which may remove both keys at once.
    private boolean keepsRequiredKey(KVCommand.LeaderTransaction<K, V> transaction, K key) {
        return holdsRequiredKey(key)
               && key instanceof PresenceGuarded guarded
               && !removes(transaction, guarded.requiredKey());
    }

    /// #2981: a put to a [PresenceGuarded] key in the leader transaction that removes the key it requires; [#lacksRequiredKey] sees only the
    /// storage before the transaction.
    private boolean removesRequiredKey(KVCommand.LeaderTransaction<K, V> transaction, K key) {
        return key instanceof PresenceGuarded guarded && removes(transaction, guarded.requiredKey());
    }

    /// #2981: a write of a value that is not of the type its [ValueTypedKey] holds; see that type.
    private static boolean mistypesValue(Object key, Object incoming) {
        return key instanceof ValueTypedKey typed && !typed.valueType()
                                                           .isInstance(incoming);
    }

    /// #1278: a write that would replace the committed non-zero life of an [IncarnationFenced] value; see that type.
    private boolean reincarnates(K key, Object incoming) {
        return incoming instanceof IncarnationFenced in
               && storage.get(key) instanceof IncarnationFenced stored
               && stored.fenceIncarnation() != 0
               && stored.fenceIncarnation() != in.fenceIncarnation();
    }

    private boolean dropsOwnerFence(K key, Object incoming) {
        return storage.get(key) instanceof OwnerFenced<?, ?> && !(incoming instanceof OwnerFenced<?, ?>);
    }

    /// The authority-drop fence for [LeaderAuthorized] values, mirroring [#dropsOwnerFence]: a write
    /// replacing a committed `LeaderAuthorized` value with one that is NOT `LeaderAuthorized` is
    /// rejected. Without it the marker is a property of the VALUE only, so a single authorized
    /// transaction writing a derived or defaulted replacement that happens not to carry the marker
    /// leaves the key unprotected forever — a bare `Put` then lands ([#processCommand] only drops a
    /// `Put` while one of the two values is marked) and a witnessless `Remove` deletes it
    /// ([#staleRemove] only refuses while the COMMITTED value is marked). De-authorization is still
    /// available, but only as a deletion: [#armAdmits] admits a transaction that REMOVES a
    /// `LeaderAuthorized` value, which leaves no fenced key behind.
    private boolean dropsLeaderAuthorization(K key, Object incoming) {
        return storage.get(key) instanceof LeaderAuthorized && !(incoming instanceof LeaderAuthorized);
    }

    /// Ownership/governance epoch fence (#345 piece 1a) over ANY [EpochBearing] value (governor announcement,
    /// DHT partition ownership, and the H4 leader fence: a [LeaderValue] mints its `viewSequence`, so a stale
    /// or equal election is refused, mutates nothing and emits NO notification — a stale leader is never
    /// observed by the election FSMs). Values of different kinds ([EpochBearing#fenceKind]) are never compared: a mismatched kind is not
    /// stale ([#sameEpochKind]). When BOTH the incoming
    /// and the currently-committed value under the key are `EpochBearing`, the write is rejected iff
    /// its epoch is STRICTLY older than the committed one — a deposed governor/owner cannot commit an
    /// OLD epoch over a newer one. A first write (no committed value) and any non-`EpochBearing`
    /// value pass through unchanged unless it would erase an existing owner fence. Equal epochs additionally require matching owner identity for [OwnerFenced] values.
    /// Equal-or-newer epochs otherwise permit refreshes: governor reannouncement and
    /// dissolution legitimately re-write at the same epoch, and a stale-owner takeover rewrites
    /// ownership at the same epoch while bumping only its `ownershipTerm` — see [EpochBearing].
    /// #1333: a write that MINTS its epoch ([EpochBearing#mintsEpoch]) is stale at an EQUAL epoch too —
    /// the mint must be strictly newer than the committed record, so a second minter deriving the same
    /// next epoch from the same committed state is refused rather than silently accepted.
    /// A plain `Put` refused by the epoch fence leaves no other trace: no notification, and the caller's
    /// apply still succeeds. A writer whose epoch source lags (#1529: an incarnation mirror behind the commit)
    /// would refuse itself on every retry in silence, so each refusal is counted ([#staleEpochRefusals]). The WARN
    /// is throttled: after a failover every in-flight write of the deposed writer is a refusal on every replica,
    /// which is normal, so the first refusal of each (incoming, committed) epoch pair is logged in full and the
    /// repeats are summarised at most once per interval.
    /// A write that opts out ([EpochBearing#reportsStaleRefusal], a lost leader election) is refused silently.
    private void reportStaleEpochRefusal(K key, Object incoming) {
        if (incoming instanceof EpochBearing<?> in && in.reportsStaleRefusal() && storage.get(key) instanceof EpochBearing<?> stored && staleEpochWrite(key,
                                                                                                                                                        in)) {
            var refusals = staleEpochRefusals.incrementAndGet();

            refusalWarning.report(List.of(in.fenceEpoch(), stored.fenceEpoch()),
                                  () -> "Refused a stale-epoch write to " + key
                                       + ": incoming epoch " + in.fenceEpoch()
                                       + " is older than the committed " + stored.fenceEpoch()
                                       + " (refusals: " + refusals
                                       + ")");
        }
    }

    /// A plain `Put` refused for its value's type leaves no other trace either, so it is counted ([#mistypedPutRefusals]) and reported by a
    /// throttled WARN: the first refusal of each (key class, value class) pair in full, repeats summarised. The line names the two types and the
    /// key's class, never the key's content or the value.
    private void reportMistypedPutRefusal(K key, Object incoming) {
        if (key instanceof ValueTypedKey typed && mistypesValue(key, incoming)) {
            var refusals = mistypedPutRefusals.incrementAndGet();

            mistypedPutWarning.report(List.of(key.getClass(), incoming.getClass()),
                                      () -> "Refused a put under a " + key.getClass()
                                                                          .getSimpleName()
                                           + " key: it takes " + typed.valueType()
                                                                      .getSimpleName()
                                           + ", the value is a " + incoming.getClass()
                                                                           .getSimpleName()
                                           + " (refusals: " + refusals
                                           + ")");
        }
    }

    /// How many plain `Put`s this replica has refused for the type of their value (see [#reportMistypedPutRefusal]). A put that the key or a
    /// marked value already drops, whatever its type, is not counted.
    public long mistypedPutRefusals() {
        return mistypedPutRefusals.get();
    }

    /// The throttled WARN behind [#reportStaleEpochRefusal], for tests and diagnostics.
    ThrottledWarning refusalWarning() {
        return refusalWarning;
    }

    /// How many plain `Put`s this replica's epoch fence has refused (see [#reportStaleEpochRefusal]).
    public long staleEpochRefusals() {
        return staleEpochRefusals.get();
    }

    private boolean staleEpochWrite(K key, Object incoming) {
        return incoming instanceof EpochBearing<?> in
               && storage.get(key) instanceof EpochBearing<?> stored
               && sameEpochKind(in, stored)
               && incomingEpochIsStale(in, stored);
    }

    /// Two values are compared only when their [EpochBearing#fenceKind] match: by default the epoch's class, and a
    /// [LeaderValue] is its own kind, so a non-leader value whose epoch is also a `Long` is never taken for a leader.
    /// Every caller of [#incomingEpochIsStale] and [#newerOwnerWitness] checks this first, which is what makes
    /// their epoch casts safe: a mismatched kind never fences a `Put` and never authorizes a `Remove`, and no
    /// comparison can throw inside the applier.
    private static boolean sameEpochKind(EpochBearing<?> incoming, EpochBearing<?> stored) {
        return incoming.fenceKind() == stored.fenceKind();
    }

    /// Captures the recursive epoch type variable so the [Comparable#compareTo] is fully type-checked
    /// (never reflective). The cast of the stored epoch is safe only after [#sameEpochKind], which every
    /// caller checks first.
    @SuppressWarnings("unchecked")
    private static <E extends Comparable<E>> boolean incomingEpochIsStale(EpochBearing<E> incoming,
                                                                          EpochBearing<?> stored) {
        var comparison = incoming.fenceEpoch().compareTo((E) stored.fenceEpoch());

        return comparison < 0 || comparison == 0 && (incoming.mintsEpoch() || differentOwner(incoming, stored));
    }

    private static boolean differentOwner(EpochBearing<?> incoming, EpochBearing<?> stored) {
        return stored instanceof OwnerFenced<?, ?> owner && (!(incoming instanceof OwnerFenced<?, ?> candidate) || !owner.fenceOwner()
                                                                                                                         .equals(candidate.fenceOwner()));
    }

    /// Lost-update fence (RFC-0018, #570): [VersionFenced] values are compare-and-put on their
    /// version chain — a write is applied only when its incoming version is the IMMEDIATE SUCCESSOR
    /// of the committed one. An EQUAL version is rejected, unlike the epoch arm: epoch equality is a
    /// legitimate re-announcement, but on a version chain an equal write is the second writer of the
    /// read-modify-write race, silently overwriting the first. Version jumps are rejected too — a
    /// write built on anything but the current committed value is built on a stale read. A first
    /// write (no committed value, or a non-fenced one) passes: there is no chain to fence yet.
    /// Deterministic for the same reason as the arms above: reads only committed storage and the
    /// incoming value. A rejected write mutates nothing and emits NO notification; callers detect
    /// the loss by re-reading committed state after the apply (the applier's return value does not
    /// report it — see [VersionFenced]).
    private boolean staleSuccessorWrite(K key, Object incoming) {
        return incoming instanceof VersionFenced in
               && storage.get(key) instanceof VersionFenced stored
               && in.fenceVersion() != stored.fenceVersion() + 1;
    }

    /// Running-max fence (#700): [MonotonicFenced] values are advance-only — the write is rejected
    /// iff its watermark is STRICTLY LOWER than the committed one. Equal is ACCEPTED (unlike the
    /// successor arm): re-publishing the same coverage with fresh contents is legitimate; only
    /// regression loses data, because the retention floor may already have reclaimed the log below
    /// the committed claim, and a lower claim landing second would leave those records reachable
    /// from nowhere. First write passes (no claim yet). Deterministic like the arms above: reads
    /// only committed storage and the incoming value. A rejected write mutates nothing and emits NO
    /// notification (see [MonotonicFenced] for the caller-side detection caveat).
    private boolean regressiveWatermarkWrite(K key, Object incoming) {
        return incoming instanceof MonotonicFenced in
               && storage.get(key) instanceof MonotonicFenced stored
               && in.fenceWatermark() < stored.fenceWatermark();
    }

    /// Scoped advance-only fence (#1961, I-18): a [ScopedMonotonic] value is rejected iff its scope is STRICTLY LOWER than
    /// the committed one, or EQUAL with a STRICTLY LOWER watermark. A strictly newer scope may lower the watermark (an
    /// operator rewind, a KIP-320 re-seek); an equal scope at an equal watermark is accepted, as in the running-max arm.
    /// Scopes of different classes are never compared, so no comparison can throw inside the applier. First write passes
    /// (no committed scope yet). Deterministic like the arms above: reads only committed storage and the incoming value.
    /// A rejected write mutates nothing and emits NO notification (see [ScopedMonotonic]).
    private boolean regressiveScopedWrite(K key, Object incoming) {
        return incoming instanceof ScopedMonotonic<?> in
               && storage.get(key) instanceof ScopedMonotonic<?> stored
               && sameScopeKind(in, stored)
               && incomingScopeRegresses(in, stored);
    }

    /// Every caller of [#incomingScopeRegresses] checks this first, which is what makes its scope cast safe.
    private static boolean sameScopeKind(ScopedMonotonic<?> incoming, ScopedMonotonic<?> stored) {
        return incoming.scope()
                       .getClass() == stored.scope()
                                            .getClass();
    }

    /// Captures the scope type variable so the [Comparable#compareTo] is fully type-checked (never reflective). The cast
    /// of the stored scope is safe only after [#sameScopeKind], which every caller checks first.
    @SuppressWarnings("unchecked")
    private static <S extends Comparable<S>> boolean incomingScopeRegresses(ScopedMonotonic<S> incoming,
                                                                            ScopedMonotonic<?> stored) {
        var comparison = incoming.scope().compareTo((S) stored.scope());

        return comparison < 0 || comparison == 0 && incoming.watermark() < stored.watermark();
    }

    /// Cross-key assignment fence (#1271): a write to an [AssignmentGuarded] key is rejected unless the
    /// committed value under its guard key is an [AssignmentTokenBearing] authority whose token EQUALS
    /// the incoming value's. An absent authority, a non-token incoming value, or a different token all
    /// reject. Deterministic like the arms above: reads only committed storage (the guard key's value) and
    /// the incoming value. A rejected write mutates nothing and emits NO notification (see
    /// [AssignmentGuarded] for the caller-side detection caveat).
    private boolean unassignedWrite(K key, Object incoming) {
        return key instanceof AssignmentGuarded guarded && !heldAssignment(guarded, incoming);
    }

    private boolean heldAssignment(AssignmentGuarded guarded, Object incoming) {
        return incoming instanceof AssignmentTokenBearing claim
               && storage.get(guarded.guardKey()) instanceof AssignmentTokenBearing authority
               && authority.guardToken()
                           .equals(claim.guardToken());
    }

    /// Write-once community fence (#1840, H11): a [CommunityFenced] write is rejected iff the committed
    /// value under the key is also `CommunityFenced`, carries a non-empty community, and the incoming
    /// community differs from it. A committed empty community fences nothing (the first non-empty
    /// assignment is the one that is final), an identical community passes, and a first write passes.
    /// Deterministic like the arms above: reads only committed storage and the incoming value. A rejected
    /// write mutates nothing and emits NO notification (see [CommunityFenced] for the caller-side caveat).
    private boolean reassignsCommunity(K key, Object incoming) {
        return incoming instanceof CommunityFenced in
               && storage.get(key) instanceof CommunityFenced stored
               && !stored.fenceCommunity()
                         .isEmpty()
               && !stored.fenceCommunity()
                         .equals(in.fenceCommunity());
    }

    private Option<V> handleRemove(Remove<K> remove) {
        if (staleRemove(remove) || removesWriteOnce(remove.key()) || holdsRequiredKey(remove.key())) {
            return Option.option(storage.get(remove.key()));
        }

        var oldValue = Option.option(removeRecorded(remove.key()));

        publish(new ValueRemove<>(remove, oldValue));

        return oldValue;
    }

    /// The delete-side committed-state fence (#379) — STRICTER than the `Put` fence by design. A
    /// `Remove` of a key whose COMMITTED value is fenced (any [EpochBearing] value, the [LeaderValue]
    /// included) is rejected — applied to nothing, NO
    /// `ValueRemove` emitted — UNLESS it carries a witness that is (a) present, (b) the SAME fenced kind as
    /// the committed value (an `EpochBearing` witness of the same [EpochBearing#fenceKind], so a `LeaderValue`
    /// for the `LeaderKey`; see [#sameEpochKind]), and (c) current
    /// (equal-or-newer ordinary epoch, strictly-newer OwnerFenced epoch, or strictly-greater `viewSequence`). A missing, wrong-typed, or stale
    /// witness fails, so a deposed owner cannot delete a fenced key even with a bare `Remove(key)` —
    /// closing the witnessless-delete gap. A non-fenced committed value, or an absent key, deletes
    /// freely — preserving every existing unfenced remover (locks, blueprints, registry entries; no
    /// production remover targets an epoch- or owner-fenced key today) — except a [WitnessedRemoval] value
    /// (#806), which is deleted only by a witness EQUAL to it. Two production users: the schema
    /// migration lock is never removed at all (it is released by a tombstone `Put` so its version chain
    /// never restarts, and this arm refuses a bare `Remove` that would restart it); a stream-registry
    /// holder value (#1978) is removed by a release or departure sweep carrying the value it read, so a
    /// remover that read an earlier life of the key cannot delete a later one. A fourth refusal, [#removesLiveLife], precedes
    /// all of these for an [AssignmentGuarded] key (#3041). The decision reads only committed storage and
    /// the command, so every replica accepts or rejects a delete identically inside the applier.
    private boolean staleRemove(Remove<K> remove) {
        var key = remove.key();

        if (storage.get(key) instanceof LeaderAuthorized || key instanceof RestoreAuthorityKey || key instanceof LeaderAuthorizedKey || removesLiveLife(remove)) {
            return true;
        }

        return switch (storage.get(key)) {
            case OwnerFenced<?, ?> committed -> !newerOwnerWitness(committed, remove.witness());
            case EpochBearing<?> committed -> !currentEpochWitness(committed, remove.witness());
            case WitnessedRemoval committed -> !remove.witness().map(committed::equals).or(false);
            case null, default -> false;
        };
    }

    /// Delete-side life fence for an [AssignmentGuarded] key (#3041): a `Remove` is refused when the COMMITTED record
    /// under the key carries the token of the COMMITTED authority under its guard key, that is, when the record belongs to
    /// the live life of its stream. Only the records of a life that is not the committed one (the authority absent, or
    /// carrying another token) can be deleted, whatever the `Remove`'s witness says or what its proposer read: the decision
    /// is made here, at apply time, against committed storage, so a sweep that raced a recreate, or a late `Remove` of an
    /// older life, deletes nothing of the live life. A record that carries no token, or a guard key with no token-bearing
    /// authority, is not a live life, so this arm refuses nothing there. This arm only narrows (a witnessless `Remove` is
    /// still decided by the arms below, which refuse it for an [EpochBearing] value).
    private boolean removesLiveLife(Remove<K> remove) {
        return remove.key() instanceof AssignmentGuarded guarded
               && storage.get(remove.key()) instanceof AssignmentTokenBearing record
               && storage.get(guarded.guardKey()) instanceof AssignmentTokenBearing authority
               && authority.guardToken()
                           .equals(record.guardToken());
    }

    @SuppressWarnings("unchecked")
    private static <E extends Comparable<E>> boolean newerOwnerWitness(OwnerFenced<E, ?> committed,
                                                                       Option<Object> witness) {
        return witness.map(value -> value instanceof OwnerFenced<?, ?> owner
                                    && sameEpochKind(owner, committed)
                                    && ((E) owner.fenceEpoch()).compareTo(committed.fenceEpoch()) > 0)
                      .or(false);
    }

    /// A witness authorizes deleting an `EpochBearing`-valued key iff it is present, itself
    /// `EpochBearing` (matching kind), and NOT strictly-older than the committed epoch — the current
    /// owner or a newer one. Reuses the same [#incomingEpochIsStale] comparator as the `Put` fence.
    private boolean currentEpochWitness(EpochBearing<?> committed, Option<Object> witness) {
        return witness.map(w -> w instanceof EpochBearing<?> incoming
                                && sameEpochKind(incoming, committed)
                                && !incomingEpochIsStale(incoming, committed))
                      .or(false);
    }

    /// The core-to-core image: the storage and the state of the stamp rule (#4334), so a core that joins by it decides like its source. A
    /// list, where the images that carry no stamps ([#captureReplicaSnapshot], the worker projection) are a plain map ([#imageOf]).
    @Override
    public synchronized Result<byte[]> makeSnapshot() {
        return Result.lift(Causes::fromThrowable,
                           () -> serializer.canonical()
                                           .encode(List.of(new HashMap<>(storage),
                                                           stamps.image())));
    }

    /// The serializer used for snapshot serialization. [StateMachine#createBatch] reuses it to
    /// derive the command-hash part of a batch id.
    @Override
    public Serializer serializer() {
        return serializer;
    }

    /// SILENT snapshot install (cluster-topology-overhaul §5.8, AMENDED 2026-06-11): replaces
    /// storage with the synced state and fires NO notifications. The deferred notification burst
    /// is delivered by [#replayNotifications()] once the engine is ACTIVE, so consumers never see
    /// a KV notification before the engine is operational.
    @SuppressWarnings("unchecked")
    @Override
    public Result<Unit> restoreSnapshot(byte[] snapshot) {
        return mutate(() -> restoreSilently(snapshot).onSuccess(_ -> ring.invalidate(readTag(), committedRevision)));
    }

    @SuppressWarnings("unchecked")
    private Result<Unit> restoreSilently(byte[] snapshot) {
        return Result.lift(Causes::fromThrowable,
                           () -> deserializer.<Object> decode(snapshot))
                     .flatMap(this::imageOf)
                     .onSuccess(this::installImage)
                     .mapToUnit();
    }

    /// What an install replaces: the storage and the state of the stamp rule, always together.
    private record Image<K extends StructuredKey, V>(Map<K, V> storage, SubmissionStamps<K> stamps) {
        static <K extends StructuredKey, V> Image<K, V> image(Map<K, V> storage, SubmissionStamps<K> stamps) {
            return new Image<>(storage, stamps);
        }
    }

    /// The two images an install accepts: the list [#makeSnapshot] writes, and the plain map of a worker, which carries no stamps and so
    /// leaves none. Anything else fails the install before it changes the store.
    @SuppressWarnings("unchecked")
    private Result<Image<K, V>> imageOf(Object decoded) {
        return switch (decoded) {
            case Map<?, ?> plain -> Result.success(Image.image((Map<K, V>) plain, SubmissionStamps.submissionStamps()));
            case List<?> parts -> coreImage(parts);
            case null, default -> NOT_A_STORE_IMAGE.result();
        };
    }

    @SuppressWarnings("unchecked")
    private Result<Image<K, V>> coreImage(List<?> parts) {
        return parts.size() == 2 && parts.getFirst() instanceof Map<?, ?> stored && parts.getLast() instanceof List<?> stampImage
               ? SubmissionStamps.<K> fromImage(stampImage).map(restored -> Image.image((Map<K, V>) stored, restored))
               : NOT_A_STORE_IMAGE.result();
    }

    private void installImage(Image<K, V> image) {
        stamps = image.stamps();
        noteStamp(stamps.highest());
        installSilently(image.storage());
    }

    /// Silent install: replace storage with the restored map, NO notifications. The
    /// notification consequences are computed later by [#replayNotifications()] as a diff against
    /// [#lastReplayedView].
    ///
    /// Overlay first, then drop the keys the snapshot lacks — never `clear()` then `putAll()`. A
    /// concurrent reader on another thread (a gate deciding whether a committed record exists, #1068)
    /// must never observe an EMPTY store mid-install: between the two steps here it sees the union of
    /// old and new, never less than either.
    private void installSilently(Map<K, V> restored) {
        recordInstall(restored);
        storage.putAll(restored);
        indexAll(restored.keySet());
        storage.keySet().retainAll(restored.keySet());
        retainIndexed(restored.keySet());
    }

    /// Every key the install writes or drops is recorded for the fence (design §3.1): O(store), trimmed on delivery.
    private void recordInstall(Map<K, V> restored) {
        restored.keySet().forEach(key -> dispatcher.recordWrite(key, currentSeq));
        storage.keySet()
               .stream()
               .filter(key -> !restored.containsKey(key))
               .forEach(key -> dispatcher.recordRemoval(key, currentSeq));
    }

    /// Notification replay — the `sync → activate → replay` step (cluster-topology-overhaul §5.8,
    /// AMENDED 2026-06-11). Synthesises the notification burst for the current storage as a DIFF
    /// against the last-replayed view: a synthetic `ValuePut` per new/changed key and a synthetic
    /// `ValueRemove` per vanished key. The first replay after a cold boot diffs against an empty
    /// view, so it fires one put per restored key (full replay); a mid-life install on an
    /// already-ACTIVE lagging node fires only the delta. MUTATION-FREE: it reads `storage` and
    /// routes notifications, never touching `storage` itself (the H4 `LeaderKey` fence in
    /// [#handlePut] is never exercised — replay does not go through the apply path). The
    /// delivered view follows every delivered notification, so the next install diffs correctly.
    ///
    /// **Synchronous for its caller** (design §3.7, ruling 9): with a dispatcher, the replay item is enqueued under the
    /// mutation guard like any batch, and the caller then waits, holding neither the guard nor the monitor, until the
    /// burst and everything queued before it is delivered. A caller that holds the store monitor or the mutation guard,
    /// or is the dispatcher thread, would wait for itself: the replay is refused through the failure path
    /// (`replay-refused`) instead of hanging (R3.1). A closed store fails the wait, and this call then throws: the
    /// engine's `runIsolated` logs it (R3 N3).
    @Override
    public Unit replayNotifications() {
        return dispatcher.replayRefusal(mutationLock)
                         .map(this::refuseReplay)
                         .or(this::replayAndWait);
    }

    private Unit refuseReplay(String reason) {
        return dispatcher.fail("replay-refused", new IllegalStateException("replayNotifications() refused: " + reason));
    }

    @TerminalOperation
    private Unit replayAndWait() {
        var seq = mutate(this::enqueueReplay, true);

        return dispatcher.threaded()
               ? awaitDelivered(seq).await()
                               .unwrap()
               : Unit.unit();
    }

    /// Registers the listener told the revision of every replay item ([#replayNotifications()]) on the delivering thread, before the item's burst
    /// is delivered and whether or not the burst is empty: the snapshot install itself, not something to infer from its burst. The revision is the
    /// store's committed revision at the replay: the install's for a `restoreCommittedSnapshot`, the unchanged one for a `restoreSnapshot`.
    /// Registration APPENDS (#2981 C1): every registered listener is told, in registration order, and one that throws does not skip the others.
    @Contract
    public void onReplayStart(LongConsumer listener) {
        dispatcher.onReplayStart(listener);
    }

    /// Registers the listener told the revision of every replay item ([#replayNotifications()]) on the delivering thread, AFTER the item's burst is
    /// delivered and whether or not the burst is empty: the delivered view ([#delivered]) then reflects the installed snapshot (#3028). One listener;
    /// a second registration replaces the first.
    @Contract
    public void onReplayEnd(LongConsumer listener) {
        dispatcher.onReplayEnd(listener);
    }

    /// The replay item carries no notifications: its burst is computed when the delivery loop dequeues it (§3.7).
    private long enqueueReplay() {
        return currentSeq;
    }

    /// True while THIS thread is delivering a replay burst. Subscribers use this to suppress side-effects that must fire
    /// only on a live apply (e.g. re-publishing historical cluster events). Set per batch by the delivering thread
    /// (design §3.2), so a reader on any other thread (the 1 s tick, a reaction) reads false.
    public boolean isReplaying() {
        return dispatcher.isReplaying();
    }

    /// The burst of a replay item, computed on the delivering thread at dequeue, under the monitor: a `ValueRemove` per
    /// key of the delivered view absent from storage and a `ValuePut` per key new or changed, emitted **rank-major**
    /// (design §3.7 exit (z)): for each [NotificationDelivery.ReplayRank] ascending, that rank's removals, then its puts,
    /// each in iteration order. The flat rank reproduces the pre-D1 order.
    @SuppressWarnings({"unchecked", "rawtypes"})
    synchronized List<Message> replayBurst() {
        var rank = dispatcher.replayRank();
        var removals = new TreeMap<Integer, List<Message>>();
        var puts = new TreeMap<Integer, List<Message>>();

        for (var entry : lastReplayedView.entrySet()) {
            if (!storage.containsKey(entry.getKey())) {
                removals.computeIfAbsent(rank.rank(entry.getKey()),
                                         _ -> new ArrayList<>())
                        .add(new ValueRemove<>(new Remove<>(entry.getKey()),
                                               Option.some(entry.getValue())));
            }
        }

        for (var entry : storage.entrySet()) {
            var delivered = lastReplayedView.get(entry.getKey());

            if (!entry.getValue().equals(delivered)) {
                puts.computeIfAbsent(rank.rank(entry.getKey()),
                                     _ -> new ArrayList<>())
                    .add(new ValuePut<>(new Put<>(entry.getKey(),
                                                  entry.getValue()),
                                        Option.option(delivered)));
            }
        }

        return rankMajor(removals, puts);
    }

    private static List<Message> rankMajor(TreeMap<Integer, List<Message>> removals,
                                           TreeMap<Integer, List<Message>> puts) {
        var ranks = new TreeMap<Integer, Boolean>();
        var burst = new ArrayList<Message>();

        removals.keySet().forEach(rank -> ranks.put(rank, true));
        puts.keySet().forEach(rank -> ranks.put(rank, true));
        for (var rank : ranks.keySet()) {
            burst.addAll(removals.getOrDefault(rank, List.of()));
            burst.addAll(puts.getOrDefault(rank, List.of()));
        }

        return burst;
    }

    /// The delivered view's only writer (R3 N5): called by the delivering thread after each delivered notification.
    @SuppressWarnings("unchecked")
    Unit trackDelivered(Message message) {
        switch (message) {
            case ValuePut<?, ?> put -> lastReplayedView.put((K) put.cause().key(),
                                                            (V) put.cause().value());
            case ValueRemove<?, ?> remove -> lastReplayedView.remove(remove.cause().key());
            default -> {}
        }

        return Unit.unit();
    }

    /// Resolves when every batch up to `deliverySeq` has been delivered; fails with
    /// [KVDeliveryError.DeliveryOutcomeUnknown] once the store is closed, including for a wait registered after the
    /// close (design §3.2). An engine stop does not fail it: the store stays open across a stop.
    public Promise<Unit> awaitDelivered(long deliverySeq) {
        return dispatcher.awaitDelivered(deliverySeq);
    }

    /// Completes an apply promise after the notifications of its batch are delivered, never at apply (P3, design §3.3),
    /// on a store-owned virtual thread with every escaping `Throwable` sent to the failure path. Fails with an
    /// outcome-unknown cause once the store is closed: the write committed.
    @Override
    public <T> Unit completeAfterDelivery(Promise<T> promise, T value) {
        return dispatcher.completeAfterDelivery(promise, value);
    }

    /// Node teardown, outside the `StateMachine` contract (design §3.2 Lifecycle): closes the store, fails every pending
    /// wait with outcome-unknown, drops the undelivered queue (one INFO line with the count) and joins the delivery thread
    /// with a bound. An engine stop must NOT call this: the store stays open across an engine stop/start.
    public Unit close() {
        return dispatcher.close();
    }

    /// The revision of the batch being delivered on this thread: its COMMIT revision, the [#committedRevision()] read under
    /// the monitor right after the batch applied, in the same space as a snapshot's revision (CTO ruling 2026-11-05,
    /// amending D1's monotone revision). A batch applied through [#processCommitted] carries its `nextSlot`, a replica
    /// entry its `slot + 1`, a mutation without a slot ([#process]) the unchanged committed revision, a replay burst the
    /// revision of the state it replays, and the reset's remove burst 0. FSM2 uses it only as the snapshot dedupe
    /// watermark (`FsmRuntime` drops `revision <= watermark`, the watermark being `KvSnapshotter`'s committed revision of
    /// the cut), so "the batch is in the snapshot" iff "its stamp <= the watermark"; a synthetic floor above the commit
    /// revision would make a batch already in the snapshot step again. Empty outside a delivery.
    public Option<Long> notificationRevision() {
        return dispatcher.deliveringBatch()
                         .map(DeliveryBatch::revision);
    }

    /// The `deliverySeq` of the batch being delivered on this thread (R3: a reaction captures it at absorb).
    public Option<Long> deliveringSeq() {
        return dispatcher.deliveringBatch()
                         .map(DeliveryBatch::seq);
    }

    /// The last allocated `deliverySeq`.
    public long enqueuedSeq() {
        return dispatcher.enqueuedSeq();
    }

    /// The last delivered `deliverySeq`.
    public long deliveredSeq() {
        return dispatcher.deliveredSeq();
    }

    /// Delivery metrics (design §3.6), for the node metrics surface.
    public DeliveryMetrics deliveryMetrics() {
        return new DeliveryMetrics(dispatcher.lagBatches(),
                                   dispatcher.oldestAgeMillis(),
                                   dispatcher.queueDepth(),
                                   dispatcher.highWater(NotificationDispatcher.PHASE_LIVE),
                                   dispatcher.highWater(NotificationDispatcher.PHASE_REPLAY),
                                   dispatcher.queueBytes(),
                                   dispatcher.counter("readahead.reads", NotificationDispatcher.PHASE_LIVE),
                                   dispatcher.counter("readahead.reads", NotificationDispatcher.PHASE_REPLAY),
                                   dispatcher.counter("readahead.snapshotReads", NotificationDispatcher.PHASE_LIVE),
                                   dispatcher.counter("readahead.snapshotReads", NotificationDispatcher.PHASE_REPLAY),
                                   dispatcher.slowHandlerCount(),
                                   dispatcher.slowHandlerMaxNanos(),
                                   dispatcher.closed());
    }

    /// `kv.dispatch.readahead.reads` for one phase and one tag (the delivering notification's key class).
    public long readAheadReads(String phase, String tag) {
        return dispatcher.counter("readahead.reads", phase, tag);
    }

    /// A store's delivery metrics: `lag.batches` and `lag.oldestAgeMs` (seq-based), `queue.depth` with its high-water
    /// per phase, `queue.bytes` (an estimate), the read-ahead counters per phase, the slow-handler count and max, and
    /// whether the store is closed.
    public record DeliveryMetrics(long lagBatches,
                                  long lagOldestAgeMillis,
                                  long queueDepth,
                                  long queueHighWaterLive,
                                  long queueHighWaterReplay,
                                  long queueBytesEstimate,
                                  long readAheadReadsLive,
                                  long readAheadReadsReplay,
                                  long snapshotReadAheadsLive,
                                  long snapshotReadAheadsReplay,
                                  long slowHandlers,
                                  long slowHandlerMaxNanos,
                                  boolean closed) {}

    /// True when this store delivers its notifications on its own dispatcher thread ([NotificationDelivery.Dispatched]),
    /// false for inline delivery. A node's store must be dispatched (AetherNodeKvDispatcherWiringBootTest pins it).
    public boolean deliversOnDispatcherThread() {
        return dispatcher.threaded();
    }

    /// The name of this store's delivery thread (the teardown probe looks for it).
    public String dispatcherThreadName() {
        return dispatcher.threadName();
    }

    /// Registers a listener told, on the resetting thread and BEFORE the store is emptied, that a [#reset()] is about to install an empty
    /// view (#2981 §2.1 r7 S2: a later restore may install a view OLDER than the one a node lease was renewed under, so the lease is revoked
    /// first). Registration appends; listeners run in registration order.
    @Contract
    public void onReset(Runnable listener) {
        resetListeners.add(listener);
    }

    @Override
    public Unit reset() {
        resetListeners.forEach(Runnable::run);

        return mutate(this::resetStorage);
    }

    /// The reset's remove burst, once delivered, empties the delivered view; this applying thread never writes the
    /// view (R3 N5). `deliverySeq` is not reset (design §3.1). The committed revision returns to 0, and the burst carries
    /// revision 0 ([#notificationRevision()]): FSM2 drops it and re-snapshots on the restore. The emptied store is the exact state at
    /// revision 0, so `exact` returns to true (#3274, design erratum 3).
    private Unit resetStorage() {
        committedRevision = 0;
        exact = true;
        notifyRemoveAll();
        storage.keySet().forEach(key -> dispatcher.recordRemoval(key, currentSeq));
        storage.clear();
        stamps = SubmissionStamps.submissionStamps();
        clearIndexed();
        ring.invalidate(IncarnationTag.NONE, 0);

        return Unit.unit();
    }

    private void notifyRemoveAll() {
        storage.forEach((key, value) -> publish(new ValueRemove<>(new Remove<>(key), Option.some(value))));
    }

    /// A whole-store read; on the delivering thread while later batches are applied it counts a snapshot read-ahead
    /// (design §3.4).
    public synchronized Map<K, V> snapshot() {
        dispatcher.onSnapshotRead();

        return Map.copyOf(storage);
    }

    /// Starts keeping the keys of `storage` that are instances of `keyClass`, for [#typedEntriesWhen]. The set is built from `storage` under the
    /// monitor, so it does not matter whether the first apply came before or after. A class already tracked keeps its set (which is current).
    @Contract
    public synchronized void trackKeyClass(Class<?> keyClass) {
        keyClassIndex.computeIfAbsent(keyClass, this::indexedKeys);
    }

    /// The tracked entries of `keyClass` when `guardKey` is present in the store and `guard` accepts its value, read under the store monitor and
    /// counting no read-ahead. None means the guard key is absent (after a reset) or the guard refused: "authority absent here", never "no rows".
    /// `guard` is not called for an absent key. An untracked `keyClass` is a defect and fails with [IllegalStateException], never an empty map; so
    /// does a call from the delivering thread (this read is for scheduled passes, which would otherwise read ahead of delivery undetected).
    /// Costs O(tracked keys), never O(store). The index is trusted, not re-filtered: a key of a tracked class holds a value of the paired class,
    /// and a stale index entry fails loudly here instead of being masked.
    public synchronized <KK, VV> Option<Map<KK, VV>> typedEntriesWhen(StructuredKey guardKey,
                                                                      Predicate<Object> guard,
                                                                      Class<KK> keyClass,
                                                                      Class<VV> valueClass) {
        rejectDeliveryThread();
        var tracked = trackedKeys(keyClass);

        return option(storage.get(guardKey)).filter(guard)
                     .map(_ -> entriesOf(tracked, keyClass, valueClass));
    }

    @SuppressWarnings("JBCT-EX-01")
    private void rejectDeliveryThread() {
        if (dispatcher.onDeliveryThread()) {
            throw new IllegalStateException("typedEntriesWhen must not be called from the delivering thread");
        }
    }

    @SuppressWarnings("JBCT-EX-01")
    private Set<K> trackedKeys(Class<?> keyClass) {
        var tracked = keyClassIndex.get(keyClass);

        if (tracked == null) {
            throw new IllegalStateException("key class is not tracked: " + keyClass.getName());
        }

        return tracked;
    }

    private Set<K> indexedKeys(Class<?> keyClass) {
        return storage.keySet()
                      .stream()
                      .filter(keyClass::isInstance)
                      .collect(Collectors.toCollection(HashSet::new));
    }

    private <KK, VV> Map<KK, VV> entriesOf(Set<K> keys, Class<KK> keyClass, Class<VV> valueClass) {
        return keys.stream()
                   .collect(Collectors.toUnmodifiableMap(keyClass::cast,
                                                         key -> valueClass.cast(storage.get(key))));
    }

    private void indexPut(K key) {
        indexAll(Set.of(key));
    }

    private void indexAll(Set<K> keys) {
        keyClassIndex.forEach((keyClass, indexed) -> keys.stream()
                                                         .filter(keyClass::isInstance)
                                                         .forEach(indexed::add));
    }

    private void indexRemove(K key) {
        keyClassIndex.values().forEach(indexed -> indexed.remove(key));
    }

    private void retainIndexed(Set<K> keys) {
        keyClassIndex.values().forEach(indexed -> indexed.retainAll(keys));
    }

    private void clearIndexed() {
        keyClassIndex.values().forEach(Set::clear);
    }

    /// A point read of the DELIVERED view: the value subscribers were last told for `key`, which may trail `storage` by the batches applied and not yet
    /// delivered (#3028: a catch-up sweep compares local state with what was delivered, never with a snapshot mid-install).
    public Option<V> delivered(K key) {
        return Option.option(lastReplayedView.get(key));
    }

    /// A point read; on the delivering thread, a read of a key some later applied batch wrote counts a read-ahead
    /// (design §3.4, the fence).
    public synchronized Option<V> get(K key) {
        dispatcher.onPointRead(key);

        return Option.option(storage.get(key));
    }

    /// Typed lookup that tolerates the runtime mixed-storage model (e.g., a `KVStore<AetherKey,
    /// AetherValue>` also stores `LeaderKey`/`LeaderValue` entries via the unchecked-cast path in
    /// `process`). Used by callers that need to read foreign-typed atoms (e.g., the leader-election
    /// FSM pulls `LeaderKey`/`LeaderValue` even though its kvStore is parameterized for AetherKey).
    /// Returns `Option.none()` when the key is absent OR the stored value isn't an instance of
    /// `valueClass`.
    @SuppressWarnings({"unchecked", "rawtypes"})
    public synchronized <VV> Option<VV> getTyped(StructuredKey key, Class<VV> valueClass) {
        dispatcher.onPointRead(key);
        var raw = ((Map) storage).get(key);

        if (raw == null || !valueClass.isInstance(raw)) {
            return Option.none();
        }

        return Option.some((VV) raw);
    }

    /// Lock-free typed lookup for the node lease checks (#2981 §2.2): unlike [#getTyped] it does not take the store
    /// monitor, so it never waits behind a batch the apply thread is applying, and it counts no read-ahead. `storage` is a
    /// `ConcurrentHashMap` of immutable values, so a reader sees, per key, the old or the new value, never a torn one.
    /// During `reset` and a snapshot install a key can read ABSENT; the lease checks treat absence as "the record does not
    /// name me" and fail closed, so use it only where absence is safe to read as "not mine" (#2981 step 2 moves the whole `OwnershipRecordSource` lambda to it). Returns
    /// `Option.none()` when the key is absent OR the stored value isn't an instance of `valueClass`.
    public <VV> Option<VV> peekTyped(StructuredKey key, Class<VV> valueClass) {
        return Option.option(storage.get(key))
                     .filter(valueClass::isInstance)
                     .map(valueClass::cast);
    }

    /// Iterates over entries matching the specified key and value types.
    /// This avoids ClassCastException when the store contains mixed key types (e.g., AetherKey and LeaderKey).
    ///
    /// @param keyClass   the expected key class
    /// @param valueClass the expected value class
    /// @param consumer   the action to perform on each matching entry
    /// @param <KK>       the key type
    /// @param <VV>       the value type
    @SuppressWarnings("unchecked")
    @Contract
    public <KK, VV> void forEach(Class<KK> keyClass, Class<VV> valueClass, BiConsumer<KK, VV> consumer) {
        snapshot().forEach((key, value) -> {
            if (keyClass.isInstance(key) && valueClass.isInstance(value)) {
                consumer.accept((KK) key, (VV) value);
            }
        });
    }

    @MessageReceiver
    @Contract
    public void find(Find find) {
        router.routeAsync(() -> new FoundEntries<>(List.copyOf(snapshot().entrySet())));
    }
}
