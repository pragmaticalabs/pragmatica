package org.pragmatica.storage;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.storage.ContentFixture.failureOf;
import static org.pragmatica.storage.ContentFixture.payload;
import static org.pragmatica.storage.ContentFixture.uploaded;


/// #1425: a delete that takes the unreadable path leaves credits it cannot release, and says so where an operator sees it: a
/// WARN naming the object and the record that could not be read (for a manifest, its block id: the chunks it credited are
/// known only to it, so they stay credited).
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ContentStoreDeleteCorruptLogTest {
    private static final ObjectName NAME = ObjectName.objectName("logged").unwrap();

    private final ContentFixture fixture = ContentFixture.contentFixture();

    @Test
    void delete_ofAnObjectWhoseManifestIsCorrupt_warnsWithTheObjectAndManifestWhoseChunkCreditsStay() {
        var store = fixture.store("alpha");
        var info = uploaded(store, payload(ContentFixture.CHUNK * 3, 51));
        var failing = FailingReads.failingAlways(fixture, info.ref().manifest(), ContentStoreError.General.MANIFEST_PARSE_FAILED);

        try (var capture = LogCapture.capture(LocalContentStore.class, Level.WARN, false)) {
            assertThat(failureOf(failing.delete(info.ref().id()))).isNull();
            assertThat(capture.messages(Level.WARN)).as("a WARN that names what stays credited")
                      .anyMatch(message -> message.contains(info.ref().id().asString())
                                           && message.contains(info.ref().manifest().hexString()));
        }
    }

    @Test
    void delete_ofAnObjectWhoseEntryIsCorrupt_warnsWithTheObjectWhoseBlocksAndNamesStay() {
        var store = fixture.store("alpha");
        var info = uploaded(store, payload(ContentFixture.CHUNK * 3, 52));

        fixture.storage.swapRef("o/alpha/" + info.ref().id().asString(),
                                ContentEnvelope.wrap(ContentEnvelope.ENTRY, new byte[3])).await().unwrap();

        try (var capture = LogCapture.capture(LocalCatalog.class, Level.WARN, false)) {
            assertThat(failureOf(store.delete(info.ref().id()))).isNull();
            assertThat(capture.messages(Level.WARN)).as("a WARN that names the object whose entry was dropped unread")
                      .anyMatch(message -> message.contains(info.ref().id().asString()));
        }
    }

    @Test
    void delete_ofAnObjectWhoseNameBindingIsCorrupt_warnsWithTheObjectAndTheName() {
        var store = fixture.store("alpha");
        var info = uploaded(store, payload(ContentFixture.CHUNK * 3, 53));

        store.bind(NAME, info.ref().id(), Precondition.nameFree()).await().unwrap();
        fixture.storage.swapRef("n/alpha/" + NAME.value(),
                                ContentEnvelope.wrap(ContentEnvelope.NAME, new byte[3])).await().unwrap();

        try (var capture = LogCapture.capture(LocalCatalog.class, Level.WARN, false)) {
            assertThat(failureOf(store.delete(info.ref().id()))).isNull();
            assertThat(capture.messages(Level.WARN)).as("a WARN that names the binding dropped unread and the object it was read for")
                      .anyMatch(message -> message.contains(info.ref().id().asString()) && message.contains(NAME.value()));
        }
    }
}
