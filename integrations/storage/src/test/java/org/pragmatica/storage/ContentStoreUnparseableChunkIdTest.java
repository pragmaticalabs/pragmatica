package org.pragmatica.storage;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #1425 (ruling C-1425-1): a chunk id in a manifest that is not a block id is corruption of the manifest, never a chunk to
/// skip: a delete that read it would otherwise release the other chunks and drop the one it cannot name without a word. The
/// cause names the id, so the WARN of the corrupt path says what it was. Not reachable through a stored manifest (its decoder
/// writes every id as hex), so the manifest is built by hand and read through the seam delete reads it by.
class ContentStoreUnparseableChunkIdTest {
    private static final String SHA256 = "00".repeat(32);
    private static final String VALID_ID = "ab".repeat(32);

    @Test
    void aManifestNamingAChunkIdThatIsNotHex_isCorrupt_andNamesTheId() {
        var manifest = ContentManifest.contentManifest(8, 16, SHA256, List.of(VALID_ID, "not-hex"));

        LocalContentStore.chunkIds(manifest)
                         .onSuccess(ids -> fail("a manifest naming a chunk id that is not hex must not yield chunk ids, got " + ids.size()))
                         .onFailure(ContentStoreUnparseableChunkIdTest::assertCorruptAndNamesTheId);
    }

    private static void assertCorruptAndNamesTheId(Cause cause) {
        assertThat(ReadFailure.isCorrupt(cause)).as("corrupt, so delete takes the unreadable path").isTrue();
        assertThat(cause.message()).as("names the id").contains("not-hex");
    }
}
