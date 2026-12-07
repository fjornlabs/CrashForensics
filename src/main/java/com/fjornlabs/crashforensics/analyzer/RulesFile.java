package com.fjornlabs.crashforensics.analyzer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Creates crash-forensics/rules.json (one DISABLED example rule) on first start so staff can edit it. Never overwrites.
 */
public final class RulesFile {
    public static final String EXAMPLE_RULES =
            "{\n \"rules\": [\n  {\n   \"id\": \"staff.example\",\n   \"severity\": \"warn\",\n   \"role\": \"info\",\n"
                    + "   \"match\": \"Some text that appears in a log line (?<thing>\\\\w+)\",\n"
                    + "   \"title\": \"Example rule for ${thing}\",\n   \"explanation\": \"What this means in plain words.\",\n"
                    + "   \"action\": \"What staff should do.\",\n   \"disabled\": true\n  }\n ]\n}\n";

    private RulesFile() {
    }

    public static void ensure(Path root) throws IOException {
        Path rulesFile = root.resolve("rules.json");
        if (Files.exists(rulesFile)) return;
        Files.createDirectories(root);
        Files.writeString(rulesFile, EXAMPLE_RULES, StandardCharsets.UTF_8);
    }
}
