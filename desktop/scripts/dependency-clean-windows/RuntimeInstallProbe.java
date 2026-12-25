// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import com.checkba.service.pack.NativePackService;
import com.checkba.service.pack.PackProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Compile against installed app.jar/lib with CI javac; run with the installed application JRE. */
public class RuntimeInstallProbe {
    // Both runtimes must download well inside real-models.ps1's 3600 s cap (dev-board#2079):
    // a slow pack source fails here within minutes, naming the rate, instead of eating the whole job.
    static final Duration BUDGET = Duration.ofSeconds(Long.getLong("probe.budgetSeconds", 40 * 60));
    static final Duration WARMUP = Duration.ofSeconds(Long.getLong("probe.warmupSeconds", 120));

    /** Runs install(id) on a worker thread; fails as soon as the measured rate cannot finish before deadline. */
    static String installWithinBudget(NativePackService service, String id, long deadline, List<String> sources) throws Exception {
        var task = new FutureTask<>(() -> service.install(id));
        var worker = new Thread(task, "probe-install-" + id);
        worker.setDaemon(true);
        long started = System.nanoTime();
        worker.start();
        long lastLog = started;
        while (true) {
            try {
                return task.get(15, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                throw e.getCause() instanceof Exception cause ? cause : e;
            } catch (TimeoutException ignored) {
                // still running: check the rate below
            }
            var st = service.status(id);
            long now = System.nanoTime(), done = st.getBytesDownloaded(), total = st.getBytesTotal();
            double elapsed = (now - started) / 1e9, rate = done / Math.max(elapsed, 1);
            String progress = String.format("%s %s %s: %.1f of %.1f MB in %.0f s (%.0f KB/s)", id, st.getPhase(),
                    st.getComponent(), done / 1e6, total / 1e6, elapsed, rate / 1024);
            if (now - lastLog >= TimeUnit.SECONDS.toNanos(60)) { System.out.println("progress " + progress); lastLog = now; }
            boolean downloading = total > 0 && done < total;
            if (downloading && now - started >= WARMUP.toNanos()) {
                double needed = (total - done) / Math.max(rate, 1);
                if (now + (long) (needed * 1e9) > deadline) {
                    throw new IllegalStateException("Pack source too slow, not a code failure: " + progress + "; needs ~"
                            + Math.round(needed / 60) + " more min, over the " + BUDGET.toMinutes()
                            + " min download budget. Sources: " + sources);
                }
            }
            if (now > deadline) throw new IllegalStateException("Download budget exceeded: " + progress);
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        var props = new PackProperties();
        props.setDir(root.resolve("packs").toString());
        props.setAutoUpgrade(false);
        // CI only: the default first source is billed by traffic; the international mirror serves the same signed files.
        props.setBaseUrls(List.of("https://www.workdeck.ai/plugin-packs")); // brand-ok: acceptance runs of our own installers on our CI
        var service = new NativePackService(props, Files.readString(Path.of(args[1])), args[2]);
        var result = new LinkedHashMap<String, Object>();
        result.put("javaHome", System.getProperty("java.home"));
        result.put("platform", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        result.put("sources", props.getBaseUrls());
        var packs = new ArrayList<Map<String, Object>>();
        result.put("packs", packs);
        long deadline = System.nanoTime() + BUDGET.toNanos();
        result.put("downloadBudgetSeconds", BUDGET.toSeconds());
        try {
            for (String id : List.of("asr-runtime", "kokoro-runtime")) {
                if (service.isReady(id)) throw new AssertionError("Probe requires a fresh pack directory: " + id);
                long started = System.nanoTime();
                String version = installWithinBudget(service, id, deadline, props.getBaseUrls());
                double seconds = (System.nanoTime() - started) / 1e9;
                if (!service.isReady(id)) throw new AssertionError("Installed pack not ready: " + id);
                var evidence = new LinkedHashMap<String, Object>();
                evidence.put("id", id);
                evidence.put("version", version);
                evidence.put("state", service.status(id).getState());
                evidence.put("seconds", Math.round(seconds));
                evidence.put("bytes", service.status(id).getBytesTotal());
                evidence.put("kbPerSecond", Math.round(service.status(id).getBytesTotal() / 1024.0 / Math.max(seconds, 1)));
                evidence.put("current", Files.readString(root.resolve("packs/" + id + "/current.json")));
                for (String component : List.of("lib", "app")) {
                    Path dir = service.componentDir(id, component).orElseThrow();
                    byte[] hashes = Files.readAllBytes(dir.resolve("contents.sha256"));
                    evidence.put(component, dir.toString());
                    evidence.put(component + "ContentsSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(hashes)));
                }
                packs.add(evidence);
            }
            result.put("passed", true);
        } catch (Throwable failure) {
            result.put("passed", false);
            result.put("error", failure.toString());
            throw failure;
        } finally {
            service.shutdown();
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(root.resolve("runtime-install.json").toFile(), result);
        }
    }
}
