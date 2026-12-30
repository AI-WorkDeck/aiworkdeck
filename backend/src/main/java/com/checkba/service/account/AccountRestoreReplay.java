// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.RestoreIsolation;
import com.checkba.model.entity.AccountDeletionJob;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountDeletionJobRepository;
import com.checkba.repository.ProjectCleanupRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectCleanupService;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBackupService;
import com.checkba.service.mobile.MobileVersionObjectService;
import com.checkba.service.site.SiteProfileService;
import com.checkba.storage.ProjectStorageResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * After a backup of the database was put back: carries out again every closure and change of owner the backup is too old to
 * know, from the file {@link AccountClosureLedger} keeps, then checks the result (dev-board#2715). Runs only on a server
 * started with {@code account.restore.isolated=true}, which serves nobody. The server can be opened when the report beside
 * the file says {@code "complete": true}; started normally before that, it stops by itself.
 *
 * <p>Nothing is deleted for an account or project whose number now belongs to something else. That is reported and keeps
 * the server closed.
 */
@Service
public class AccountRestoreReplay {
    private static final Logger log = LoggerFactory.getLogger(AccountRestoreReplay.class);
    private static final Set<String> FINISHED = Set.of(AccountDeletionExecutor.ONLINE_DONE, AccountDeletionExecutor.NEEDS_REVIEW, "COMPLETED");

    private final AccountDeletionExecutionProperties properties;
    private final AccountClosureLedger ledger;
    private final AccountClosureRegister register;
    private final AccountDeletionService accounts;
    private final AccountDeletionExecutor executor;
    private final AccountPersonalData personal;
    private final AccountDeletionJobRepository jobs;
    private final ProjectRepository projects;
    private final ProjectMemberRepository members;
    private final ProjectCleanupService cleanups;
    private final ProjectCleanupRepository cleaning;
    private final MobileBackupService backups;
    private final MobileVersionObjectService versionObjects;
    private final CloudStorageQuotaService quota;
    private final ProjectStorageResolver storage;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final String site;
    @Value("${account.sign-in-changes.reader:cloud}")
    private String instance;
    @Value("${" + RestoreIsolation.PROPERTY + ":false}")
    private boolean isolated;
    @PersistenceContext
    private EntityManager entityManager;

    private boolean applied;
    private String replay;
    /** Projects whose new owner the backup doesn't know, by number. Everyone is kept out until a person decides. */
    private final Set<Long> ownerless = new TreeSet<>();
    private JsonNode report = MissingNode.getInstance();

    AccountRestoreReplay(AccountDeletionExecutionProperties properties, AccountClosureLedger ledger, AccountClosureRegister register, AccountDeletionService accounts,
                         AccountDeletionExecutor executor, AccountPersonalData personal, AccountDeletionJobRepository jobs, ProjectRepository projects,
                         ProjectMemberRepository members, ProjectCleanupService cleanups, ProjectCleanupRepository cleaning, MobileBackupService backups,
                         MobileVersionObjectService versionObjects, CloudStorageQuotaService quota, ProjectStorageResolver storage, ObjectMapper json,
                         JdbcTemplate jdbc, PlatformTransactionManager transactions, SiteProfileService site) {
        this.properties = properties;
        this.ledger = ledger;
        this.register = register;
        this.accounts = accounts;
        this.executor = executor;
        this.personal = personal;
        this.jobs = jobs;
        this.projects = projects;
        this.members = members;
        this.cleanups = cleanups;
        this.cleaning = cleaning;
        this.backups = backups;
        this.versionObjects = versionObjects;
        this.quota = quota;
        this.storage = storage;
        this.json = json;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.site = site.statisticsSite();
    }

    /** Scheduled work is off on such a server. */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!isolated) return;
        Thread worker = new Thread(() -> {
            try {
                for (; ; Thread.sleep(60_000)) {
                    try {
                        if (round(Instant.now())) break;
                    } catch (RuntimeException e) {
                        // Ours name what to do; others may carry content.
                        log.error("Carrying closures out again failed and will be tried again: {}", e instanceof IllegalStateException ? e.toString() : e.getClass().getName());
                    }
                }
                log.info("Every closure since the backup has been carried out again. Restart without {} to open.", RestoreIsolation.PROPERTY);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "account-restore-replay");
        worker.setDaemon(true);
        worker.start();
    }

    JsonNode report() { return report; }

    /** One pass. True once nothing is missing any more, which is then on record. */
    synchronized boolean round(Instant now) {
        if (!applied) {
            replay = ledger.startReplay();
            ownerless.clear();
            reportFile().filter(r -> replay.equals(r.path("replay").asText())).ifPresent(r -> r.path("ownerless").forEach(id -> ownerless.add(id.asLong())));
            var known = ledger.read();
            passUsedNumbers(known);
            known.owners().values().forEach(line -> transaction.executeWithoutResult(status -> owner(line)));
            known.closures().values().forEach(line -> transaction.executeWithoutResult(status -> close(line)));
            applied = true;
        }
        register.settlePending();
        executor.run(now);
        cleanups.sweep();
        backups.cleanDeleted();
        versionObjects.cleanDeleted();
        ledger.sync();
        if (!check()) return false;
        ledger.finishReplay(replay);
        applied = false;
        return true;
    }

    // ---------- carrying out ----------

    /** New accounts and projects must not get a number the file knows as somebody else's. */
    private void passUsedNumbers(AccountClosureLedger.Contents known) {
        long[] highest = new long[2];
        for (JsonNode line : known.closures().values()) {
            highest[0] = Math.max(highest[0], line.path("user").asLong());
            for (JsonNode project : line.path("checkpoint").path("projects")) highest[1] = Math.max(highest[1], project.path("id").asLong());
        }
        for (JsonNode line : known.owners().values()) {
            highest[0] = Math.max(highest[0], line.path("owner").asLong());
            highest[1] = Math.max(highest[1], line.path("project").asLong());
        }
        startAfter("app_users", highest[0]);
        startAfter("project", highest[1]);
    }

    private void startAfter(String table, long number) {
        String database = jdbc.execute((java.sql.Connection connection) -> connection.getMetaData().getDatabaseProductName());
        if ("PostgreSQL".equals(database)) {
            String sequence = jdbc.queryForObject("select pg_get_serial_sequence(?, 'id')", String.class, table);
            // Also at the same number: a sequence that has not given its last_value out yet would still do so.
            if (jdbc.queryForObject("select last_value from " + sequence, Long.class) <= number)
                jdbc.queryForObject("select setval(cast(? as regclass), ?)", Long.class, sequence, number);
        } else {
            // The base is where counting began, not where it is.
            long taken = Math.max(number, jdbc.queryForObject("select coalesce(max(id), 0) from " + table, Long.class));
            Long next = jdbc.queryForObject("select identity_base from information_schema.columns where table_schema = 'public' and table_name = ? and column_name = 'id'", Long.class, table);
            if (next != null && next <= taken) jdbc.execute("alter table " + table + " alter column id restart with " + (taken + 1));
        }
    }

    /** Owners first: a closure then finds only the projects that were still the person's at the time. */
    private void owner(ObjectNode line) {
        Project project = projects.lockForImWrite(line.path("project").asLong()).orElse(null);
        long revision = line.path("revision").asLong();
        if (project == null || !AccountClosureLedger.isOf(line, project) || AccountClosureLedger.revision(project) > revision) return;
        String state = line.path("state").asText();
        Long former = project.getUserId(), owner = line.path("owner").asLong();
        if (Project.OWNER_ACTIVE.equals(state)) {
            User found = entityManager.find(User.class, owner);
            if (found == null || !AccountClosureLedger.sameAccount(found.getCreatedAt(), line.path("ownerCreated"))) {
                project.setOwnerState(Project.OWNER_UNVERIFIED);
                project.setOwnerRevision(revision + 1);
                ownerless.add(project.getId());
                return;
            }
        }
        quota.storageChanging(former);
        quota.storageChanging(owner);
        project.setUserId(owner);
        project.setCloudBillingOwnerId(line.hasNonNull("payer") ? line.path("payer").asLong() : null);
        project.setOwnerState(state);
        project.setOwnerRevision(revision);
        projects.saveAndFlush(project);
        if (!Project.OWNER_ACTIVE.equals(state)) return;
        admin(project.getId(), owner, true);
        // As when it was handed over; one who has closed their account since loses this again below.
        if (!owner.equals(former) && entityManager.find(User.class, former) != null) admin(project.getId(), former, false);
    }

    private void admin(Long project, Long user, boolean always) {
        ProjectMember member = members.findByProjectIdAndUserId(project, user).orElse(null);
        if (member != null && !always) return;
        if (member == null) {
            member = new ProjectMember();
            member.setProjectId(project);
            member.setUserId(user);
        }
        member.setRole("ADMIN");
        members.saveAndFlush(member);
    }

    private void close(ObjectNode line) {
        String id = line.path("id").asText();
        Long user = line.path("user").asLong();
        User account = entityManager.find(User.class, user, LockModeType.PESSIMISTIC_WRITE);
        AccountDeletionJob job = jobs.lockById(id).orElse(null);
        ObjectNode here = register.read(job == null ? null : job.getCheckpointJson());
        if (replay.equals(here.path("replay").asText())) return;
        if (someoneElse(account, line)) {
            // Reported by the check. The executor goes by the number, so it must not get to this one.
            if (job != null) {
                ledger.begin(id);
                job.setStatus(AccountDeletionExecutor.NEEDS_REVIEW);
            }
            return;
        }
        for (AccountDeletionJob other : jobs.lockOf(site, instance, user, List.of(AccountClosureRegister.PREPARING, AccountClosureRegister.ACCEPTED)))
            if (!other.getId().equals(id)) other.setStatus(AccountClosureRegister.ABORTED);

        // The file can be a minute behind the database it was written from.
        boolean newer = job != null && job.getVersion() > line.path("version").asLong();
        ObjectNode checkpoint = newer ? here : ((ObjectNode) line.path("checkpoint")).deepCopy();
        if (!newer) {
            if (job == null) {
                job = new AccountDeletionJob();
                job.setId(id);
                job.setSiteId(site);
                job.setInstanceId(instance);
                job.setUserId(user);
            }
            job.setEventId(line.path("event").asText());
            job.setExternalAccountId(line.path("account").asText(null));
            job.setRequestedAt(AccountClosureLedger.instant(line.path("requestedAt")));
            job.setClosedAt(AccountClosureLedger.instant(line.path("closedAt")));
            job.setOwnershipDecidedAt(AccountClosureLedger.instant(line.path("decidedAt")));
            job.setPolicyVersion(line.path("policy").asText());
            job.setLastCoveredBackupExpiresAt(AccountClosureLedger.instant(line.path("backupsUntil")));
            job.setIdentityRemovalDueAt(AccountClosureLedger.instant(line.path("removalDue")));
            // Files and uploads the restored rows still name.
            for (String known : List.of("inbox", "moved", "credentials")) add(checkpoint, here, known);
            addLeft(checkpoint, here);
            for (JsonNode project : here.path("projects")) for (JsonNode same : checkpoint.path("projects")) {
                if (!project.path("id").equals(same.path("id"))) continue;
                add((ObjectNode) same, project, "recordings");
                addLeft((ObjectNode) same, project);
            }
        }
        Instant closed = job.getClosedAt() == null ? Instant.now() : job.getClosedAt();
        if (!AccountClosureLedger.UNTOUCHED.contains(newer ? job.getStatus() : line.path("status").asText())) checkpoint.put("executed", true);
        checkpoint.remove("done");
        job.setCheckpointJson(checkpoint.toString());
        job.setFailureKind(null);
        job.setStatus(account == null ? AccountClosureRegister.REGISTERED : AccountClosureRegister.ACCEPTED);
        entityManager.persist(job);
        entityManager.flush();
        if (account != null) {
            register.register(user, null, null);
            accounts.deleteAgain(user, closed);
            // Bulk statements in there let go of everything loaded before.
            job = jobs.lockById(id).orElseThrow();
            ObjectNode registered = register.read(job.getCheckpointJson());
            add(registered, checkpoint, "credentials");
            checkpoint = registered;
        }
        job.setClosedAt(closed);
        checkpoint.put("replay", replay);
        if (job.getOwnershipDecidedAt() != null) review(checkpoint, user);
        job.setCheckpointJson(checkpoint.toString());
        entityManager.flush();
        jobs.moveVersion(id, Math.max(job.getVersion(), line.path("version").asLong()) + 1);
    }

    private static boolean someoneElse(User account, JsonNode line) {
        return account != null && !AccountClosureLedger.sameAccount(account.getCreatedAt(), line.path("checkpoint").path("accountCreated"));
    }

    private static void add(ObjectNode to, JsonNode from, String list) {
        if (from.path(list).isEmpty()) return;
        ArrayNode all = to.withArray(list);
        Set<JsonNode> known = new HashSet<>();
        all.forEach(known::add);
        from.path(list).forEach(one -> { if (known.add(one)) all.add(one); });
    }

    /** What was left for a person: the file has digests only, so the paths the database still has take their place. */
    private static void addLeft(ObjectNode to, JsonNode from) {
        for (JsonNode path : from.path("left")) {
            String digest = AccountClosureLedger.digest(path.asText());
            to.withArray("left").removeIf(known -> digest.equals(AccountClosureLedger.digest(known.asText())));
            to.withArray("left").add(path);
        }
    }

    /** What the person owns here and nobody decided on back then, or can't be taken over any more, is for a person to decide. */
    private void review(ObjectNode checkpoint, Long user) {
        ArrayNode decided = checkpoint.withArray("projects");
        for (Project project : entityManager.createQuery("select p from Project p where p.userId = :user order by p.id", Project.class).setParameter("user", user).getResultList()) {
            ObjectNode found = null;
            for (JsonNode one : decided) if (one.path("id").asLong() == project.getId() && AccountClosureLedger.isOf(one, project)) found = (ObjectNode) one;
            if (found == null) decided.addObject().put("id", project.getId()).put("uid", project.getUid()).put("outcome", "REVIEW");
            else if ("OWNERLESS".equals(found.path("outcome").asText()) && !Project.OWNER_OWNERLESS.equals(project.getOwnerState())) found.put("outcome", "REVIEW");
        }
    }

    // ---------- checking ----------

    /** Writes down what is still missing: numbers, tables and states only. */
    private boolean check() {
        var known = ledger.read();
        Map<String, String> problems = new LinkedHashMap<>(), waiting = new LinkedHashMap<>();
        for (JsonNode line : known.closures().values()) transaction.executeWithoutResult(status -> closure(line, problems, waiting));
        ledger.missing(known).forEach(problems::putIfAbsent);
        cleaning.findAll().forEach(row -> waiting.put("project " + row.getProjectId(), "files being removed"));

        ObjectNode now = json.createObjectNode().put("at", Instant.now().toString()).put("replay", replay)
                .put("complete", problems.isEmpty() && waiting.isEmpty()).put("closures", known.closures().size()).put("owners", known.owners().size());
        list(now.putArray("problems"), problems);
        list(now.putArray("waiting"), waiting);
        ownerless.forEach(now.putArray("ownerless")::add);
        report = now;
        try {
            Files.writeString(reportPath(), now.toPrettyString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return now.path("complete").asBoolean();
    }

    private static void list(ArrayNode to, Map<String, String> what) { what.forEach((which, why) -> to.addObject().put("what", which).put("why", why)); }

    private Path reportPath() { return Path.of(properties.getLedgerFile() + ".replay.json"); }

    private java.util.Optional<JsonNode> reportFile() {
        try {
            return Files.exists(reportPath()) ? java.util.Optional.of(json.readTree(reportPath().toFile())) : java.util.Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void closure(JsonNode line, Map<String, String> problems, Map<String, String> waiting) {
        String which = "closure " + line.path("id").asText();
        Long user = line.path("user").asLong();
        User account = entityManager.find(User.class, user);
        AccountDeletionJob job = entityManager.find(AccountDeletionJob.class, line.path("id").asText());
        if (someoneElse(account, line)) problems.put(which, "account " + user + (account.getCreatedAt() == null || !line.path("checkpoint").has("accountCreated")
                ? " may be someone else's: when it was made is not known" : " belongs to someone else now"));
        else if (account != null) problems.put(which, "account " + user + " is still there");
        else if (job != null) {
            ObjectNode checkpoint = register.read(job.getCheckpointJson());
            if (!properties.isExecutionEnabled()) {
                if (checkpoint.path("executed").asBoolean()) problems.put(which, "its data had been removed; switch on account.deletion.execution-enabled");
                else if (job.getOwnershipDecidedAt() == null) waiting.put(which, "projects not decided on");
            } else if (!FINISHED.contains(job.getStatus())) {
                waiting.put(which, job.getStatus() + (job.getFailureKind() == null ? "" : " " + job.getFailureKind()));
            } else {
                Map<String, Long> rows = personal.remaining(user);
                List<String> files = files(user, checkpoint);
                if (!rows.isEmpty()) problems.put(which, "rows left: " + rows);
                else if (!files.isEmpty()) problems.put(which, "files left: " + files);
            }
        }
    }

    /** Folders with files in them that should be gone and aren't already noted for review: the files may come from an older copy than the rows. */
    private List<String> files(Long user, JsonNode checkpoint) {
        Set<String> folders = new TreeSet<>(Set.of("clipboard/" + user, "favorites/" + user)), noted = new HashSet<>();
        checkpoint.path("left").forEach(path -> noted.add(AccountClosureLedger.digest(path.asText())));
        for (JsonNode project : checkpoint.path("projects")) {
            if (!"DELETE".equals(project.path("outcome").asText())) continue;
            folders.addAll(List.of("projects/" + project.path("id").asLong(), "repos/project-" + project.path("id").asLong() + ".git"));
            project.path("left").forEach(path -> noted.add(AccountClosureLedger.digest(path.asText())));
        }
        folders.removeIf(folder -> noted.contains(AccountClosureLedger.digest(folder)) || !holdsFiles(folder, noted));
        return List.copyOf(folders);
    }

    private boolean holdsFiles(String folder, Set<String> noted) {
        Path root = storage.globalRoot(), at = root.resolve(folder);
        if (!Files.exists(at)) return false;
        try (var all = Files.walk(at)) {
            return all.anyMatch(path -> !Files.isDirectory(path) && !noted.contains(AccountClosureLedger.digest(root.relativize(path).toString().replace('\\', '/'))));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
