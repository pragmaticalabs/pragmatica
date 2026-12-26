package org.pragmatica.kafka;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.testing.PollUntil;
import org.pragmatica.testing.RequiresDocker;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.kafka.KafkaContainer;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// Real broker (Testcontainers, Apache Kafka image): the bridge against the thing it wraps.
@RequiresDocker
class KafkaBridgeBrokerTest {
    private static final String IMAGE = "apache/kafka:4.1.0";
    private static final int RECORDS_PER_PARTITION = 50;
    private static KafkaContainer broker;
    private static KafkaConfig config;

    @BeforeAll
    static void startBroker() {
        // #3257: CI start failures (exit 126, missed RUNNING line) are rare and load-dependent; retry the start and give it CI-sized room.
        broker = new KafkaContainer(IMAGE).withStartupAttempts(3).withStartupTimeout(Duration.ofMinutes(3));
        broker.start();
        config = KafkaConfig.kafkaConfig(broker.getBootstrapServers().replace("PLAINTEXT://", ""),
                                         "bridge-test")
                            .unwrap();
    }

    @AfterAll
    static void stopBroker() {
        broker.stop();
    }

    private static String newTopic(int partitions) {
        var topic = "t-" + UUID.randomUUID();
        var admin = KafkaAdmin.kafkaAdmin(config).unwrap();

        admin.createTopic(topic, partitions, (short) 1).await().onFailure(c -> fail(c.message()));
        admin.close().await();

        return topic;
    }

    private static OutboundRecord record(String topic, int partition, String value) {
        return OutboundRecord.outboundRecord(topic,
                                             Option.some(partition),
                                             Option.none(),
                                             value.getBytes())
                             .unwrap();
    }

    /// Waits for every send and reports all the failed ones with their causes (#4690).
    private static void assertAllSent(List<Promise<SendReceipt>> sends) {
        var failures = IntStream.range(0, sends.size())
                                .mapToObj(i -> sendFailure(i, sends.get(i)))
                                .flatMap(Option::stream)
                                .toList();

        assertThat(failures).as("failed sends of %d", sends.size()).isEmpty();
    }

    /// Waits for the send before the caller issues the next one; [#assertAllSent] reports its outcome.
    private static Promise<SendReceipt> settled(Promise<SendReceipt> send) {
        send.await();
        return send;
    }

    private static Option<String> sendFailure(int index, Promise<SendReceipt> send) {
        return send.await()
                   .fold(cause -> Option.some("send " + index + ": " + withOrigin(cause)), _ -> Option.none());
    }

    /// The bridge's message names the class of failure only; the broker's or client's reason is in the source.
    private static String withOrigin(Cause cause) {
        return cause.message() + cause.source().map(origin -> ": " + origin.message()).or("");
    }

    private static List<InboundRecord> pollUntil(KafkaConsumerClient consumer, int expected) {
        var all = new ArrayList<InboundRecord>();
        var deadline = System.nanoTime() + 30_000_000_000L;

        while (all.size() < expected && System.nanoTime() < deadline) {
            all.addAll(consumer.poll(timeSpan(500).millis()).await().unwrap());
        }

        return all;
    }

    /// Sends one partition's records while the broker cannot answer, and lets it answer only when several of their batches
    /// are in flight. Without that the order across batches was not tested, and the test says so.
    private static void sendWithBatchesInFlight(Producer<byte[], byte[]> kafka,
                                                KafkaProducerClient producer,
                                                String topic,
                                                int partition) {
        try {
            broker.getDockerClient().pauseContainerCmd(broker.getContainerId()).exec();
            var sends = IntStream.range(0, RECORDS_PER_PARTITION)
                                 .mapToObj(i -> producer.send(record(topic, partition, "p" + partition + "-" + i)))
                                 .toList();

            // One of the requests in flight may be a metadata request, so three of them mean at least two batches.
            PollUntil.pollUntil(() -> requestsInFlight(kafka), count -> count >= 3, Duration.ofSeconds(10))
                     .assertMet("order not tested: fewer than two batches of partition " + partition + " in flight");
            unpauseIfPaused();
            assertAllSent(sends);
        } finally {
            unpauseIfPaused();
        }
    }

    private static int requestsInFlight(Producer<byte[], byte[]> kafka) {
        return kafka.metrics()
                    .entrySet()
                    .stream()
                    .filter(metric -> metric.getKey().group().equals("producer-metrics"))
                    .filter(metric -> metric.getKey().name().equals("requests-in-flight"))
                    .mapToInt(metric -> ((Number) metric.getValue().metricValue()).intValue())
                    .sum();
    }

    @Test
    void produceThenFetch_preservesPerPartitionOrder() {
        var topic = newTopic(3);
        // No batching, so every record is a batch of its own and a partition has as many batches in flight as the client allows.
        var properties = config.producerProperties();

        properties.put("batch.size", 0);
        var kafka = new KafkaProducer<byte[], byte[]>(properties);
        var producer = KafkaProducerClient.kafkaProducerClient(kafka, config);

        // One awaited record per partition first. On a partition that was just created, the broker can reject the first of
        // several batches in flight while its leader is not ready and accept a later one; the retry of the rejected batch
        // is then out of order until the delivery timeout (KAFKA-15591; the producer's javadoc names the limit).
        assertAllSent(IntStream.range(0, 3)
                               .mapToObj(p -> settled(producer.send(record(topic, p, "warm-" + p))))
                               .toList());
        // One partition at a time against a paused broker: every produce request in flight then holds a batch of it.
        for (var p = 0; p < 3; p++) {
            sendWithBatchesInFlight(kafka, producer, topic, p);
        }

        var partitions = List.of(Partition.partition(topic, 0).unwrap(),
                                 Partition.partition(topic, 1).unwrap(),
                                 Partition.partition(topic, 2).unwrap());
        var consumer = KafkaConsumerClient.kafkaConsumerClient(config, "g-" + topic).unwrap();

        consumer.assign(partitions).await();
        consumer.seekToBeginning(partitions).await();
        var fetched = pollUntil(consumer, 3 + 3 * RECORDS_PER_PARTITION);

        assertThat(fetched).hasSize(3 + 3 * RECORDS_PER_PARTITION);
        for (var p = 0; p < 3; p++) {
            var partition = p;
            var values = fetched.stream()
                                .filter(r -> r.partition()
                                              .partition() == partition)
                                .map(r -> new String(r.value()))
                                .toList();
            var expected = new ArrayList<String>();

            expected.add("warm-" + partition);
            for (var i = 0; i < RECORDS_PER_PARTITION; i++) {
                expected.add("p" + partition + "-" + i);
            }

            assertThat(values).containsExactlyElementsOf(expected);
        }

        consumer.close().await();
        producer.close().await();
    }

    @Test
    void commit_thenCommittedOffset_roundTripsThroughConsumerAndAdmin() {
        var topic = newTopic(1);
        var group = "g-" + topic;
        var partition = Partition.partition(topic, 0).unwrap();
        var consumer = KafkaConsumerClient.kafkaConsumerClient(config, group).unwrap();
        var admin = KafkaAdmin.kafkaAdmin(config).unwrap();

        consumer.assign(List.of(partition)).await();
        assertThat(consumer.committed(List.of(partition)).await().unwrap()).containsEntry(partition, Option.none());
        assertThat(consumer.commitSync(Map.of(partition, 7L)).await().isSuccess()).isTrue();
        assertThat(consumer.committed(List.of(partition)).await().unwrap()).containsEntry(partition, Option.some(7L));
        assertThat(admin.committedOffset(group, partition).await().unwrap()).isEqualTo(Option.some(7L));
        assertThat(admin.committedOffset("other-" + group, partition).await().unwrap()).isEqualTo(Option.none());
        consumer.close().await();
        admin.close().await();
    }

    @Test
    void offsetsAndLayout_reflectProducedRecords() {
        var topic = newTopic(2);
        var producer = KafkaProducerClient.kafkaProducerClient(config).unwrap();

        var sends = new ArrayList<Promise<SendReceipt>>();

        for (var i = 0; i < 4; i++) {
            sends.add(settled(producer.send(record(topic, 1, "v" + i))));
        }

        assertAllSent(sends);

        var p0 = Partition.partition(topic, 0).unwrap();
        var p1 = Partition.partition(topic, 1).unwrap();
        var consumer = KafkaConsumerClient.kafkaConsumerClient(config, "g-" + topic).unwrap();
        var admin = KafkaAdmin.kafkaAdmin(config).unwrap();

        assertThat(consumer.beginningOffsets(List.of(p0, p1)).await().unwrap()).containsEntry(p0, 0L)
                  .containsEntry(p1, 0L);
        assertThat(consumer.endOffsets(List.of(p0, p1)).await().unwrap()).containsEntry(p0, 0L).containsEntry(p1, 4L);
        var layout = admin.describeTopic(topic).await().unwrap();

        assertThat(layout.partitions()).hasSize(2);
        assertThat(layout.partitions().getFirst().leader()).isGreaterThanOrEqualTo(0);
        consumer.close().await();
        admin.close().await();
        producer.close().await();
    }

    @Test
    void seek_positionsTheNextPoll() {
        var topic = newTopic(1);
        var producer = KafkaProducerClient.kafkaProducerClient(config).unwrap();

        var sends = new ArrayList<Promise<SendReceipt>>();

        for (var i = 0; i < 5; i++) {
            sends.add(settled(producer.send(record(topic, 0, "v" + i))));
        }

        assertAllSent(sends);

        var partition = Partition.partition(topic, 0).unwrap();
        var consumer = KafkaConsumerClient.kafkaConsumerClient(config, "g-" + topic).unwrap();

        consumer.assign(List.of(partition)).await();
        consumer.seek(partition, 3).await();
        var fetched = pollUntil(consumer, 2);

        assertThat(fetched).extracting(InboundRecord::offset).containsExactly(3L, 4L);
        consumer.close().await();
        producer.close().await();
    }

    @Test
    void close_whilePolling_endsThePollAndFinishesWithinBound() {
        var topic = newTopic(1);
        var partition = Partition.partition(topic, 0).unwrap();
        var consumer = KafkaConsumerClient.kafkaConsumerClient(config, "g-" + topic).unwrap();

        consumer.assign(List.of(partition)).await();
        var polling = consumer.poll(timeSpan(60).seconds());
        var started = System.nanoTime();
        var closed = consumer.close().await(timeSpan(30).seconds());

        assertThat(closed.isSuccess()).isTrue();
        assertThat(polling.await(timeSpan(30).seconds()).isFailure()).isTrue();
        assertThat((System.nanoTime() - started) / 1_000_000_000L).isLessThan(30);
        assertThat(consumer.close().await().isSuccess()).isTrue();
    }

    /// The client's own text for this case is what [KafkaError#fromSend] reads, so it is taken from the real client.
    @Test
    void send_toPartitionTheTopicDoesNotHave_isRetriableBecauseNothingWasSent() {
        var cfg = KafkaConfig.kafkaConfig(config.bootstrapServers(),
                                          KafkaSecurity.Plaintext.plaintext(),
                                          Acks.ALL,
                                          "partition-test",
                                          timeSpan(10).seconds(),
                                          timeSpan(30).seconds(),
                                          timeSpan(2).seconds(),
                                          timeSpan(3).seconds())
                             .unwrap();
        var topic = newTopic(1);
        var producer = KafkaProducerClient.kafkaProducerClient(cfg).unwrap();
        var outcome = producer.send(record(topic, 5, "nowhere")).await(timeSpan(30).seconds());

        producer.close().await();
        assertThat(outcome.<Cause> fold(c -> c, _ -> fail("must not succeed"))).isInstanceOf(KafkaError.Retriable.class);
    }

    /// Probes the shared broker until it answers a metadata-changing call, so a test that paused it leaves it serving.
    private static void awaitBrokerServing() {
        var deadline = System.nanoTime() + 60_000_000_000L;

        while (System.nanoTime() < deadline) {
            var admin = KafkaAdmin.kafkaAdmin(config).unwrap();
            var probe = admin.createTopic("ready-" + UUID.randomUUID(), 1, (short) 1).await(timeSpan(5).seconds());

            admin.close().await();
            if (probe.isSuccess()) {
                return;
            }
        }

        fail("shared broker not serving 60 s after unpause");
    }

    /// Pauses the SHARED broker (no second container to start, #3257); unpause plus a readiness wait run in `finally`,
    /// so the broker is never left paused or half-awake for the tests that follow.
    @Test
    void send_brokerPausedMidSend_neverReportsSuccess() {
        var cfg = KafkaConfig.kafkaConfig(config.bootstrapServers(),
                                          KafkaSecurity.Plaintext.plaintext(),
                                          Acks.ALL,
                                          "pause-test",
                                          timeSpan(2).seconds(),
                                          timeSpan(4).seconds(),
                                          timeSpan(3).seconds(),
                                          timeSpan(3).seconds())
                             .unwrap();
        var topic = newTopic(1);
        var producer = KafkaProducerClient.kafkaProducerClient(cfg).unwrap();

        try {
            assertThat(producer.send(record(topic, 0, "warm")).await().isSuccess()).isTrue();
            broker.getDockerClient().pauseContainerCmd(broker.getContainerId()).exec();
            var outcome = producer.send(record(topic, 0, "lost")).await(timeSpan(30).seconds());

            broker.getDockerClient().unpauseContainerCmd(broker.getContainerId()).exec();
            assertThat(outcome.isFailure()).isTrue();
            assertThat(outcome.<Cause> fold(c -> c, _ -> fail("must not succeed"))).isInstanceOfAny(KafkaError.OutcomeUnknown.class,
                                                                                                    KafkaError.Retriable.class);
        } finally {
            unpauseIfPaused();
            producer.close().await();
            awaitBrokerServing();
        }
    }

    private static void unpauseIfPaused() {
        var paused = broker.getDockerClient()
                           .inspectContainerCmd(broker.getContainerId())
                           .exec()
                           .getState()
                           .getPaused();

        if (Boolean.TRUE.equals(paused)) {
            broker.getDockerClient().unpauseContainerCmd(broker.getContainerId()).exec();
        }
    }
}
