package io.routelens.chat;

public enum Protocol {
    CHAT("/chat/completions","chat.completions","Authorization"),
    RESPONSES("/responses","responses","Authorization"),
    MESSAGES("/messages","messages","x-api-key");

    final String path, id, credentialHeader;

    Protocol(String path,String id,String credentialHeader) {
        this.path = path;
        this.id = id;
        this.credentialHeader = credentialHeader;
    }

    public String planId(boolean stream) { return stream ? id + ".stream.v1" : id; }
}
