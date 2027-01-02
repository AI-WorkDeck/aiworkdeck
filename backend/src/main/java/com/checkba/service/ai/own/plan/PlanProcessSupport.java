// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Shared process hygiene helpers for subscription plan CLIs: environment scrubbing, absolute-path
 * enforcement, Windows batch metacharacter rejection, owner-only temp files, and POSIX process-group
 * plus descendant process-tree termination (even when the root process exits first).
 */
final class PlanProcessSupport {

    private static final Set<PosixFilePermission> DIR_OWNER_ONLY = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> FILE_OWNER_ONLY = PosixFilePermissions.fromString("rw-------");
    private static final String BATCH_FORBIDDEN_CHARS = "&|<>^\"%!";
    private static final Path POSIX_PERL = Path.of("/usr/bin/perl");
    private static final Path POSIX_KILL = Path.of("/bin/kill");

    record PreparedCommand(List<String> argv, boolean isolatedProcessGroup) {
    }

    private PlanProcessSupport() {
    }

    static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * Only accepts absolute paths (POSIX {@code /...}, Windows drive {@code C:\...} / {@code C:/...},
     * or UNC {@code \\server\share\...}). Rejects relative paths such as {@code codex}, {@code ./codex},
     * or {@code node_modules/.bin/codex}.
     */
    static boolean isAbsoluteExecutablePath(String raw) {
        if (raw == null || raw.isBlank()) return false;
        String s = raw.trim();
        if (s.startsWith("/")) return true;
        if (s.length() >= 3
                && ((s.charAt(0) >= 'A' && s.charAt(0) <= 'Z') || (s.charAt(0) >= 'a' && s.charAt(0) <= 'z'))
                && s.charAt(1) == ':'
                && (s.charAt(2) == '\\' || s.charAt(2) == '/')) {
            return true;
        }
        return s.startsWith("\\\\");
    }

    /**
     * Removes inherited credentials and CLI overrides per INTERFACE-PLANS.md §2:
     * removes {@code ANTHROPIC_*}, {@code CLAUDE_CODE_*} (preserving {@code CLAUDE_CODE_GIT_BASH_PATH}),
     * {@code CLAUDE_CONFIG_DIR}, {@code CLAUDE_SECURESTORAGE_CONFIG_DIR}, {@code OPENAI_*}, and
     * {@code CODEX_*} (preserving {@code CODEX_CA_CERTIFICATE}).
     */
    static void scrubInheritedEnvironment(Map<String, String> env) {
        if (env == null) return;
        Iterator<String> it = env.keySet().iterator();
        while (it.hasNext()) {
            String key = it.next();
            if (shouldScrubEnvKey(key)) {
                it.remove();
            }
        }
    }

    static boolean shouldScrubEnvKey(String key) {
        if (key == null) return false;
        String upper = key.toUpperCase(Locale.ROOT);
        if ("CODEX_CA_CERTIFICATE".equals(upper) || "CLAUDE_CODE_GIT_BASH_PATH".equals(upper)) {
            return false;
        }
        return upper.startsWith("ANTHROPIC_")
                || upper.startsWith("CLAUDE_CODE_")
                || upper.equals("CLAUDE_CONFIG_DIR")
                || upper.equals("CLAUDE_SECURESTORAGE_CONFIG_DIR")
                || upper.startsWith("OPENAI_")
                || upper.startsWith("CODEX_");
    }

    /**
     * Applies desktop-provided extra environment variables (e.g. {@code NODE_PATH} on Windows)
     * while refusing to re-inject any scrubbed credential/profile variables.
     */
    static void applyDesktopEnv(Map<String, String> target, Map<String, String> desktopEnv) {
        if (target == null || desktopEnv == null || desktopEnv.isEmpty()) return;
        for (Map.Entry<String, String> entry : desktopEnv.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k == null || k.isBlank() || v == null) continue;
            if (shouldScrubEnvKey(k) || "AWD_MCP_TOKEN".equalsIgnoreCase(k)) continue;
            target.put(k, v);
        }
    }

    /** The CLI fetches its tools from this computer; a proxy in the environment must not get those requests. */
    static void keepLoopbackOffProxy(Map<String, String> env) {
        for (String key : List.of("NO_PROXY", "no_proxy")) {
            String current = env.get(key);
            env.put(key, current == null || current.isBlank() ? "127.0.0.1,localhost" : current + ",127.0.0.1,localhost");
        }
    }

    /**
     * Builds the final argv for launching a desktop-reported CLI.
     *
     * <p>Enforces absolute executable path; when {@code batch} is true (or Windows {@code .cmd}/{@code .bat}),
     * rejects any argument containing {@code & | < > ^ " % !} so cmd.exe metacharacter injection is
     * impossible (caller surfaces {@link PlanErrorReason#BROKEN}).
     */
    static List<String> buildCommand(List<String> baseCommand, List<String> extraArgs,
                                     boolean batch, boolean windows) {
        if (baseCommand == null || baseCommand.isEmpty()) {
            throw new IllegalArgumentException("Base command must not be empty");
        }
        List<String> full = new ArrayList<>(baseCommand.size() + (extraArgs == null ? 0 : extraArgs.size()));
        for (String part : baseCommand) {
            if (part == null || part.isEmpty()) continue;
            rejectControlChars(part);
            full.add(part);
        }
        if (full.isEmpty() || !isAbsoluteExecutablePath(full.get(0))) {
            throw new IllegalArgumentException("Command executable must be an absolute path");
        }
        if (extraArgs != null) {
            for (String arg : extraArgs) {
                String safe = arg == null ? "" : arg;
                rejectControlChars(safe);
                full.add(safe);
            }
        }
        boolean useBatch = batch || (windows && isWindowsBatchFile(full.get(0)));
        if (useBatch) {
            for (String arg : full) {
                rejectBatchMetacharacters(arg);
            }
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < full.size(); i++) {
                if (i > 0) line.append(' ');
                line.append(quoteSafeWindowsBatchArg(full.get(i), i == 0));
            }
            return List.of("cmd.exe", "/d", "/s", "/c", "\"" + line + "\"");
        }
        return List.copyOf(full);
    }

    /**
     * Wraps a POSIX launch in its own process group ({@code setpgrp(0,0); exec @ARGV}) when
     * {@code /usr/bin/perl} is available so {@code PGID == child.pid} from the first instruction,
     * allowing complete group cleanup even if the root process exits before its children.
     */
    static PreparedCommand prepareForLaunch(List<String> argv, boolean windows) {
        if (!windows && Files.isExecutable(POSIX_PERL) && Files.isExecutable(POSIX_KILL)) {
            List<String> wrapped = new ArrayList<>(argv.size() + 4);
            wrapped.add(POSIX_PERL.toString());
            wrapped.add("-e");
            wrapped.add("setpgrp(0,0); exec @ARGV");
            wrapped.add("--");
            wrapped.addAll(argv);
            return new PreparedCommand(List.copyOf(wrapped), true);
        }
        return new PreparedCommand(argv, false);
    }

    static boolean isWindowsBatchFile(String executable) {
        if (executable == null) return false;
        String lower = executable.trim().toLowerCase(Locale.ROOT);
        return lower.endsWith(".cmd") || lower.endsWith(".bat");
    }

    private static void rejectControlChars(String arg) {
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                throw new IllegalArgumentException("Command argument contains illegal control character");
            }
        }
    }

    static boolean containsBatchMetacharacter(String arg) {
        if (arg == null) return false;
        for (int i = 0; i < arg.length(); i++) {
            if (BATCH_FORBIDDEN_CHARS.indexOf(arg.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static void rejectBatchMetacharacters(String arg) {
        if (containsBatchMetacharacter(arg)) {
            throw new IllegalArgumentException("Windows batch argument contains forbidden shell metacharacter");
        }
    }

    private static String quoteSafeWindowsBatchArg(String arg, boolean isProgram) {
        if (arg.isEmpty()) {
            return "\"\"";
        }
        boolean needsQuotes = isProgram
                || arg.indexOf(' ') >= 0
                || arg.indexOf('\t') >= 0
                || arg.indexOf('(') >= 0
                || arg.indexOf(')') >= 0
                || arg.indexOf(';') >= 0
                || arg.indexOf(',') >= 0
                || arg.indexOf('=') >= 0;
        return needsQuotes ? "\"" + arg + "\"" : arg;
    }

    /** The hook reaches the whole application context, so a closed context must not leave it with the JVM. */
    static void removeShutdownHook(Thread hook) {
        if (hook == null) return;
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException alreadyShuttingDown) {
            // The JVM is running its hooks and drops them all.
        }
    }

    static void terminateProcessTree(Process process, Duration grace) {
        terminateProcessTree(process, false, grace);
    }

    /**
     * Terminates a child process and its entire descendant tree / POSIX process group so no orphan
     * processes survive stop, crash, root-first exit, or application exit.
     */
    static void terminateProcessTree(Process process, boolean isolatedProcessGroup, Duration grace) {
        if (process == null) return;
        long pgid = process.pid();
        ProcessHandle root = process.toHandle();
        List<ProcessHandle> captured = new ArrayList<>();
        try {
            root.descendants().forEach(captured::add);
        } catch (Exception ignored) {
        }
        Collections.reverse(captured);

        if (isolatedProcessGroup && pgid > 0 && !isWindows()) {
            sendPosixGroupSignal("-TERM", pgid);
        }
        for (ProcessHandle child : captured) {
            try {
                if (child.isAlive()) child.destroy();
            } catch (Exception ignored) {
            }
        }
        try {
            if (process.isAlive()) process.destroy();
        } catch (Exception ignored) {
        }

        long graceMs = grace == null ? 500L : Math.max(50L, grace.toMillis());
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs);
        try {
            process.waitFor(graceMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        try {
            root.descendants().forEach(h -> {
                if (!captured.contains(h)) captured.add(h);
            });
        } catch (Exception ignored) {
        }

        for (ProcessHandle child : captured) {
            waitUntilDeadline(child, deadlineNanos);
            try {
                if (child.isAlive()) child.destroyForcibly();
            } catch (Exception ignored) {
            }
        }
        try {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(500, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        }

        if (isolatedProcessGroup && pgid > 0 && !isWindows()) {
            // Confirm entire process group is gone — even when the root exited before its children.
            if (isPosixGroupAlive(pgid)) {
                sendPosixGroupSignal("-KILL", pgid);
                long verifyDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1000L);
                while (isPosixGroupAlive(pgid) && System.nanoTime() < verifyDeadline) {
                    try {
                        Thread.sleep(25);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        for (ProcessHandle child : captured) {
            try {
                if (child.isAlive()) {
                    child.onExit().get(500, TimeUnit.MILLISECONDS);
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static void sendPosixGroupSignal(String signal, long pgid) {
        try {
            Process p = new ProcessBuilder(POSIX_KILL.toString(), signal, "--", "-" + pgid)
                    .redirectErrorStream(true)
                    .start();
            p.waitFor(1000, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
    }

    private static boolean isPosixGroupAlive(long pgid) {
        try {
            Process p = new ProcessBuilder(POSIX_KILL.toString(), "-0", "--", "-" + pgid)
                    .redirectErrorStream(true)
                    .start();
            boolean finished = p.waitFor(1000, TimeUnit.MILLISECONDS);
            return finished && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void waitUntilDeadline(ProcessHandle handle, long deadlineNanos) {
        if (!handle.isAlive()) return;
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (remainingMs <= 0) return;
        try {
            handle.onExit().get(Math.min(remainingMs, 100L), TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
    }

    static Path ensurePrivateDirectory(Path dir) throws IOException {
        Files.createDirectories(dir);
        applyPosixPermissions(dir, DIR_OWNER_ONLY);
        return dir;
    }

    static Path writePrivateFileAtomic(Path target, String content) throws IOException {
        ensurePrivateDirectory(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp." + ProcessHandle.current().pid() + "." + System.nanoTime());
        Files.writeString(tmp, content == null ? "" : content, StandardCharsets.UTF_8);
        applyPosixPermissions(tmp, FILE_OWNER_ONLY);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        applyPosixPermissions(target, FILE_OWNER_ONLY);
        return target;
    }

    static void deleteQuietly(Path path) {
        if (path == null || !Files.exists(path)) return;
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    try { Files.deleteIfExists(file); } catch (IOException ignored) { }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    try { Files.deleteIfExists(dir); } catch (IOException ignored) { }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | java.io.UncheckedIOException ignored) {
            try (var stream = Files.walk(path)) {
                stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored2) { }
                });
            } catch (IOException | java.io.UncheckedIOException ignored2) {
            }
        }
    }

    private static void applyPosixPermissions(Path path, Set<PosixFilePermission> perms) {
        try {
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
        }
    }
}
