package io.routelens.chat;

import com.fasterxml.jackson.databind.JsonNode;

/** One provider declaration can span many frames. Publish it only on stream exit. */
final class NativeUsage {
    private final Protocol protocol;
    private final Counter input = new Counter(), cached = new Counter(), creation = new Counter();
    private final Counter output = new Counter(), reasoning = new Counter(), total = new Counter();
    private boolean seen, invalid, outputUpdated, malformed;

    NativeUsage(Protocol protocol) { this.protocol = protocol; }

    private final class Counter {
        Long value;
        boolean rejected;

        void accept(JsonNode node, String name) {
            if (!node.has(name) || rejected) return;
            Long next = ChatResponse.count(node.get(name));
            if (next == null || value != null && (this == output ? next < value : !next.equals(value))) {
                rejected = invalid = true;
                return;
            }
            value = next;
        }

        Long trusted() { return rejected ? null : value; }
    }

    void update(JsonNode u, boolean initial) {
        if (u.isMissingNode() || u.isNull()) return;
        seen = true;
        if (!u.isObject()) malformed = invalid = true;
        input.accept(u,"input_tokens");
        output.accept(u,"output_tokens");
        if (!initial && u.has("output_tokens")) outputUpdated = true;
        if (protocol == Protocol.MESSAGES) {
            creation.accept(u,"cache_creation_input_tokens");
            cached.accept(u,"cache_read_input_tokens");
        } else {
            if (u.hasNonNull("input_tokens_details") && !u.get("input_tokens_details").isObject()
                    || u.hasNonNull("output_tokens_details") && !u.get("output_tokens_details").isObject())
                invalid = true;
            total.accept(u,"total_tokens");
            cached.accept(u.path("input_tokens_details"),"cached_tokens");
            reasoning.accept(u.path("output_tokens_details"),"reasoning_tokens");
        }
    }

    private Long prompt() {
        Long n = input.trusted(), c = cached.trusted(), w = creation.trusted();
        if (protocol == Protocol.RESPONSES) {
            if (n != null && c != null && c > n) invalid = true;
            return n;
        }
        if (n == null || c == null || w == null) return null;
        try { return Math.addExact(Math.addExact(n,c),w); }
        catch (ArithmeticException overflow) { invalid = true; return null; }
    }

    void publish(ObservationSession session, boolean complete) {
        Long p = prompt(), o = complete && outputUpdated ? output.trusted() : null;
        Long t = total.trusted(), r = reasoning.trusted();
        if (o != null && r != null && r > o) invalid = true;
        if (protocol == Protocol.RESPONSES && p != null && o != null && p > Long.MAX_VALUE-o) invalid = true;
        if (t != null && (p != null && p > t || o != null && (o > t || p != null && p != t-o)))
            invalid = true;
        boolean conflict=malformed || total.rejected || t!=null && (p!=null && p>t ||
                o!=null && (o>t || p!=null && p!=t-o));
        if (complete && !conflict) {
            Long c=cached.trusted();
            session.declare(cached.rejected || c!=null && p!=null && c>p ? null : p,
                    reasoning.rejected || r!=null && o!=null && r>o ? null : o);
        }
        session.evidence(new Measurement.Evidence(protocol,input.trusted(),cached.trusted(),
                creation.trusted(),output.value,o != null));
        if (seen) session.usage(new ProtocolEvent.Usage(p,o,t,r,invalid,false));
    }
}
