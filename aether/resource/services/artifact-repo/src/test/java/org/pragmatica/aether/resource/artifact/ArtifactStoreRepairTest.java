package org.pragmatica.aether.resource.artifact;

import java.util.Arrays;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.resource.artifact.ArtifactTestFixture.CHUNK;
import static org.pragmatica.aether.resource.artifact.ArtifactTestFixture.artifactTestFixture;
import static org.pragmatica.aether.resource.artifact.ArtifactTestFixture.blockKey;
import static org.pragmatica.aether.resource.artifact.ArtifactTestFixture.failureMessage;
import static org.pragmatica.aether.resource.artifact.ArtifactTestFixture.failureName;
import static org.pragmatica.aether.resource.artifact.ArtifactTestFixture.pattern;

/// Design 420, rows T1 and T2: a dropped block must be written back by a deploy of the same bytes.
///
/// Each row has an enabled TRIPWIRE that asserts the behaviour at the rc6 pin (the defect), and the real assertion
/// beside it, `@Disabled`. The PR named in the tripwire's message flips them: delete the tripwire, enable the real test.
class ArtifactStoreRepairTest {
    private final ArtifactTestFixture af = artifactTestFixture();

    private Result<ArtifactStore.DeployResult> droppedBlockThenIdenticalRePut() {
        af.deployOk(af.store1, af.v1, af.bytesA).unwrap();
        assertThat(af.blocksHeld()).as("PRECONDITION block written by first deploy").isTrue();
        assertThat(af.store2.metadata(af.v1).await().unwrap().isPresent()).as("PRECONDITION store 2 sees meta").isTrue();
        af.dropBlocks(0, 1, 2);
        assertThat(af.blocksHeld()).as("PRECONDITION block dropped from every replica").isFalse();

        return af.store1.deploy(af.v1, af.bytesA).await();
    }

    private void droppedChunkThenDeployOfAnotherCoordinateWithTheSameFirstChunk() {
        af.deployOk(af.store1, af.v1, af.bytesA).unwrap();
        assertThat(af.dht.union()).as("PRECONDITION chunk c written by deploy A").containsKey(blockKey(af.bytesA));
        af.dropBlocks(0, 1, 2);
        assertThat(af.dht.union()).as("PRECONDITION chunk c dropped").doesNotContainKey(blockKey(af.bytesA));

        var bFirstEqualsC = Arrays.copyOf(af.bytesA, CHUNK + 1000);

        System.arraycopy(pattern(1000, 5), 0, bFirstEqualsC, CHUNK, 1000);
        af.deployOk(af.store1, af.v2, bFirstEqualsC).unwrap();
    }

    @Test
    void T1_tripwire_identicalRePutDoesNotReassertTheBlock() {
        var again = droppedBlockThenIdenticalRePut();

        var resolved = af.store2.resolve(af.v1).await();

        assertThat(failureName(again))
            .as("T1 TRIPWIRE (rc6 behaviour: the re-PUT does not write the block back; since D7 it reads the pointer's manifest first and is"
                + " refused with a typed ResolveFailed, C-D7U2-1.am3, so no pointer is committed over the missing block). PR-2 flips it: delete"
                + " this test, enable T1_real; the write-back must cover the manifest block, not only chunks. Got: " + again)
            .isEqualTo("ResolveFailed");
        assertThat(failureName(resolved))
            .as("T1 TRIPWIRE the resolve after the refused re-PUT is a typed ResolveFailed (C-D7U2-1.am3). Got: " + resolved)
            .isEqualTo("ResolveFailed");
        assertThat(failureMessage(resolved))
            .as("T1 TRIPWIRE the ResolveFailed names the pointer's missing manifest block (C-D7U2-1.am3). Got: " + resolved)
            .contains("manifest block")
            .contains("named by the pointer is missing");
    }

    @Disabled("PR-2 (writeShared): enable when the identical re-PUT writes the block back")
    @Test
    void T1_real_identicalRePutReassertsTheBlock() {
        var again = droppedBlockThenIdenticalRePut();

        assertThat(again.isSuccess()).as("T1 identical re-PUT accepted: " + again).isTrue();

        var resolved = af.store2.resolve(af.v1).await();

        assertThat(resolved.isSuccess()).as("T1 store 2 resolve after identical re-PUT: " + resolved).isTrue();
        assertThat(resolved.unwrap()).isEqualTo(af.bytesA);
    }

    @Test
    void T2_tripwire_newDeployDoesNotRewriteADroppedChunk() {
        droppedChunkThenDeployOfAnotherCoordinateWithTheSameFirstChunk();

        assertThat(af.dht.union())
            .as("T2 TRIPWIRE (rc6 behaviour: deduplicateBlock credits the record and writes nothing). PR-2 flips it: delete this test, enable T2_real")
            .doesNotContainKey(blockKey(af.bytesA));
    }

    @Disabled("PR-2 (writeShared): enable when a new deploy writes a chunk whose record exists but whose block is gone")
    @Test
    void T2_real_newDeployChunkEqualToADroppedOneIsWrittenToTheSharedTier() {
        droppedChunkThenDeployOfAnotherCoordinateWithTheSameFirstChunk();

        assertThat(af.dht.union()).as("T2 dht.union() holds c after deploy B").containsKey(blockKey(af.bytesA));
    }
}
