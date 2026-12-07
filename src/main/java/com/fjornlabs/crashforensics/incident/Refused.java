package com.fjornlabs.crashforensics.incident;

/**
 * A request the store or service will not do. The message is written for the person who asked and is safe to show.
 */
public final class Refused extends RuntimeException {
    public Refused(String message) {
        super(message, null, false, false);
    }
}
