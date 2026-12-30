// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.DesktopMode;
import com.checkba.model.entity.AccountDeletionJob;
import com.checkba.model.entity.MobileCaptureRemoval;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectHandoverRequest;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountDeletionJobRepository;
import com.checkba.repository.ProjectHandoverRequestRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ai.mcp.UserMcpConnectionService;
import com.checkba.service.lawfirm.LawFirmAuthority;
import com.checkba.service.lawfirm.LawFirmAuthority.FirmLookup;
import com.checkba.service.lawfirm.LawFirmAuthority.FirmStanding;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingClient.SignInChange;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The one register row behind every account closure on a server (dev-board#2715), whichever route it came by.
 *
 * <p>PREPARING is written before the website is asked, ACCEPTED once it has agreed, REGISTERED in the transaction that
 * deletes the account; ABORTED when the website refused. With REGISTERED every project of that person stops taking
 * changes. What becomes of each project is decided right after, one short transaction per project, and a decision that
 * was interrupted is finished by the next round. This class never deletes project content.
 *
 * <p>The desktop app is one person's own computer: nothing is registered there.
 */
@Service
public class AccountClosureRegister {
    /** The retention rules a closure was registered under. */
    static final String POLICY_VERSION = "2026-12-29";
    static final String PREPARING = "PREPARING", ACCEPTED = "ACCEPTED", REGISTERED = "REGISTERED", ABORTED = "ABORTED";
    /** Not one of the reasons assignments resume from by themselves. */
    static final String PAUSED_BY_CLOSURE = "ACCOUNT_CLOSED";

    /** DELETE and REVIEW leave the project undecided to everyone else; only OWNERLESS can be taken over. */
    enum Outcome { DELETE, OWNERLESS, REVIEW }

    private static final Logger log = LoggerFactory.getLogger(AccountClosureRegister.class);

    private final AccountDeletionJobRepository jobs;
    private final ProjectRepository projects;
    private final ProjectHandoverRequestRepository invitations;
    private final LawFirmAuthority firms;
    private final AccountService accounts;
    private final CloudStorageQuotaService quota;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final boolean desktop;
    private final String site;
    @Value("${account.sign-in-changes.reader:cloud}")
    private String instance;
    @Value("${lawfirm.case-library:false}")
    private boolean caseLibrary;
    @PersistenceContext
    private EntityManager entityManager;

    public AccountClosureRegister(AccountDeletionJobRepository jobs, ProjectRepository projects, ProjectHandoverRequestRepository invitations, LawFirmAuthority firms, AccountService accounts, CloudStorageQuotaService quota, ObjectMapper json,
                                  PlatformTransactionManager transactions, Environment environment, SiteProfileService site) {
        this.jobs = jobs;
        this.projects = projects;
        this.invitations = invitations;
        this.firms = firms;
        this.accounts = accounts;
        this.quota = quota;
        this.json = json;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.desktop = DesktopMode.isDesktop(environment);
        this.site = site.statisticsSite();
    }

    /**
     * Writes the request down before the website is asked to close anything. A request still open for this person is used
     * again. Asks the account directory over the network first, so call it outside any transaction.
     *
     * @param confirmed projects the person said nobody else took part in
     * @return the register row, or null on the desktop
     */
    public String prepare(Long userId, String externalAccountId, Collection<Long> confirmed) {
        if (desktop) return null;
        FirmLookup firm = firms.firmOf(userId);
        return transaction.execute(status -> {
            User closing = entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
            if (closing == null) return null;
            AccountDeletionJob job = jobs.lockOf(site, instance, userId, List.of(PREPARING, ACCEPTED)).stream().findFirst()
                    .orElseGet(() -> blank(userId, "app:" + UUID.randomUUID(), PREPARING, Instant.now()));
            job.setExternalAccountId(externalAccountId);
            Set<Long> own = new HashSet<>(entityManager.createQuery("select p.id from Project p where p.userId = :user", Long.class)
                    .setParameter("user", userId).getResultList());
            ObjectNode checkpoint = json.createObjectNode();
            rememberWho(checkpoint, closing);
            checkpoint.put("firm", standing(job.getCheckpointJson(), firm.standing()).name());
            ArrayNode ids = checkpoint.putArray("confirmed");
            confirmed.stream().filter(own::contains).distinct().sorted().forEach(ids::add);
            job.setCheckpointJson(checkpoint.toString());
            return jobs.save(job).getId();
        });
    }

    /**
     * An earlier try may already have closed the website account, after which the directory no longer knows this person's
     * firm. Two different answers therefore count as not knowing.
     */
    private FirmStanding standing(String earlier, FirmStanding now) {
        String before = read(earlier).path("firm").asText(null);
        return before == null || before.equals(now.name()) ? now : FirmStanding.UNAVAILABLE_OR_UNKNOWN;
    }

    /** The website agreed. Does nothing when its notice already finished this closure. */
    public void accept(String job) { leavePreparing(job, ACCEPTED, null); }

    /** The website refused: nothing was closed. */
    public void abort(String job, String kind) { leavePreparing(job, ABORTED, kind); }

    private void leavePreparing(String job, String to, String failure) {
        if (job != null) transaction.executeWithoutResult(status -> jobs.leavePreparing(job, to, failure));
    }

    /**
     * Registers the closure in the caller's transaction, with the account row already locked: from the commit on nobody
     * writes to this person's projects and nothing runs in their name.
     *
     * @param notice the website's notice, or null when the person closed the account in the app
     * @return the register row, or null on the desktop
     */
    public String register(Long userId, String externalAccountId, SignInChange notice) {
        if (desktop) return null;
        AccountDeletionJob job = jobs.lockOf(site, instance, userId, List.of(PREPARING, ACCEPTED)).stream().findFirst()
                .orElseGet(() -> blank(userId, "app:" + UUID.randomUUID(), REGISTERED, Instant.now()));
        if (externalAccountId != null) job.setExternalAccountId(externalAccountId);
        if (notice != null) {
            job.setEventId(eventId(notice));
            if (notice.at().isBefore(job.getRequestedAt())) job.setRequestedAt(notice.at());
        }
        job.setStatus(REGISTERED);
        job.setClosedAt(Instant.now());
        ObjectNode checkpoint = read(job.getCheckpointJson());
        User closing = entityManager.find(User.class, userId);
        if (closing != null) rememberWho(checkpoint, closing);
        rememberFiles(checkpoint, userId);
        rememberCredentials(checkpoint, userId);
        job.setCheckpointJson(checkpoint.toString());
        jobs.save(job);
        entityManager.flush();

        LocalDateTime now = LocalDateTime.now();
        entityManager.createQuery("update Project p set p.ownerState = 'UNVERIFIED', p.ownerRevision = coalesce(p.ownerRevision, 0) + 1 "
                + "where p.userId = :user and (p.ownerState is null or p.ownerState = 'ACTIVE')").setParameter("user", userId).executeUpdate();
        // Neither side can still answer; what the notices say keeps up without locking the other person's account.
        invitations.end(invitations.openOf(userId), ProjectHandoverRequest.CANCELLED, Instant.now(), Instant.now());
        // Single columns, as every other status change beside a publish.
        entityManager.createQuery("update ClientAgent a set a.status = 'PAUSED', a.updatedAt = :now where a.status = 'ACTIVE' and "
                        + "(a.ownerUserId = :user or a.projectId in (select p.id from Project p where p.userId = :user))")
                .setParameter("user", userId).setParameter("now", Instant.now()).executeUpdate();
        entityManager.createQuery("update AssistantAssignment a set a.state = 'PAUSED', a.pausedReason = :reason, a.pausedAt = :now, "
                        + "a.updatedAt = :now, a.version = coalesce(a.version, 0) + 1 where a.userId = :user and a.state = 'ACTIVE'")
                .setParameter("reason", PAUSED_BY_CLOSURE).setParameter("user", userId).setParameter("now", now).executeUpdate();
        // Colleagues' assignments in the projects that now have no owner could only fail, after reserving the cost.
        entityManager.createQuery("update AssistantAssignment a set a.state = 'PAUSED', a.pausedReason = :reason, a.pausedAt = :now, "
                        + "a.updatedAt = :now, a.version = coalesce(a.version, 0) + 1 where a.state = 'ACTIVE' "
                        + "and a.projectId in (select p.id from Project p where p.userId = :user)")
                .setParameter("reason", com.checkba.service.assignment.AssignmentTexts.NO_OWNER).setParameter("user", userId).setParameter("now", now).executeUpdate();
        return job.getId();
    }

    /** The number alone does not tell people apart once a backup was put back. */
    private static void rememberWho(ObjectNode checkpoint, User closing) {
        Instant created = AccountClosureLedger.instant(closing.getCreatedAt());
        if (created != null) checkpoint.put("accountCreatedAt", created.toString()).put("accountCreated", closing.getCreatedAt().toString());
    }

    /** Adds where files are that only a row about to be deleted or cleared names. */
    void rememberFiles(ObjectNode checkpoint, Long user) {
        ArrayNode inbox = checkpoint.withArray("inbox"), moved = checkpoint.withArray("moved");
        for (String table : List.of("MobileMediaInbox", "MobileTransferRequest"))
            entityManager.createQuery("select x.storagePath from " + table + " x where x.userId = :user and x.storagePath is not null", String.class)
                    .setParameter("user", user).getResultList().forEach(inbox::add);
        entityManager.createQuery("select r from MobileCaptureRemoval r where r.accountScope = :scope and r.state <> 'DONE'", MobileCaptureRemoval.class)
                .setParameter("scope", "cloud:" + user).getResultList()
                .forEach(r -> moved.addObject().put("path", r.getQuarantinePath()).put("file", r.getFileId()).put("uid", r.getFileUid()));
    }

    /**
     * Some connections are kept under a digest of the person and the website account they were made with, which cannot be
     * computed any more once the rows naming that account are gone. CourtListenerConnectorService uses the same digest
     * as UserMcpConnectionService.
     */
    private void rememberCredentials(ObjectNode checkpoint, Long user) {
        Set<String> signedInWith = new TreeSet<>(Set.of("local"));
        for (String table : List.of("CloudConnection", "TrialBalance"))
            signedInWith.addAll(entityManager.createQuery("select x.accountFingerprint from " + table + " x where x.userId = :user "
                    + "and x.accountFingerprint is not null", String.class).setParameter("user", user).getResultList());
        String current = accounts.accountFingerprintOrNull();
        if (current != null) signedInWith.add(current);
        ArrayNode credentials = checkpoint.putArray("credentials");
        signedInWith.forEach(account -> credentials.add(UserMcpConnectionService.ownerDigest(user, account)));
    }

    /** A notice about an account the app has already deleted here. Takes no account lock: there is no row left to lock. */
    public void claim(SignInChange notice) {
        if (!desktop) jobs.claim(site, instance, notice.accountId(), eventId(notice), notice.at());
    }

    /** Closures the website agreed to whose deletion here never committed. */
    public List<AccountDeletionJob> acceptedBefore(Instant before) {
        return desktop ? List.of() : jobs.acceptedBefore(site, instance, before);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void settlePending() {
        if (desktop) return;
        for (String job : jobs.undecided(site, instance)) {
            try {
                settle(job);
            } catch (RuntimeException e) {
                log.warn("Deciding on the projects of a closed account will be retried: job={}, {}", job, e.getClass().getSimpleName());
            }
        }
    }

    /** Decides on every project the closed account still owns, then marks the row as decided. Safe to repeat. */
    public void settle(String jobId) {
        AccountDeletionJob job = jobId == null ? null : jobs.findById(jobId).orElse(null);
        if (job == null || !REGISTERED.equals(job.getStatus()) || job.getOwnershipDecidedAt() != null) return;
        ObjectNode checkpoint = read(job.getCheckpointJson());
        FirmStanding standing = FirmStanding.valueOf(checkpoint.path("firm").asText(FirmStanding.UNAVAILABLE_OR_UNKNOWN.name()));
        Set<Long> confirmed = new HashSet<>();
        checkpoint.path("confirmed").forEach(id -> confirmed.add(id.asLong()));

        ArrayNode decided = json.createArrayNode();
        for (Long id : transaction.execute(status -> entityManager.createQuery(
                "select p.id from Project p where p.userId = :user order by p.id", Long.class).setParameter("user", job.getUserId()).getResultList())) {
            Decision decision = decide(id, job.getUserId(), standing, confirmed.contains(id));
            if (decision != null) decided.addObject().put("id", id).put("uid", decision.uid()).put("outcome", decision.outcome().name());
        }
        transaction.executeWithoutResult(status -> {
            AccountDeletionJob row = jobs.lockById(jobId).orElseThrow();
            if (row.getOwnershipDecidedAt() != null) return;
            ObjectNode saved = read(row.getCheckpointJson());
            saved.remove("confirmed");
            saved.set("projects", decided);
            row.setCheckpointJson(saved.toString());
            row.setOwnershipDecidedAt(Instant.now());
        });
    }

    private record Decision(String uid, Outcome outcome) {}

    private Decision decide(Long id, Long owner, FirmStanding standing, boolean confirmed) {
        // A failed query spoils a PostgreSQL transaction, so the traces are read in one of their own: failing counts as a trace.
        boolean traces = readOr(true, () -> hasTraces(id, owner));
        boolean colleague = readOr(false, () -> !editors(id, owner).isEmpty());
        return transaction.execute(status -> {
            Project project = projects.lockForImWrite(id).orElse(null);
            if (project == null || !owner.equals(project.getUserId())) return null;
            if (Project.OWNER_OWNERLESS.equals(project.getOwnerState())) return new Decision(project.getUid(), Outcome.OWNERLESS);
            Outcome outcome = outcome(project, traces, colleague, standing, confirmed);
            String state = outcome == Outcome.OWNERLESS ? Project.OWNER_OWNERLESS : Project.OWNER_UNVERIFIED;
            if (!state.equals(project.getOwnerState())) {
                project.setOwnerState(state);
                project.setOwnerRevision((project.getOwnerRevision() == null ? 0 : project.getOwnerRevision()) + 1);
            }
            return new Decision(project.getUid(), outcome);
        });
    }

    /** First match wins. Anything that can't be told for certain goes to review: neither deleted nor open to take over. */
    private Outcome outcome(Project project, boolean traces, boolean colleague, FirmStanding standing, boolean confirmed) {
        if (project.isHiddenWorkspace()) return traces ? Outcome.REVIEW : Outcome.DELETE;
        if (project.getFirmId() != null) return Outcome.OWNERLESS;
        boolean noFirm = standing == FirmStanding.CONFIRMED_NO_FIRM || standing == FirmStanding.NO_BINDING && !caseLibrary;
        if (!noFirm) return Outcome.REVIEW;
        if (!traces) return confirmed ? Outcome.DELETE : Outcome.REVIEW;
        return colleague ? Outcome.OWNERLESS : Outcome.REVIEW;
    }

    /**
     * @param bytes null when it can't be read just now
     * @param candidates colleagues who could be asked to take it over; none where that isn't the owner's to decide
     * @param invitation how the last one sent for this owner stands, or null
     */
    public record PreviewItem(Long projectId, String name, String group, long ownerRevision, Long bytes,
                              List<ProjectHandoverService.Candidate> candidates, ProjectHandoverService.Invitation invitation) {}
    public record Preview(List<PreviewItem> items, int page, int size, long total, boolean hasMore) {}
    static final int PREVIEW_SIZE = 20;

    /**
     * What would become of this person's projects if they closed their account now, assuming they confirm for each project
     * nobody else took part in. Changes nothing; the decision itself is made again at closing. Asks the account directory
     * over the network, so call it outside any transaction.
     */
    public Preview preview(Long userId, int page) {
        int at = Math.max(0, page);
        if (desktop) return new Preview(List.of(), at, PREVIEW_SIZE, 0, false);
        Page<Project> found = projects.findListedOfOwner(userId, Project.HIDDEN_TYPES, PageRequest.of(at, PREVIEW_SIZE));
        FirmLookup firm = found.isEmpty() ? null : firms.firmOf(userId);
        List<PreviewItem> items = found.getContent().stream().map(project -> {
            Long id = project.getId();
            boolean traces = readOr(true, () -> hasTraces(id, userId));
            Map<Long, String> editors = readOr(Map.of(), () -> editors(id, userId));
            String group = switch (outcome(project, traces, !editors.isEmpty(), firm.standing(), true)) {
                case DELETE -> "DELETE_WITH_ACCOUNT";
                case OWNERLESS -> project.getFirmId() == null ? "SHARED" : "FIRM";
                case REVIEW -> "REVIEW";
            };
            long revision = project.getOwnerRevision() == null ? 0 : project.getOwnerRevision();
            boolean asks = project.getFirmId() == null;
            return new PreviewItem(id, project.getName(), group, revision, quota.projectBytes(id),
                    asks ? editors.entrySet().stream().map(e -> new ProjectHandoverService.Candidate(e.getKey(), nameOf(e.getKey()), e.getValue())).toList() : List.of(),
                    asks ? lastInvitation(id, userId, revision) : null);
        }).toList();
        return new Preview(items, at, PREVIEW_SIZE, found.getTotalElements(), found.hasNext());
    }

    private ProjectHandoverService.Invitation lastInvitation(Long project, Long owner, long revision) {
        return invitations.findFirstByProjectIdAndFromUserIdAndExpectedRevisionOrderByIdDesc(project, owner, revision)
                .filter(r -> !ProjectHandoverRequest.CANCELLED.equals(r.getState()))
                .map(r -> new ProjectHandoverService.Invitation(r.getId(), r.getToUserId(), nameOf(r.getToUserId()),
                        ProjectHandoverRequest.PENDING.equals(r.getState()) && !r.openAt(Instant.now()) ? ProjectHandoverRequest.EXPIRED : r.getState(), r.getExpiresAt()))
                .orElse(null);
    }

    /** How this person is shown to others now. */
    String nameOf(Long user) {
        User found = entityManager.find(User.class, user);
        return found == null ? AccountNames.deleted() : LocalIdentityService.displayNameOf(found.getDisplayName());
    }

    /** Any sign that somebody other than the owner has had to do with this project, whether or not they still do. */
    boolean hasTraces(Long project, Long owner) {
        for (String others : List.of(
                "ProjectMember x where x.projectId = :project and x.userId <> :owner",
                "ImConversation x where x.projectId = :project or (x.agentProjectId = :project and x.ownerId <> :owner)",
                "CollabEvent x where x.projectId = :project and (x.actorUserId <> :owner or (x.targetUserId is not null and x.targetUserId <> :owner))")) {
            if (entityManager.createQuery("select count(x) from " + others, Long.class)
                    .setParameter("project", project).setParameter("owner", owner).getSingleResult() > 0) return true;
        }
        for (String entity : List.of("ProjectInvitation", "DdRequest", "ClientAgent",
                "LawFirmMatterIntake", "LawFirmTimeEntry", "LawFirmBill", "LawFirmInvoice")) {
            if (entityManager.createQuery("select count(x) from " + entity + " x where x.projectId = :project", Long.class)
                    .setParameter("project", project).getSingleResult() > 0) return true;
        }
        return false;
    }

    /** Whoever could take the project over: can edit it, isn't a client, and isn't closing their own account. With their role. */
    Map<Long, String> editors(Long project, Long owner) {
        Map<Long, String> editors = new TreeMap<>();
        entityManager.createQuery("select m.userId, m.role " + STAFF + "and m.userId <> :owner and m.role in ('ADMIN', 'PARTICIPANT')", Object[].class)
                .setParameter("project", project).setParameter("owner", owner).getResultList()
                .forEach(m -> { if (!isClosing((Long) m[0])) editors.put((Long) m[0], (String) m[1]); });
        return editors;
    }

    /** Everyone in the project who isn't a client. */
    List<Long> staff(Long project) {
        return entityManager.createQuery("select m.userId " + STAFF + "and m.role not like 'CLIENT%'", Long.class).setParameter("project", project).getResultList();
    }

    private static final String STAFF = "from ProjectMember m, User u where u.id = m.userId and m.projectId = :project "
            + "and (u.role is null or upper(u.role) <> 'CLIENT') ";

    /** Whether this person's account is being closed here. */
    public boolean isClosing(Long user) { return !desktop && jobs.isClosing(site, instance, user); }

    private <T> T readOr(T ifUnreadable, Supplier<T> question) {
        try {
            return transaction.execute(status -> question.get());
        } catch (RuntimeException e) {
            log.warn("Could not check who took part in a project of a closed account: {}", e.getClass().getSimpleName());
            return ifUnreadable;
        }
    }

    private AccountDeletionJob blank(Long userId, String event, String status, Instant at) {
        AccountDeletionJob job = new AccountDeletionJob();
        job.setId(UUID.randomUUID().toString());
        job.setSiteId(site);
        job.setInstanceId(instance);
        job.setEventId(event);
        job.setUserId(userId);
        job.setRequestedAt(at);
        job.setPolicyVersion(POLICY_VERSION);
        job.setStatus(status);
        return job;
    }

    /** With the time: the website's numbers start over when its database is restored. */
    private static String eventId(SignInChange notice) { return "signin-change:" + notice.id() + ":" + notice.at().toEpochMilli(); }

    /** Changes the checkpoint of a registered closure, in a transaction of its own. */
    void note(String jobId, Consumer<ObjectNode> change) {
        transaction.executeWithoutResult(status -> {
            AccountDeletionJob job = jobs.lockById(jobId).orElseThrow();
            ObjectNode checkpoint = read(job.getCheckpointJson());
            change.accept(checkpoint);
            job.setCheckpointJson(checkpoint.toString());
        });
    }

    ObjectNode read(String checkpoint) {
        try {
            return checkpoint == null ? json.createObjectNode() : (ObjectNode) json.readTree(checkpoint);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable closure checkpoint", e);
        }
    }
}
