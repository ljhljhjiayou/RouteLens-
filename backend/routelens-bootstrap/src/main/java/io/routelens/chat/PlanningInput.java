package io.routelens.chat;

import java.util.Locale;

public final class PlanningInput {
    private PlanningInput() {}

    public static boolean model(String id) {
        return id != null && !id.isBlank() && id.codePointCount(0,id.length()) <= 512
                && !Character.isSpaceChar(id.codePointAt(0)) && !Character.isSpaceChar(id.codePointBefore(id.length()))
                && id.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c)==Character.SURROGATE);
    }

    public static ChatRequest.Scope scope(String owner,String key,String root,Protocol protocol) {
        var scope = new ChatRequest.Scope(owner,key,root,protocol);
        String lower = scope.root().toLowerCase(Locale.ROOT);
        ChatRequest.require(!lower.endsWith("/models"));
        for (var p : Protocol.values()) ChatRequest.require(!lower.endsWith(p.path));
        return scope;
    }
}
