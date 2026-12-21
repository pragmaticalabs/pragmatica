package org.pragmatica.aether.resource.artifact;

import org.junit.jupiter.api.Test;
import org.assertj.core.api.SoftAssertions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.resource.artifact.ArtifactTestFixture.artifactTestFixture;

/// Design 420, rows T5 (identity readers) and T6b (archive dating without the `files` key).
///
/// D7 (U2 artifact pointers) flipped both rows: identity and archive dating read the committed pointers and the manifests they
/// name, never a DHT `meta` or `files` key, so dropping those keys changes nothing.
class ArtifactIdentityTest {
    private final ArtifactTestFixture af = artifactTestFixture();

    private void deployedThenMetaKeyDroppedThenRetentionElapsed() {
        af.deployOk(af.store1, af.v1, af.bytesA).unwrap();
        af.dropKeys("/meta");
        assertThat(af.keyHeld("/meta")).as("PRECONDITION meta key dropped").isFalse();
        af.advanceDays(8);
    }

    private void deployedThenFilesKeyDroppedThenRetentionElapsed() {
        af.deployOk(af.store1, af.v1, af.bytesA).unwrap();
        af.dropKeys("/files");
        assertThat(af.keyHeld("/files")).as("PRECONDITION files key dropped").isFalse();
        af.advanceDays(8);
    }

    @Test
    void T5_real_identityReadersReadTheIndexNotTheMetaKey() {
        deployedThenMetaKeyDroppedThenRetentionElapsed();
        var soft = new SoftAssertions();
        var resolved = af.store2.resolve(af.v1).await();

        soft.assertThat(resolved.isSuccess()).as("T5 resolve: " + resolved).isTrue();
        soft.assertThat(af.store2.exists(af.v1).await().unwrap()).as("T5 exists").isTrue();
        soft.assertThat(af.store2.metadata(af.v1).await().unwrap().isPresent()).as("T5 metadata present").isTrue();

        var archived = af.store2.archive(af.v1).await();

        soft.assertThat(archived.isSuccess()).as("T5 archive: " + archived).isTrue();
        soft.assertAll();
    }

    @Test
    void T6b_real_archiveDatesWithoutTheFilesKey() {
        deployedThenFilesKeyDroppedThenRetentionElapsed();

        var archived = af.store1.archive(af.v1).await();

        assertThat(archived.isSuccess()).as("T6b archive after retention with files key absent: " + archived).isTrue();
    }
}
