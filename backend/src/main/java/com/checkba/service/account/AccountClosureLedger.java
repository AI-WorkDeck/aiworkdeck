// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.DesktopMode;
import com.checkba.config.RestoreIsolation;
import com.checkba.model.entity.AccountDeletionJob;
import com.checkba.model.entity.Project;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What happened to accounts and project owners, written down outside the database (dev-board#2715): a backup of the
 * database that is put back later knows nothing of the closures since. The file has one JSON object per line and the last
 * line about something counts. It holds numbers, times and states, never names or content.
 *
 * <p>Lines are added once a minute and before {@link AccountDeletionExecutor} removes anything. A server whose database is
 * older than the file does not start, except to carry out what is missing ({@link AccountRestoreReplay}).
 */
@Service
public class AccountClosureLedger implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(AccountClosureLedger.class);
    /** Closures nothing has been removed for yet. */
    static final List<String> UNTOUCHED = List.of(AccountClosureRegister.PREPARING, AccountClosureRegister.ABORTED,
            AccountClosureRegister.ACCEPTED, AccountClosureRegister.REGISTERED);

    /**
     * @param owners by the project's uid, or # and its number where it has none
     * @param replay the last line about a replay, or null
     * @param length how many bytes are whole lines
     */
    record Contents(boolean exists, Map<String, ObjectNode> closures, Map<String, ObjectNode> owners, ObjectNode replay, long expired, int length) {}

    private final AccountDeletionExecutionProperties properties;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final boolean desktop;
    private final String site;
    @Value("${account.sign-in-changes.reader:cloud}")
    private String instance;
    @Value("${" + RestoreIsolation.PROPERTY + ":false}")
    private boolean isolated;
    @PersistenceContext
    private EntityManager entityManager;
    private boolean failing;

    AccountClosureLedger(AccountDeletionExecutionProperties properties, ObjectMapper json, PlatformTransactionManager transactions,
                         Environment environment, SiteProfileService site) {
        this.properties = properties;
        this.json = json;
        this.transaction = new TransactionTemplate(transactions);
        this.desktop = DesktopMode.isDesktop(environment);
        this.site = site.statisticsSite();
    }

    // ---------- writing ----------

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void write() {
        try {
            sync();
            failing = false;
        } catch (RuntimeException e) {
            if (!failing) log.error("Closures can't be written down outside the database; nothing is removed until they can: {}", e.toString());
            failing = true;
        }
    }

    /**
     * Adds whatever the database knows and the file doesn't.
     *
     * @return false when no file is set up
     */
    synchronized boolean sync() {
        if (desktop || file() == null) return false;
        locked(() -> {
            Contents known = read();
            List<ObjectNode> lines = new ArrayList<>();
            transaction.executeWithoutResult(status -> {
                for (AccountDeletionJob job : jobs()) {
                    ObjectNode now = closure(job), before = known.closures.get(job.getId());
                    if (before == null || job.getVersion() > before.path("version").asLong() && !sameButVersion(now, before)) lines.add(now);
                }
                for (ObjectNode owner : owners()) {
                    ObjectNode before = known.owners.get(keyOf(owner));
                    if (before == null || owner.path("revision").asLong() > before.path("revision").asLong()) lines.add(owner);
                }
            });
            append(known, lines);
        });
        return true;
    }

    private static boolean sameButVersion(ObjectNode one, ObjectNode other) {
        return one.deepCopy().<ObjectNode>without("version").equals(other.deepCopy().<ObjectNode>without("version"));
    }

    /** The number of the replay still under way, or of a new one. */
    synchronized String startReplay() {
        String[] id = new String[1];
        locked(() -> {
            Contents known = read();
            if (!known.exists) throw new IllegalStateException("The register of closed accounts (account.deletion.ledger-file) is not there; a replay needs it");
            if (replaying(known)) id[0] = known.replay.path("id").asText();
            else append(known, List.of(marker(id[0] = java.util.UUID.randomUUID().toString(), "started")));
        });
        return id[0];
    }

    synchronized void finishReplay(String id) { locked(() -> append(read(), List.of(marker(id, "finished")))); }

    private ObjectNode marker(String id, String state) {
        return json.createObjectNode().put("kind", "replay").put("id", id).put("state", state).put("at", Instant.now().toString());
    }

    private static boolean replaying(Contents contents) { return contents.replay != null && "started".equals(contents.replay.path("state").asText()); }

    /** Takes a closure out of the file altogether; only how many went stays. */
    synchronized void forget(String job) {
        if (desktop || file() == null) return;
        locked(() -> {
            Contents known = read();
            if (!known.closures.containsKey(job)) return;
            Path file = file(), next = file.resolveSibling(file.getFileName() + ".new");
            try {
                StringBuilder kept = new StringBuilder();
                for (String line : new String(Files.readAllBytes(file), 0, known.length, StandardCharsets.UTF_8).lines().toList()) {
                    JsonNode node = json.readTree(line);
                    if (!job.equals(node.path("id").asText()) && !"expired".equals(node.path("kind").asText())) kept.append(line).append('\n');
                }
                kept.append(json.createObjectNode().put("kind", "expired").put("expired", known.expired + 1)).append('\n');
                Files.deleteIfExists(next);
                create(next);
                put(next, 0, kept.toString());
                Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private void append(Contents known, List<ObjectNode> lines) {
        StringBuilder text = new StringBuilder();
        try {
            if (!known.exists) create(file());
            if (known.length == 0) text.append(json.createObjectNode().put("kind", "ledger").put("site", site).put("instance", instance)).append('\n');
            lines.forEach(line -> text.append(line).append('\n'));
            if (!text.isEmpty()) put(file(), known.length, text.toString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Whatever follows {@code from} is a line a crash cut off. */
    private static void put(Path file, long from, String text) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(from).position(from);
            for (ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)); bytes.hasRemaining(); ) channel.write(bytes);
            channel.force(true);
        }
    }

    /** Never makes the folder: a missing one is more likely a disk that isn't there. */
    private static void create(Path file) throws IOException {
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix"))
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        else Files.createFile(file);
    }

    /** During an update the old and the new server run side by side for a moment. */
    private void locked(Runnable work) {
        Path file = file(), lock = file.resolveSibling(file.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock held = channel.lock()) {
            work.run();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---------- reading ----------

    private Path file() {
        String file = properties.getLedgerFile();
        return file == null || file.isBlank() ? null : Path.of(file).toAbsolutePath();
    }

    /** A last line without its end was being written when the server stopped. Anything else unreadable is for a person to look at. */
    Contents read() {
        Map<String, ObjectNode> closures = new LinkedHashMap<>(), owners = new LinkedHashMap<>();
        Path file = file();
        if (file == null || !Files.exists(file)) return new Contents(false, closures, owners, null, 0, 0);
        ObjectNode replay = null;
        long expired = 0;
        int length = 0, number = 0;
        try {
            byte[] bytes = Files.readAllBytes(file);
            for (int i = 0; i < bytes.length; i++) if (bytes[i] == '\n') length = i + 1;
            for (String line : new String(bytes, 0, length, StandardCharsets.UTF_8).lines().toList()) {
                number++;
                if (!(json.readTree(line) instanceof ObjectNode node)) throw unreadable(number);
                String kind = node.path("kind").asText();
                if (number == 1) {
                    if (!"ledger".equals(kind)) throw unreadable(number);
                    if (!site.equals(node.path("site").asText()) || !instance.equals(node.path("instance").asText()))
                        throw new IllegalStateException("The register of closed accounts belongs to another server: " + node.path("site").asText() + "/" + node.path("instance").asText());
                    continue;
                }
                switch (kind) {
                    case "closure" -> closures.put(node.required("id").asText(), node);
                    case "owner" -> owners.put(keyOf(node), node);
                    case "replay" -> replay = node;
                    case "expired" -> expired = node.path("expired").asLong();
                    default -> throw unreadable(number);
                }
            }
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw unreadable(number);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Contents(true, closures, owners, replay, expired, length);
    }

    private static IllegalStateException unreadable(int line) {
        return new IllegalStateException("The register of closed accounts can't be read at line " + line + "; put back its last good copy or have it repaired by hand");
    }

    private static String keyOf(JsonNode owner) { return owner.hasNonNull("uid") ? owner.path("uid").asText() : "#" + owner.required("project").asLong(); }

    // ---------- comparing with the database ----------

    @Override
    public void afterSingletonsInstantiated() {
        // Before anyone is served and before scheduled work starts.
        if (!isolated) requireComplete();
    }

    /** Refuses to go on with a database that is older than the file. */
    void requireComplete() {
        if (desktop) return;
        Contents known = read();
        Map<String, String> missing = missing(known);
        if (replaying(known)) missing.put("replay " + known.replay.path("id").asText(), "not finished");
        if (missing.isEmpty()) return;
        List<String> some = missing.entrySet().stream().limit(20).map(e -> e.getKey() + ": " + e.getValue()).toList();
        throw new IllegalStateException("This database does not match the register of closed accounts, as after a backup was put back: " + some + (missing.size() > 20 ? "…" : "")
                + ". Start with " + RestoreIsolation.PROPERTY + "=true to carry out what is missing first (deploy/backup/README.md).");
    }

    /** What the file says and the database doesn't, by closure or project. */
    Map<String, String> missing(Contents known) {
        Map<String, String> missing = new LinkedHashMap<>();
        transaction.executeWithoutResult(status -> {
            Map<String, AccountDeletionJob> here = new LinkedHashMap<>();
            jobs().forEach(job -> here.put(job.getId(), job));
            if (!known.exists) {
                here.values().stream().filter(job -> !UNTOUCHED.contains(job.getStatus()))
                        .forEach(job -> missing.put("closure " + job.getId(), "data was removed for it, but the file (account.deletion.ledger-file) is not there"));
                return;
            }
            known.closures.forEach((id, line) -> {
                AccountDeletionJob job = entityManager.find(AccountDeletionJob.class, id);
                if (job == null) missing.put("closure " + id, "not registered");
                else if (job.getVersion() < line.path("version").asLong()) missing.put("closure " + id, "registered in an older state");
            });
            known.owners.values().forEach(line -> {
                Project project = entityManager.find(Project.class, line.path("project").asLong());
                if (project != null && isOf(line, project) && revision(project) < line.path("revision").asLong())
                    missing.put("project " + project.getId(), "older owner");
            });
        });
        return missing;
    }

    /** The number alone doesn't tell: numbers can be given out again after a restore. */
    static boolean isOf(JsonNode line, Project project) { return line.path("uid").asText("").equals(project.getUid() == null ? "" : project.getUid()); }

    static long revision(Project project) { return project.getOwnerRevision() == null ? 0 : project.getOwnerRevision(); }

    // ---------- lines ----------

    private List<AccountDeletionJob> jobs() {
        return entityManager.createQuery("select j from AccountDeletionJob j where j.siteId = :site and j.instanceId = :instance "
                        + "and j.status not in ('PREPARING', 'ABORTED') order by j.requestedAt, j.id", AccountDeletionJob.class)
                .setParameter("site", site).setParameter("instance", instance).getResultList();
    }

    private ObjectNode closure(AccountDeletionJob job) {
        ObjectNode line = json.createObjectNode().put("kind", "closure").put("id", job.getId()).put("version", job.getVersion())
                .put("event", job.getEventId()).put("user", job.getUserId()).put("account", job.getExternalAccountId())
                .put("requestedAt", text(job.getRequestedAt())).put("closedAt", text(job.getClosedAt())).put("decidedAt", text(job.getOwnershipDecidedAt()))
                .put("policy", job.getPolicyVersion()).put("status", job.getStatus())
                .put("backupsUntil", text(job.getLastCoveredBackupExpiresAt())).put("removalDue", text(job.getIdentityRemovalDueAt()));
        try {
            line.set("checkpoint", job.getCheckpointJson() == null ? json.createObjectNode() : json.readTree(job.getCheckpointJson()));
            // As it will be read back, so that comparing the two works.
            return (ObjectNode) json.readTree(line.toString());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable closure checkpoint", e);
        }
    }

    /** Every project whose owner ever changed. */
    private List<ObjectNode> owners() {
        return entityManager.createQuery("select p.id, p.uid, p.userId, u.createdAt, p.ownerState, p.ownerRevision, p.cloudBillingOwnerId "
                        + "from Project p left join User u on u.id = p.userId where p.ownerRevision > 0 order by p.id", Object[].class).getResultList().stream()
                .map(p -> json.createObjectNode().put("kind", "owner").put("project", (Long) p[0]).put("uid", (String) p[1]).put("owner", (Long) p[2])
                        .put("ownerCreatedAt", text(instant((LocalDateTime) p[3]))).put("state", p[4] == null ? Project.OWNER_ACTIVE : (String) p[4])
                        .put("revision", ((Number) p[5]).longValue()).put("payer", (Long) p[6])).toList();
    }

    static Instant instant(LocalDateTime at) { return at == null ? null : at.atZone(ZoneId.systemDefault()).toInstant(); }
    private static String text(Instant at) { return at == null ? null : at.toString(); }
    static Instant instant(JsonNode at) { return at.isTextual() ? Instant.parse(at.asText()) : null; }

    /** Whether an account here is the one a line is about: the same number, made at the same time. */
    static boolean sameAccount(LocalDateTime here, JsonNode written) {
        Instant one = instant(here), other = instant(written);
        return one == null || other == null ? one == other : java.time.Duration.between(one, other).abs().toMillis() <= 1000;
    }
}
