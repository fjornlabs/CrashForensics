package com.fjornlabs.crashforensics.client;

import java.util.List;
import java.util.Set;

/** Asks the player whether a crash report may be sent. No Minecraft classes; the real implementation is a small Swing window. */
public interface ReportPrompt {
    /** What is shown: who, how long the session ran, where the report goes, and the (already redacted) files. */
    record Request(String player, String server, long sessionSeconds, String destination, List<CrashCollector.File> files) {}

    /** send = the player pressed Send; chosen = names of the files that stay ticked; always = stop asking in the future. */
    record Decision(boolean send, Set<String> chosen, boolean always) {}

    /** Blocks until the player answers. Returns null when no window could be shown. */
    Decision ask(Request request);
}
