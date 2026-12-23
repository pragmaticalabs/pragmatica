package org.pragmatica.storage;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

/// A node-private durable tier double whose reads and deletes can be held open, and whose existence answers can be made to
/// fail or be preceded by an action, so a test decides what happens in between. Like a disk, it shares no array with callers.
final class GatedDurableTier implements StorageTier {
    private final MemoryTier inner = MemoryTier.memoryTier(Long.MAX_VALUE / 4, TierLevel.LOCAL_DISK);
    private final List<Runnable> heldGets = new CopyOnWriteArrayList<>();
    private final List<Runnable> heldDeletes = new CopyOnWriteArrayList<>();
    final AtomicBoolean holdGets = new AtomicBoolean();
    final AtomicBoolean holdDeletes = new AtomicBoolean();
    final AtomicBoolean failExists = new AtomicBoolean();
    /// Resolve when the first read, and the first delete, is held.
    final Promise<Unit> getHeld = Promise.promise();
    final Promise<Unit> deleteHeld = Promise.promise();
    final AtomicInteger gets = new AtomicInteger();
    volatile Consumer<BlockId> beforeExistsAnswer = _ -> {};

    @Override
    public Promise<Option<byte[]>> get(BlockId id) {
        gets.incrementAndGet();

        if (!holdGets.get()) {
            return inner.get(id).map(found -> found.map(byte[]::clone));
        }

        // The bytes are read when the call is made: what a read that began before a delete carries.
        var snapshot = inner.get(id).await().unwrap();
        var held = Promise.<Option<byte[]>> promise();

        heldGets.add(() -> held.succeed(snapshot));
        getHeld.succeed(Unit.unit());

        return held;
    }

    @Override
    public Promise<Unit> delete(BlockId id) {
        if (!holdDeletes.get()) {
            return inner.delete(id);
        }

        var held = Promise.<Unit> promise();

        heldDeletes.add(() -> inner.delete(id).onResult(held::resolve));
        deleteHeld.succeed(Unit.unit());

        return held;
    }

    /// The answer is taken first, so the action can make it stale.
    @Override
    public Promise<Boolean> exists(BlockId id) {
        var answer = inner.exists(id).await().unwrap();

        beforeExistsAnswer.accept(id);

        return failExists.get()
               ? Causes.cause("the durable tier cannot answer").promise()
               : Promise.success(answer);
    }

    void releaseGets() {
        holdGets.set(false);
        run(heldGets);
    }

    void releaseDeletes() {
        holdDeletes.set(false);
        run(heldDeletes);
    }

    private static void run(List<Runnable> held) {
        var copy = List.copyOf(held);

        held.clear();
        copy.forEach(Runnable::run);
    }

    @Override
    public Promise<Unit> put(BlockId id, byte[] content) {
        return inner.put(id, content.clone());
    }

    @Override
    public boolean isDurable() {
        return true;
    }

    @Override
    public TierLevel level() {
        return TierLevel.LOCAL_DISK;
    }

    @Override
    public long usedBytes() {
        return inner.usedBytes();
    }

    @Override
    public long maxBytes() {
        return inner.maxBytes();
    }
}
