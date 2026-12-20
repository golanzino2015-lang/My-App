package com.mybrain.engine;

/** A problem the user can fix. The message is one clear sentence: what is wrong and what to do. */
public class UserError extends RuntimeException {
    public UserError(String message) { super(message); }
    public UserError(String message, Throwable cause) { super(message, cause); }
}
