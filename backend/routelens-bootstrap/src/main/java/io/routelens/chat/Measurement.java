package io.routelens.chat;

/** Monotonic offsets from the first request write. Contains no provider text. */
public record Measurement(int version, Long firstByteNs, Long firstTextNs, Long lastTextNs, Long endNs,
                          int characters, int firstCharacters, int batches,
                          Double charactersPerSecond, String characterReason,
                          Long completionTokens, Long reasoningTokens, boolean nonText, boolean conflict,
                          Double estimatedTokensPerSecond, String tokenReason, String tokenSource) {
    public static Measurement missing(String reason) {
        return new Measurement(1,null,null,null,null,0,0,0,null,reason,null,null,false,false,null,reason,null);
    }
}
