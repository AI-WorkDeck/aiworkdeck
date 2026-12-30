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
import org.apache.commons.codec.digest.DigestUtils;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What happened to accounts and project owners, written down outside the database (dev-board#2715): a backup of the
 * database that is put back later knows nothing of the closures since. The file has one JSON object per line and the last
 * line about something counts. It holds numbers, times and states, never names or content; of paths, which can carry both,
 * only digests.
 *
 * <p>Lines are added right after a closure or a change of owner, once a minute in case that failed, and before
 * {@link AccountDeletionExecutor} removes anything. The account itself is deleted first, so a line that is cut off can be
 * the only word of a closure: it goes only when this database will write it again. A server whose database is
 * older than the file does not start, except to carry out what is missing ({@link AccountRestoreReplay}). Neither does one
 * whose file doesn't know of a removal the database knows: that is an old copy of the file.
 */
@Service
public class AccountClosureLedger implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(AccountClosureLedger.class);
    /** Closures nothing has been removed for yet. */
    static final List<String> UNTOUCHED = List.of(AccountClosureRegister.PREPARING, AccountClosureRegister.ABORTED,
            AccountClosureRegister.ACCEPTED, AccountClosureRegister.REGISTERED);
    /** What is written down of a checkpoint. Anything new in there stays out until it is named here. */
    private static final List<String> OF_CHECKPOINT = List.of("firm", "accountCreated", "accountCreatedAt", "confirmed", "credentials", "done", "executed", "replay", "onlineDoneAt"),
            OF_PROJECT = List.of("id", "uid", "outcome", "recordings");
    private static final String DIGEST = "sha256:";

    /**
     * @param begun closures any line says data was, or was about to be, removed for
     * @param owners by the project's uid, or # and its number where it has none
     * @param replay the last line about a replay, or null
     * @param length how many bytes are whole lines
     * @param cut what follows them: a line without its end, byte by byte
     */
    record Contents(boolean exists, Map<String, ObjectNode> closures, Set<String> begun, Map<String, ObjectNode> owners, ObjectNode replay, long expired, int length, String cut) {}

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
            Contents known = usable();
            append(known, unwritten(known));
        });
        return true;
    }

    private List<ObjectNode> unwritten(Contents known) {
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
        return lines;
    }

    /**
     * Writes down that data is about to be removed for a closure already in the file. The database says so only after this,
     * so losing power in between never leaves the file behind on that.
     */
    synchronized void begin(String job) {
        locked(() -> {
            Contents known = usable();
            if (known.begun.contains(job)) return;
            ObjectNode line = known.closures.get(job);
            if (line == null) throw new IllegalStateException("This closure is not in the register of closed accounts: " + job);
            append(known, List.of(begins(line)));
        });
    }

    private static ObjectNode begins(ObjectNode line) { return line.deepCopy().put("status", AccountDeletionExecutor.RUNNING); }

    private static boolean sameButVersion(ObjectNode one, ObjectNode other) {
        return one.deepCopy().<ObjectNode>without("version").equals(other.deepCopy().<ObjectNode>without("version"));
    }

    /** The number of the replay still under way, or of a new one. */
    synchronized String startReplay() {
        String[] id = new String[1];
        locked(() -> {
            Contents known = read();
            if (!known.exists) throw new IllegalStateException("The register of closed accounts (account.deletion.ledger-file) is not there; a replay needs it");
            if (!known.cut.isEmpty()) throw cutOff();
            requireCurrent(known);
            if (replaying(known)) id[0] = known.replay.path("id").asText();
            else append(known, List.of(marker(id[0] = java.util.UUID.randomUUID().toString(), "started")));
        });
        return id[0];
    }

    synchronized void finishReplay(String id) { locked(() -> append(usable(), List.of(marker(id, "finished")))); }

    private ObjectNode marker(String id, String state) {
        return json.createObjectNode().put("kind", "replay").put("id", id).put("state", state).put("at", Instant.now().toString());
    }

    private static boolean replaying(Contents contents) { return contents.replay != null && "started".equals(contents.replay.path("state").asText()); }

    /** Takes a closure out of the file altogether; only how many went stays. */
    synchronized void forget(String job) {
        if (desktop || file() == null) return;
        locked(() -> {
            Contents known = usable();
            if (!known.closures.containsKey(job)) return;
            try {
                StringBuilder kept = new StringBuilder();
                for (String line : new String(Files.readAllBytes(file()), 0, known.length, StandardCharsets.UTF_8).lines().toList()) {
                    JsonNode node = json.readTree(line);
                    if (!job.equals(node.path("id").asText()) && !"expired".equals(node.path("kind").asText())) kept.append(line).append('\n');
                }
                kept.append(json.createObjectNode().put("kind", "expired").put("expired", known.expired + 1)).append('\n');
                replace(kept.toString());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private void append(Contents known, List<ObjectNode> lines) {
        StringBuilder text = new StringBuilder();
        try {
            if (!known.exists) text.append(json.createObjectNode().put("kind", "ledger").put("site", site).put("instance", instance)).append('\n');
            lines.forEach(line -> text.append(line).append('\n'));
            if (!known.exists) replace(text.toString());
            else if (!text.isEmpty()) put(file(), known.length, text.toString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** All or nothing: a file that exists always has its first line. */
    private void replace(String text) throws IOException {
        Path file = file(), next = file.resolveSibling(file.getFileName() + ".new");
        Files.deleteIfExists(next);
        create(next);
        put(next, 0, text);
        Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        // Without this the old name can be back after a power cut. Windows can't open folders.
        if (posix(file)) try (FileChannel folder = FileChannel.open(file.getParent(), StandardOpenOption.READ)) { folder.force(true); }
    }

    /** Whatever follows {@code from} is a line a crash cut off. */
    private static void put(Path file, long from, String text) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(from).position(from);
            try {
                for (ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)); bytes.hasRemaining(); ) channel.write(bytes);
                channel.force(true);
            } catch (IOException e) {
                // A full disk, say. Half of what belongs together is not to stay.
                try {
                    channel.truncate(from);
                } catch (IOException again) {
                    e.addSuppressed(again);
                }
                throw e;
            }
        }
    }

    /** Never makes the folder: a missing one is more likely a disk that isn't there. */
    private static void create(Path file) throws IOException {
        if (posix(file))
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        else Files.createFile(file);
    }

    private static boolean posix(Path file) { return file.getFileSystem().supportedFileAttributeViews().contains("posix"); }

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

    /**
     * The file, as far as it can be added to. A last line without its end is dropped by the next write, so only if this
     * database will write it again. While a backup is being put right the database is the older of the two, and never can.
     */
    private Contents usable() {
        Contents known = read();
        if (known.cut.isEmpty()) return known;
        if (isolated || replaying(known) || !comesBack(known)) throw cutOff();
        log.warn("The last line of the register of closed accounts {} was cut off after {} bytes. This database has it in full and writes it again.", file(), known.cut.length());
        return known;
    }

    private boolean comesBack(Contents known) {
        for (ObjectNode line : unwritten(known)) if (bytes(line).startsWith(known.cut)) return true;
        // Or it is the start of a removal, which is on record here first: that closure is still untouched. Its number has to be readable.
        return known.cut.contains("\"version\"") && Boolean.TRUE.equals(transaction.execute(status -> jobs().stream()
                .filter(job -> UNTOUCHED.contains(job.getStatus()) && known.closures.containsKey(job.getId()) && !known.begun.contains(job.getId()))
                .anyMatch(job -> bytes(begins(known.closures.get(job.getId()))).startsWith(known.cut))));
    }

    private static String bytes(ObjectNode line) { return new String(line.toString().getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1); }

    private IllegalStateException cutOff() {
        return new IllegalStateException("The last line of the register of closed accounts " + file() + " is cut off, and this database can't write it again. "
                + "It may be the only record of a closure. Nothing was changed. Put back a complete copy, or have a person check that line (deploy/backup/README.md).");
    }

    /** Anything unreadable but a last line without its end is for a person to look at. */
    Contents read() {
        Map<String, ObjectNode> closures = new LinkedHashMap<>(), owners = new LinkedHashMap<>();
        Set<String> begun = new HashSet<>();
        Path file = file();
        if (file == null || !Files.exists(file)) return new Contents(false, closures, begun, owners, null, 0, 0, "");
        ObjectNode replay = null;
        long expired = 0;
        int length = 0, number = 0;
        String cut;
        try {
            byte[] bytes = Files.readAllBytes(file);
            for (int i = 0; i < bytes.length; i++) if (bytes[i] == '\n') length = i + 1;
            if (length == 0) throw unreadable(1);
            cut = new String(bytes, length, bytes.length - length, StandardCharsets.ISO_8859_1);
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
                    case "closure" -> {
                        String id = node.required("id").asText();
                        closures.put(id, node);
                        if (!UNTOUCHED.contains(node.path("status").asText())) begun.add(id);
                    }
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
        return new Contents(true, closures, begun, owners, replay, expired, length, cut);
    }

    private static IllegalStateException unreadable(int line) {
        return new IllegalStateException("The register of closed accounts can't be read at line " + line + "; put back its last good copy or have it repaired by hand");
    }

    private static String keyOf(JsonNode owner) { return owner.hasNonNull("uid") ? owner.path("uid").asText() : "#" + owner.required("project").asLong(); }

    // ---------- comparing with the database ----------

    @Override
    public void afterSingletonsInstantiated() {
        // Before anyone is served and before scheduled work starts.
        if (desktop) return;
        if (isolated) {
            usable();
            return;
        }
        requireComplete();
        // Right away: after another change to the same closure or project nothing here would match the half line any more.
        if (!read().cut.isEmpty()) write();
    }

    /** Refuses to go on with a database that is older than the file. */
    void requireComplete() {
        if (desktop) return;
        Contents known = usable();
        requireCurrent(known);
        Map<String, String> missing = missing(known);
        if (replaying(known)) missing.put("replay " + known.replay.path("id").asText(), "not finished");
        if (missing.isEmpty()) return;
        List<String> some = missing.entrySet().stream().limit(20).map(e -> e.getKey() + ": " + e.getValue()).toList();
        throw new IllegalStateException("This database does not match the register of closed accounts, as after a backup was put back: " + some + (missing.size() > 20 ? "…" : "")
                + ". Start with " + RestoreIsolation.PROPERTY + "=true to carry out what is missing first (deploy/backup/README.md).");
    }

    /**
     * Refuses a file that is not there or is an old copy: it lacks closures data was removed for. The file being behind on
     * anything else is normal, as it is written after the database.
     */
    private void requireCurrent(Contents known) {
        Instant now = Instant.now();
        List<String> unknown = transaction.execute(status -> jobs().stream()
                .filter(job -> !UNTOUCHED.contains(job.getStatus()) && !known.begun.contains(job.getId()))
                // Goes from the file first when its time is over (AccountClosureRetention).
                .filter(job -> job.getIdentityRemovalDueAt() == null || job.getIdentityRemovalDueAt().isAfter(now))
                .map(AccountDeletionJob::getId).toList());
        if (!unknown.isEmpty()) throw new IllegalStateException("The register of closed accounts (account.deletion.ledger-file) is not there or is an old copy. It doesn't know that data was removed for these closures: "
                + unknown.stream().limit(20).toList() + (unknown.size() > 20 ? "…" : "") + ". Put back its newest copy (deploy/backup/README.md).");
    }

    /** What the file says and the database doesn't, by closure or project. */
    Map<String, String> missing(Contents known) {
        Map<String, String> missing = new LinkedHashMap<>();
        transaction.executeWithoutResult(status -> {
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
            line.set("checkpoint", ofCheckpoint(job.getCheckpointJson() == null ? json.createObjectNode() : json.readTree(job.getCheckpointJson())));
            // As it will be read back, so that comparing the two works.
            return (ObjectNode) json.readTree(line.toString());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable closure checkpoint", e);
        }
    }

    /**
     * Not where files were that are still to be deleted: a replay finds those again in the rows and the storage that were
     * put back. What was left for a person is needed to tell it from what should have gone.
     */
    private ObjectNode ofCheckpoint(JsonNode checkpoint) {
        ObjectNode kept = only(OF_CHECKPOINT, checkpoint);
        // Closures registered before this file existed have the moment only. This server's zone is still the one it was made in.
        if (!kept.has("accountCreated") && kept.has("accountCreatedAt"))
            kept.put("accountCreated", LocalDateTime.ofInstant(Instant.parse(kept.path("accountCreatedAt").asText()), java.time.ZoneId.systemDefault()).toString());
        if (checkpoint.has("projects")) {
            var projects = kept.putArray("projects");
            checkpoint.path("projects").forEach(project -> projects.add(only(OF_PROJECT, project)));
        }
        return kept;
    }

    private ObjectNode only(List<String> fields, JsonNode from) {
        ObjectNode kept = json.createObjectNode();
        for (String field : fields) if (from.has(field)) kept.set(field, from.path(field));
        if (!from.path("left").isEmpty()) from.path("left").forEach(path -> kept.withArray("left").add(digest(path.asText())));
        return kept;
    }

    /** Of a path; a digest stays what it is. */
    static String digest(String path) { return path.startsWith(DIGEST) ? path : DIGEST + DigestUtils.sha256Hex(path); }

    /** Every project whose owner ever changed. */
    private List<ObjectNode> owners() {
        return entityManager.createQuery("select p.id, p.uid, p.userId, u.createdAt, p.ownerState, p.ownerRevision, p.cloudBillingOwnerId "
                        + "from Project p left join User u on u.id = p.userId where p.ownerRevision > 0 order by p.id", Object[].class).getResultList().stream()
                .map(p -> json.createObjectNode().put("kind", "owner").put("project", (Long) p[0]).put("uid", (String) p[1]).put("owner", (Long) p[2])
                        .put("ownerCreated", p[3] == null ? null : p[3].toString()).put("state", p[4] == null ? Project.OWNER_ACTIVE : (String) p[4])
                        .put("revision", ((Number) p[5]).longValue()).put("payer", (Long) p[6])).toList();
    }

    static Instant instant(LocalDateTime at) { return at == null ? null : at.atZone(ZoneId.systemDefault()).toInstant(); }
    private static String text(Instant at) { return at == null ? null : at.toString(); }
    static Instant instant(JsonNode at) { return at.isTextual() ? Instant.parse(at.asText()) : null; }

    /**
     * Whether an account here is the one a line is about: the same number, made at the same time. Not when either time is
     * unknown. The database keeps these times without a zone, and so they are written down: the server a backup is put back
     * on may be in another one.
     */
    static boolean sameAccount(LocalDateTime here, JsonNode written) {
        return here != null && written.isTextual() && Duration.between(here, LocalDateTime.parse(written.asText())).abs().toMillis() <= 1000;
    }
}
