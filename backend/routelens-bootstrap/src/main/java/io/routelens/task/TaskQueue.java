package io.routelens.task;

import java.time.Duration;
import java.util.Map;
import java.util.function.Predicate;
import java.nio.charset.StandardCharsets;
import org.apache.rocketmq.client.apis.*;
import org.apache.rocketmq.client.apis.consumer.*;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.slf4j.LoggerFactory;

final class TaskQueue implements AutoCloseable, TaskOutbox.Sender {
    static final String TOPIC = "RL_EVALUATION_TASK";
    private final ClientServiceProvider api = ClientServiceProvider.loadService();
    private final SimpleConsumer consumer;
    private final Producer producer;

    TaskQueue(int port) throws Exception {
        var config = ClientConfiguration.newBuilder().setEndpoints("127.0.0.1:" + port)
                .enableSsl(false).setRequestTimeout(Duration.ofSeconds(4)).build();
        consumer = api.newSimpleConsumerBuilder().setClientConfiguration(config)
                .setConsumerGroup(TOPIC + "_GROUP").setAwaitDuration(Duration.ofSeconds(2))
                .setSubscriptionExpressions(Map.of(TOPIC,new FilterExpression("*",FilterExpressionType.TAG))).build();
        try {
            producer = api.newProducerBuilder().setClientConfiguration(config).setTopics(TOPIC).build();
        } catch (Exception ex) {
            consumer.close();
            throw ex;
        }
    }

    @Override public void send(byte[] payload) throws Exception {
        producer.send(api.newMessageBuilder().setTopic(TOPIC).setBody(payload).build());
    }

    static boolean handle(String body, Predicate<String> execute) {
        if (body.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}:1"))
            return execute.test(body.substring(0,36));
        LoggerFactory.getLogger(TaskQueue.class).warn("task event rejected: invalid format or version");
        return true;
    }

    void receive(Predicate<String> execute) throws Exception {
        receive(execute, item -> {});
    }

    void receive(Predicate<String> execute, java.util.function.Consumer<org.apache.rocketmq.client.apis.message.MessageView> inspect) throws Exception {
        for (var item : consumer.receive(1,Duration.ofSeconds(60))) {
            inspect.accept(item);
            var buf = item.getBody();
            String body = buf.remaining() == 38 ? StandardCharsets.US_ASCII.decode(buf).toString() : "";
            if (handle(body,execute)) consumer.ack(item);
        }
    }

    @Override public void close() throws java.io.IOException {
        try { consumer.close(); } finally { producer.close(); }
    }
}
