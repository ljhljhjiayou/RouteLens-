import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.FilterExpressionType;

public final class MessageProbe {
    private static final String TOPIC = "RL_CHECK";
    public static void main(String[] args) {
        String phase = "connect";
        try {
            String run = args[0];
            if (!run.matches("[a-f0-9]{32}")) throw new IllegalArgumentException();
            var api = ClientServiceProvider.loadService();
            var config = ClientConfiguration.newBuilder().setEndpoints("broker:8081")
                    .enableSsl(false).setRequestTimeout(Duration.ofSeconds(4)).build();
            var all = new FilterExpression("*", FilterExpressionType.TAG);
            try (var consumer = api.newSimpleConsumerBuilder().setClientConfiguration(config)
                         .setConsumerGroup("RL_CHECK_GROUP").setAwaitDuration(Duration.ofSeconds(2))
                         .setSubscriptionExpressions(Map.of(TOPIC, all)).build();
                 var producer = api.newProducerBuilder().setClientConfiguration(config).setTopics(TOPIC).build()) {
                phase = "send";
                String payload = run + ":1";
                var message = api.newMessageBuilder().setTopic(TOPIC)
                        .setBody(payload.getBytes(StandardCharsets.UTF_8)).build();
                var id = producer.send(message).getMessageId();
                System.out.println("SENT " + run + " " + id);
                phase = "consume";
                long end = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                int stale = 0, matches = 0;
                while (System.nanoTime() < end && matches == 0) {
                    if (args.length > 1 && args[1].equals("pause")) {
                        Thread.sleep(250);
                        continue;
                    }
                    for (var item : consumer.receive(16, Duration.ofSeconds(15))) {
                        String body = StandardCharsets.UTF_8.decode(item.getBody()).toString();
                        if (body.startsWith(run + ":") || id.equals(item.getMessageId())) {
                            if (!payload.equals(body)) throw new IllegalStateException();
                            matches++;
                        } else {
                            stale++;
                        }
                        phase = "ack";
                        consumer.ack(item);
                        phase = "consume";
                    }
                }
                if (matches == 0) throw new IllegalStateException();
                System.out.printf("ACK %s version=1 stale=%d duplicates=%d%n", run, stale, matches - 1);
            }
        } catch (Exception failure) {
            System.err.println("FAILED " + phase + " " + failure.getClass().getSimpleName());
            System.exit(1);
        }
    }
}
