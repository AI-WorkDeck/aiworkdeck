// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.DesktopMode;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.collab.DirectoryUnavailableException;
import com.checkba.service.lawfirm.LawFirmAuthority;
import com.checkba.service.messagecenter.MessageCenterService;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.version.cloud.CollabEvent;
import com.checkba.version.cloud.CollabEventService;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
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
 * <p>Lock order: account rows by id, then the project row. The firm directory is asked over the network before any lock.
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
    private final ProjectMemberService permissions;
    private final AccountClosureRegister closures;
    private final LawFirmAuthority firms;
    private final CloudStorageQuotaService quota;
    private final CollabEventService events;
    private final MessageCenterService messages;
    private final TransactionTemplate transaction;
    private final boolean desktop;

    public ProjectHandoverService(ProjectRepository projects, ProjectMemberRepository members, UserRepository users, ProjectMemberService permissions,
                                  AccountClosureRegister closures, LawFirmAuthority firms, CloudStorageQuotaService quota, CollabEventService events, MessageCenterService messages,
                                  PlatformTransactionManager transactions, Environment environment) {
        this.projects = projects;
        this.members = members;
        this.users = users;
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

    /** The matters without an owner of the firm this person administers; empty for everyone else. */
    public List<Ownerless> ownerlessOfFirm(Long user) {
        if (desktop) return List.of();
        LawFirmAuthority.Member member;
        try {
            member = firms.current(user);
        } catch (DirectoryUnavailableException e) {
            throw directoryUnavailable();
        } catch (IllegalArgumentException notInAFirm) {
            return List.of();
        }
        if (member == null || !member.firmAdmin() || member.firmId() == null) return List.of();
        return projects.findOwnerlessOfFirm(member.firmId()).stream().map(p -> new Ownerless(p.getId(), p.getName(), revision(p),
                closures.editors(p.getId(), p.getUserId()).entrySet().stream().map(e -> new Candidate(e.getKey(), name(e.getKey()), e.getValue())).toList())).toList();
    }

    /**
     * What the firm's administrator does from the page the website and the desktop app share. The desktop app passes on
     * only ordinary answers, so a refusal becomes one of the exceptions that page already shows in words.
     */
    public Map<String, Object> firmAction(Long admin, String action, Map<String, Object> params) {
        try {
            Long project = number(params, "projectId");
            if (!"list".equals(action) && (project == null || administeredFirm(project, admin) == null)) throw notEligible();
            switch (action) {
                case "list" -> { return Map.of("projects", ownerlessOfFirm(admin)); }
                case "addMember" -> permissions.addMember(project, String.valueOf(params.get("identifier")), "PARTICIPANT", admin);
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
        return change(projectId, user, user, expectedRevision, null);
    }

    /** An administrator of the matter's firm names a member who can already edit it as its owner. */
    public Standing assign(Long projectId, Long admin, Long target, long expectedRevision) {
        String firm = administeredFirm(projectId, admin);
        if (firm == null || target == null) throw notEligible();
        return change(projectId, admin, target, expectedRevision, firm);
    }

    private String administeredFirm(Long projectId, Long admin) {
        try {
            return permissions.administeredFirm(projectId, admin);
        } catch (DirectoryUnavailableException e) {
            throw directoryUnavailable();
        }
    }

    /** @param firm the firm {@code actor} administers, or null when they take the project over themselves */
    private Standing change(Long projectId, Long actor, Long owner, long expected, String firm) {
        if (desktop) throw notEligible();
        return transaction.execute(status -> {
            Long former = projects.readOwnerId(projectId);
            if (former == null) throw notEligible();
            List<Long> staff = closures.staff(projectId);
            Set<Long> accounts = new TreeSet<>(staff);
            accounts.addAll(List.of(actor, owner, former));
            Set<Long> locked = new TreeSet<>();
            for (Long id : accounts) if (users.lockStorageOwner(id).isPresent()) locked.add(id);
            Project project = projects.lockForImWrite(projectId).orElseThrow(ProjectHandoverService::notEligible);

            ProjectMember member = members.findByProjectIdAndUserId(projectId, owner).orElse(null);
            if (!Objects.equals(firm, project.getFirmId())) {
                if (firm != null || member == null) throw notEligible();
                throw new HandoverException("firm_assignment_required", HttpStatus.FORBIDDEN, "handover.firmOnly", Map.of());
            }
            if (member == null || !locked.contains(actor)) throw notEligible();
            String state = state(project);
            if (Project.OWNER_ACTIVE.equals(state)) {
                if (owner.equals(project.getUserId()) && revision(project) == expected + 1) return new Standing(state, revision(project), false, false, false);
                throw new HandoverException("owner_changed", HttpStatus.CONFLICT, "handover.taken", Map.of("name", name(project.getUserId())));
            }
            if (!Project.OWNER_OWNERLESS.equals(state))
                throw new HandoverException("ownership_unverified", HttpStatus.CONFLICT, "handover.unverified", Map.of());
            if (revision(project) != expected)
                throw new HandoverException("owner_changed", HttpStatus.CONFLICT, "handover.changed", Map.of());
            if (firm == null ? !eligible(project, owner) : !closures.editors(projectId, project.getUserId()).containsKey(owner)) throw notEligible();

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

            events.record(CollabEvent.Kind.OWNER_CHANGED, projectId, actor, null, null, null, null, owner, null);
            // Whoever joined since the locks were taken sees the new owner anyway.
            List<Long> told = new ArrayList<>(staff);
            told.removeIf(id -> id.equals(actor) || id.equals(former) || !locked.contains(id));
            String title = AccountClosureText.get(firm == null ? "handover.notice" : "handover.assigned",
                    Map.of("name", name(owner), "project", shortened(project.getName())));
            for (int from = 0; from < told.size(); from += 100)
                messages.publishAuthorizedBusiness("project-handover", AccountClosureText.get("handover.source", Map.of()), actor,
                        told.subList(from, Math.min(from + 100, told.size())), projectId, "owner:" + projectId + ":" + project.getOwnerRevision(),
                        "owner_changed", title.length() > 256 ? title.substring(0, 256) : title, "", "none", Map.of());
            return new Standing(Project.OWNER_ACTIVE, expected + 1, false, false, false);
        });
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

    private String name(Long user) {
        return users.findById(user).map(User::getDisplayName).map(LocalIdentityService::displayNameOf).orElseGet(AccountNames::deleted);
    }

    private static String shortened(String name) { return name == null ? "" : name.length() > 120 ? name.substring(0, 120) + "…" : name; }

    public static HandoverException notConfirmed() {
        return new HandoverException("not_confirmed", HttpStatus.BAD_REQUEST, "handover.confirmFirst", Map.of());
    }

    private static HandoverException directoryUnavailable() {
        return new HandoverException("directory_unavailable", HttpStatus.SERVICE_UNAVAILABLE, "handover.directoryUnavailable", Map.of());
    }

    private static HandoverException notEligible() {
        return new HandoverException("not_eligible", HttpStatus.FORBIDDEN, "handover.notEligible", Map.of());
    }
}
