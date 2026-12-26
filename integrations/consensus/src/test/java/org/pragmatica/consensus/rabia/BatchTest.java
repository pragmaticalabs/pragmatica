/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.StateMachine.Batch;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BatchTest {

    record TestCommand(String value) implements Command {}

    /// Has no codec in [#SERIALIZER].
    record UnknownCommand() implements Command {}

    private static final org.pragmatica.serialization.SliceCodec SERIALIZER =
        TestSerializers.stringCommandSerializer(TestCommand.class, TestCommand::value, TestCommand::new);

    @Test
    void batch_creates_batch_with_commands() {
        var commands = List.of(new TestCommand("a"), new TestCommand("b"));

        var batch = Batch.create(SERIALIZER, commands);

        assertThat(batch.commands()).hasSize(2);
        assertThat(batch.id().id()).startsWith("batch-");
        assertThat(batch.correlationIds().getFirst().id()).startsWith("xref-");
        assertThat(batch.isNotEmpty()).isTrue();
    }

    @Test
    void emptyBatch_creates_empty_batch() {
        var batch = Batch.<TestCommand>emptyBatch();

        assertThat(batch.commands()).isEmpty();
        assertThat(batch.id().id()).isEqualTo("empty");
        assertThat(batch.isNotEmpty()).isFalse();
    }

    @Test
    void batches_are_comparable_by_timestamp() {
        var batch1 = Batch.create(SERIALIZER, List.of(new TestCommand("a")));
        var batch2 = Batch.create(SERIALIZER, List.of(new TestCommand("b")));

        // batch2 created after batch1, so batch1 < batch2
        assertThat(batch1.compareTo(batch2)).isLessThanOrEqualTo(0);
    }

    @Test
    void batch_hashCode_uses_id() {
        var commands = List.of(new TestCommand("a"));
        var batch = Batch.create(SERIALIZER, commands);

        assertThat(batch.hashCode()).isEqualTo(batch.id().hashCode());
    }

    @Test
    void create_idIsTheSubmissionIdAndAShortHashOfTheCommands() {
        var submissionId = CorrelationId.randomCorrelationId();
        var batch = Batch.create(SERIALIZER, submissionId, List.of(new TestCommand("a")));

        assertThat(batch.id().id()).matches("batch-" + submissionId.id() + "-[0-9a-f]{16}");
    }

    /// Many submissions share a millisecond here, so a merely time-stamped id would not be enough.
    @Test
    void create_idsSortInSubmissionOrder_whateverTheCommands() {
        var ids = IntStream.range(0, 1_000)
                           .mapToObj(index -> Batch.create(SERIALIZER, List.of(new TestCommand("value-" + index))).id())
                           .toList();

        assertThat(ids).isSorted().doesNotHaveDuplicates();
    }

    /// Two requests with equal commands are two submissions: sharing an id would complete the later one with a slot
    /// decided before it was submitted (#4333).
    @Test
    void create_sameCommandsSubmittedTwice_yieldDifferentIds() {
        var commands = List.of(new TestCommand("a"), new TestCommand("b"));

        assertThat(Batch.create(SERIALIZER, commands).id()).isNotEqualTo(Batch.create(SERIALIZER, commands).id());
    }

    @Test
    void create_sameSubmissionIdAndCommands_yieldsSameId_acrossIndependentSerializers() {
        var serializerA = TestSerializers.stringCommandSerializer(TestCommand.class, TestCommand::value, TestCommand::new);
        var serializerB = TestSerializers.stringCommandSerializer(TestCommand.class, TestCommand::value, TestCommand::new);
        var commands = List.of(new TestCommand("a"), new TestCommand("b"));
        var submissionId = CorrelationId.randomCorrelationId();

        var batchA = Batch.create(serializerA, submissionId, commands);
        var batchB = Batch.create(serializerB, submissionId, commands);

        assertThat(batchA.id()).isEqualTo(batchB.id());
        assertThat(batchA.correlationIds()).containsExactly(submissionId);
    }

    @Test
    void create_sameSubmissionIdWithChangedCommands_yieldsDifferentIds() {
        var submissionId = CorrelationId.randomCorrelationId();

        var idA = Batch.create(SERIALIZER, submissionId, List.of(new TestCommand("a"))).id();
        var idB = Batch.create(SERIALIZER, submissionId, List.of(new TestCommand("b"))).id();

        assertThat(idA).isNotEqualTo(idB);
    }

    /// A queued batch that cannot be encoded would be proposed forever, so `create` refuses it.
    @Test
    void create_unencodableCommand_isRefused() {
        var commands = List.of(new UnknownCommand());

        assertThatThrownBy(() -> Batch.create(SERIALIZER, commands)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void create_differentCommands_yieldDifferentIds() {
        var idA = Batch.create(SERIALIZER, List.of(new TestCommand("a"))).id();
        var idB = Batch.create(SERIALIZER, List.of(new TestCommand("b"))).id();

        assertThat(idA).isNotEqualTo(idB);
    }
}
