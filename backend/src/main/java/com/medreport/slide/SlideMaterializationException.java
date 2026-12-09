package com.medreport.slide;

public class SlideMaterializationException extends RuntimeException {
    private final String code;

    public SlideMaterializationException(String code, String message) {
        this(code, message, null);
    }

    public SlideMaterializationException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }

    public String persistedMessage() {
        return "MATERIALIZE/" + code + ": " + getMessage();
    }
}
