package io.routelens.chat;

/** In-process evidence only. Never attach wire text, exceptions or capabilities. */
sealed interface ProtocolEvent {
    record Started() implements ProtocolEvent {}
    record FirstByte(int batch, long elapsedNs) implements ProtocolEvent {}
    record VisibleText(int batch, long elapsedNs, int characters) implements ProtocolEvent {}
    enum Kind { THINKING, TOOL, OTHER }
    record NonText(Kind kind) implements ProtocolEvent {}
    record Usage(Long prompt, Long completion, Long total, Long reasoning,
                 boolean invalid, boolean nonText) implements ProtocolEvent {
        static final Usage MISSING = new Usage(null,null,null,null,false,false);
    }
    record FinishObserved() implements ProtocolEvent {}
    record Terminal(ChatResult.State state, ChatResult.Reason reason, long elapsedNs) implements ProtocolEvent {}
}
