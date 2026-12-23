package io.routelens.task;

import io.routelens.chat.ChatRequest;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import static java.nio.charset.StandardCharsets.UTF_8;

public record TaskPlan(String owner, UUID key, String root, String model, String text, int version, int limit, boolean stream) {
    public TaskPlan(String owner, UUID key, String root, String model, String text, int version, int limit) {
        this(owner,key,root,model,text,version,limit,false);
    }
    public TaskPlan(String owner, UUID key, String root, String model, String text) {
        this(owner, key, root, model, text, 1, 1);
    }

    public TaskPlan {
        if (owner == null || !owner.matches("(user|guest):[a-zA-Z0-9_-]{1,128}") || key == null
                || version < 1 || limit < 0 || limit > 1) throw new IllegalArgumentException("Invalid plan");
        var scope = new ChatRequest.Scope(owner, key.toString(), root);
        root = scope.root();
        new ChatRequest(scope, model, text, stream).validateSize();
    }

    ChatRequest request(String task) {
        return new ChatRequest(new ChatRequest.Scope(owner, task, root), model, text, stream);
    }

    String digest() {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String field : new String[]{root, stream ? "chat.completions.stream.v1" : "chat.completions", model, text, "" + limit, "" + version}) {
                if (!UTF_8.newEncoder().canEncode(field)) throw new IllegalArgumentException("Invalid plan");
                byte[] bytes = field.getBytes(UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Digest unavailable");
        }
    }

    @Override public String toString() { return "TaskPlan[private]"; }
}
