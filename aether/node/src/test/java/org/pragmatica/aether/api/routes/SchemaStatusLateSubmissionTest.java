// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.schema.AetherSchemaManager;
import org.pragmatica.aether.deployment.schema.AetherSchemaManager.SchemaResult;
import org.pragmatica.aether.deployment.schema.SchemaOrchestratorService;
import org.pragmatica.aether.deployment.schema.SchemaPolicy;
import org.pragmatica.aether.deployment.schema.SchemaRecordWrite;
import org.pragmatica.aether.resource.artifact.ArtifactStore;
import org.pragmatica.aether.resource.db.DatasourceConnectionProvider;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334: a schema status that arrives late is refused, and nothing of it is applied. A refusal says nothing about the migration: red when it
/// is recorded as FAILED, when it consumes an attempt, when it runs the scripts again, or when a newer record is written over.
class SchemaStatusLateSubmissionTest {
    private static final String DATASOURCE = "database.orders";
    private static final SchemaVersionKey KEY = SchemaVersionKey.schemaVersionKey(DATASOURCE);
    private static final String COORDS = "org.example:my-app:1.0.0";
    private static final String NEWER_COORDS = "org.example:my-app:2.0.0";
    private static final String BLUEPRINT_TOML = """
            id = "org.example:my-app:1.0.0"

            [[slices]]
            artifact = "org.example:order-service:1.0.0"
            """;
    private static final SchemaVersionValue REPUBLISHED = record(SchemaStatus.PENDING, NEWER_COORDS);

    private final LateSubmissions late = new LateSubmissions();
    /// Every schema status submitted, refused ones included.
    private final List<SchemaStatus> submitted = new CopyOnWriteArrayList<>();
    private final AetherSchemaManager manager = mock(AetherSchemaManager.class);
    private SchemaStatus lateStatus = SchemaStatus.UNKNOWN;
    private SchemaOrchestratorService orchestrator;

    @BeforeEach
    void setUp() throws IOException {
        seedLeader();
        when(manager.policy()).thenReturn(SchemaPolicy.schemaPolicy());
        when(manager.migrate(anyString(), anyList(), any(), anyString(), any()))
            .thenReturn(Promise.success(SchemaResult.schemaResult(1, 3, 1L)));
        when(manager.undo(anyString(), anyInt(), anyList(), any(), anyString(), any()))
            .thenReturn(Promise.success(SchemaResult.schemaResult(1, 2, 1L)));
        orchestrator = SchemaOrchestratorService.schemaOrchestratorService(cluster(),
                                                                           late.store,
                                                                           artifacts(),
                                                                           nothingLocal(),
                                                                           manager,
                                                                           connections(),
                                                                           LateSubmissions.SELF);
    }

    @AfterEach
    void tearDown() {
        orchestrator.stop();
    }

    @Test
    void aLateMigrating_overAnUnchangedRecord_isWrittenAgain_andTheMigrationCompletes() {
        seed(SchemaStatus.PENDING);
        lateStatus = SchemaStatus.MIGRATING;
        late.overtakenBy();

        migrate().onFailure(cause -> fail(cause.message()));

        assertThat(held().status()).isEqualTo(SchemaStatus.COMPLETED);
        assertThat(submitted).containsExactly(SchemaStatus.MIGRATING, SchemaStatus.MIGRATING, SchemaStatus.COMPLETED);
        verifyMigrations(1);
    }

    @Test
    void aMigratingThatIsAlwaysLate_leavesTheRecordPending_neverFailed_andRunsNoScript() {
        seed(SchemaStatus.PENDING);
        lateStatus = SchemaStatus.MIGRATING;
        late.alwaysOvertaken();

        assertThat(migrate().isFailure()).as("a status that was never recorded is not answered as a success").isTrue();

        assertThat(submitted).doesNotContain(SchemaStatus.FAILED);
        assertThat(held().status()).isEqualTo(SchemaStatus.PENDING);
        assertThat(held().attemptCount()).as("a refused write is not a failed attempt").isZero();
        verifyMigrations(0);
    }

    @Test
    void aCompletedOvertakenByARepublish_keepsTheRepublish() {
        seed(SchemaStatus.PENDING);
        lateStatus = SchemaStatus.COMPLETED;
        late.overtakenBy(put(REPUBLISHED));

        assertThat(migrate().isFailure()).as("the attempt's own outcome is not in the record").isTrue();

        assertThat(held()).as("the newer record is the one kept").isEqualTo(REPUBLISHED);
        assertThat(submitted).containsExactly(SchemaStatus.MIGRATING, SchemaStatus.COMPLETED);
    }

    @Test
    void aLateCompleted_overTheAttemptsOwnMigrating_isWrittenAgain_withoutRunningTheScriptsAgain() {
        seed(SchemaStatus.PENDING);
        lateStatus = SchemaStatus.COMPLETED;
        late.overtakenBy();

        migrate().onFailure(cause -> fail(cause.message()));

        assertThat(held().status()).isEqualTo(SchemaStatus.COMPLETED);
        verifyMigrations(1);
    }

    @Test
    void aCompletedThatIsAlwaysLate_returnsTheRecordToPending_neverFailed() {
        seed(SchemaStatus.PENDING);
        lateStatus = SchemaStatus.COMPLETED;
        late.alwaysOvertaken();

        assertThat(migrate().isFailure()).as("a status that was never recorded is not answered as a success").isTrue();

        assertThat(submitted).doesNotContain(SchemaStatus.FAILED);
        assertThat(held().status()).isEqualTo(SchemaStatus.PENDING);
        assertThat(held().attemptCount()).as("a refused write is not a failed attempt").isZero();
        verifyMigrations(1);
    }

    @Test
    void aLateUndoOutcome_overAnUnchangedRecord_isWrittenAgain_withoutUndoingTwice() {
        seed(SchemaStatus.COMPLETED);
        lateStatus = SchemaStatus.COMPLETED;
        late.overtakenBy();

        undo().onFailure(cause -> fail(cause.message()));

        assertThat(held().status()).isEqualTo(SchemaStatus.COMPLETED);
        assertThat(held().currentVersion()).as("the version the undo left behind").isEqualTo(2);
        verify(manager, times(1)).undo(anyString(), anyInt(), anyList(), any(), anyString(), any());
    }

    @Test
    void anUndoOutcomeOvertakenByARepublish_answersConflict_andKeepsTheRepublish() {
        seed(SchemaStatus.COMPLETED);
        lateStatus = SchemaStatus.COMPLETED;
        late.overtakenBy(put(REPUBLISHED));

        undo().onSuccess(_ -> fail("the undo outcome is not in the record"))
              .onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(HttpStatusAware.class,
                                                                          aware -> assertThat(aware.httpStatus()).isEqualTo(HttpStatus.CONFLICT)));

        assertThat(held()).as("the newer record is the one kept").isEqualTo(REPUBLISHED);
    }

    /// A retry of an unchanged PENDING record can build the very record it read (same millisecond); the dispatcher still needs the put.
    @Test
    void aWriteEqualToTheRecordItReplaces_isStillSubmitted() {
        seed(SchemaStatus.PENDING);
        var stored = held();

        SchemaRecordWrite.replace(late.store, cluster()::apply, List.of(stored), stored, "before PENDING is written")
                         .await(timeSpan(10).seconds())
                         .onFailure(cause -> fail(cause.message()));

        assertThat(submitted).containsExactly(SchemaStatus.PENDING);
    }

    private Result<Unit> migrate() {
        return orchestrator.migrateIfNeeded(DATASOURCE).await(timeSpan(10).seconds());
    }

    private Result<Unit> undo() {
        return orchestrator.undoTo(DATASOURCE, 2).await(timeSpan(10).seconds());
    }

    private void verifyMigrations(int count) {
        verify(manager, count == 0 ? never() : times(count)).migrate(anyString(), anyList(), any(), anyString(), any());
    }

    /// The orchestrator's record writes are leader transactions, admitted only under a committed leader.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void seedLeader() {
        late.commit((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(LateSubmissions.SELF, 1))));
    }

    private void seed(SchemaStatus status) {
        late.commit(List.of(put(record(status, COORDS))));
    }

    private SchemaVersionValue held() {
        return late.held(KEY, SchemaVersionValue.class);
    }

    private static KVCommand<AetherKey> put(SchemaVersionValue value) {
        return new KVCommand.Put<>(KEY, value);
    }

    private static SchemaVersionValue record(SchemaStatus status, String coords) {
        return SchemaVersionValue.schemaVersionValue(DATASOURCE,
                                                     3,
                                                     "V003__add_index.sql",
                                                     status,
                                                     coords,
                                                     BlueprintId.blueprintId(coords).unwrap());
    }

    @SuppressWarnings("unchecked")
    private ClusterNode<KVCommand<AetherKey>> cluster() {
        var cluster = (ClusterNode<KVCommand<AetherKey>>) mock(ClusterNode.class);

        when(cluster.<Object> apply(anyList())).thenAnswer(invocation -> submit(invocation.getArgument(0)));

        return cluster;
    }

    /// Only `lateStatus` can be overtaken; the migration lock and every other status are committed at once.
    private Promise<List<Object>> submit(List<KVCommand<AetherKey>> commands) {
        return writtenStatus(commands.getFirst()).onPresent(submitted::add)
                            .filter(status -> status == lateStatus)
                            .fold(() -> Promise.success(late.commit(commands)),
                                  _ -> late.apply(commands));
    }

    /// The status a schema record write carries; none for every other command.
    private static Option<SchemaStatus> writtenStatus(KVCommand<AetherKey> command) {
        if (!(command instanceof KVCommand.LeaderTransaction<?, ?> transaction)) {
            return Option.none();
        }

        return Option.from(transaction.mutations()
                                      .stream()
                                      .flatMap(mutation -> mutation.replacement().stream())
                                      .filter(SchemaVersionValue.class::isInstance)
                                      .map(value -> SchemaVersionValue.class.cast(value)
                                                                            .status())
                                      .findFirst());
    }

    private static ArtifactStore artifacts() throws IOException {
        var artifacts = mock(ArtifactStore.class);

        when(artifacts.resolve(any(Artifact.class))).thenReturn(Promise.success(blueprintJar()));

        return artifacts;
    }

    private static Repository nothingLocal() {
        return _ -> ((Repository.Absent) () -> "Artifact not present in local repository").promise();
    }

    private static DatasourceConnectionProvider connections() {
        var connections = mock(DatasourceConnectionProvider.class);

        when(connections.connector(anyString())).thenReturn(Promise.success(mock(SqlConnector.class)));
        when(connections.release(anyString())).thenReturn(Promise.unitPromise());

        return connections;
    }

    private static byte[] blueprintJar() throws IOException {
        var bytes = new ByteArrayOutputStream();

        try (var zip = new ZipOutputStream(bytes)) {
            writeEntry(zip, "META-INF/blueprint.toml", BLUEPRINT_TOML);
            writeEntry(zip, "schema/orders/V003__add_index.sql", "CREATE INDEX idx_orders ON orders(id);");
        }

        return bytes.toByteArray();
    }

    private static void writeEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
