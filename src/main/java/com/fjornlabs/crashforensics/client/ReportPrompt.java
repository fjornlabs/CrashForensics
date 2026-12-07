package com.fjornlabs.crashforensics.client;

/**
 * Tells the player their report was sent and its incident ID. 
 */
public interface ReportPrompt {
    /**
     * After a successful upload: tells the player their incident ID (to give staff, e.g. in a Discord ticket). Blocks until closed.
     */
    void sent(String code, String destination);
}
