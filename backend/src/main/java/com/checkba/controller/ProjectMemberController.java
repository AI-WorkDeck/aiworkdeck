// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.service.AuthAbuseGuard;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ClientInvitationService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/projects")
@RequiredArgsConstructor
public class ProjectMemberController {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.ProjectHandoverService handover;

    private final ProjectMemberService projectMemberService;
    private final ClientInvitationService clientInvitationService;
    private final AuthAbuseGuard authAbuseGuard;

    @GetMapping("/{projectId}/members")
    public Map<String, Object> getMembers(
            @PathVariable Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        
        // 越权校验：此前无成员校验，可枚举任意项目的成员名单/用户名
        Long callerId = AuthController.getUserIdFromSession(sessionId);
        if (callerId == null || !projectMemberService.hasReadPermission(projectId, callerId)
                && !projectMemberService.managesMembers(projectId, callerId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("无权访问该项目成员", "You do not have access to this project's members"));
        }
        // 客户（访问码进来的 CLIENT）不读名单：门户与客户工作区都不用这张表，而它带着律师的
        // 用户名、官网账户 id、头像地址（内含账户 id）和同项目其他客户，同级的找人/文件树端点也拒客户。
        if (projectMemberService.isClient(projectId, callerId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("客户无权查看项目成员名单", "Clients cannot view the project member list"));
        }

        // Fetch project owner (implicitly an ADMIN member)
        com.checkba.model.entity.User owner = projectMemberService.getProjectOwner(projectId);
        
        List<ProjectMember> members = projectMemberService.getMembers(projectId);
        List<User> users = projectMemberService.getMemberUsers(projectId);
        
        // Combine data
        List<Map<String, Object>> resultList = members.stream().map(member -> {
            User user = users.stream().filter(u -> u.getId().equals(member.getUserId())).findFirst().orElse(null);
            Map<String, Object> map = new HashMap<>();
            map.put("id", member.getId());
            map.put("userId", member.getUserId());
            map.put("role", member.getRole());
            // C6: the case owner (project.userId) is listed as ADMIN like any admin; say who owns the case
            map.put("owner", owner != null && owner.getId().equals(member.getUserId()));
            map.put("joinedAt", member.getJoinedAt());
            if (user != null) {
                // username 保留一版给老客户端，前端不再读它（spec 2026-09-10 §4/§5：
                // 用户名退成内部标识，任何界面都不再当名字显示）
                map.put("username", user.getUsername());
                // local-mode 下项目 owner/成员可能是库里存了中文哨兵值的本机用户，按界面语言本地化
                map.put("displayName", LocalIdentityService.displayNameOf(user.getDisplayName()));
                // 本机有就本机，否则官网 /api/avatar/{accountId}——与「加同事」确认卡同一个口径
                map.put("avatarUrl", projectMemberService.avatarUrlFor(user));
                // 官网账户 id：本机名单与案件库名单的唯一去重键（spec 2026-09-14 §2.6）。
                // 不知道就是 null，前端退回按用户名比。
                map.put("accountId", projectMemberService.accountIdFor(user, callerId));
            } else if (accountNames != null && accountNames.gone(member.getUserId())) {
                map.putAll(deletedUser());
            }
            // C16：客户行带上「能看到加入之前的消息吗」，律师在参与人名单里就能核对每位客户的范围
            if (member.getRole() != null && member.getRole().startsWith("CLIENT")) {
                Boolean scope = clientInvitationService.shareHistoryFor(projectId, member.getUserId());
                if (scope != null) map.put("clientShareHistory", scope);
            }
            return map;
        }).collect(Collectors.toList());

        // Add owner if not present
        if (owner != null) {
            boolean ownerExists = resultList.stream().anyMatch(m -> m.get("userId").equals(owner.getId()));
            if (!ownerExists) {
                Map<String, Object> ownerMap = new HashMap<>();
                ownerMap.put("id", 0L); // Virtual ID
                ownerMap.put("userId", owner.getId());
                ownerMap.put("role", "ADMIN");
                ownerMap.put("owner", true);
                ownerMap.put("joinedAt", null);
                ownerMap.put("username", owner.getUsername());
                ownerMap.put("displayName", LocalIdentityService.displayNameOf(owner.getDisplayName()));
                ownerMap.put("avatarUrl", projectMemberService.avatarUrlFor(owner));
                ownerMap.put("accountId", projectMemberService.accountIdFor(owner, callerId));
                resultList.add(0, ownerMap); // Add to top
            }
        } else if (accountNames != null) {
            // The owner closed their account: their place stays, without a name (dev-board#2715)
            Long gone = projectMemberService.ownerId(projectId);
            if (accountNames.gone(gone)) {
                resultList.removeIf(m -> gone.equals(m.get("userId")));
                Map<String, Object> place = deletedUser();
                place.put("id", 0L);
                place.put("userId", gone);
                place.put("role", "ADMIN");
                place.put("owner", true);
                place.put("joinedAt", null);
                resultList.add(0, place);
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("data", resultList);
        // The desktop app reads this list anyway; without an invitation the field is left out (dev-board#2715)
        var asked = handover == null ? null : handover.askedOf(projectId, callerId);
        if (asked != null) result.put("handoverInvitation", asked);
        // Said only when there is no owner to turn to; their account may still be in the list for a while
        String ownerState = handover == null ? null : handover.ownerState(projectId);
        if (ownerState != null && !com.checkba.model.entity.Project.OWNER_ACTIVE.equals(ownerState)) result.put("ownerState", ownerState);
        return result;
    }

    private static Map<String, Object> deletedUser() {
        Map<String, Object> m = new HashMap<>();
        m.put("deleted", true);
        m.put("username", "");
        m.put("displayName", com.checkba.service.account.AccountNames.deleted());
        m.put("accountId", null);
        return m;
    }

    /**
     * 先查人再确认加入（dev-board#444）：回一张只带展示名 + 头像 + 打码联系方式的卡片。
     *
     * <p>查不到**不是错误**（{@code code=0} + {@code found:false} + 一句话），
     * 界面就地显示那句话即可，不该弹一个像是出了故障的提示。
     *
     * <p>限频与加人共用一个计数（{@link AuthAbuseGuard#checkMemberLookupRate}）：
     * 两个端点是同一个「这个手机号注册过没有」的探测面，分开计等于把额度翻倍。
     */
    @GetMapping("/{projectId}/members/lookup")
    public Map<String, Object> lookupMember(
            @PathVariable Long projectId,
            @RequestParam(value = "identifier", required = false) String identifier,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {

        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("未登录");
        }

        Map<String, Object> result = new HashMap<>();
        try {
            authAbuseGuard.checkMemberLookupRate(userId);
            authAbuseGuard.recordMemberLookup(userId);
            ProjectMemberService.MemberLookup lookup =
                    projectMemberService.lookupMember(projectId, identifier, userId);
            Map<String, Object> data = new HashMap<>();
            data.put("found", lookup.found());
            data.put("displayName", lookup.displayName());
            data.put("avatarUrl", lookup.avatarUrl());
            data.put("maskedContact", lookup.maskedContact());
            data.put("alreadyMember", lookup.alreadyMember());
            data.put("currentRole", lookup.currentRole());
            data.put("message", lookup.message());
            // 拒绝理由（Denial 名或 null）：桌面端据此把「未找到」块分三态，各给对的动作按钮。
            // 老客户端没有这个键也照常显示 message，所以服务端可以先上线。
            data.put("reason", lookup.reason());
            // C9：已经在案卷里时回他的 userId，确认卡上的「改为协作人」据此直接改角色
            if (lookup.memberUserId() != null) data.put("memberUserId", lookup.memberUserId());
            result.put("code", 0);
            result.put("data", data);
        } catch (IllegalArgumentException e) {
            result.put("code", 1);
            result.put("message", e.getMessage());
        }
        return result;
    }

    // X-Session-Id 一律 required=false（同 ActivityLogController 注释）：local-mode
    // 免登请求不带 header，required 会在进 controller 前被 Spring 500 掉。
    @PostMapping("/{projectId}/members")
    public Map<String, Object> addMember(
            @PathVariable Long projectId,
            @RequestBody AddMemberRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("未登录");
        }

        try {
            // 与 lookup 共用同一个计数：只挂在 lookup 上的话，交替调两个端点就能绕开限频
            authAbuseGuard.checkMemberLookupRate(userId);
            authAbuseGuard.recordMemberLookup(userId);
            projectMemberService.addMember(projectId, request.getUsername(), request.getRole(), userId);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", com.checkba.service.LangText.of("添加成功", "Added successfully"));
            return result;
        } catch (IllegalArgumentException e) {
            Map<String, Object> result = new HashMap<>();
            result.put("code", 1);
            result.put("message", e.getMessage());
            return result;
        }
    }

    @PostMapping("/{projectId}/invite/client")
    public ResponseEntity<Map<String, Object>> inviteClient(
            @PathVariable Long projectId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("未登录");
        }

        String clientName = (body != null && body.get("clientName") instanceof String name) ? name : null;
        // 项目沟通里客户能否看入群之前的消息（B4）：只认明确的 true，缺省 = 只看入群之后
        boolean shareHistory = body != null && (Boolean.TRUE.equals(body.get("shareHistory")) || "true".equals(body.get("shareHistory")));

        try {
            ClientInvitationService.Issued issued = clientInvitationService.issueClientCode(projectId, userId, clientName, shareHistory);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", com.checkba.service.LangText.of("邀请码生成成功", "Invitation code generated successfully"));
            // expiresAt（ISO 本地时间）与 clientUserId（撤销时按它移出）供桌面端代理转述（dev-board#1050）
            Map<String, Object> data = new HashMap<>();
            data.put("accessCode", issued.code());
            data.put("expiresAt", issued.expiresAt() == null ? null : issued.expiresAt().toString());
            data.put("clientUserId", issued.clientUserId());
            // 回显：桌面端据此判断案件库是否已执行这次的消息范围选择（老案件库不回这个字段）
            data.put("shareHistory", issued.shareHistory());
            result.put("data", data);
            return ResponseEntity.ok(result);
        } catch (ClientInvitationService.LibraryRequiredException e) {
            // 本机未上云的案卷（dev-board#1039）：明确 400，不是一次可重试的业务失败
            Map<String, Object> result = new HashMap<>();
            result.put("code", 1);
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result);
        } catch (IllegalArgumentException e) {
            Map<String, Object> result = new HashMap<>();
            result.put("code", 1);
            result.put("message", e.getMessage());
            return ResponseEntity.ok(result);
        }
    }

    /** C9：改一位参与人的角色（body {role}: ADMIN | PARTICIPANT | READ_ONLY）。 */
    @PutMapping("/{projectId}/members/{userId}/role")
    public Map<String, Object> changeRole(
            @PathVariable Long projectId,
            @PathVariable Long userId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long requesterId = AuthController.getUserIdFromSession(sessionId);
        if (requesterId == null) {
            throw new IllegalArgumentException("未登录");
        }
        Map<String, Object> result = new HashMap<>();
        try {
            projectMemberService.changeRole(projectId, userId, body == null ? null : (String) body.get("role"), requesterId);
            result.put("code", 0);
            result.put("message", com.checkba.service.LangText.of("已修改角色", "Role changed"));
        } catch (IllegalArgumentException | ClassCastException e) {
            result.put("code", 1);
            result.put("message", e.getMessage());
        }
        return result;
    }

    @DeleteMapping("/{projectId}/members/{userIdToRemove}")
    public Map<String, Object> removeMember(
            @PathVariable Long projectId,
            @PathVariable Long userIdToRemove,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        
        Long requesterId = AuthController.getUserIdFromSession(sessionId);
        if (requesterId == null) {
            throw new IllegalArgumentException("未登录");
        }

        try {
            boolean sharedCodeRevoked = projectMemberService.removeMember(projectId, userIdToRemove, requesterId);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", com.checkba.service.LangText.of("移除成功", "Removed successfully"));
            // dev-board#2967: the person held a shared access code, which is now revoked; the lawyer issues a new one
            // to invite anyone else. Older desktops ignore this field.
            if (sharedCodeRevoked) result.put("data", Map.of("sharedCodeRevoked", true));
            return result;
        } catch (IllegalArgumentException e) {
            Map<String, Object> result = new HashMap<>();
            result.put("code", 1);
            result.put("message", e.getMessage());
            return result;
        }
    }

    static class AddMemberRequest {
        private String username;
        private String role; // ADMIN, PARTICIPANT, READ_ONLY

        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
    }
}
