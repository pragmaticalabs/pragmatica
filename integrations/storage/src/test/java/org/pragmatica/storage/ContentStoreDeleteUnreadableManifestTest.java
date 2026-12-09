package org.pragmatica.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.storage.ContentFixture.payload;
import static org.pragmatica.storage.ContentFixture.uploaded;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #1425: an object registered in the catalog can always be removed from it. Delete today reads the object's manifest BEFORE
/// it touches the catalog (`LocalContentStore.deleteObject`), so a manifest the tiers cannot return intact makes the object, and
/// the name bound to it, undeletable: the only answer is manual metadata surgery. These tests are red at the tip for that
/// reason (the delete fails with the manifest's integrity error) and say what must hold once it is fixed; the chunk leak
/// the fix accepts is not asserted here because the ruling on how it is bounded is not made.
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ContentStoreDeleteUnreadableManifestTest {
    private static final ObjectName NAME = ObjectName.objectName("stuck").unwrap();

    /// A fixture over a tier that corrupts the manifest of the object it uploads on every read. The manifest id is
    /// content-addressed, so a clean upload of the same payload names the block to rot before the real upload happens.
    private static ContentFixture fixtureWithRottedManifest(byte[] data) {
        var clean = ContentFixture.contentFixture();
        var manifest = uploaded(clean.store("alpha"), data).ref().manifest();

        return new ContentFixture(new ContentFixture.TamperingTier(MemoryTier.memoryTier(1 << 20), manifest));
    }

    @Test
    void delete_ofAnObjectWhoseManifestIsUnreadable_removesItFromTheCatalog() {
        var data = payload(ContentFixture.CHUNK * 3, 21);
        var fixture = fixtureWithRottedManifest(data);
        var store = fixture.store("alpha");
        var info = uploaded(store, data);
        var id = info.ref().id();

        store.delete(id)
             .await()
             .onFailure(cause -> fail("delete of an unreadable-manifest object failed: " + cause.message()));
        assertThat(store.stat(id).await().unwrap()).as("the object is gone from the catalog").isEqualTo(none());
    }

    @Test
    void delete_ofAnObjectWhoseManifestIsUnreadable_freesItsName() {
        var data = payload(ContentFixture.CHUNK * 3, 22);
        var fixture = fixtureWithRottedManifest(data);
        var store = fixture.store("alpha");
        var info = uploaded(store, data);

        store.bind(NAME,
                   info.ref().id(),
                   Precondition.nameFree()).await().unwrap();
        store.delete(info.ref().id())
             .await()
             .onFailure(cause -> fail("delete of an unreadable-manifest object failed: " + cause.message()));
        assertThat(store.lookup(NAME, none()).await().unwrap()).as("the name is no longer bound").isEqualTo(none());
    }
}
