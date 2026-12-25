package io.routelens.task;

import io.routelens.chat.PlanningRelay;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;

/** Explicit test launcher. Only synthetic credentials and loopback relays are accepted. */
@EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
public class PlanningLauncher {
    @TestConfiguration(proxyBeanMethods=false)
    @EnableAutoConfiguration(exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration.class)
    @Import({TaskConfiguration.class,ProgressEndpoint.class,EvaluationEndpoint.class,WorkbenchPages.class})
    static class Server {}

    @Test void run(@TempDir Path directory) throws Exception {
        var stop=Path.of("target","stop-planning");
        if (Files.exists(stop)) throw new IllegalStateException("Stale stop marker");
        try (var relay=new PlanningRelay(directory,19131,19132)) {
            if ("true".equals(System.getenv("RL_TEST_HOLD"))) {
                relay.textDelay=100;
                relay.postGate=()->{
                    long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                    while (Files.exists(Path.of("target","hold-planning")) && System.nanoTime()<end)
                        java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
                };
            }
            relay.chatScenario(System.getenv().getOrDefault("RL_TEST_CHAT","success"));
            relay.a.scenario(System.getenv().getOrDefault("RL_TEST_A","ok"));
            relay.b.scenario(System.getenv().getOrDefault("RL_TEST_B","missing"));
            try (var app=new SpringApplicationBuilder(Server.class)
                    .initializers(ctx -> {
                        ctx.getBeanFactory().registerSingleton("chatAccess",relay.chat);
                        ctx.getBeanFactory().registerSingleton("modelDirectory",relay.directory);
                    })
                    .run("--server.address=127.0.0.1","--server.port=18083","--rl.tasks.enabled=true",
                            "--rl.progress.enabled=true","--rl.evaluation.enabled=true")) {
                System.out.println("PLANNING READY (模拟验收，仅限合成凭据)");
                long deadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(30);
                while (!Files.exists(stop) && System.nanoTime()<deadline) Thread.sleep(500);
                Files.deleteIfExists(stop);
            }
        }
    }
}
