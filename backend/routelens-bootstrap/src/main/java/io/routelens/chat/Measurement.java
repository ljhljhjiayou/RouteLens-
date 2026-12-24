package io.routelens.chat;

/** Monotonic offsets from the first request write. Contains no provider text. */
public record Measurement(int version, Long firstByteNs, Long firstTextNs, Long lastTextNs, Long endNs,
                          int characters, int firstCharacters, int batches,
                          Double charactersPerSecond, String characterReason,
                          Long completionTokens, Long reasoningTokens, boolean nonText, boolean conflict,
                          Double estimatedTokensPerSecond, String tokenReason, String tokenSource,
                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                          Evidence evidence) {
    /** Null extension denotes the original Chat format. No provider strings. */
    public record Evidence(Protocol protocol, Long input, Long cached, Long cacheCreation,
                           Long observedOutput, boolean finalOutput) {
        public static Evidence initial(Protocol protocol) {
            return protocol == Protocol.CHAT ? null : new Evidence(protocol,null,null,null,null,false);
        }
    }

    public Measurement(int version, Long firstByteNs, Long firstTextNs, Long lastTextNs, Long endNs,
                       int characters, int firstCharacters, int batches, Double charactersPerSecond,
                       String characterReason, Long completionTokens, Long reasoningTokens, boolean nonText,
                       boolean conflict, Double estimatedTokensPerSecond, String tokenReason, String tokenSource) {
        this(version,firstByteNs,firstTextNs,lastTextNs,endNs,characters,firstCharacters,batches,
                charactersPerSecond,characterReason,completionTokens,reasoningTokens,nonText,conflict,
                estimatedTokensPerSecond,tokenReason,tokenSource,null);
    }

    public Measurement withEvidence(Evidence value) {
        if (value == null) return this;
        return new Measurement(version,firstByteNs,firstTextNs,lastTextNs,endNs,characters,firstCharacters,batches,
                charactersPerSecond,characterReason,completionTokens,reasoningTokens,nonText,conflict,
                estimatedTokensPerSecond,tokenReason,tokenSource,value);
    }

    public static Measurement missing(String reason) {
        return new Measurement(1,null,null,null,null,0,0,0,null,reason,null,null,false,false,null,reason,null);
    }
}
