package com.fjornlabs.crashforensics.client;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Starts the Watcher as a separate java process that outlives the game: a plain process with the game's own Java and this
 * jar, no shell and no scripts. A few launchers end everything the game started together with it; the report then goes out
 * at the next game start.
 */
public final class HelperLauncher {
    private HelperLauncher() {
    }

    /**
     * The java launcher of the running JVM (javaw on Windows: no console window).
     */
    public static Path javaBinary() {
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path javaw = bin.resolve("javaw.exe");
        return win && Files.exists(javaw) ? javaw : bin.resolve(win ? "java.exe" : "java");
    }

    /**
     * Our own jar (or classes folder) plus the gson jar from the game's classpath: all the Watcher needs.
     */
    public static List<Path> classpath(Path ownJar, String gameClasspath, Path gsonFallback) {
        Set<Path> cp = new LinkedHashSet<>();
        if (ownJar != null) cp.add(ownJar);
        if (gameClasspath != null) {
            for (String e : gameClasspath.split(File.pathSeparator)) {
                String n = Path.of(e).getFileName() == null ? "" : Path.of(e).getFileName().toString().toLowerCase();
                if (n.startsWith("gson") && n.endsWith(".jar")) cp.add(Path.of(e));
            }
        }
        if (cp.size() <= 1 && gsonFallback != null) cp.add(gsonFallback);
        return new ArrayList<>(cp);
    }

    /**
     * @return false if the process could not be started (the next-start fallback still works)
     */
    public static boolean launch(Path javaExe, List<Path> classpath, long parentPid, Path gameDir, Path configFile, Path stateDir, String name, String uuid, Path logFile) {
        if (classpath.size() < 2) return false;   // no gson jar found
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe.toString());
        cmd.add("-Xmx128m");
        cmd.add("-Dsun.java2d.noddraw=true");
        cmd.add("-cp");
        StringBuilder cp = new StringBuilder();
        for (Path p : classpath) {
            if (cp.length() > 0) cp.append(File.pathSeparatorChar);
            cp.append(p.toAbsolutePath());
        }
        cmd.add(cp.toString());
        cmd.add(Watcher.class.getName());
        cmd.add("--parent");
        cmd.add(Long.toString(parentPid));
        cmd.add("--game-dir");
        cmd.add(gameDir.toAbsolutePath().toString());
        cmd.add("--config");
        cmd.add(configFile.toAbsolutePath().toString());
        cmd.add("--state-dir");
        cmd.add(stateDir.toAbsolutePath().toString());
        cmd.add("--name");
        cmd.add(name);
        if (uuid != null && !uuid.isEmpty()) {
            cmd.add("--uuid");
            cmd.add(uuid);
        }
        cmd.add("--log");
        cmd.add(logFile.toAbsolutePath().toString());
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        try {
            Files.createDirectories(stateDir);
            // Linux/macOS: setsid puts the helper in its own session so a launcher killing the game's process group does not take it along.
            if (!win) for (String sp : new String[]{"/usr/bin/setsid", "/bin/setsid", "/usr/local/bin/setsid"}) {
                if (Files.isExecutable(Path.of(sp))) {
                    cmd.add(0, sp);
                    break;
                }
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            pb.redirectInput(ProcessBuilder.Redirect.from(new File(win ? "NUL" : "/dev/null")));
            pb.start();
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
