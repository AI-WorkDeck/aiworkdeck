// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectInvitation;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.collab.CollaboratorAdmission;
import com.checkba.service.collab.Denial;
import com.checkba.service.collab.DirectoryUnavailableException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class ProjectMemberService {

    /** 与 SmsAuthService 的落库口径同形：大陆号 11 位裸号，境外号 E.164。 */
    private static final java.util.regex.Pattern MAINLAND_PHONE =
            java.util.regex.Pattern.compile("1[3-9]\\d{9}");
    private static final java.util.regex.Pattern E164_PHONE =
            java.util.regex.Pattern.compile("\\+[1-9]\\d{6,14}");

    private final ProjectMemberRepository projectMemberRepository;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final ProjectInvitationRepository invitationRepository;

    // 下面两样只服务「查人卡片」的头像，**刻意用字段注入而不是构造器参数**：
    // 本类的构造器被 ProjectMemberAddByContactTest / ProjectMemberServiceAddMemberRaceTest
    // 手工 new，加参数是纯 churn（同 ProjectRepoService.maxTrackedFileSizeBytes 的先例）。
    @Autowired(required = false)
    private AccountBindingRepository accountBindingRepository;

    @Value("${ai.account.base-url}")
    private String accountBaseUrl;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.site.SiteProfileService sites;

    /** 账户所在站点的官网；桌面端切站后跟着换。 */
    private String accountBaseUrl() {
        return sites == null ? accountBaseUrl : sites.baseUrl();
    }

    // 本地查不到时回官网名录找账户 + 资格门（spec 2026-09-10）。同样**字段注入**，理由同上。
    // required=false：自建服务器与桌面单机上这条根本不接线，接了也因为名录未配置而短路。
    @Autowired(required = false)
    private CollaboratorAdmission collaboratorAdmission;

    /**
     * 本机连着的官网账户（spec 2026-09-14 §2.6：参与人列表里「我自己」那一行的
     * accountId）。同样**字段注入**，理由同上；required=false，案件库/自建服务器上
     * 这条根本不接线也照常跑。
     */
    @Autowired(required = false)
    private com.checkba.service.account.AccountService accountService;

    /**
     * 协作事件（spec 2026-09-14 §2.3）：谁把谁加进/移出了案卷。**字段注入**，理由同上；
     * required=false，桌面单机上这条根本不接线（那里没有案件库，也没人看事件行）。
     */
    @Autowired(required = false)
    private com.checkba.version.cloud.CollabEventService collabEventService;

    /** 加成员的锁内那段事务（见 {@link #addMember}）；手工 new 的单测实例没有，就地执行。 */
    @Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    /**
     * Ends an access-code client's sessions when their access is taken back (dev-board#2967). Field injection for the
     * same reason as above; required=false so hand-built instances in older tests keep working.
     */
    @Autowired(required = false)
    private UserSessionService userSessionService;

    /** Whether the project still has an owner (dev-board#2715); field-injected like the above. */
    @Autowired(required = false)
    private ProjectOwnershipGuard ownershipGuard;

    /** Whose account is being closed (dev-board#2715); field-injected like the above. */
    @Autowired(required = false)
    private com.checkba.service.account.AccountClosureRegister closures;

    /** Which firm a person administers (dev-board#2715); field-injected like the above. */
    @Autowired(required = false)
    private com.checkba.service.lawfirm.LawFirmAuthority lawFirms;

    /** Re-reads a locked access code (dev-board#2967); field-injected like the above, absent in hand-built instances. */
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    /** 单测用：同上。 */
    void setCollabEventServiceForTest(com.checkba.version.cloud.CollabEventService service) {
        this.collabEventService = service;
    }

    /** 单测用：这两样走字段注入，手工 new 出来的实例得有地方补上。 */
    void setAccountLookupForTest(AccountBindingRepository repo, String accountBaseUrl) {
        this.accountBindingRepository = repo;
        this.accountBaseUrl = accountBaseUrl;
    }

    /** 单测用：同上。 */
    void setAccountServiceForTest(com.checkba.service.account.AccountService service) {
        this.accountService = service;
    }

    /** 单测用：同上。 */
    void setCollaboratorAdmissionForTest(CollaboratorAdmission admission) {
        this.collaboratorAdmission = admission;
    }

    public List<ProjectMember> getProjectMembers(Long projectId) {
        return projectMemberRepository.findByProjectId(projectId);
    }

    /**
     * Get member details (with User info populated if possible, but here we return entities)
     * Usually we need a DTO to return User info.
     */
    public List<ProjectMember> getMembers(Long projectId) {
        return projectMemberRepository.findByProjectId(projectId);
    }
    
    // Helper to get User objects for members
    public List<User> getMemberUsers(Long projectId) {
        List<Long> userIds = projectMemberRepository.findByProjectId(projectId).stream()
                .map(ProjectMember::getUserId)
                .collect(Collectors.toList());
        return userRepository.findAllById(userIds);
    }

    public User getProjectOwner(Long projectId) {
        Project project = projectRepository.findById(projectId).orElse(null);
        if (project != null) {
            return userRepository.findById(project.getUserId()).orElse(null);
        }
        return null;
    }

    public Long ownerId(Long projectId) {
        return projectRepository.findById(projectId).map(Project::getUserId).orElse(null);
    }

    /** Serialize every cloud membership addition with irreversible project cleanup. */
    /**
     * Row lock on one access code, with its current state re-read (dev-board#2967). Sign-in, removal, direct
     * revocation and re-issue all take it, after {@link #lockCloudMembership}, so they run one after another and
     * client access revocation takes effect immediately.
     */
    public Optional<ProjectInvitation> lockInvitation(Long invitationId) {
        if (invitationId == null) return Optional.empty();
        Optional<ProjectInvitation> row = invitationRepository.lockById(invitationId);
        // A row already loaded in this transaction comes back as it was loaded: read it again under the lock.
        if (row.isPresent() && entityManager != null && entityManager.contains(row.get())) entityManager.refresh(row.get());
        return row;
    }

    public void lockCloudMembership(Long projectId) {
        Project billingProject = projectRepository.findById(projectId).orElse(null);
        if (billingProject != null && billingProject.getCloudBillingOwnerId() != null) {
            boolean ownerLocked = userRepository.lockStorageOwner(billingProject.getCloudBillingOwnerId()).isPresent();
            // A closed account has no row to lock; the project row alone then serializes changes (dev-board#2715).
            if (!ownerLocked && hasActiveOwner(projectId)) throw new java.util.NoSuchElementException("billing owner");
            projectRepository.lockForImWrite(projectId).orElseThrow();
        }
    }

    /**
     * 把一个人加进项目。
     *
     * <p>本方法刻意不挂 {@code @Transactional}（dev-board#2701 复审第 5 轮 R1/R2）：解析人可能经官网名录
     * 预建桥接用户，那段事务必须自己提交、放掉账号行锁，否则两个互加对方的请求会以相反顺序锁同两行账号。
     * 解析完之后才在一个新事务里按用户 id 升序锁候选人与计费所有者、再锁案卷，锁里用当前库值重判权限。
     * 顺序统一为：监视器 → 账号行（按 id）→ 绑定行 → 案卷；持有行锁时不出网、不进监视器。
     *
     * @param identifier 手机号 / 邮箱 / 用户名——律师输入什么就传什么，解析见
     *                   {@link #resolveMemberUser(String)}
     */
    public void addMember(Long projectId, String identifier, String role, Long requesterId) {
        // 不持锁的预检：没权限就别去问官网名录
        String firm = requireMemberManager(projectId, requesterId);
        User user = resolveMemberUser(identifier, requesterId);
        if (firm != null) requireFirmCandidate(user, role, requesterId);
        inTransaction(() -> admitResolvedMember(projectId, user.getId(), role, requesterId, firm));
    }

    /** 律所管理员只能给无主案卷补一位内部协作人：不能放自己进保密案卷，也不能给出更大的权限（dev-board#2715）。 */
    private static void requireFirmCandidate(User user, String role, Long requesterId) {
        if (user.getId().equals(requesterId)) throw new IllegalArgumentException(com.checkba.service.account.AccountClosureText.get("handover.notYourself", Map.of()));
        if (!"PARTICIPANT".equals(assignableRole(role)) || "CLIENT".equalsIgnoreCase(user.getRole())) throw staffOnly();
    }

    private static IllegalArgumentException staffOnly() {
        return new IllegalArgumentException(com.checkba.service.account.AccountClosureText.get("handover.staffOnly", Map.of()));
    }

    private void admitResolvedMember(Long projectId, Long candidateId, String role, Long requesterId, String firm) {
        Long billingOwner = projectRepository.readCloudBillingOwnerId(projectId);
        java.util.TreeSet<Long> accounts = new java.util.TreeSet<>();
        accounts.add(candidateId);
        if (billingOwner != null) accounts.add(billingOwner);
        for (Long id : accounts) {
            if (userRepository.lockStorageOwner(id).isEmpty()
                    && (id.equals(candidateId) || hasActiveOwner(projectId))) {
                throw new IllegalArgumentException(id.equals(candidateId)
                        ? LangText.of("用户不存在", "User not found")
                        : LangText.of("项目刚发生变化，请重试", "The project just changed; please try again"));
            }
        }
        if (billingOwner != null || firm != null) {
            projectRepository.lockForImWrite(projectId).orElseThrow(() ->
                    new IllegalArgumentException(LangText.of("项目不存在", "Project not found")));
            if (!java.util.Objects.equals(billingOwner, projectRepository.readCloudBillingOwnerId(projectId))) {
                throw new IllegalArgumentException(LangText.of("项目刚发生变化，请重试", "The project just changed; please try again"));
            }
        }
        // 锁之前的权限判断可能已过时。按库里的当前值重判：同一请求里早先读进持久化上下文的成员实体
        // （开着 OSIV 时一直受管）不会随别的事务提交而刷新，拿它判等于没判（第 5 轮 R1）。
        // 律所管理员的身份已在锁外问过名录；锁里只核案卷仍无主、仍属于那家律所。
        if (firm == null) checkCurrentAdminPermission(projectId, requesterId);
        else if (!ownershipGuard.isOwnerless(projectId) || !firm.equals(projectRepository.readFirmId(projectId))) {
            throw new IllegalArgumentException(LangText.of("项目刚发生变化，请重试", "The project just changed; please try again"));
        }

        if (firm != null && closures != null && closures.isClosing(candidateId)) throw staffOnly();

        if (projectMemberRepository.findByProjectIdAndUserId(projectId, candidateId).isPresent()) {
            throw new IllegalArgumentException(LangText.of("用户已在项目中", "User is already in this project"));
        }

        ProjectMember member = new ProjectMember();
        member.setProjectId(projectId);
        member.setUserId(candidateId);
        member.setRole(assignableRole(role));
        try {
            projectMemberRepository.save(member);
        } catch (DataIntegrityViolationException e) {
            // 先查后插不是原子的：两个并发请求都查到"不在项目中"就都会插入，第二个撞上
            // (project_id, user_id) 唯一约束。这里不追加恢复性查询——插入失败后同一事务在部分
            // 数据库（如 Postgres）上已经不可再用，追加查询本身会再报错——只把异常翻译成查重分支
            // 本该给出的提示，跟着事务一起干净回滚。
            throw new IllegalArgumentException(LangText.of("用户已在项目中", "User is already in this project"));
        }
        recordMemberEvent(com.checkba.version.cloud.CollabEvent.Kind.MEMBER_ADDED,
                projectId, requesterId, candidateId, role);
    }

    private void inTransaction(Runnable work) {
        if (transactionManager == null) {
            work.run();
            return;
        }
        new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> work.run());
    }

    /** 与 {@link #checkAdminPermission} 同一判据，但只读标量：不取、不信持久化上下文里的旧实体。 */
    private void checkCurrentAdminPermission(Long projectId, Long userId) {
        Long owner = projectRepository.readOwnerId(projectId);
        if (owner == null) {
            throw new IllegalArgumentException(LangText.of("项目不存在", "Project not found"));
        }
        if (owner.equals(userId)) {
            if (hasActiveOwner(projectId)) return;
        } else if ("ADMIN".equals(projectMemberRepository.readRole(projectId, userId).orElse(null))) return;
        throw new IllegalArgumentException(LangText.of("权限不足：只有管理员可以执行此操作", "Insufficient permissions: only project administrators can perform this action"));
    }

    /**
     * 记一条成员事件。{@code collabEventService} 自己永不抛（见其 record），这里再包一层
     * 只是防「这条链路上还有别的东西会抛」——把人加进案卷是真动作，不能被旁白拖垮。
     */
    private void recordMemberEvent(com.checkba.version.cloud.CollabEvent.Kind kind, Long projectId,
                                   Long actorUserId, Long targetUserId, String role) {
        if (collabEventService == null || projectId == null) return;
        try {
            collabEventService.record(kind, projectId, actorUserId, null, null, null, null,
                    targetUserId, role == null ? null : java.util.Map.of("role", role));
        } catch (Exception e) {
            log.warn("协作成员事件记录失败（已吞）: kind={}, project={}", kind, projectId, e);
        }
    }

    /**
     * 把律师输入的一串东西解析成人：**手机号 / 邮箱优先，用户名兜底**。
     *
     * <p>为什么不能只认用户名：官方团队案件库里的账号是 awdk 桥自动建的
     * {@code awd_} 前缀用户名（{@code AwdkLoginService.allocateUsername}），
     * 律师根本无从知道同事叫什么——他知道的是手机号。用户名这条留着，是自建
     * 服务器上人工建号的场景（也覆盖「账号名恰好是一串数字」这种情况）。
     *
     * <p>手机号按存储形态查：大陆号 11 位裸号（{@code +86} 与分隔符都剥掉），
     * 与 {@code SmsAuthService.normalizePhone} 落库时的口径一致——写法不同就查不到，
     * 而律师从通讯录粘出来的号常带 {@code +86} 和空格。邮箱查的是
     * {@code verifiedEmail}（验证过因而可当身份），不是自由填写的资料邮箱。
     */
    private User resolveMemberUser(String identifier, Long requesterId) {
        Resolution resolved = resolve(identifier, requesterId);
        if (resolved.user() == null) {
            throw new IllegalArgumentException(notFoundMessage(identifier, resolved.denial()));
        }
        return resolved.user();
    }

    /** 解析结果：人，或者一个说得清下一步的拒绝理由（{@code denial} 为 null = 就是没查到）。 */
    private record Resolution(User user, Denial denial) {}

    /**
     * 本库查一遍，再按需过一道准入（回官网名录找账户 + 资格门，spec 2026-09-10）。
     *
     * <p>准入没接线或名录未配置时**逐字维持今天的行为**：只查本库、拒绝理由为 null、
     * 文案还是今天那三句。自建服务器与桌面单机走的就是这条。
     */
    private Resolution resolve(String identifier, Long requesterId) {
        Optional<User> local = findMemberUser(identifier);
        boolean blank = identifier == null || identifier.trim().isEmpty();
        if (blank || collaboratorAdmission == null || !collaboratorAdmission.directoryConfigured()) {
            return new Resolution(local.orElse(null), null);
        }
        try {
            CollaboratorAdmission.Admission admission =
                    collaboratorAdmission.admit(local, identifier.trim(), requesterId);
            return new Resolution(admission.user(), admission.denial());
        } catch (DirectoryUnavailableException e) {
            // 名录故障不是"没找到"：抛成业务异常让界面红字显示，绝不说"还没有人用这个号注册"
            log.warn("同事名录不可用，本次查人未完成: {}", e.toString());
            throw new IllegalArgumentException(LangText.of(
                    "暂时没能核对同事身份，请稍后再试",
                    "Could not verify that colleague right now, please try again later"));
        }
    }

    /** 解析本体。查不到不抛异常——查人卡片要把「查不到」当成一个正常结果回显。 */
    private Optional<User> findMemberUser(String identifier) {
        String raw = identifier == null ? "" : identifier.trim();
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        if (raw.contains("@")) {
            Optional<User> byMail = userRepository.findByVerifiedEmail(raw.toLowerCase(Locale.ROOT));
            if (byMail.isPresent()) return byMail;
        } else {
            String phone = phoneForLookup(raw);
            if (phone != null) {
                Optional<User> byPhone = userRepository.findByPhone(phone);
                if (byPhone.isPresent()) return byPhone;
            }
        }
        return userRepository.findByUsername(raw);
    }

    /**
     * 查不到 / 加不进来时说下一步该做什么（「用户不存在」对律师没有任何指导意义）。
     *
     * <p>三种 {@link Denial} 的落点各不相同——让对方去注册、去团队设置里核对组织归属、
     * 自己先创建或加入团队——所以文案必须分开；桌面端也按 {@code reason} 分三态。
     * {@code denial} 为 null 是「名录没接线」那条老路，文案逐字保持今天的样子。
     */
    private static String notFoundMessage(String identifier, Denial denial) {
        String raw = identifier == null ? "" : identifier.trim();
        if (raw.isEmpty()) {
            return LangText.of("请填写同事的手机号或邮箱", "Enter your colleague's phone number or email");
        }
        if (denial == Denial.NOT_IN_ORG) {
            return LangText.branded(
                    "对方已有 [[brand]] 账户。案件协作需要双方在同一团队或同一律所。对方尚未加入团队时，可在设置「团队」邀请加入；已有团队时，请双方团队负责人确认律所归属",
                    "This person has an [[brand]] account. Case collaboration requires both people to be in the same team or law firm. If they have no team, you can invite them under Settings > Team. If they already have a team, ask both team owners to check their teams' law firm affiliations");
        }
        if (denial == Denial.REQUESTER_NO_TEAM) {
            return LangText.of(
                    "你还没有加入团队。协作对象要和你在同一律所或同一团队，先在设置「团队」里创建或加入团队",
                    "You have not joined a team yet. Collaborators must share your law firm or team. Create or join a team under Settings > Team first");
        }
        if (denial == Denial.NOT_REGISTERED) {
            if (raw.contains("@")) {
                return LangText.branded(
                        "还没有人用这个邮箱注册 [[brand]] 账户，请让对方先注册并登录一次桌面端",
                        "Nobody has registered an [[brand]] account with that email yet. Ask them to register and sign in to the desktop app once");
            }
            if (phoneForLookup(raw) != null) {
                return LangText.branded(
                        "还没有人用这个手机号注册 [[brand]] 账户，请让对方先注册并登录一次桌面端",
                        "Nobody has registered an [[brand]] account with that phone number yet. Ask them to register and sign in to the desktop app once");
            }
            return LangText.of("用户不存在: ", "User not found: ") + raw;
        }
        if (raw.contains("@")) {
            return LangText.branded(
                    "对方还没用这个邮箱登录过 [[brand]]，请让对方先登录一次再加",
                    "Nobody has signed in to [[brand]] with that email yet - ask them to sign in once, then add them");
        }
        if (phoneForLookup(raw) != null) {
            return LangText.branded(
                    "对方还没用这个手机号登录过 [[brand]]，请让对方先登录一次再加",
                    "Nobody has signed in to [[brand]] with that phone number yet - ask them to sign in once, then add them");
        }
        return LangText.of("用户不存在: ", "User not found: ") + raw;
    }

    /**
     * 查人卡片（dev-board#444）：{@code found} 之外的字段只在查到人时有值。
     *
     * <p><b>绝不携带原始手机号、用户名、userId</b>——这个端点是一个「这个号注册过没有」
     * 的探测口，回原料等于替撞库与社工做了半件事。展示名 + 打码联系方式 + 头像
     * 足够律师确认「是不是这个人」，也就够了。
     */
    /**
     * {@code memberUserId}: only when already a member (C9: 「改为协作人」 from the lookup card). The
     * requester can already see that id in the member list, so it reveals nothing new.
     */
    public record MemberLookup(boolean found, String displayName, String avatarUrl,
                               String maskedContact, boolean alreadyMember, String currentRole,
                               String message, String reason, Long memberUserId) {
        public MemberLookup(boolean found, String displayName, String avatarUrl, String maskedContact,
                            boolean alreadyMember, String currentRole, String message, String reason) {
            this(found, displayName, avatarUrl, maskedContact, alreadyMember, currentRole, message, reason, null);
        }
    }

    /**
     * 按手机号/邮箱找人并回一张确认卡，**不**做任何改动。
     *
     * <p>存在理由：号码打错一位就把一个陌生人加进了案卷，而案卷里是客户材料。
     * 先看清姓名与头像再点确认，是加人这条路上唯一的可核对环节。
     *
     * <p>权限与 {@link #addMember} 同一道（项目管理员）——查人本身也是能力泄漏，
     * 谁不能加人谁就不该能查。
     */
    public MemberLookup lookupMember(Long projectId, String identifier, Long requesterId) {
        requireMemberManager(projectId, requesterId);

        Resolution resolved = resolve(identifier, requesterId);
        if (resolved.user() == null) {
            // 被资格门拒绝时**一个身份字段都不回**：存在与否可以说，是谁不能说
            return new MemberLookup(false, null, null, null, false, null,
                    notFoundMessage(identifier, resolved.denial()),
                    resolved.denial() == null ? null : resolved.denial().name());
        }
        User user = resolved.user();
        String currentRole = currentRoleOrNull(projectId, user.getId());
        return new MemberLookup(
                true,
                LocalIdentityService.displayNameOf(user.getDisplayName()),
                avatarUrlFor(user),
                maskedContactFor(user, identifier),
                currentRole != null,
                currentRole,
                null,
                null,
                currentRole != null ? user.getId() : null);
    }

    /** 已经在案卷里就回现在的角色，否则 null。项目负责人算 OWNER（member 表里可能没有他）。 */
    private String currentRoleOrNull(Long projectId, Long userId) {
        Project project = projectRepository.findById(projectId).orElse(null);
        if (project != null && project.getUserId().equals(userId)) {
            return hasActiveOwner(projectId) ? "OWNER" : null;
        }
        return projectMemberRepository.findByProjectIdAndUserId(projectId, userId)
                .map(ProjectMember::getRole)
                .orElse(null);
    }

    /**
     * 头像地址：本机上传过就用本机那份（自建服务器的人工账号），否则按官网账户绑定
     * 拼出官网的公开头像地址。没有绑定就给 null——硬拼一个必然 404 的地址只会让
     * 界面白等一次网络请求，前端本来就有首字母降级。
     *
     * <p>public：查人卡片与参与人列表（{@code ProjectMemberController.getMembers}，含 owner 那行）
     * 共用这一处口径（spec 2026-09-10 §4）。桥接进来的同事本机表里根本没有头像，
     * 直接回 {@code user.avatarUrl} 的那一版在参与人列表里就是一片空白首字母。
     */
    public String avatarUrlFor(User user) {
        if (user.getAvatarUrl() != null && !user.getAvatarUrl().isBlank()) {
            return user.getAvatarUrl();
        }
        if (accountBindingRepository == null || accountBaseUrl() == null || accountBaseUrl().isBlank()) {
            return null;
        }
        return accountBindingRepository.findByUserId(user.getId())
                .map(b -> trimTrailingSlash(accountBaseUrl()) + "/api/avatar/" + b.getExternalAccountId())
                .orElse(null);
    }

    /**
     * {@link #avatarUrlFor} 的批量版：一页消息的发送者一次查完绑定表（每 3 秒轮询一次，逐人查是 N+1）。
     * 没有头像的人不出现在结果里。
     */
    public Map<Long, String> avatarUrlsFor(Collection<User> users) {
        Map<Long, String> result = new HashMap<>();
        List<Long> unbound = new ArrayList<>();
        for (User user : users) {
            if (user.getAvatarUrl() != null && !user.getAvatarUrl().isBlank()) result.put(user.getId(), user.getAvatarUrl());
            else unbound.add(user.getId());
        }
        if (unbound.isEmpty() || accountBindingRepository == null || accountBaseUrl() == null || accountBaseUrl().isBlank()) {
            return result;
        }
        for (AccountBinding binding : accountBindingRepository.findByUserIdIn(unbound)) {
            result.putIfAbsent(binding.getUserId(), trimTrailingSlash(accountBaseUrl()) + "/api/avatar/" + binding.getExternalAccountId());
        }
        return result;
    }

    /**
     * 这个人的官网账户 id（spec 2026-09-14 §2.6）；不知道就回 null。
     *
     * <p>参与人「2 人」的病根：本机成员表里的 {@code luzhiwei} 与案件库成员表里的
     * {@code awd_luzhiwei} 是同一个官网账户，前端按用户名字符串去重所以显示两次。
     * 账户 id 是两边唯一对得上的键，两侧的 members 都带上它，去重才有依据。
     *
     * <p>取法两级：{@code account_binding}（案件库侧每个人都桥接过，本机侧的同事也是
     * 「加同事」预建出来的）→ 查不到时，如果问的就是**调用者自己**，用本机连着的那个
     * 官网账户（桌面 local-mode 下本机用户从来不桥接，库里没有他的绑定行）。
     * {@code callerId} 传 null 就只走第一级。
     */
    public String accountIdFor(User user, Long callerId) {
        if (user == null || user.getId() == null) return null;
        if (accountBindingRepository != null) {
            String bound = accountBindingRepository.findByUserId(user.getId())
                    .map(com.checkba.model.entity.AccountBinding::getExternalAccountId)
                    .orElse(null);
            if (bound != null && !bound.isBlank()) return bound;
        }
        if (accountService != null && user.getId().equals(callerId)) {
            try {
                return accountService.currentAccountIdOrNull();
            } catch (Exception e) {
                log.warn("读取本机账户 id 失败（参与人去重退化）: userId={}", user.getId(), e);
            }
        }
        return null;
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /**
     * 打码联系方式：优先回显律师刚才输入的那一类（他输邮箱却看到一个手机号会以为查错人），
     * 那一类没有再退到另一类，两类都没有（纯用户名建的本地账号）回 null。
     */
    private static String maskedContactFor(User user, String identifier) {
        boolean typedEmail = identifier != null && identifier.contains("@");
        String phone = blankToNull(com.checkba.service.sms.SmsAuthService.maskPhone(user.getPhone()));
        String mail = blankToNull(com.checkba.service.mail.MailAuthService.maskEmail(user.getVerifiedEmail()));
        if (typedEmail) {
            return mail != null ? mail : phone;
        }
        return phone != null ? phone : mail;
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v;
    }

    /** 号码形态则返回存储形态，否则 null（不抛异常——这里是"要不要按号码查"的判断，不是校验）。 */
    private static String phoneForLookup(String raw) {
        String trimmed = raw.replaceAll("[\\s()-]", "");
        if (trimmed.startsWith("+86")) {
            trimmed = trimmed.substring(3);
        }
        if (MAINLAND_PHONE.matcher(trimmed).matches() || E164_PHONE.matcher(trimmed).matches()) {
            return trimmed;
        }
        return null;
    }

    private static final java.util.Set<String> ASSIGNABLE_ROLES = java.util.Set.of("ADMIN", "PARTICIPANT", "READ_ONLY");

    /**
     * Lane C retest 0.91.1: addMember stored any role string. A colleague added through the API as "MEMBER" (not a
     * project role) could read the case, but every 交稿 was refused (git-receive-pack not permitted) and the roster
     * showed the raw 「MEMBER」. Missing means 协作人; anything outside ADMIN / PARTICIPANT / READ_ONLY is refused.
     */
    static String assignableRole(String role) {
        if (role == null || role.isBlank()) return "PARTICIPANT";
        String r = role.trim().toUpperCase(java.util.Locale.ROOT);
        if (!ASSIGNABLE_ROLES.contains(r)) throw new IllegalArgumentException(LangText.of(
                "角色无效：只能是案件管理员、协作人或只读成员", "Invalid role: use case admin, collaborator or read-only"));
        return r;
    }

    /**
     * C9：改一位参与人的角色，不用移出再加回（加入时间与一条审计事件都保住）。权限矩阵与 removeMember 同源：
     * 负责人可改除自己外的任何律师；管理员只能在协作人与只读之间改，且不能把人升成管理员；谁都改不了
     * 负责人；客户的访问由访问码决定，不在这里改。改成现有角色 = 无事发生（不记事件）。
     * 推送权限按请求现查（GitAccessService → hasWritePermission），降为只读的人下一次交稿就会被拒。
     */
    @Transactional
    public void changeRole(Long projectId, Long targetUserId, String newRole, Long requesterId) {
        if (newRole == null || !ASSIGNABLE_ROLES.contains(newRole)) {
            throw new IllegalArgumentException(LangText.of("不支持的角色", "Unsupported role"));
        }
        if (targetUserId.equals(requesterId)) {
            throw new IllegalArgumentException(LangText.of("不能修改自己的角色", "You cannot change your own role"));
        }
        lockCloudMembership(projectId);
        String requesterRole = getMemberRole(projectId, requesterId);
        String targetRole = getMemberRole(projectId, targetUserId);
        if (targetRole == null || requesterRole == null) {
            throw new IllegalArgumentException(LangText.of("成员不存在", "Member not found"));
        }
        boolean allowed = !"OWNER".equals(targetRole) && !targetRole.startsWith("CLIENT")
                && ("OWNER".equals(requesterRole)
                    || ("ADMIN".equals(requesterRole)
                        && ("PARTICIPANT".equals(targetRole) || "READ_ONLY".equals(targetRole))
                        && !"ADMIN".equals(newRole)));
        if (!allowed) {
            throw new IllegalArgumentException(LangText.of("权限不足：您无法修改该成员的角色",
                    "Insufficient permissions: you cannot change this member's role"));
        }
        if (newRole.equals(targetRole)) return;
        ProjectMember member = projectMemberRepository.findByProjectIdAndUserId(projectId, targetUserId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("成员不存在", "Member not found")));
        member.setRole(newRole);
        projectMemberRepository.save(member);
        if (collabEventService != null) {
            try {
                collabEventService.record(com.checkba.version.cloud.CollabEvent.Kind.MEMBER_ROLE_CHANGED, projectId,
                        requesterId, null, null, null, null, targetUserId,
                        java.util.Map.of("fromRole", targetRole, "toRole", newRole));
            } catch (Exception e) {
                log.warn("协作成员事件记录失败（已吞）: kind=MEMBER_ROLE_CHANGED, project={}", projectId, e);
            }
        }
    }

    /**
     * @return true when the removed person held a shared access code: that code is revoked as well, so the lawyer is
     *         told to issue a new one for anyone else they want to invite.
     */
    @Transactional
    public boolean removeMember(Long projectId, Long userIdToRemove, Long requesterId) {
        if (userIdToRemove.equals(requesterId)) {
             throw new IllegalArgumentException(LangText.of("无法将自己移出项目", "You cannot remove yourself from the project"));
        }

        lockCloudMembership(projectId);
        String requesterRole = getMemberRole(projectId, requesterId);
        String targetRole = getMemberRole(projectId, userIdToRemove);

        if (requesterRole == null) {
            throw new IllegalArgumentException(LangText.of("无权操作", "Permission denied"));
        }

        boolean allowed = false;
        if ("OWNER".equals(requesterRole)) {
            allowed = true;
        } else if ("ADMIN".equals(requesterRole)) {
            if (!"OWNER".equals(targetRole)) {
                allowed = true;
            }
        } else if ("PARTICIPANT".equals(requesterRole)) {
            if ("READ_ONLY".equals(targetRole) || "CLIENT".equals(targetRole) || "CLIENT_NAMED".equals(targetRole) || "CLIENT_GENERIC".equals(targetRole)) {
                allowed = true;
            }
        }

        if (!allowed) {
            throw new IllegalArgumentException(LangText.of("权限不足：您无法移除该角色的成员", "Insufficient permissions: you cannot remove a member with this role"));
        }

        // The client's access codes are locked before the membership goes, so a sign-in with them waits for this.
        boolean client = targetRole != null && targetRole.startsWith("CLIENT");
        List<ProjectInvitation> codes = client ? clientCodesOf(projectId, userIdToRemove) : List.of();

        ProjectMember member = projectMemberRepository.findByProjectIdAndUserId(projectId, userIdToRemove)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("成员不存在", "Member not found")));

        projectMemberRepository.delete(member);
        recordMemberEvent(com.checkba.version.cloud.CollabEvent.Kind.MEMBER_REMOVED,
                projectId, requesterId, userIdToRemove, targetRole);

        // Client access revocation takes effect immediately (dev-board#2967). The code the client came in with is
        // revoked so it can't bring them back; a named code takes everyone who came in with it (it is one client);
        // a shared code takes only this person and stays revoked for new sign-ins. Their sessions end now.
        // Only access is taken back: messages, files and records stay.
        boolean sharedCodeRevoked = false;
        if (client) {
            for (ProjectInvitation code : codes) {
                if ("CLIENT_NAMED".equals(code.getType())) {
                    revokeAndRemoveEveryone(code, requesterId);
                } else {
                    revoke(code);
                    sharedCodeRevoked = true;
                }
            }
            endAccessCodeSessions(userIdToRemove);
        }
        return sharedCodeRevoked;
    }

    /**
     * A lawyer revokes one access code directly (dev-board#2967): the code stops working and everyone who came in
     * with it leaves the project with their sessions ended at once. Same permission as issuing a code.
     *
     * @return how many people were removed from the project
     */
    @Transactional
    public int revokeAccessCode(Long projectId, Long invitationId, Long requesterId) {
        lockCloudMembership(projectId);
        if (!hasCleanupPermission(projectId, requesterId)) {
            throw new IllegalArgumentException(LangText.of("权限不足：只有管理员或参与者可以作废访问码",
                    "Insufficient permissions: only administrators or participants can revoke access codes"));
        }
        ProjectInvitation code = lockInvitation(invitationId)
                .filter(i -> projectId.equals(i.getProjectId()))
                .filter(i -> i.getType() != null && i.getType().startsWith("CLIENT"))
                .orElse(null);
        if (code == null) {
            throw new IllegalArgumentException(LangText.of("访问码不存在", "Access code not found"));
        }
        return revokeAndRemoveEveryone(code, requesterId);
    }

    /**
     * The project's access codes this client came in with, locked: as the code's own identity, or by a name typed
     * with it (only an access-code account, role CLIENT, can have come in by a name).
     */
    private List<ProjectInvitation> clientCodesOf(Long projectId, Long userId) {
        java.util.SortedSet<Long> ids = new java.util.TreeSet<>();
        invitationRepository.findByProjectIdAndRelatedUserId(projectId, userId).map(ProjectInvitation::getId).ifPresent(ids::add);
        userRepository.findById(userId).filter(ProjectMemberService::isAccessCodeAccount)
                .map(u -> ClientInvitationService.invitationIdOfUsername(u.getUsername())).ifPresent(ids::add);
        List<ProjectInvitation> codes = new java.util.ArrayList<>();
        for (Long id : ids) { // id order: every path takes code locks in the same order
            lockInvitation(id).filter(c -> projectId.equals(c.getProjectId())).ifPresent(codes::add);
        }
        return codes;
    }

    /**
     * Revokes a code and takes back access from everyone who came in with it: the code's own identity and the
     * access-code accounts created from names typed with it, whether or not they are still members. Only client
     * memberships of access-code accounts are removed; the project owner and staff are never touched.
     */
    private int revokeAndRemoveEveryone(ProjectInvitation code, Long requesterId) {
        revoke(code);
        Long projectId = code.getProjectId();
        Long ownerId = projectRepository.findById(projectId).map(Project::getUserId).orElse(null);
        String prefix = ClientInvitationService.usernamePrefixOf(code.getId());
        java.util.Map<Long, User> cameIn = new java.util.LinkedHashMap<>();
        if (code.getRelatedUserId() != null) {
            userRepository.findById(code.getRelatedUserId()).filter(ProjectMemberService::isAccessCodeAccount)
                    .ifPresent(u -> cameIn.put(u.getId(), u));
        }
        for (User u : userRepository.findByUsernameStartingWith(prefix)) {
            if (u.getUsername() != null && u.getUsername().startsWith(prefix) && isAccessCodeAccount(u)) cameIn.put(u.getId(), u);
        }
        int removed = 0;
        for (Long userId : cameIn.keySet()) {
            if (userId.equals(ownerId)) continue;
            Optional<ProjectMember> row = projectMemberRepository.findByProjectIdAndUserId(projectId, userId)
                    .filter(m -> m.getRole() != null && m.getRole().startsWith("CLIENT"));
            if (row.isPresent()) {
                projectMemberRepository.delete(row.get());
                recordMemberEvent(com.checkba.version.cloud.CollabEvent.Kind.MEMBER_REMOVED,
                        projectId, requesterId, userId, row.get().getRole());
                removed++;
            }
            if (userSessionService != null) userSessionService.revokeAllForUser(userId);
        }
        return removed;
    }

    private static boolean isAccessCodeAccount(User u) {
        return u != null && "CLIENT".equalsIgnoreCase(u.getRole());
    }

    private void revoke(ProjectInvitation code) {
        if (code.getRevokedAt() != null) return;
        code.setRevokedAt(LocalDateTime.now());
        invitationRepository.save(code);
    }

    /**
     * Sessions end only for access-code identities (account role CLIENT). An ordinary account that was a client of
     * this one project keeps its sign-in: it may still work in other projects.
     */
    private void endAccessCodeSessions(Long userId) {
        if (userSessionService == null || userId == null) return;
        boolean accessCodeIdentity = userRepository.findById(userId).map(ProjectMemberService::isAccessCodeAccount).orElse(false);
        if (accessCodeIdentity) userSessionService.revokeAllForUser(userId);
    }

    /**
     * C47: this user was a client of the project and the lawyer revoked them (removeMember stamps the invitation's
     * revokedAt), and they are not a member now. Only this case may say 「律师已收回访问」; anyone else is refused with the
     * generic answer, so a stranger can't learn whether a project exists.
     */
    public boolean clientAccessRevoked(Long projectId, Long userId) {
        if (projectId == null || userId == null) return false;
        if (projectMemberRepository.findByProjectIdAndUserId(projectId, userId).isPresent()) return false;
        return clientInvitationRevoked(projectId, userId);
    }

    /** C47: this user's access code for the project was revoked (the IM path re-checks the code itself). */
    public boolean clientInvitationRevoked(Long projectId, Long userId) {
        if (projectId == null || userId == null) return false;
        return invitationRepository.findByProjectIdAndRelatedUserId(projectId, userId)
                .map(invitation -> invitation.getRevokedAt() != null).orElse(false);
    }

    private String getMemberRole(Long projectId, Long userId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("项目不存在", "Project not found")));
        
        if (project.getUserId().equals(userId)) {
            return hasActiveOwner(projectId) ? "OWNER" : null;
        }
        
        return projectMemberRepository.findByProjectIdAndUserId(projectId, userId)
                .map(ProjectMember::getRole)
                .orElse(null);
    }

    public void checkAdminPermission(Long projectId, Long userId) {
        // Check if user is creator
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("项目不存在", "Project not found")));
        
        boolean formerOwner = false;
        if (project.getUserId().equals(userId)) {
            if (hasActiveOwner(projectId)) return;
            formerOwner = true;
        }

        // Check if user is ADMIN member
        Optional<ProjectMember> memberOpt = projectMemberRepository.findByProjectIdAndUserId(projectId, userId);
        if (!formerOwner && memberOpt.isPresent() && "ADMIN".equals(memberOpt.get().getRole())) {
            return;
        }

        throw new IllegalArgumentException(LangText.of("权限不足：只有管理员可以执行此操作", "Insufficient permissions: only project administrators can perform this action"));
    }

    public boolean hasReadPermission(Long projectId, Long userId) {
        Project project = projectRepository.findById(projectId).orElse(null);
        if (project == null) return false;
        if (project.getUserId().equals(userId)) return hasActiveOwner(projectId);
        
        return projectMemberRepository.findByProjectIdAndUserId(projectId, userId).isPresent();
    }
    
    public boolean hasWritePermission(Long projectId, Long userId) {
        if (userId != null && userRepository.findById(userId)
                .map(user -> "CLIENT".equalsIgnoreCase(user.getRole())).orElse(false)) return false;
        Project project = projectRepository.findById(projectId).orElse(null);
        if (project == null) return false;
        if (!hasActiveOwner(projectId)) return false;
        return isOwnerOrWriter(project, userId);
    }

    /** The same people as {@link #hasWritePermission} while the project has no owner too: for looking at what only they may see. */
    public boolean hasWriteRole(Long projectId, Long userId) {
        if (hasActiveOwner(projectId)) return hasWritePermission(projectId, userId);
        if (userId == null || userRepository.findById(userId)
                .map(user -> "CLIENT".equalsIgnoreCase(user.getRole())).orElse(true)) return false;
        Project project = projectRepository.findById(projectId).orElse(null);
        return project != null && !userId.equals(project.getUserId()) && isOwnerOrWriter(project, userId);
    }

    /** For writes that ask for less than write permission, such as a client's; everything else is refused by hasWritePermission. */
    public void requireActiveOwner(Long projectId) {
        if (ownershipGuard != null) ownershipGuard.requireWritable(projectId);
    }

    private boolean isOwnerOrWriter(Project project, Long userId) {
        Long projectId = project.getId();
        if (project.getUserId().equals(userId)) return true;

        Optional<ProjectMember> memberOpt = projectMemberRepository.findByProjectIdAndUserId(projectId, userId);
        if (memberOpt.isEmpty()) return false;
        
        String role = memberOpt.get().getRole();
        return "ADMIN".equals(role) || "PARTICIPANT".equals(role);
    }

    /** Deleting content or taking access back; unlike other writes this stays possible without an owner. */
    public boolean hasCleanupPermission(Long projectId, Long userId) {
        if (hasActiveOwner(projectId)) return hasWritePermission(projectId, userId);
        if (userId == null || userRepository.findById(userId)
                .map(user -> "CLIENT".equalsIgnoreCase(user.getRole())).orElse(true)) return false;
        if (userId.equals(projectRepository.readOwnerId(projectId))) return false;
        String role = projectMemberRepository.readRole(projectId, userId).orElse(null);
        return "ADMIN".equals(role) || ("PARTICIPANT".equals(role) && ownershipGuard.isOwnerless(projectId));
    }

    /**
     * The law firm this person administers and this matter belongs to, while the matter has no owner (dev-board#2715);
     * otherwise null. Lets them see and add members, nothing else. Asks the firm directory: call it outside any lock.
     */
    public String administeredFirm(Long projectId, Long userId) {
        if (lawFirms == null || userId == null || ownershipGuard == null || !ownershipGuard.isOwnerless(projectId)) return null;
        String firm = projectRepository.readFirmId(projectId);
        if (firm == null) return null;
        try {
            var member = lawFirms.current(userId);
            return member.firmAdmin() && firm.equals(member.firmId()) ? firm : null;
        } catch (IllegalArgumentException notInAFirm) {
            return null;
        }
    }

    /** {@link #administeredFirm} for showing or hiding things: a directory that can't be reached counts as no. */
    public boolean managesMembers(Long projectId, Long userId) {
        try {
            return administeredFirm(projectId, userId) != null;
        } catch (DirectoryUnavailableException e) {
            return false;
        }
    }

    /** @return the firm when the permission comes from administering it, null for the project's own administrators */
    private String requireMemberManager(Long projectId, Long userId) {
        try {
            checkAdminPermission(projectId, userId);
            return null;
        } catch (IllegalArgumentException refused) {
            String firm;
            try {
                firm = administeredFirm(projectId, userId);
            } catch (DirectoryUnavailableException e) {
                throw new IllegalArgumentException(com.checkba.service.account.AccountClosureText.get("handover.directoryUnavailable", Map.of()));
            }
            if (firm == null) throw refused;
            return firm;
        }
    }

    /** Hand-built instances in older tests have no guard; the rules are then what they were. */
    private boolean hasActiveOwner(Long projectId) {
        return ownershipGuard == null || ownershipGuard.hasActiveOwner(projectId);
    }

    public boolean isClient(Long projectId, Long userId) {
        // Account-level clients cannot become staff merely through an owner/default project role.
        if (userId != null && userRepository.findById(userId)
                .map(user -> "CLIENT".equalsIgnoreCase(user.getRole())).orElse(false)) return true;
        Project project = projectRepository.findById(projectId).orElse(null);
        if (project != null && project.getUserId().equals(userId)) return false; // Owner is not client

        Optional<ProjectMember> memberOpt = projectMemberRepository.findByProjectIdAndUserId(projectId, userId);
        if (memberOpt.isEmpty()) return false;
        
        return isClientRole(memberOpt.get().getRole());
    }

    /**
     * 去掉这个人以客户身份参加的项目，判断与 {@link #isClient} 相同。
     * 整批只查一次账户、一次成员表；项目多时别逐个调 isClient。
     */
    public List<Project> withoutClientProjects(List<Project> projects, Long userId) {
        if (projects.isEmpty() || isAccessCodeAccount(userRepository.findById(userId).orElse(null))) return List.of();
        Set<Long> asClient = projectMemberRepository.findByUserId(userId).stream()
                .filter(member -> isClientRole(member.getRole()))
                .map(ProjectMember::getProjectId)
                .collect(Collectors.toSet());
        return projects.stream()
                .filter(project -> project.getUserId().equals(userId) || !asClient.contains(project.getId()))
                .toList();
    }

    private static boolean isClientRole(String role) {
        return "CLIENT".equals(role) || "CLIENT_NAMED".equals(role) || "CLIENT_GENERIC".equals(role);
    }
}
