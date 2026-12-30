// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.model.entity.AccountBinding;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.service.account.AccountClosureRegister;
import com.checkba.service.account.ProjectHandoverService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** What closing an account would mean for each project, and giving a project a new owner afterwards (dev-board#2715). */
@RestController
@RequestMapping("/api")
public class ProjectHandoverController {
    /** @param expectedOwnerRevision the revision the person was looking at when they confirmed */
    public record Request(Long targetUserId, Long expectedOwnerRevision, Boolean confirmed) {}

    /** @param projectIds projects the person said nobody else took part in */
    public record Confirmation(List<Long> projectIds) {}

    private final ProjectHandoverService handover;
    private final AccountClosureRegister closures;
    private final AccountBindingRepository bindings;

    public ProjectHandoverController(ProjectHandoverService handover, AccountClosureRegister closures, AccountBindingRepository bindings) {
        this.handover = handover;
        this.closures = closures;
        this.bindings = bindings;
    }

    /** Changes nothing and asks no billing service. */
    @GetMapping("/account/closure-preview")
    public Map<String, Object> closurePreview(@RequestParam(defaultValue = "0") int page,
                                              @RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(closures.preview(user(session), page));
    }

    /**
     * What the person confirmed on the website, kept for when the website closes the account a moment later. The last
     * answer counts; nothing is closed or held back here.
     */
    @PostMapping("/account/closure-confirmations")
    public Map<String, Object> confirm(@RequestBody Confirmation request,
                                       @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Long user = user(session);
        List<Long> ids = request.projectIds() == null ? List.of() : request.projectIds().stream().filter(Objects::nonNull).toList();
        closures.prepare(user, bindings.findByUserId(user).map(AccountBinding::getExternalAccountId).orElse(null), ids);
        return ok(Map.of());
    }

    @PostMapping("/projects/{id}/claim-ownership")
    public Map<String, Object> claim(@PathVariable Long id, @RequestBody Request request,
                                     @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Long user = user(session);
        return ok(handover.claim(id, user, confirmed(request)));
    }

    /** The owner asks a colleague to take the project over; nothing changes until they agree. */
    @PostMapping("/projects/{id}/handover-invitations")
    public Map<String, Object> invite(@PathVariable Long id, @RequestBody Request request,
                                      @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Long user = user(session);
        if (request.expectedOwnerRevision() == null) throw ProjectHandoverService.notConfirmed();
        return ok(handover.invite(id, user, request.targetUserId(), request.expectedOwnerRevision()));
    }

    @PostMapping("/projects/{id}/handover-invitations/{inviteId}/accept")
    public Map<String, Object> accept(@PathVariable Long id, @PathVariable Long inviteId, @RequestBody Request request,
                                      @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Long user = user(session);
        return ok(handover.accept(id, inviteId, user, confirmed(request)));
    }

    @PostMapping("/projects/{id}/handover-invitations/{inviteId}/decline")
    public Map<String, Object> decline(@PathVariable Long id, @PathVariable Long inviteId,
                                       @RequestHeader(value = "X-Session-Id", required = false) String session) {
        handover.decline(id, inviteId, user(session));
        return ok(Map.of());
    }

    @PostMapping("/projects/{id}/handover-invitations/{inviteId}/cancel")
    public Map<String, Object> cancel(@PathVariable Long id, @PathVariable Long inviteId,
                                      @RequestHeader(value = "X-Session-Id", required = false) String session) {
        handover.cancel(id, inviteId, user(session));
        return ok(Map.of());
    }

    @GetMapping("/lawfirm/projects/ownerless")
    public Map<String, Object> ownerless(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        return ok(handover.ownerlessOfFirm(user(session)));
    }

    @PostMapping("/lawfirm/projects/{id}/assign-owner")
    public Map<String, Object> assign(@PathVariable Long id, @RequestBody Request request,
                                      @RequestHeader(value = "X-Session-Id", required = false) String session) {
        Long user = user(session);
        return ok(handover.assign(id, user, request.targetUserId(), confirmed(request)));
    }

    private static long confirmed(Request request) {
        if (!Boolean.TRUE.equals(request.confirmed()) || request.expectedOwnerRevision() == null) throw ProjectHandoverService.notConfirmed();
        return request.expectedOwnerRevision();
    }

    private static Long user(String session) {
        Long user = AuthController.getUserIdFromSession(session);
        if (user == null) throw new UnauthorizedException();
        return user;
    }

    private static Map<String, Object> ok(Object data) { return Map.of("code", 0, "data", data); }
}
