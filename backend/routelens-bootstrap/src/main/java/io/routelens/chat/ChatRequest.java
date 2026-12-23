package io.routelens.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public record ChatRequest(Scope scope, String model, String text, boolean stream) {
    public ChatRequest(Scope scope, String model, String text) {
        this(scope,model,text,false);
    }
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Scope(String owner, String task, String root) {
        public Scope {
            require(valid(owner) && valid(task) && valid(root) && root.length() <= 2048);
            URI uri;
            try {
                uri = URI.create(root);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid input");
            }
            String host = uri.getHost();
            String path = uri.getRawPath();
            int port = uri.getPort();
            require("https".equalsIgnoreCase(uri.getScheme()) && host != null && host.length() <= 253
                    && host.matches("[A-Za-z0-9.-]+\\.[A-Za-z][A-Za-z0-9-]*")
                    && uri.getRawAuthority().matches("[A-Za-z0-9.-]+(:[1-9][0-9]{0,4})?")
                    && port <= 65535 && uri.getRawQuery() == null && uri.getRawFragment() == null);
            host = host.toLowerCase(Locale.ROOT);
            for (String suffix : List.of(".local", ".internal", ".localhost", ".home.arpa", ".localdomain", ".lan"))
                require(!host.endsWith(suffix));
            path = path.replaceFirst("/$", "");
            require(!path.toLowerCase(Locale.ROOT).endsWith("/chat/completions"));
            if (!path.isEmpty()) {
                for (String segment : path.substring(1).split("/", -1))
                    require(segment.matches("[a-zA-Z0-9._~-]+") && !segment.equals(".") && !segment.equals(".."));
            }
            root = "https://" + host + (port < 0 || port == 443 ? "" : ":" + port) + path;
        }

        URI endpoint() { return URI.create(root + "/chat/completions"); }
        @Override public String toString() { return "Scope[private]"; }
    }

    public ChatRequest {
        require(scope != null && valid(model) && valid(text) && model.length() <= 65536 && text.length() <= 65536);
    }

    public void validateSize() { body(); }

    byte[] body() {
        try {
            var payload = new java.util.HashMap<String,Object>(Map.of("model", model, "stream", stream,
                    "messages", List.of(Map.of("role", "user", "content", text))));
            if (stream) payload.put("stream_options", Map.of("include_usage",true));
            byte[] data = JSON.writeValueAsBytes(payload);
            require(data.length <= 65536);
            return data;
        } catch (java.io.IOException invalid) {
            throw new IllegalArgumentException("Invalid input");
        }
    }

    static void validateKey(char[] key) {
        require(key != null && key.length > 0 && key.length <= 8192);
        for (char c : key) require(c >= 33 && c <= 126);
    }

    private static boolean valid(String s) { return s != null && !s.isBlank(); }
    static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException("Invalid input");
    }
    @Override public String toString() { return "ChatRequest[private]"; }
}
