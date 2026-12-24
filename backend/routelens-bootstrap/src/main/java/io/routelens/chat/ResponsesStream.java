package io.routelens.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.*;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.NativeStream.*;
import static io.routelens.chat.ProtocolEvent.Kind.*;

final class ResponsesStream implements NativeStream.Adapter {
    private final NativeStream stream;
    private String id;
    private final Map<Integer,Item> items = new HashMap<>();
    private final Set<String> ids = new HashSet<>();

    private static final class Item {
        final String id, type;
        final Map<Integer,String> parts = new HashMap<>();
        final Set<Integer> textDone = new HashSet<>();
        int nextPart;
        boolean closed;
        Item(JsonNode node) throws IOException {
            id = required(node,"id");
            type = required(node,"type");
            if (type.equals("message")) require("assistant".equals(node.path("role").textValue()));
        }
    }

    ResponsesStream(NativeStream stream) { this.stream = stream; }

    private Item item(JsonNode frame) throws IOException {
        Item item = items.get(index(frame,"output_index"));
        require(item != null && !item.closed);
        if (frame.has("item_id")) require(item.id.equals(required(frame,"item_id")));
        return item;
    }

    @Override public ChatResult.Reason accept(String type, JsonNode frame) throws IOException {
        var response = frame.path("response");
        if (frame.has("response_id"))
            require(required(frame,"response_id").equals(type.equals("response.created") ? required(response,"id") : id));
        if (response.has("id") && id != null) require(id.equals(required(response,"id")));
        switch (type) {
            case "response.created" -> {
                require(id == null);
                id = required(response,"id");
                stream.model(response);
            }
            case "response.in_progress" -> require(id != null);
            case "response.output_item.added" -> {
                require(id != null && index(frame,"output_index") == items.size());
                var added = new Item(frame.path("item"));
                require(ids.add(added.id));
                if (frame.has("item_id")) require(added.id.equals(required(frame,"item_id")));
                items.put(items.size(),added);
                if (!added.type.equals("message"))
                    stream.nonText(added.type.equals("reasoning") ? THINKING :
                            added.type.endsWith("_call") ? TOOL : OTHER);
            }
            case "response.content_part.added", "response.content_part.done",
                 "response.output_text.delta", "response.output_text.done",
                 "response.refusal.delta", "response.refusal.done" -> {
                Item item = item(frame);
                require(item.type.equals("message") && item.id.equals(required(frame,"item_id")));
                int i = index(frame,"content_index");
                if (type.equals("response.content_part.added")) {
                    require(i == item.nextPart++);
                    String kind = required(frame.path("part"),"type");
                    item.parts.put(i,kind);
                    if (!kind.equals("output_text")) stream.nonText(OTHER);
                } else if (type.equals("response.content_part.done")) {
                    require(required(frame.path("part"),"type").equals(item.parts.remove(i)));
                } else if (type.startsWith("response.refusal.")) {
                    require("refusal".equals(item.parts.get(i)));
                } else {
                    require("output_text".equals(item.parts.get(i)) && !item.textDone.contains(i));
                    if (type.endsWith(".delta")) stream.delta(frame.path("delta"));
                    else item.textDone.add(i);
                }
            }
            case "response.output_item.done" -> {
                Item item = item(frame);
                var snapshot = frame.path("item");
                require(item.parts.isEmpty() && item.id.equals(required(snapshot,"id"))
                        && item.type.equals(required(snapshot,"type")));
                if (item.type.equals("message") && snapshot.has("role"))
                    require("assistant".equals(required(snapshot,"role")));
                item.closed = true;
            }
            case "response.completed", "response.failed", "response.incomplete" -> {
                String status = type.substring("response.".length());
                require(id != null && id.equals(required(response,"id")) && status.equals(required(response,"status")));
                stream.model(response);
                stream.counts(response,false);
                if (status.equals("completed")) require(items.values().stream().allMatch(i -> i.closed));
                return stream.terminal(status,switch (status) {
                    case "completed" -> OK;
                    case "failed" -> RESPONSE_FAILED;
                    default -> RESPONSE_INCOMPLETE;
                });
            }
            default -> {
                if (type.startsWith("response.reasoning")) stream.nonText(THINKING);
                else if (type.contains("_call")) stream.nonText(TOOL);
                else if (type.startsWith("response.output_") || type.endsWith(".delta")) stream.nonText(OTHER);
            }
        }
        return null;
    }
}
