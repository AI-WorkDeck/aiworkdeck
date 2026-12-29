// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.ProjectInvitation;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ClientInvitationService {

    private final ProjectInvitationRepository invitationRepository;
    private final ProjectMemberRepository projectMemberRepository;
    private final UserRepository userRepository;
    private final ProjectMemberService projectMemberService;
    private final LocalIdentityService localIdentityService;
    private final ProjectRemoteRepository remoteRepository;
    /** Only consulted to explain a project-chat invitation code typed into the portal. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.repository.ImInvitationRepository chatInvitations;

    /**
     * 本机（local-mode）案卷还没放进案件库时拒绝签发访问码（dev-board#1039）。
     * 桌面端后端只听回环、所有请求都解析为本机用户，客户拿着一张落在本机库里的码
     * 没有任何入口够得着——签出来就是一张没人能用的码。前端已按同一判据收起「客户」页签，
     * 这里兜住绕过前端直调接口的情况。
     */
    public static class LibraryRequiredException extends IllegalStateException {
        public LibraryRequiredException() {
            this(LangText.of(
                    "这份案卷还没放进团队案件库，客户无法凭访问码查看。请先放进团队案件库再邀请客户。",
                    "This case file is not in the Team Case Library yet, so clients cannot view it with an access code. Add it to the Team Case Library first, then invite clients."));
        }

        protected LibraryRequiredException(String message) {
            super(message);
        }
    }

    /**
     * 本机（local-mode）案卷已经放进案件库时，访问码必须由**案件库**签发（dev-board#1050）：
     * 客户登录的是案件库的客户门户，本机 H2 里签出来的码与影子用户案件库上根本不存在。
     * 前端云端轨道走 {@code POST /api/cloud/projects/{id}/invite/client} 代理，不会打到这里；
     * 这里兜住绕过前端直调本机接口的情况。
     */
    public static class IssueViaLibraryException extends LibraryRequiredException {
        public IssueViaLibraryException() {
            super(LangText.of(
                    "这份案卷已放进团队案件库，客户访问码需要通过案件库签发，本机签的码客户无法使用。",
                    "This case file is in the Team Case Library, so client access codes must be issued through the library; a code issued on this computer would not work for the client."));
        }
    }

    /** 访问码默认有效天数（dev-board#1050）。重新签发即续期。 */
    public static final int VALID_DAYS = 30;

    /** C16：这位客户最近一次访问码选择的消息范围（true = 能看加入之前的消息）；没有记录回 null。 */
    public Boolean shareHistoryFor(Long projectId, Long clientUserId) {
        if (clientUserId == null) return null;
        return invitationRepository.findByRelatedUserId(clientUserId).stream()
                .filter(i -> projectId.equals(i.getProjectId()))
                .max(java.util.Comparator.comparing(i -> i.getId() == null ? 0L : i.getId()))
                .map(i -> Boolean.TRUE.equals(i.getImShareHistory()))
                .orElse(null);
    }

    /**
     * 同一张通用码最多能建出多少个具名客户用户（带 displayName 登录那一支）。
     * 同名复用之后，刷不同的名字仍能建人，这是兜底上限——一家客户公司里凭同一张码
     * 进来看材料的人不会有这么多。
     */
    static final int MAX_USERS_PER_INVITATION = 20;

    /** 签发结果：码、有效期截止、它登录成的那个客户用户（撤销时按这个 id 移出）。 */
    /** {@code shareHistory}: what the code now says about earlier project-chat messages (echoed to the lawyer). */
    public record Issued(String code, LocalDateTime expiresAt, Long clientUserId, boolean shareHistory) {
        public Issued(String code, LocalDateTime expiresAt, Long clientUserId) { this(code, expiresAt, clientUserId, false); }
    }

    @Transactional
    public String inviteClient(Long projectId, Long requesterId, String clientName) {
        return issueClientCode(projectId, requesterId, clientName).code();
    }

    @Transactional
    public Issued issueClientCode(Long projectId, Long requesterId, String clientName) {
        return issueClientCode(projectId, requesterId, clientName, false);
    }

    /**
     * {@code shareHistory}：客户进项目群后能否看此前的消息（B4）。默认 false = 只看入群之后；
     * 通用码重新签发时只能收窄不能放宽（同一张码已发给别人）。
     */
    @Transactional
    public Issued issueClientCode(Long projectId, Long requesterId, String clientName, boolean shareHistory) {
        Issued issued = issueClientCodeInternal(projectId, requesterId, clientName, shareHistory);
        if (firmAudit != null) {
            boolean named = clientName != null && !clientName.trim().isEmpty();
            var e = com.checkba.service.audit.FirmAuditLog.event("CLIENT", "CLIENT_INVITE_ISSUED").actor(requesterId).project(projectId)
                    .detail("kind", named ? "named" : "shared")
                    .detail("expiresAt", issued.expiresAt() == null ? null : issued.expiresAt().toString())
                    .detail("shareHistory", issued.shareHistory());
            if (issued.clientUserId() != null) e.targetUser(issued.clientUserId());
            firmAudit.record(e);
        }
        return issued;
    }

    /** 律所审计日志（S20）：只记谁给哪个项目签了客户访问码、具名与否、到期时间与消息范围；不记码本身。 */
    private com.checkba.service.audit.FirmAuditLog firmAudit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFirmAudit(com.checkba.service.audit.FirmAuditLog firmAudit) { this.firmAudit = firmAudit; }

    private Issued issueClientCodeInternal(Long projectId, Long requesterId, String clientName, boolean shareHistory) {
        projectMemberService.lockCloudMembership(projectId);
        // 1. Check permissions (Allow Admin and Participant)
        if (!projectMemberService.hasWritePermission(projectId, requesterId)) {
             throw new IllegalArgumentException(LangText.of("权限不足：只有管理员或参与者可以邀请客户", "Insufficient permissions: only administrators or participants can invite clients"));
        }
        // 判据与前端 InviteMemberDialog 的轨道同源：local-mode 且没有 project_remote 绑定 = 未放进案件库；
        // 有绑定则必须经案件库签发（本机签的码客户用不了）
        if (localIdentityService.isLocalMode()) {
            if (remoteRepository.findByProjectId(projectId).isEmpty()) {
                throw new LibraryRequiredException();
            }
            throw new IssueViaLibraryException();
        }

        // 2. If clientName is provided, generate a UNIQUE named invitation
        if (clientName != null && !clientName.trim().isEmpty()) {
             String code = generateUniqueCode();
             
             // Create specific user linked to this code
             User user = new User();
             user.setUsername("client_" + code);
             user.setPassword("{noop}" + UUID.randomUUID().toString());
             user.setDisplayName(clientName);
             user.setRole("CLIENT");
             user.setSubscriptionType("FREE");
             user.setCreatedAt(LocalDateTime.now());
             user.setUpdatedAt(LocalDateTime.now());
             user = userRepository.save(user);
             
             // Add to project immediately
             ProjectMember member = new ProjectMember();
             member.setProjectId(projectId);
             member.setUserId(user.getId());
             member.setRole("CLIENT");
             projectMemberRepository.save(member);
             
             // Save Invitation
             ProjectInvitation invitation = new ProjectInvitation();
             invitation.setProjectId(projectId);
             invitation.setAccessCode(code);
             invitation.setType("CLIENT_NAMED");
             invitation.setRelatedUserId(user.getId());
             invitation.setCreatedBy(requesterId);
             invitation.setExpiresAt(freshExpiry());
             invitation.setImShareHistory(shareHistory);
             invitationRepository.save(invitation);
             
             return new Issued(code, invitation.getExpiresAt(), user.getId(), shareHistory);
        }

        // 3. Standard Shared Code Logic (Generic)
        // Reuse only a live shared code. A revoked one stays revoked (dev-board#2967): issuing again creates a new code
        // with a new shared identity, so the people and sessions that held the old code get nothing back.
        // Both kinds of shared code are locked in one pass, in id order, the order removal takes them in.
        List<ProjectInvitation> sharedCodes = lockedSharedCodes(projectId);
        Optional<ProjectInvitation> existingGeneric = earliest(sharedCodes, "CLIENT_GENERIC");
        if (existingGeneric.isPresent()) {
            return reissue(existingGeneric.get(), shareHistory);
        }
        
        // Check for legacy "CLIENT" type
        Optional<ProjectInvitation> existingLegacy = earliest(sharedCodes, "CLIENT");
        if (existingLegacy.isPresent()) {
             return reissue(existingLegacy.get(), shareHistory);
        }

        // Create new Generic Invitation
        String code = generateUniqueCode();
        String username = "client_template_" + code;
        User templateUser = new User();
        templateUser.setUsername(username);
        templateUser.setPassword("{noop}" + UUID.randomUUID().toString());
        templateUser.setDisplayName("客户(通用)");
        templateUser.setRole("CLIENT");
        templateUser.setSubscriptionType("FREE");
        templateUser.setCreatedAt(LocalDateTime.now());
        templateUser.setUpdatedAt(LocalDateTime.now());
        templateUser = userRepository.save(templateUser);
        
        ProjectInvitation invitation = new ProjectInvitation();
        invitation.setProjectId(projectId);
        invitation.setAccessCode(code);
        invitation.setType("CLIENT_GENERIC");
        invitation.setRelatedUserId(templateUser.getId());
        invitation.setCreatedBy(requesterId);
        invitation.setExpiresAt(freshExpiry());
        invitation.setImShareHistory(shareHistory);
        invitationRepository.save(invitation);

        // 通用码此前只建影子用户与 invitation 行，从不建成员行；而客户登录恒走
        // 「登录成 relatedUserId 这个影子用户」那一支（前端传 displayName=null），
        // 同样不建成员行。项目访问权全靠 project_member（hasReadPermission 只认成员行
        // 或项目所有者），于是律师把码发出去，客户登录提示成功、页面跳进工作台，
        // 之后每个文件接口都回 403——「登录成功」与「什么都打不开」并存。
        ensureClientMember(projectId, templateUser.getId());

        return new Issued(code, invitation.getExpiresAt(), templateUser.getId(), shareHistory);
    }

    /** 重新签发同一行通用码：续期并取（必要时升级成长码）的码。 */
    private Issued reissue(ProjectInvitation invitation, boolean shareHistory) {
        invitation.setExpiresAt(freshExpiry());
        // The same code goes back out to people who may not have opened chat yet: a reissue may narrow, never widen.
        boolean effective = Boolean.TRUE.equals(invitation.getImShareHistory()) && shareHistory;
        invitation.setImShareHistory(effective);
        String code = ensureLongCode(invitation);
        invitationRepository.save(invitation);
        return new Issued(code, invitation.getExpiresAt(), invitation.getRelatedUserId(), effective);
    }

    private static LocalDateTime freshExpiry() {
        return LocalDateTime.now().plusDays(VALID_DAYS);
    }

    /** 老码（本列上线前签的）没有 expiresAt：按签发时间推算；两者都缺就不设限。 */
    static LocalDateTime effectiveExpiry(ProjectInvitation invitation) {
        if (invitation.getExpiresAt() != null) return invitation.getExpiresAt();
        return invitation.getCreatedAt() == null ? null : invitation.getCreatedAt().plusDays(VALID_DAYS);
    }

    /** 把影子用户补成 CLIENT 成员；已经是成员就不动（重发访问码会走到这里）。 */
    private void ensureClientMember(Long projectId, Long userId) {
        if (projectMemberRepository.findByProjectIdAndUserId(projectId, userId).isPresent()) {
            return;
        }
        ProjectMember member = new ProjectMember();
        member.setProjectId(projectId);
        member.setUserId(userId);
        member.setRole("CLIENT");
        projectMemberRepository.save(member);
    }

    /**
     * 同项目同类型的最早一行。并发签发能插出两行通用码，取「最早」保证之后每次都命中同一行，
     * 不会今天用 A 明天用 B。
     */
    private static Optional<ProjectInvitation> earliest(List<ProjectInvitation> lockedRows, String type) {
        // Locked (dev-board#2967): a code revoked while this waited is seen as revoked and skipped, never reissued.
        return lockedRows.stream().filter(r -> type.equals(r.getType()) && r.getRevokedAt() == null).findFirst();
    }

    private List<ProjectInvitation> lockedSharedCodes(Long projectId) {
        List<ProjectInvitation> rows = new java.util.ArrayList<>();
        for (ProjectInvitation row : invitationRepository.lockByProjectIdAndTypeIn(projectId, List.of("CLIENT_GENERIC", "CLIENT"))) {
            projectMemberService.lockInvitation(row.getId()).ifPresent(rows::add);
        }
        return rows;
    }

    private String ensureLongCode(ProjectInvitation invitation) {
        // Only live codes get here (earliest() skips revoked rows). Keep the shared identity a member of the project.
        ensureClientMember(invitation.getProjectId(), invitation.getRelatedUserId());
        String existingCode = invitation.getAccessCode();
        if (existingCode.length() < 10) {
            String newCode = generateUniqueCode();
            invitation.setAccessCode(newCode);
            invitationRepository.save(invitation);
            return newCode;
        }
        return existingCode;
    }

    /**
     * 带 displayName 的客户登录：同一张码、同一个称呼**复用同一个客户用户**（dev-board#1050）。
     *
     * <p>此前每登录一次就新建一个用户并加一行成员——客户门户上了公网之后，这是一个能被
     * 无限刷出用户行的口子。现在用户名按 {@code client_inv{invitationId}_{称呼摘要}} 确定性
     * 生成，同名即同人；不同称呼的人数设上限 {@link #MAX_USERS_PER_INVITATION}。
     *
     * <p>复用到的用户若已不是成员，说明律师把这个人移出过案卷：拒绝，而不是悄悄把他加回来
     * （与「移出客户同时作废访问码」同一条纪律，这里作用在单个人身上）。
     */
    @Transactional
    public User createClientUser(ProjectInvitation validated, String displayName) {
        Long projectId = validated.getProjectId();
        projectMemberService.lockCloudMembership(projectId);
        ProjectInvitation invitation = lockAndRecheck(validated);
        // A named code belongs to one client (dev-board#2967): any name typed with it signs in as that client.
        if ("CLIENT_NAMED".equals(invitation.getType())) {
            User named = userRepository.findById(invitation.getRelatedUserId())
                    .filter(u -> projectMemberRepository.findByProjectIdAndUserId(projectId, u.getId()).isPresent())
                    .orElseThrow(() -> new IllegalArgumentException(LangText.of("访问码已失效", "This access code is no longer valid")));
            return named;
        }
        String name = displayName.trim();
        String prefix = usernamePrefixOf(invitation.getId());
        String username = prefix + nameDigest(name);

        Optional<User> existing = userRepository.findByUsername(username);
        if (existing.isPresent()) {
            User user = existing.get();
            if (projectMemberRepository.findByProjectIdAndUserId(projectId, user.getId()).isEmpty()) {
                throw new IllegalArgumentException(LangText.of("访问码已失效", "This access code is no longer valid"));
            }
            return user;
        }
        if (userRepository.countByUsernameStartingWith(prefix) >= MAX_USERS_PER_INVITATION) {
            throw new IllegalArgumentException(LangText.of(
                    "这个访问码登录的人数已达上限，请联系律师",
                    "Too many people have signed in with this access code; please contact your lawyer"));
        }

        User user = new User();
        user.setUsername(username);
        user.setPassword("{noop}" + UUID.randomUUID().toString()); // No password
        user.setDisplayName(name);
        user.setRole("CLIENT");
        user.setSubscriptionType("FREE");
        user.setCreatedAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        user = userRepository.save(user);

        // Add to project
        ProjectMember member = new ProjectMember();
        member.setProjectId(projectId);
        member.setUserId(user.getId());
        member.setRole("CLIENT");
        projectMemberRepository.save(member);
        
        return user;
    }

    /** A portal sign-in: who signed in and their new session. */
    public record SignedIn(User user, String sessionId) {}

    /**
     * Signs a client in with a code {@link #validateCode} accepted (dev-board#2967). Under the code's row lock the
     * code and the person's membership are checked again and the session is stored before the lock is released, so
     * client access revocation takes effect immediately: a sign-in either finishes before a removal or revocation
     * (whose session end then covers it) or sees it and is refused.
     */
    @Transactional
    public SignedIn signIn(ProjectInvitation validated, String displayName) {
        User user;
        if (displayName != null && !displayName.trim().isEmpty()) {
            user = createClientUser(validated, displayName);
        } else {
            Long projectId = validated.getProjectId();
            projectMemberService.lockCloudMembership(projectId);
            ProjectInvitation invitation = lockAndRecheck(validated);
            user = userRepository.findById(invitation.getRelatedUserId())
                    .filter(u -> projectMemberRepository.findByProjectIdAndUserId(projectId, u.getId()).isPresent())
                    .orElseThrow(() -> new IllegalArgumentException(LangText.of("访问码已失效", "This access code is no longer valid")));
        }
        return new SignedIn(user, userSessionService.issue(user.getId()));
    }

    private ProjectInvitation lockAndRecheck(ProjectInvitation validated) {
        ProjectInvitation current = projectMemberService.lockInvitation(validated.getId())
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("访问码无效", "Invalid access code")));
        checkUsable(current);
        return current;
    }

    /** The sign-in session is stored inside {@link #signIn}'s transaction. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private UserSessionService userSessionService;

    /** Why a client's code no longer lets them in, for the refusal a portal shows. */
    public enum InactiveCodeReason {
        /** The lawyer took back this person's access. */
        ACCESS_REVOKED,
        /** The shared code is closed to new sign-ins, but this person keeps their place in the project. */
        SHARED_CODE,
        /** Expired, or no longer valid for another reason. */
        CODE_INACTIVE,
        /** Nothing is left of the code: codes only disappear together with their case. */
        CASE_DELETED
    }

    /** For a client with no {@link #activeInvitationFor active code}. */
    @Transactional(readOnly = true)
    public InactiveCodeReason inactiveCodeReason(User user) {
        ProjectInvitation code = invitationsOf(user).stream().min(java.util.Comparator.comparing(ProjectInvitation::getId)).orElse(null);
        if (code == null) return InactiveCodeReason.CASE_DELETED;
        if (code.getRevokedAt() == null) return InactiveCodeReason.CODE_INACTIVE;
        boolean stillMember = projectMemberRepository.findByProjectIdAndUserId(code.getProjectId(), user.getId()).isPresent();
        if (!stillMember) return InactiveCodeReason.ACCESS_REVOKED;
        return "CLIENT_NAMED".equals(code.getType()) ? InactiveCodeReason.ACCESS_REVOKED : InactiveCodeReason.SHARED_CODE;
    }

    /** 称呼的短摘要：username 列有长度限制，且称呼里可能有任意字符。 */
    private static String nameDigest(String name) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String generateUniqueCode() {
        String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder sb = new StringBuilder();
        // 用 SecureRandom：该码是客户访问项目的唯一凭证，可预测的 java.util.Random 可被枚举/预测
        java.security.SecureRandom random = new java.security.SecureRandom();
        String code;
        do {
            sb.setLength(0);
            for (int i = 0; i < 20; i++) {
                sb.append(chars.charAt(random.nextInt(chars.length())));
            }
            code = sb.toString();
        } while (invitationRepository.findByAccessCode(code).isPresent());
        return code;
    }

    private boolean isChatInvitationCode(String code) {
        if (chatInvitations == null || code == null || code.isBlank() || code.length() > 64) return false;
        return chatInvitations.existsById(com.checkba.service.im.ImService.sha(code.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    /**
     * 持访问码的客户（全局 CLIENT 用户）此刻凭哪张码、在哪个项目里（B4）。每次项目沟通请求都调：
     * 码作废、过期或客户已被移出项目，立即返回空——会话令牌还有效也不行（登录时只验一次码）。
     * 找码：具名码与通用码的影子用户是 relatedUserId；通用码带称呼登录建出的用户名是
     * {@code client_inv{invitationId}_…}。
     */
    @Transactional(readOnly = true)
    public Optional<ProjectInvitation> activeInvitationFor(User user) {
        LocalDateTime now = LocalDateTime.now();
        return invitationsOf(user).stream()
                .filter(i -> i.getRevokedAt() == null)
                .filter(i -> { LocalDateTime expiry = effectiveExpiry(i); return expiry == null || !expiry.isBefore(now); })
                .filter(i -> projectMemberRepository.findByProjectIdAndUserId(i.getProjectId(), user.getId()).isPresent())
                .min(java.util.Comparator.comparing(ProjectInvitation::getId));
    }

    /** The project this client's code was for, live or not: where a refusal is filed in the firm's audit log. */
    @Transactional(readOnly = true)
    public Optional<Long> invitedProjectOf(User user) {
        return invitationsOf(user).stream().min(java.util.Comparator.comparing(ProjectInvitation::getId)).map(ProjectInvitation::getProjectId);
    }

    private List<ProjectInvitation> invitationsOf(User user) {
        if (user == null || user.getId() == null) return List.of();
        List<ProjectInvitation> candidates = new java.util.ArrayList<>(invitationRepository.findByRelatedUserId(user.getId()));
        if (candidates.isEmpty()) {
            Long invitationId = invitationIdOfUsername(user.getUsername());
            if (invitationId != null) invitationRepository.findById(invitationId).ifPresent(candidates::add);
        }
        return candidates;
    }

    /** Username prefix of the clients a shared code created from typed names: {@code client_inv{invitationId}_}. */
    static String usernamePrefixOf(Long invitationId) {
        return "client_inv" + invitationId + "_";
    }

    /** The code a {@code client_inv{invitationId}_…} user signed in with; null for any other username. */
    static Long invitationIdOfUsername(String username) {
        if (username == null || !username.startsWith("client_inv")) return null;
        int end = username.indexOf('_', "client_inv".length());
        if (end <= "client_inv".length()) return null;
        try {
            return Long.parseLong(username.substring("client_inv".length(), end));
        } catch (NumberFormatException e) {
            return null; // 不是本服务签出的用户名：没有对应的码
        }
    }

    /** A project-chat invitation code typed where an access code belongs; the portal explains instead of "invalid" (B4). */
    public static class ChatInvitationCodeException extends IllegalArgumentException {
        public static final String REASON = "CHAT_INVITE_CODE";
        public ChatInvitationCodeException(String message) { super(message); }
    }

    public ProjectInvitation validateCode(String code) {
        ProjectInvitation invitation = invitationRepository.findByAccessCode(code)
                .orElseThrow(() -> isChatInvitationCode(code)
                        ? new ChatInvitationCodeException(LangText.branded(
                                "这是项目沟通的群聊邀请码，不能在客户门户使用。请登录 [[brand]] 应用，在「消息中心 → 对话 → 邀请码加入」中输入。",
                                "This is a project chat invitation code, not a client portal access code. Sign in to the [[brand]] app and enter it under Message Center → Conversations → Join with invite code."))
                        : new IllegalArgumentException(LangText.of("访问码无效", "Invalid access code")));
        checkUsable(invitation);
        return invitation;
    }

    /** Revoked or expired codes let no one in; checked at validation and again under the lock at sign-in. */
    private static void checkUsable(ProjectInvitation invitation) {
        // 已作废的码必须在这里挡住：过了这一关 createClientUser 会无条件把持码人
        // 重新加成 CLIENT 成员，被移出的客户就自己回到项目里了。
        if (invitation.getRevokedAt() != null) {
            throw new IllegalArgumentException(LangText.of("访问码已失效", "This access code is no longer valid"));
        }
        LocalDateTime expiry = effectiveExpiry(invitation);
        if (expiry != null && expiry.isBefore(LocalDateTime.now())) {
            throw new IllegalArgumentException(LangText.of(
                    "访问码已过期，请联系律师重新发送", "This access code has expired; please ask your lawyer for a new one"));
        }
    }
}
