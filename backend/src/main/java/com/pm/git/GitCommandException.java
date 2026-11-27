package com.pm.git;

/** A git CLI invocation that failed; {@link #fullOutput} keeps everything git printed. */
class GitCommandException extends Exception {
    final String fullOutput;
    GitCommandException(String message, String fullOutput) {
        super(message);
        this.fullOutput = fullOutput;
    }
}
