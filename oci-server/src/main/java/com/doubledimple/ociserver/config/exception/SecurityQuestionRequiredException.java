package com.doubledimple.ociserver.config.exception;

public class SecurityQuestionRequiredException extends RuntimeException {
    private final String question;
    private final int remainingAttempts;
    private final int maxAttempts;

    public SecurityQuestionRequiredException(String message, String question, int remainingAttempts, int maxAttempts) {
        super(message);
        this.question = question == null ? "" : question;
        this.remainingAttempts = Math.max(0, remainingAttempts);
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    public String getQuestion() {
        return question;
    }

    public int getRemainingAttempts() {
        return remainingAttempts;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }
}
