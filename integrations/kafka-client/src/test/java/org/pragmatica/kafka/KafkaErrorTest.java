package org.pragmatica.kafka;

import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.DisconnectException;
import org.apache.kafka.common.errors.NotEnoughReplicasAfterAppendException;
import org.apache.kafka.common.errors.NotEnoughReplicasException;
import org.apache.kafka.common.errors.NotLeaderOrFollowerException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.kafka.common.errors.WakeupException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


class KafkaErrorTest {
    @Test
    void fromSend_metadataTimeout_isRetriable() {
        assertThat(KafkaError.fromSend(new TimeoutException("Failed to update metadata after 1000 ms."))).isInstanceOf(KafkaError.Retriable.class);
        assertThat(KafkaError.fromSend(new TimeoutException("Topic t not present in metadata after 1000 ms."))).isInstanceOf(KafkaError.Retriable.class);
        assertThat(KafkaError.fromSend(new TimeoutException("Partition 5 of topic t with partition count 1 is not present in metadata after 1000 ms."))).isInstanceOf(KafkaError.Retriable.class);
    }

    @Test
    void fromSend_topicTimeoutWithoutTheMetadataPhrase_isOutcomeUnknown() {
        assertThat(KafkaError.fromSend(new TimeoutException("Topic t expired after 3000 ms"))).isInstanceOf(KafkaError.OutcomeUnknown.class);
    }

    @Test
    void fromSend_deliveryTimeout_isOutcomeUnknown() {
        assertThat(KafkaError.fromSend(new TimeoutException("Expiring 1 record(s) for t-0: 3000 ms has passed since batch creation"))).isInstanceOf(KafkaError.OutcomeUnknown.class);
    }

    @Test
    void fromSend_brokerRejection_isOutcomeUnknownBecauseEarlierRetriesMayHaveAppended() {
        assertThat(KafkaError.fromSend(new NotEnoughReplicasException("isr"))).isInstanceOf(KafkaError.OutcomeUnknown.class);
        assertThat(KafkaError.fromSend(new NotLeaderOrFollowerException("leader"))).isInstanceOf(KafkaError.OutcomeUnknown.class);
        assertThat(KafkaError.fromSend(new UnknownTopicOrPartitionException("topic"))).isInstanceOf(KafkaError.OutcomeUnknown.class);
    }

    @Test
    void fromSendWhileClosing_closeInducedFailures_areClosed() {
        assertThat(KafkaError.fromSendWhileClosing(new IllegalStateException("Cannot perform operation after producer has been closed"))).isSameAs(KafkaError.General.CLOSED);
        assertThat(KafkaError.fromSendWhileClosing(new KafkaException("Producer closed while send in progress"))).isSameAs(KafkaError.General.CLOSED);
    }

    @Test
    void fromSendWhileClosing_otherFailures_classifyAsSend() {
        assertThat(KafkaError.fromSendWhileClosing(new AuthenticationException("bad"))).isInstanceOf(KafkaError.Fatal.class);
        assertThat(KafkaError.fromSendWhileClosing(new KafkaException("Producer is closed forcefully."))).isInstanceOf(KafkaError.OutcomeUnknown.class);
    }

    @Test
    void fromSend_otherRetriable_isOutcomeUnknown() {
        assertThat(KafkaError.fromSend(new DisconnectException("gone"))).isInstanceOf(KafkaError.OutcomeUnknown.class);
        assertThat(KafkaError.fromSend(new NotEnoughReplicasAfterAppendException("after"))).isInstanceOf(KafkaError.OutcomeUnknown.class);
    }

    @Test
    void fromSend_forcedClose_isOutcomeUnknown() {
        assertThat(KafkaError.fromSend(new KafkaException("Producer is closed forcefully."))).isInstanceOf(KafkaError.OutcomeUnknown.class);
    }

    @Test
    void fromSend_nonRetriable_isFatal() {
        assertThat(KafkaError.fromSend(new AuthenticationException("bad"))).isInstanceOf(KafkaError.Fatal.class);
        assertThat(KafkaError.fromSend(new RecordTooLargeException("big"))).isInstanceOf(KafkaError.Fatal.class);
        assertThat(KafkaError.fromSend(new KafkaException("other"))).isInstanceOf(KafkaError.Fatal.class);
        assertThat(KafkaError.fromSend(new IllegalStateException("not kafka"))).isInstanceOf(KafkaError.Fatal.class);
    }

    @Test
    void fromOperation_classifiesWakeupRetriableAndFatal() {
        assertThat(KafkaError.fromOperation(new WakeupException())).isSameAs(KafkaError.General.CLOSED);
        assertThat(KafkaError.fromOperation(new TimeoutException("t"))).isInstanceOf(KafkaError.Retriable.class);
        assertThat(KafkaError.fromOperation(new AuthenticationException("a"))).isInstanceOf(KafkaError.Fatal.class);
    }

    @Test
    void classification_flagsMatchTheContract() {
        var origin = new TimeoutException("t");
        var retriable = KafkaError.fromOperation(origin);
        var unknown = KafkaError.fromSend(new DisconnectException("d"));
        var fatal = KafkaError.fromSend(new AuthenticationException("a"));

        assertThat(retriable.isTransient()).isTrue();
        assertThat(retriable.isTerminal()).isFalse();
        assertThat(unknown.isTransient()).isFalse();
        assertThat(unknown.isTerminal()).isFalse();
        assertThat(fatal.isTransient()).isFalse();
        assertThat(fatal.isTerminal()).isTrue();
    }

    @Test
    void wrappedErrors_carryTheOriginatingFailure() {
        var cause = KafkaError.fromSend(new RecordTooLargeException("big"));

        assertThat(cause.source().isPresent()).isTrue();
        assertThat(cause.message()).doesNotContain("big");
    }

    @Test
    void message_retriable_namesTheClientClassWithoutItsText() {
        assertThat(KafkaError.fromOperation(new TimeoutException("secret-value")).message()).isEqualTo("Kafka operation failed, retriable: TimeoutException");
    }

    @Test
    void message_outcomeUnknown_namesTheClientClassWithoutItsText() {
        assertThat(KafkaError.fromSend(new DisconnectException("secret-value")).message()).isEqualTo("Kafka produce outcome unknown: DisconnectException");
    }

    @Test
    void message_fatal_namesTheClientClassWithoutItsText() {
        assertThat(KafkaError.fromSend(new AuthenticationException("secret-value")).message()).isEqualTo("Kafka operation failed, fatal: AuthenticationException");
    }

    @Test
    void message_wrappedFailure_namesTheInnermostCauseClassWithoutItsText() {
        var failure = new KafkaException("Failed to construct kafka producer",
                                         new KafkaException("secret-value", new ConfigException("secret-value")));

        assertThat(KafkaError.fromOperation(failure).message()).isEqualTo("Kafka operation failed, fatal: KafkaException, caused by ConfigException");
    }
}
