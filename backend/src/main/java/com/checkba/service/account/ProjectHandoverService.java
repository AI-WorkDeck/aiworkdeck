// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.DesktopMode;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectHandoverRequest;
import com.checkba.model.entity.ProjectMember;
import com.checkba.repository.ProjectHandoverRequestRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.collab.DirectoryUnavailableException;
import com.checkba.service.lawfirm.LawFirmAuthority;
import com.checkba.service.messagecenter.MessageCenterService;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.version.cloud.CollabEvent;
import com.checkba.version.cloud.CollabEventService;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Gives a project a new owner after its owner closed their account (dev-board#2715).
 *
 * <p>A colleague takes over an ordinary project themselves; the owner of a law firm's matter is assigned by an
 * administrator of that firm, who neither becomes a member nor the owner by doing so. Ownership, the storage it counts
 * toward, the activity record and the notices to colleagues change in one transaction. Nothing of the former owner's
 * comes along: no credentials, consents or accepted prices, and a paused client assistant stays paused.
 *
 * <p>Before closing their account an owner may ask a colleague to take an ordinary project over. Nothing changes until
 * that colleague agrees; then ownership moves exactly as above, except that the former owner is still there and stays an
 * administrator of the project.
 *
 * <p>Lock order: account rows by id, then the project row, then the invitation. The firm directory is asked over the network before any lock.
 * Asking again for a change that already happened gives the same answer: the project's owner and revision show it.
 */
@Service
public class ProjectHandoverService {
    /**
     * @param canAssign only ever true for an administrator of the firm the matter belongs to
     * @param firmMatter without an owner, and its firm names the next one
     */
    public record Standing(String ownerState, long ownerRevision, boolean canClaim, boolean canAssign, boolean firmMatter) {}

    /** A matter of the firm that waits for a new owner, with the members who could become it. */
    public record Ownerless(Long id, String name, long ownerRevision, List<Candidate> candidates) {}

    public record Candidate(Long userId, String name, String role) {}

    /** @param name of the colleague asked; state is one of {@link ProjectHandoverRequest} */
    public record Invitation(Long id, Long toUserId, String name, String state, Instant expiresAt) {}

    /** What the colleague asked is shown. {@code bytes} is null when it can't be read just now. */
    public record Asked(Long id, String from, long ownerRevision, Instant expiresAt, Long bytes) {}

    static final Duration OPEN_FOR = Duration.ofDays(14), KEPT_FOR = Duration.ofDays(180);

    /** Why ownership did not change; {@link #kind} is stable for clients. */
    public static final class HandoverException extends RuntimeException {
        private final String kind;
        private final HttpStatus status;

        HandoverException(String kind, HttpStatus status, String text, Map<String, String> vars) {
            super(AccountClosureText.get(text, vars));
            this.kind = kind;
            this.status = status;
        }

        public String kind() { return kind; }
        public HttpStatus status() { return status; }
    }

    private final ProjectRepository projects;
    private final ProjectMemberRepository members;
    private final UserRepository users;
    private final ProjectHandoverRequestRepository requests;
    private final ProjectMemberService permissions;
    private final AccountClosureRegister closures;
    private final LawFirmAuthority firms;
    private final CloudStorageQuotaService quota;
    private final CollabEventService events;
    private final MessageCenterService messages;
    private final TransactionTemplate transaction;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AccountClosureLedger ledger;
    private final boolean desktop;

    public ProjectHandoverService(ProjectRepository projects, ProjectMemberRepository members, UserRepository users, ProjectHandoverRequestRepository requests, ProjectMemberService permissions,
                                  AccountClosureRegister closures, LawFirmAuthority firms, CloudStorageQuotaService quota, CollabEventService events, MessageCenterService messages,
                                  PlatformTransactionManager transactions, Environment environment) {
        this.projects = projects;
        this.members = members;
        this.users = users;
        this.requests = requests;
        this.permissions = permissions;
        this.closures = closures;
        this.firms = firms;
        this.quota = quota;
        this.events = events;
        this.messages = messages;
        this.transaction = new TransactionTemplate(transactions);
        // The request may have read the project before the locks; a transaction of its own reads everything afresh.
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.desktop = DesktopMode.isDesktop(environment);
    }

    /** What this person may do about the project's owner. May ask the firm directory: call it outside any lock. */
    public Standing standing(Long projectId, Long user) {
        Project project = projects.findById(projectId).orElseThrow(ProjectHandoverService::notEligible);
        long revision = revision(project);
        String state = desktop ? Project.OWNER_ACTIVE : state(project);
        if (!Project.OWNER_OWNERLESS.equals(state)) return new Standing(state, revision, false, false, false);
        if (project.getFirmId() != null) return new Standing(state, revision, false, permissions.managesMembers(projectId, user), true);
        return new Standing(state, revision, eligible(project, user), false, false);
    }

    /** Who the project belongs to, for a list its members read anyway; asks nobody else. */
    public String ownerState(Long projectId) {
        return desktop ? Project.OWNER_ACTIVE : projects.findById(projectId).map(this::state).orElse(Project.OWNER_ACTIVE);
    }

    /** The matters without an owner of the firm this person administers; empty for everyone else. */
    public List<Ownerless> ownerlessOfFirm(Long user) {
        String firm = desktop ? null : firmOfAdministrator(user);
        if (firm == null) return List.of();
        Map<Long, Boolean> colleagues = new HashMap<>(); // the directory is asked once about each person
        return projects.findOwnerlessOfFirm(firm).stream().map(p -> new Ownerless(p.getId(), p.getName(), revision(p),
                closures.editors(p.getId(), p.getUserId()).entrySet().stream()
                        .filter(e -> colleagues.computeIfAbsent(e.getKey(), id -> worksAt(firm, id)))
                        .map(e -> new Candidate(e.getKey(), closures.nameOf(e.getKey()), e.getValue())).toList())).toList();
    }

    /** The firm this person administers, or null. */
    private String firmOfAdministrator(Long user) {
        try {
            LawFirmAuthority.Member member = firms.current(user);
            return member != null && member.firmAdmin() ? member.firmId() : null;
        } catch (DirectoryUnavailableException e) {
            throw directoryUnavailable();
        } catch (IllegalArgumentException notInAFirm) {
            return null;
        }
    }

    private boolean worksAt(String firm, Long user) {
        LawFirmAuthority.FirmLookup found = firms.firmOf(user);
        if (found.standing() == LawFirmAuthority.FirmStanding.UNAVAILABLE_OR_UNKNOWN) throw directoryUnavailable();
        return firm.equals(found.firmId());
    }

    /**
     * What the firm's administrator does from the page the website and the desktop app share. The desktop app passes on
     * only ordinary answers, so a refusal becomes one of the exceptions that page already shows in words.
     */
    public Map<String, Object> firmAction(Long admin, String action, Map<String, Object> params) {
        try {
            Long project = number(params, "projectId");
            if (!"list".equals(action) && project == null) throw notEligible();
            switch (action) {
                case "list" -> { return Map.of("projects", ownerlessOfFirm(admin)); }
                case "addMember" -> {
                    if (administeredFirm(project, admin) == null || !(params.get("identifier") instanceof String who) || who.isBlank()) throw notEligible();
                    permissions.addMember(project, who, "PARTICIPANT", admin);
                }
                case "assign" -> {
                    Long expected = number(params, "expectedOwnerRevision");
                    if (!Boolean.TRUE.equals(params.get("confirmed")) || expected == null) throw notConfirmed();
                    assign(project, admin, number(params, "targetUserId"), expected);
                }
                default -> throw notEligible();
            }
            return Map.of();
        } catch (HandoverException refused) {
            throw new IllegalStateException(refused.getMessage(), refused);
        }
    }

    private static Long number(Map<String, Object> params, String key) {
        return params.get(key) instanceof Number n ? n.longValue() : null;
    }

    /** The person takes over a project that belongs to no firm. */
    public Standing claim(Long projectId, Long user, long expectedRevision) {
        return change(projectId, user, user, expectedRevision, null, null);
    }

    /** An administrator of the matter's firm names a member who can already edit it as its owner. */
    public Standing assign(Long projectId, Long admin, Long target, long expectedRevision) {
        if (desktop || target == null) throw notEligible();
        String firm = administeredFirm(projectId, admin);
        if (firm == null) return alreadyAssigned(projectId, admin, target, expectedRevision);
        if (!worksAt(firm, target)) throw new HandoverException("not_eligible", HttpStatus.FORBIDDEN, "handover.firmColleague", Map.of());
        return change(projectId, admin, target, expectedRevision, firm, null);
    }

    /** The answer to the same request sent again: once the matter has an owner, the firm has no say over it any more. */
    private Standing alreadyAssigned(Long projectId, Long admin, Long target, long expected) {
        Project project = projects.findById(projectId).orElseThrow(ProjectHandoverService::notEligible);
        if (project.getFirmId() == null || !Project.OWNER_ACTIVE.equals(state(project)) || !target.equals(project.getUserId())
                || revision(project) != expected + 1 || !project.getFirmId().equals(firmOfAdministrator(admin))) throw notEligible();
        return new Standing(Project.OWNER_ACTIVE, revision(project), false, false, false);
    }

    /** The owner asks a colleague. Asking the same person again gives the invitation already sent. */
    public Invitation invite(Long projectId, Long owner, Long target, long expected) {
        if (desktop || target == null || target.equals(owner)) throw notInvitable();
        return transaction.execute(status -> {
            Set<Long> locked = lockAccounts(Set.of(owner, target));
            Project project = projects.lockForImWrite(projectId).orElseThrow(ProjectHandoverService::notInvitable);
            if (!owner.equals(project.getUserId()) || !locked.contains(owner) || !Project.OWNER_ACTIVE.equals(state(project))) throw notInvitable();
            if (project.getFirmId() != null) throw firmDecides();
            if (!closures.editors(projectId, owner).containsKey(target)) throw notInvitable();
            if (revision(project) != expected) throw changed();

            Instant now = Instant.now();
            for (ProjectHandoverRequest open : requests.findByProjectIdAndState(projectId, ProjectHandoverRequest.PENDING)) {
                if (!stands(open, project, now)) {
                    boolean ranOut = !open.openAt(now);
                    requests.end(List.of(open.getId()), ranOut ? ProjectHandoverRequest.EXPIRED : ProjectHandoverRequest.CANCELLED, ranOut ? null : now, now);
                } else if (open.getToUserId().equals(target)) {
                    return new Invitation(open.getId(), target, closures.nameOf(target), open.getState(), open.getExpiresAt());
                } else {
                    throw new HandoverException("invitation_pending", HttpStatus.CONFLICT, "handover.invitationPending", Map.of("name", closures.nameOf(open.getToUserId())));
                }
            }
            ProjectHandoverRequest request = new ProjectHandoverRequest();
            request.setProjectId(projectId);
            request.setProjectUid(project.getUid());
            request.setFromUserId(owner);
            request.setToUserId(target);
            request.setExpectedRevision(expected);
            request.setState(ProjectHandoverRequest.PENDING);
            request.setCreatedAt(now);
            request.setExpiresAt(now.plus(OPEN_FOR));
            requests.saveAndFlush(request);
            tell(owner, List.of(target), project, ProjectHandoverRequestRepository.noticeKey(request.getId()), "handover_invited",
                    "handover.invited", closures.nameOf(owner), AccountClosureText.get("handover.invitedBody", Map.of()), "pending");
            return new Invitation(request.getId(), target, closures.nameOf(target), request.getState(), request.getExpiresAt());
        });
    }

    /** The colleague agrees, which makes the project theirs. */
    public Standing accept(Long projectId, Long invitation, Long user, long expected) {
        return change(projectId, user, user, expected, null, invitation);
    }

    public void decline(Long projectId, Long invitation, Long user) { end(projectId, invitation, user, ProjectHandoverRequest.DECLINED); }

    /** The owner takes the invitation back. */
    public void cancel(Long projectId, Long invitation, Long user) { end(projectId, invitation, user, ProjectHandoverRequest.CANCELLED); }

    private void end(Long projectId, Long invitation, Long user, String to) {
        if (desktop) throw notInvitable();
        boolean declined = ProjectHandoverRequest.DECLINED.equals(to);
        transaction.executeWithoutResult(status -> {
            // Who sent it to whom never changes, so that much is read before the locks; the row itself only after them.
            var people = requests.peopleOf(invitation, projectId).orElseThrow(ProjectHandoverService::notInvitable);
            if (!user.equals(declined ? people.getToUserId() : people.getFromUserId())) throw notInvitable();
            Set<Long> locked = lockAccounts(Set.of(people.getFromUserId(), people.getToUserId()));
            Project project = projects.lockForImWrite(projectId).orElseThrow(ProjectHandoverService::notInvitable);
            ProjectHandoverRequest request = requests.lockById(invitation).orElseThrow(ProjectHandoverService::notInvitable);
            if (to.equals(request.getState())) return;
            if (!ProjectHandoverRequest.PENDING.equals(request.getState())) throw ended();
            decide(request, to);
            if (declined && locked.contains(people.getFromUserId()))
                tell(user, List.of(people.getFromUserId()), project, "declined:" + invitation, "handover_declined", "handover.declined", closures.nameOf(user), "", "none");
        });
    }

    private void decide(ProjectHandoverRequest request, String to) {
        Instant now = Instant.now();
        request.setState(to);
        request.setDecidedAt(now);
        requests.saveAndFlush(request);
        requests.settleNotices(List.of(ProjectHandoverRequestRepository.noticeKey(request.getId())), ProjectHandoverRequest.CANCELLED.equals(to) ? "cancelled" : "done", now);
    }

    /** The invitation this person can answer now, or null. */
    public Asked askedOf(Long projectId, Long user) {
        if (desktop || user == null) return null;
        Instant now = Instant.now();
        ProjectHandoverRequest open = requests.findByProjectIdAndState(projectId, ProjectHandoverRequest.PENDING).stream()
                .filter(r -> user.equals(r.getToUserId())).findFirst().orElse(null);
        Project project = open == null ? null : projects.findById(projectId).orElse(null);
        if (project == null || !stands(open, project, now) || !closures.editors(projectId, project.getUserId()).containsKey(user)) return null;
        return new Asked(open.getId(), closures.nameOf(open.getFromUserId()), open.getExpectedRevision(), open.getExpiresAt(), quota.projectBytes(projectId));
    }

    private boolean stands(ProjectHandoverRequest request, Project project, Instant now) {
        return request.openAt(now) && request.getFromUserId().equals(project.getUserId()) && request.getExpectedRevision() == revision(project)
                && project.getFirmId() == null && Project.OWNER_ACTIVE.equals(state(project));
    }

    @Scheduled(fixedDelay = 86_400_000, initialDelay = 600_000)
    void tidyInvitations() {
        if (desktop) return;
        Instant now = Instant.now();
        transaction.executeWithoutResult(status -> {
            requests.end(requests.runOut(now), ProjectHandoverRequest.EXPIRED, null, now);
            requests.forget(now.minus(KEPT_FOR));
        });
    }

    private String administeredFirm(Long projectId, Long admin) {
        try {
            return permissions.administeredFirm(projectId, admin);
        } catch (DirectoryUnavailableException e) {
            throw directoryUnavailable();
        }
    }

    private Set<Long> lockAccounts(Set<Long> ids) {
        Set<Long> locked = new TreeSet<>();
        for (Long id : new TreeSet<>(ids)) if (users.lockStorageOwner(id).isPresent()) locked.add(id);
        return locked;
    }

    /**
     * @param firm the firm {@code actor} administers, or null when they take the project over themselves
     * @param invitation the owner's invitation they agree to, or null when there is no owner any more
     */
    private Standing change(Long projectId, Long actor, Long owner, long expected, String firm, Long invitation) {
        if (desktop) throw notEligible();
        Standing standing = transaction.execute(status -> {
            Long former = projects.readOwnerId(projectId);
            if (former == null) throw notEligible();
            List<Long> staff = closures.staff(projectId);
            Set<Long> accounts = new TreeSet<>(staff);
            accounts.addAll(List.of(actor, owner, former));
            Set<Long> locked = lockAccounts(accounts);
            Project project = projects.lockForImWrite(projectId).orElseThrow(ProjectHandoverService::notEligible);
            ProjectHandoverRequest request = invitation == null ? null : requests.lockById(invitation)
                    .filter(r -> r.getProjectId().equals(projectId) && r.getToUserId().equals(owner)).orElseThrow(ProjectHandoverService::notInvitable);

            ProjectMember member = members.findByProjectIdAndUserId(projectId, owner).orElse(null);
            if (member == null || !locked.contains(actor)) throw notEligible();
            String state = state(project);
            boolean owned = Project.OWNER_ACTIVE.equals(state), sameFirm = Objects.equals(firm, project.getFirmId());
            if (owned && sameFirm && owner.equals(project.getUserId()) && revision(project) == expected + 1) return new Standing(state, revision(project), false, false, false);
            // How the project stands is for colleagues who can edit it: a client or a reader isn't told.
            if (request == null && !closures.editors(projectId, project.getUserId()).containsKey(owner)) throw notEligible();
            if (!sameFirm) throw firm != null ? notEligible() : firmDecides();
            if (owned && request == null)
                throw new HandoverException("owner_changed", HttpStatus.CONFLICT, "handover.taken", Map.of("name", closures.nameOf(project.getUserId())));
            if (request != null) {
                if (!stands(request, project, Instant.now())) throw ended();
            } else if (!Project.OWNER_OWNERLESS.equals(state)) {
                throw new HandoverException("ownership_unverified", HttpStatus.CONFLICT, "handover.unverified", Map.of());
            }
            // former was read before the locks: the storage of someone else must not change.
            if (revision(project) != expected || !former.equals(project.getUserId())) throw changed();
            if (request != null) {
                if (!closures.editors(projectId, former).containsKey(owner)) throw notInvitable();
            } else if (firm == null && !eligible(project, owner)) throw notEligible();

            Long payer = project.getCloudBillingOwnerId();
            if (locked.contains(former)) quota.storageChanging(former);
            quota.storageChanging(owner);
            project.setUserId(owner);
            // A project that never counted toward anyone's storage still doesn't.
            if (payer != null) project.setCloudBillingOwnerId(owner);
            project.setOwnerState(Project.OWNER_ACTIVE);
            project.setOwnerRevision(expected + 1);
            member.setRole("ADMIN"); // as for whoever creates a project
            projects.saveAndFlush(project);
            if (request != null) {
                decide(request, ProjectHandoverRequest.ACCEPTED);
                // Owning it was all that let some owners in.
                if (locked.contains(former) && members.findByProjectIdAndUserId(projectId, former).isEmpty()) {
                    ProjectMember stays = new ProjectMember();
                    stays.setProjectId(projectId);
                    stays.setUserId(former);
                    stays.setRole("ADMIN");
                    members.saveAndFlush(stays);
                }
            }

            events.record(CollabEvent.Kind.OWNER_CHANGED, projectId, actor, null, null, null, null, owner, null);
            // Whoever joined since the locks were taken sees the new owner anyway.
            Set<Long> told = new LinkedHashSet<>(staff);
            if (request == null) told.remove(former); else told.add(former);
            told.removeIf(id -> id.equals(actor) || !locked.contains(id));
            tell(actor, List.copyOf(told), project, "owner:" + projectId + ":" + project.getOwnerRevision(), "owner_changed",
                    firm == null ? "handover.notice" : "handover.assigned", closures.nameOf(owner), "", "none");
            return new Standing(Project.OWNER_ACTIVE, expected + 1, false, false, false);
        });
        // On record outside the database at once; a backup put back would otherwise give the project to its former owner.
        if (ledger != null) ledger.write();
        return standing;
    }

    /** With the recipients' account rows already locked: publishing takes those locks too. */
    private void tell(Long sender, List<Long> recipients, Project project, String event, String kind, String titleKey, String name, String body, String state) {
        String title = AccountClosureText.get(titleKey, Map.of("name", name, "project", shortened(project.getName())));
        for (int from = 0; from < recipients.size(); from += 100)
            messages.publishAuthorizedBusiness(ProjectHandoverRequestRepository.NOTICES, AccountClosureText.get("handover.source", Map.of()), sender,
                    recipients.subList(from, Math.min(from + 100, recipients.size())), project.getId(), event, kind,
                    title.length() > 256 ? title.substring(0, 256) : title, body, state, Map.of());
    }

    /** Administrators come first; without one who can act, whoever else can edit the project. */
    private boolean eligible(Project project, Long user) {
        Map<Long, String> editors = closures.editors(project.getId(), project.getUserId());
        return editors.containsKey(user) && ("ADMIN".equals(editors.get(user)) || !editors.containsValue("ADMIN"));
    }

    /** An owner who is missing without a decision about it counts as undecided. */
    private String state(Project project) {
        if (project.getOwnerState() != null && !Project.OWNER_ACTIVE.equals(project.getOwnerState())) return project.getOwnerState();
        return users.existsById(project.getUserId()) ? Project.OWNER_ACTIVE : Project.OWNER_UNVERIFIED;
    }

    private static long revision(Project project) { return project.getOwnerRevision() == null ? 0 : project.getOwnerRevision(); }

    private static String shortened(String name) { return name == null ? "" : name.length() > 120 ? name.substring(0, 120) + "…" : name; }

    public static HandoverException notConfirmed() {
        return new HandoverException("not_confirmed", HttpStatus.BAD_REQUEST, "handover.confirmFirst", Map.of());
    }

    private static HandoverException directoryUnavailable() {
        return new HandoverException("directory_unavailable", HttpStatus.SERVICE_UNAVAILABLE, "handover.directoryUnavailable", Map.of());
    }

    private static HandoverException firmDecides() {
        return new HandoverException("firm_assignment_required", HttpStatus.FORBIDDEN, "handover.firmOnly", Map.of());
    }

    private static HandoverException changed() {
        return new HandoverException("owner_changed", HttpStatus.CONFLICT, "handover.changed", Map.of());
    }

    private static HandoverException ended() {
        return new HandoverException("invitation_ended", HttpStatus.CONFLICT, "handover.invitationEnded", Map.of());
    }

    private static HandoverException notInvitable() {
        return new HandoverException("not_eligible", HttpStatus.FORBIDDEN, "handover.notInvitable", Map.of());
    }

    private static HandoverException notEligible() {
        return new HandoverException("not_eligible", HttpStatus.FORBIDDEN, "handover.notEligible", Map.of());
    }
}
