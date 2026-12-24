package io.routelens.task;

import java.time.Duration;
import java.util.Map;
import java.util.function.Predicate;
import org.apache.rocketmq.client.apis.message.MessageView;
import java.util.function.Consumer;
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

    interface Delivery {
        boolean process(Predicate<String> execute);
        void ack() throws Exception;
    }

    Delivery pull() throws Exception {
        return pull(Duration.ofSeconds(60));
    }

    Delivery pull(Duration invisibility) throws Exception {
        return pull(invisibility,item -> {});
    }

    private Delivery pull(Duration invisibility, Consumer<MessageView> inspect) throws Exception {
        var batch = consumer.receive(1,invisibility);
        if (batch.isEmpty()) return null;
        var item = batch.getFirst();
        inspect.accept(item);
        return new Delivery() {
            public boolean process(Predicate<String> execute) {
                var buf = item.getBody();
                return handle(buf.remaining()==38 ? StandardCharsets.US_ASCII.decode(buf).toString() : "",execute);
            }
            public void ack() throws Exception { consumer.ack(item); }
        };
    }

    void receive(Predicate<String> execute) throws Exception {
        receive(execute, item -> {});
    }

    void receive(Predicate<String> execute, Consumer<MessageView> inspect) throws Exception {
        var delivery=pull(Duration.ofSeconds(60),inspect);
        if (delivery!=null && delivery.process(execute)) delivery.ack();
    }

    @Override public void close() throws java.io.IOException {
        try { consumer.close(); } finally { producer.close(); }
    }
}
