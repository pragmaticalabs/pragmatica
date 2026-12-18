package org.pragmatica.storage;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.storage.ContentFixture.payload;
import static org.pragmatica.storage.ContentFixture.uploaded;


/// Delete in local mode removes the object from the catalog first (the entry's drop is the commit point), then releases the
/// credits its blocks hold. Pinned here: a rename landing before delete reads the entry leaves no name binding behind, and an
/// object whose name binding is unreadable is removed, its manifest credit released (#1425).
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ContentStoreDeleteAtomicityTest {
    private static final ObjectName OLD = ObjectName.objectName("old").unwrap();
    private static final ObjectName NEW = ObjectName.objectName("new").unwrap();

    private final ContentFixture fixture = ContentFixture.contentFixture();

    @Test
    void delete_racingARename_leavesNoNameBindingBehind() {
        var plain = fixture.store("alpha");
        var info = uploaded(plain, payload(40, 7));

        plain.bind(OLD, info.ref().id(), Precondition.nameFree()).await().unwrap();

        var fired = new AtomicBoolean();
        var racing = storeRenamingWhenEntryIsResolved(plain, info.ref().id(), fired);

        racing.delete(info.ref().id()).await().unwrap();

        assertThat(fired.get()).as("the rename ran inside the delete").isTrue();
        assertThat(fixture.storage.resolveRef("o/alpha/" + info.ref().id().asString())).as("entry gone").isEqualTo(none());
        assertThat(fixture.storage.resolveRef("n/alpha/old")).as("old name gone").isEqualTo(none());
        assertThat(fixture.storage.resolveRef("n/alpha/new")).as("new name gone").isEqualTo(none());
    }

    @Test
    void delete_ofAnObjectWithAnUnreadableNameBinding_removesTheObject() {
        var store = fixture.store("alpha");
        var info = uploaded(store, payload(40, 9));
        var entryRef = "o/alpha/" + info.ref().id().asString();
        var manifest = info.ref().manifest();

        store.bind(ObjectName.objectName("x").unwrap(), info.ref().id(), Precondition.nameFree()).await().unwrap();
        fixture.storage.swapRef("n/alpha/x", ContentEnvelope.wrap(ContentEnvelope.NAME, new byte[3])).await().unwrap();

        var creditsBefore = fixture.refCountOf(manifest);

        store.delete(info.ref().id()).await().onFailure(cause -> fail("delete failed: " + cause.message()));

        assertThat(fixture.storage.resolveRef(entryRef)).as("entry gone").isEqualTo(none());
        assertThat(fixture.storage.resolveRef("n/alpha/x")).as("the unreadable binding is removed, not consulted").isEqualTo(none());
        assertThat(fixture.refCountOf(manifest)).as("the manifest credit is released").isLessThan(creditsBefore);
    }

    /// A store over the fixture's instance whose first resolution of the object's entry first renames the object (binds `NEW`
    /// unconditionally): the rename lands before delete reads the entry, so delete must see the renamed entry.
    private ContentStore storeRenamingWhenEntryIsResolved(ContentStore plain, ObjectId id, AtomicBoolean fired) {
        var entryRef = "o/alpha/" + id.asString();
        var hooked = (StorageInstance) Proxy.newProxyInstance(StorageInstance.class.getClassLoader(),
                                                              new Class<?>[]{StorageInstance.class},
                                                              (_, method, args) -> invokeRenaming(plain, id, entryRef, fired, method, args));

        return ContentStore.contentStore(hooked, ContentStoreConfig.contentStoreConfig(ContentFixture.CHUNK, Compression.NONE, "alpha", 2, 2)).unwrap();
    }

    private Object invokeRenaming(ContentStore plain, ObjectId id, String entryRef, AtomicBoolean fired, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            if (method.getName().equals("resolveRef") && entryRef.equals(args[0]) && fired.compareAndSet(false, true)) {
                plain.bind(NEW, id, Precondition.unconditional()).await().unwrap();
            }
            return method.invoke(fixture.storage, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
