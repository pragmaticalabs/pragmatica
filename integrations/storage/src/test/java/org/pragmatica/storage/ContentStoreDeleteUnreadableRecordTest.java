package org.pragmatica.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.storage.ContentFixture.payload;
import static org.pragmatica.storage.ContentFixture.uploaded;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #1425: an operator can always delete an object, whichever of its records is unreadable. Delete reads only what it needs to
/// locate the records it removes; an unreadable record is removed, not consulted. The record kinds on the delete path
/// (`LocalContentStore.delete` -> `LocalCatalog.stat` -> `LocalContentStore.deleteObject` -> `LocalCatalog.remove`):
///
/// 1. the manifest block, read first by `deleteObject`;
/// 2. the entry (`o/<namespace>/<id>`), read by `stat` and again by `remove`;
/// 3. the name binding of the entry's name (`n/<namespace>/<name>`), read by `stat` (`confirmedName`) and by `dropNames`;
/// 4. the name binding of the entry's second name (`alsoBound`, left by an interrupted rename), read by `dropNames` after the
///    entry was already dropped.
///
/// Kind 3 is asserted in `ContentStoreDeleteAtomicityTest`; the tests here cover kinds 1, 2 and 4, each red at the base because
/// delete fails on the record it should have removed. The chunk credits an unreadable manifest or entry leaves credited (nothing
/// else records which blocks they are) are not asserted.
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ContentStoreDeleteUnreadableRecordTest {
    private static final ObjectName NAME = ObjectName.objectName("stuck").unwrap();
    private static final ObjectName SECOND = ObjectName.objectName("second").unwrap();

    private final ContentFixture fixture = ContentFixture.contentFixture();

    /// A fixture over a tier that corrupts the manifest of the object it uploads on every read. The manifest id is
    /// content-addressed, so a clean upload of the same payload names the block to rot before the real upload happens.
    private static ContentFixture fixtureWithRottedManifest(byte[] data) {
        var clean = ContentFixture.contentFixture();
        var manifest = uploaded(clean.store("alpha"), data).ref().manifest();

        return new ContentFixture(new ContentFixture.TamperingTier(MemoryTier.memoryTier(1 << 20), manifest));
    }

    private static String entryRef(ObjectInfo info) {
        return "o/alpha/" + info.ref()
                                .id()
                                .asString();
    }

    private static byte[] unreadable(byte kind) {
        return ContentEnvelope.wrap(kind, new byte[3]);
    }

    private static void deleteOrFail(ContentStore store, ObjectInfo info, String what) {
        store.delete(info.ref().id())
             .await()
             .onFailure(cause -> fail("delete of an object with " + what + " failed: " + cause.message()));
    }

    // --- kind 1: the manifest ---
    @Test
    void delete_ofAnObjectWhoseManifestIsUnreadable_removesItFromTheCatalog() {
        var data = payload(ContentFixture.CHUNK * 3, 21);
        var rotted = fixtureWithRottedManifest(data);
        var store = rotted.store("alpha");
        var info = uploaded(store, data);
        var creditsBefore = rotted.refCountOf(info.ref().manifest());

        deleteOrFail(store, info, "an unreadable manifest");
        assertThat(store.stat(info.ref().id()).await().unwrap()).as("the object is gone from the catalog")
                  .isEqualTo(none());
        assertThat(rotted.refCountOf(info.ref().manifest())).as("the manifest's own credit is released")
                  .isLessThan(creditsBefore);
    }

    @Test
    void delete_ofAnObjectWhoseManifestIsUnreadable_freesItsName() {
        var data = payload(ContentFixture.CHUNK * 3, 22);
        var rotted = fixtureWithRottedManifest(data);
        var store = rotted.store("alpha");
        var info = uploaded(store, data);

        store.bind(NAME,
                   info.ref().id(),
                   Precondition.nameFree()).await().unwrap();
        deleteOrFail(store, info, "an unreadable manifest");
        assertThat(store.lookup(NAME, none()).await().unwrap()).as("the name is no longer bound").isEqualTo(none());
    }

    // --- kind 2: the entry ---
    @Test
    void delete_ofAnObjectWhoseEntryIsUnreadable_removesTheEntry() {
        var store = fixture.store("alpha");
        var info = uploaded(store, payload(ContentFixture.CHUNK * 3, 23));

        fixture.storage.swapRef(entryRef(info), unreadable(ContentEnvelope.ENTRY)).await().unwrap();
        deleteOrFail(store, info, "an unreadable entry");
        assertThat(fixture.storage.resolveRef(entryRef(info))).as("the unreadable entry is removed, not consulted")
                  .isEqualTo(none());
    }

    @Test
    void delete_ofAnObjectWhoseEntryIsUnreadable_leavesItsNameUnboundForLookup() {
        var store = fixture.store("alpha");
        var info = uploaded(store, payload(ContentFixture.CHUNK * 3, 24));

        store.bind(NAME,
                   info.ref().id(),
                   Precondition.nameFree()).await().unwrap();
        fixture.storage.swapRef(entryRef(info), unreadable(ContentEnvelope.ENTRY)).await().unwrap();
        deleteOrFail(store, info, "an unreadable entry");
        assertThat(store.lookup(NAME,
                                none()).await().unwrap()).as("the name no longer finds the deleted object")
                  .isEqualTo(none());
    }

    // --- kind 4: the second name's binding (kind 3 is pinned in ContentStoreDeleteAtomicityTest) ---
    @Test
    void delete_ofAnObjectWhoseSecondNameBindingIsUnreadable_removesTheObject() {
        var store = fixture.store("alpha");
        var info = uploaded(store, payload(ContentFixture.CHUNK * 3, 25));

        store.bind(NAME,
                   info.ref().id(),
                   Precondition.nameFree()).await().unwrap();
        leaveSecondName(info);
        fixture.storage.swapRef("n/alpha/" + SECOND.value(), unreadable(ContentEnvelope.NAME)).await().unwrap();

        var creditsBefore = fixture.refCountOf(info.ref().manifest());

        deleteOrFail(store, info, "an unreadable second-name binding");
        assertThat(fixture.refCountOf(info.ref().manifest())).as("the delete is not partial: the manifest credit is released")
                  .isLessThan(creditsBefore);
        assertThat(fixture.storage.resolveRef("n/alpha/" + SECOND.value())).as("the unreadable binding is removed").isEqualTo(none());
        assertThat(fixture.storage.resolveRef(entryRef(info))).as("entry gone").isEqualTo(none());
        assertThat(store.stat(info.ref().id()).await().unwrap()).as("the object is gone from the catalog")
                  .isEqualTo(none());
    }

    /// The state an interrupted rename leaves: the entry records `NAME` as its name and `SECOND` as `alsoBound` (rebind step 1).
    private void leaveSecondName(ObjectInfo info) {
        var entryBlock = fixture.storage.resolveRef(entryRef(info)).unwrap();
        var entry = ObjectEntry.fromBytes(fixture.storage.get(entryBlock).await().unwrap().unwrap()).unwrap();
        var intent = entry.named(some(NAME), some(SECOND));

        fixture.storage.swapRef(entryRef(info),
                                intent.toBytes().unwrap()).await().unwrap();
    }
}
