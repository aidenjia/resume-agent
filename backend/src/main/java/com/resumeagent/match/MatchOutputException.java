package com.resumeagent.match;

/** A fixed diagnostic that can be shown without exposing model output or resume text. */
public final class MatchOutputException extends IllegalArgumentException {

    public MatchOutputException(String message) {
        super(message);
    }
}
