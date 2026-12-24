package org.pragmatica.storage;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.storage.ContentFixture.failureOf;
import static org.pragmatica.storage.ContentFixture.payload;
import static org.pragmatica.storage.ContentFixture.uploaded;


/// #1425: delete takes the unreadable path only on definitive corruption (a record that does not parse, fails its integrity
/// check, or whose block is missing). Any other read failure fails the delete with no state change, so the retry finds the
/// object whole and releases every credit exactly once. Each test reads one record of the delete (or rename) path through a
/// store whose read of that record fails once, with a cause that is not corruption, then reads it fine.
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ContentStoreDeleteTransientReadTest {
    private static final ObjectName FIRST = ObjectName.objectName("first").unwrap();
    private static final ObjectName SECOND = ObjectName.objectName("second").unwrap();
    private static final Cause TRANSIENT = StorageError.ReadError.readError("disk hiccup");
    private static final BlockId SOME_BLOCK = BlockId.blockId(new byte[]{1}).unwrap();
    private static final BlockId OTHER_BLOCK = BlockId.blockId(new byte[]{2}).unwrap();

    /// Corruption: the record does not parse, does not hash to its id, or its block is missing.
    private static final List<Cause> CORRUPT = List.of(ContentStoreError.General.ENTRY_PARSE_FAILED,
                                                       ContentStoreError.General.MANIFEST_PARSE_FAILED,
                                                       ContentStoreError.General.CONTENT_NOT_FOUND,
                                                       StorageError.BlockNotFound.blockNotFound(SOME_BLOCK),
                                                       StorageError.IntegrityError.integrityError(SOME_BLOCK, OTHER_BLOCK));
    /// Everything else a read can fail with: it says nothing about the record, so it must never remove it.
    private static final List<Cause> NOT_CORRUPT = List.of(TRANSIENT,
                                                           new StorageError.TierNotAdmitted("alpha", 5),
                                                           StorageError.NoSuchTier.noSuchTier("alpha", TierLevel.MEMORY),
                                                           Causes.cause("anything else"));

    /// What a delete changes: the entry's and the name binding's blocks, and the credit of the manifest and each chunk.
    private record Trace(Option<BlockId> entry, Option<BlockId> binding, List<Integer> credits) {}

    /// The record of the delete (and rename) path a read is made to fail on.
    private enum Read {
        MANIFEST,
        ENTRY,
        BINDING
    }

    private static String entryRef(ObjectInfo info) {
        return "o/alpha/" + info.ref().id().asString();
    }

    private static Option<BlockId> bindingOf(ContentFixture scenario, ObjectName name) {
        return scenario.storage.resolveRef("n/alpha/" + name.value());
    }

    private static BlockId blockOf(ContentFixture scenario, Read read, ObjectInfo info) {
        return switch (read) {
            case MANIFEST -> info.ref().manifest();
            case ENTRY -> scenario.storage.resolveRef(entryRef(info)).unwrap();
            case BINDING -> bindingOf(scenario, FIRST).unwrap();
        };
    }

    private static Trace traceOf(ContentFixture scenario, ObjectInfo info) {
        var blocks = new ArrayList<>(scenario.chunksOf(info));

        blocks.add(info.ref().manifest());

        return new Trace(scenario.storage.resolveRef(entryRef(info)),
                         bindingOf(scenario, FIRST),
                         blocks.stream().map(scenario::refCountOf).toList());
    }

    private static List<Integer> oneLess(List<Integer> credits) {
        return credits.stream().map(count -> count - 1).toList();
    }

    private static Option<ObjectId> holderOf(ContentStore store, ObjectName name) {
        return store.lookup(name, none()).await().unwrap().map(info -> info.ref().id());
    }

    /// An object bound to `FIRST` and a second object holding the very same blocks, so a credit released twice (or by a delete
    /// that failed) shows as a count that is not exactly one lower.
    private static ObjectInfo uploadedWithTwin(ContentStore store, int seed) {
        var data = payload(ContentFixture.CHUNK * 3, seed);
        var target = uploaded(store, data);

        uploaded(store, data);
        store.bind(FIRST, target.ref().id(), Precondition.nameFree()).await().unwrap();

        return target;
    }

    /// `FIRST` is still named by `target`'s entry, but another object has since taken the name (a bind swaps the name to its
    /// new object and leaves the old object's entry as it was): the name's binding is that other object's live name.
    private static ObjectInfo takenOver(ContentStore store, int seed) {
        var rival = uploaded(store, payload(ContentFixture.CHUNK * 2, seed));

        store.bind(FIRST, rival.ref().id(), Precondition.unconditional()).await().unwrap();

        return rival;
    }

    private void assertTransientFailureLeavesNoTrace(int seed, Read read) {
        var fixture = ContentFixture.contentFixture();
        var store = fixture.store("alpha");
        var target = uploadedWithTwin(store, seed);
        var before = traceOf(fixture, target);
        var flaky = FailingReads.failingOnce(fixture, blockOf(fixture, read, target), TRANSIENT);

        assertThat(failureOf(flaky.delete(target.ref().id()))).as("the delete fails with the read's own cause").isEqualTo(TRANSIENT);
        assertThat(traceOf(fixture, target)).as("a failed delete changed nothing: entry, binding and every credit").isEqualTo(before);
        assertThat(store.stat(target.ref().id()).await().unwrap().isPresent()).as("the object is still in the catalog").isTrue();
        assertThat(holderOf(store, FIRST)).as("its name still finds it").isEqualTo(some(target.ref().id()));

        flaky.delete(target.ref().id()).await().unwrap();

        var after = traceOf(fixture, target);

        assertThat(after.credits()).as("the retry released every credit, once").isEqualTo(oneLess(before.credits()));
        assertThat(after.entry()).as("entry gone").isEqualTo(none());
        assertThat(after.binding()).as("name freed").isEqualTo(none());
    }

    // --- the four probes of the verifier: each read of the delete / rename path failing once ---
    @Test
    void delete_whenTheManifestReadFailsOnce_failsWithNoStateChange_andTheRetryReleasesEveryCreditOnce() {
        assertTransientFailureLeavesNoTrace(31, Read.MANIFEST);
    }

    @Test
    void delete_whenTheEntryReadFailsOnce_failsWithNoStateChange_andTheRetryReleasesEveryCreditOnce() {
        assertTransientFailureLeavesNoTrace(32, Read.ENTRY);
    }

    @Test
    void delete_whenTheNameBindingReadFailsOnce_failsWithNoStateChange_andTheRetryReleasesEveryCreditOnce() {
        assertTransientFailureLeavesNoTrace(33, Read.BINDING);
    }

    @Test
    void rename_whenTheFormerNamesBindingReadFailsOnce_neverDropsAnotherObjectsLiveBinding() {
        var fixture = ContentFixture.contentFixture();
        var store = fixture.store("alpha");
        var target = uploaded(store, payload(ContentFixture.CHUNK * 3, 34));

        store.bind(FIRST, target.ref().id(), Precondition.nameFree()).await().unwrap();

        var rival = takenOver(store, 35);
        var flaky = FailingReads.failingOnce(fixture, bindingOf(fixture, FIRST).unwrap(), TRANSIENT);

        assertThat(failureOf(flaky.bind(SECOND, target.ref().id(), Precondition.unconditional()))).as("the rename fails with the read's own cause")
                  .isEqualTo(TRANSIENT);
        assertThat(holderOf(store, FIRST)).as("the other object keeps its name").isEqualTo(some(rival.ref().id()));

        flaky.bind(SECOND, target.ref().id(), Precondition.unconditional()).await().unwrap();

        assertThat(holderOf(store, SECOND)).as("the retried rename lands").isEqualTo(some(target.ref().id()));
        assertThat(holderOf(store, FIRST)).as("and still leaves the other's name").isEqualTo(some(rival.ref().id()));
    }

    @Test
    void delete_whenTheBindingOfAnotherObjectsNameFailsToReadOnce_neverDropsThatBinding() {
        var fixture = ContentFixture.contentFixture();
        var store = fixture.store("alpha");
        var target = uploaded(store, payload(ContentFixture.CHUNK * 3, 36));

        store.bind(FIRST, target.ref().id(), Precondition.nameFree()).await().unwrap();

        var rival = takenOver(store, 37);
        var before = traceOf(fixture, target);
        var flaky = FailingReads.failingOnce(fixture, bindingOf(fixture, FIRST).unwrap(), TRANSIENT);

        assertThat(failureOf(flaky.delete(target.ref().id()))).as("the delete fails with the read's own cause").isEqualTo(TRANSIENT);
        assertThat(traceOf(fixture, target)).as("nothing changed").isEqualTo(before);
        assertThat(holderOf(store, FIRST)).as("the other object keeps its name").isEqualTo(some(rival.ref().id()));

        flaky.delete(target.ref().id()).await().unwrap();

        assertThat(holderOf(store, FIRST)).as("the retried delete leaves the other's name").isEqualTo(some(rival.ref().id()));
    }

    // --- the typed cause: corruption takes the unreadable path, everything else fails the delete untouched ---
    private void assertEveryCauseTakesItsPath(Read read, int seed) {
        for (var cause : CORRUPT) {
            assertDeleteRemoves(read, seed, cause);
        }
        for (var cause : NOT_CORRUPT) {
            assertDeleteRefuses(read, seed, cause);
        }
    }

    private void assertDeleteRemoves(Read read, int seed, Cause cause) {
        var fixture = ContentFixture.contentFixture();
        var store = fixture.store("alpha");
        var target = uploadedWithTwin(store, seed);
        var before = traceOf(fixture, target);
        var failing = FailingReads.failingAlways(fixture, blockOf(fixture, read, target), cause);
        var label = read + " read failing with corruption (" + cause.message() + ")";

        assertThat(failureOf(failing.delete(target.ref().id()))).as(label + ": the unreadable path succeeds").isNull();

        assertThat(traceOf(fixture, target)).as(label + ": what the unreadable path removes and what stays credited").isEqualTo(removedBy(read, before));
    }

    /// What delete leaves behind per unreadable record. The entry is the only record of an object's names and blocks, so an
    /// unreadable one releases nothing (its name binding stays, holding no name once the entry is gone); an unreadable
    /// manifest releases its own credit only, the chunks it credited staying credited; an unreadable binding is removed
    /// like the rest, nothing stays credited.
    private static Trace removedBy(Read read, Trace before) {
        var manifestLast = before.credits().size() - 1;
        var manifestOnly = new ArrayList<>(before.credits());

        manifestOnly.set(manifestLast, before.credits().get(manifestLast) - 1);

        return switch (read) {
            case MANIFEST -> new Trace(none(), none(), manifestOnly);
            case ENTRY -> new Trace(none(), before.binding(), before.credits());
            case BINDING -> new Trace(none(), none(), oneLess(before.credits()));
        };
    }

    private void assertDeleteRefuses(Read read, int seed, Cause cause) {
        var fixture = ContentFixture.contentFixture();
        var store = fixture.store("alpha");
        var target = uploadedWithTwin(store, seed);
        var before = traceOf(fixture, target);
        var failing = FailingReads.failingAlways(fixture, blockOf(fixture, read, target), cause);
        var label = read + " read failing with " + cause.message();

        assertThat(failureOf(failing.delete(target.ref().id()))).as(label + ": the delete fails with it").isEqualTo(cause);
        assertThat(traceOf(fixture, target)).as(label + ": no state change").isEqualTo(before);
    }

    @Test
    void delete_ofAnObjectWhoseManifestReadFails_takesTheUnreadablePathOnlyForCorruptCauses() {
        assertEveryCauseTakesItsPath(Read.MANIFEST, 41);
    }

    @Test
    void delete_ofAnObjectWhoseEntryReadFails_takesTheUnreadablePathOnlyForCorruptCauses() {
        assertEveryCauseTakesItsPath(Read.ENTRY, 42);
    }

    @Test
    void delete_ofAnObjectWhoseNameBindingReadFails_takesTheUnreadablePathOnlyForCorruptCauses() {
        assertEveryCauseTakesItsPath(Read.BINDING, 43);
    }
}
