package io.routelens.chat;

interface ProtocolObserver<T> {
    void observe(ProtocolEvent event);
    T snapshot();
}
