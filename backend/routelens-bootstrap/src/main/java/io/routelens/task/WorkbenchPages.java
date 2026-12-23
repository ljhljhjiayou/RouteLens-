package io.routelens.task;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.nio.file.*;

@RestController
@Conditional(EvaluationEndpoint.Enabled.class)
@ConditionalOnProperty(name="RL_EVALUATION_DIST")
final class WorkbenchPages {
    private final Path dist;

    WorkbenchPages(Environment env) throws IOException {
        dist=Path.of(TaskConfiguration.required(env,"RL_EVALUATION_DIST")).toRealPath();
        if (!valid(dist.resolve("index.html")) || !Files.isDirectory(dist.resolve("assets")))
            throw new IOException("Build the evaluation frontend first");
    }

    private boolean valid(Path file) throws IOException {
        return Files.isRegularFile(file) && file.toRealPath().startsWith(dist);
    }

    @GetMapping(value={"/","/admin","/evaluate"},produces="text/html")
    ResponseEntity<byte[]> index() throws IOException {
        Path file=dist.resolve("index.html");
        if (!valid(file)) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().header("Content-Security-Policy",
                "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
                .cacheControl(CacheControl.noStore()).body(Files.readAllBytes(file));
    }

    @GetMapping("/assets/{name}")
    ResponseEntity<byte[]> asset(@PathVariable("name") String name) throws IOException {
        if (!name.matches("[a-zA-Z0-9_-]+[.](css|js|svg|png|woff2)")) return ResponseEntity.notFound().build();
        Path file=dist.resolve("assets").resolve(name);
        if (!valid(file)) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaTypeFactory.getMediaType(name)
                .orElse(MediaType.APPLICATION_OCTET_STREAM)).body(Files.readAllBytes(file));
    }
}
