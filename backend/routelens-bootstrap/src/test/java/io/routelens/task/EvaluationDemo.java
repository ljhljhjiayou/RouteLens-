package io.routelens.task;

import io.routelens.chat.DemoRelay;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;

import java.nio.file.*;
import java.util.concurrent.TimeUnit;

/** Explicit launch only. Never included in a normal test run or the application JAR. */
@EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
public class EvaluationDemo {
    @TestConfiguration(proxyBeanMethods=false)
    @EnableAutoConfiguration(exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration.class)
    @Import({TaskConfiguration.class,ProgressEndpoint.class,EvaluationEndpoint.class,WorkbenchPages.class})
    static class Server {}

    @Test void run(@TempDir Path directory) throws Exception {
        var stop=Path.of("target","stop-demo");
        if (Files.exists(stop)) throw new IllegalStateException("Remove previous target/stop-demo before launching");
        try (var relay=new DemoRelay(directory);
             var client=relay.client();
             var app=new SpringApplicationBuilder(Server.class)
                     .initializers(ctx -> {
                         ctx.getBeanFactory().registerSingleton("chatAccess",client);
                         ctx.getBeanFactory().registerSingleton("fixture",(EvaluationEndpoint.Fixture)relay::target);
                     })
                     .run("--server.address=127.0.0.1","--server.port=18084","--rl.tasks.enabled=true",
                             "--rl.progress.enabled=true","--rl.evaluation.enabled=true")) {
            System.out.println("DEMO READY 127.0.0.1:18084 - open /evaluate/demo on the frontend");
            long deadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(30);
            while (!Files.exists(stop) && System.nanoTime()<deadline) Thread.sleep(500);
            Files.deleteIfExists(stop);
        }
    }
}
