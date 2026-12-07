package com.fjornlabs.crashforensics.analyzer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Stand-alone use, no Minecraft needed:
 * java -cp crashforensics-*.jar com.fjornlabs.crashforensics.analyzer.AnalyzerCli [--rules my-rules.json] [--json] file...
 */
public final class AnalyzerCli {
    private AnalyzerCli() {
    }

    public static void main(String[] args) throws Exception {
        Path rulesFile = null;
        boolean json = false;
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--rules") && i + 1 < args.length) rulesFile = Path.of(args[++i]);
            else if (args[i].equals("--json")) json = true;
            else files.add(Path.of(args[i]));
        }
        if (files.isEmpty()) {
            System.err.println("usage: AnalyzerCli [--rules rules.json] [--json] <crash-report-or-log>...");
            System.exit(2);
        }
        Analyzer a = new Analyzer(RuleSet.load(rulesFile));
        for (Path f : files) {
            if (!Files.isRegularFile(f)) {
                System.err.println("not a file: " + f);
                continue;
            }
            Report r = a.analyzeFile(f);
            System.out.println(json ? r.toJson() : r.toText());
        }
    }
}
