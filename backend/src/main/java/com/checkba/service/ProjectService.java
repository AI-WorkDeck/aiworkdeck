// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.util.LogSafe;
import cn.hutool.json.JSONUtil;
import com.checkba.model.dto.ProjectCreateRequest;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.ProjectVariable;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.model.dto.ProjectCardDTO;
import com.checkba.model.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ProjectService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;

    private final ProjectRepository projectRepository;
    private final ProjectMemberRepository projectMemberRepository;
    private final UserRepository userRepository;
    private final com.checkba.repository.ProjectFileRepository projectFileRepository;
    private final com.checkba.repository.ProjectProfileFieldRepository profileFieldRepository;
    private final TushareService tushareService;
    private final ProjectVariableService projectVariableService;
    private final com.checkba.service.telemetry.TelemetryService telemetryService;
    private final com.checkba.storage.ProjectStorageResolver storageResolver;
    private final com.checkba.version.ProjectRepoService projectRepoService;
    private final com.checkba.version.memory.MemoryRepoService memoryRepoService;
    private final com.checkba.repository.MemoryRemoteRepository memoryRemoteRepository;
    private final com.checkba.repository.CompletionEntryRepository completionEntryRepository;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.mobile.CloudStorageQuotaService cloudStorageQuota;
    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.storage.StorageServiceFactory storageServiceFactory;

    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.version.WorkSessionService workSessions;

    @org.springframework.beans.factory.annotation.Value("${security.local-mode:false}")
    private boolean localMode;
    /** 本实例是律所案件库（只有 case profile 打开）：在这里建的项目记下建案人所属的律所。 */
    @org.springframework.beans.factory.annotation.Value("${lawfirm.case-library:false}")
    private boolean caseLibrary;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.lawfirm.LawFirmAuthority lawFirmAuthority;
    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.repository.ProjectRemoteRepository cloudProjectRemotes;
    @org.springframework.beans.factory.annotation.Autowired
    private ProjectCleanupService cleanups;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProjectCreationPolicy projectCreationPolicy;

    /**
     * Canonical server-side project name normalization shared with plugin project creation:
     * strips control/bidi characters and path/filename separators, collapses whitespace, and trims.
     */
    public static String normalizeProjectName(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\\\/:*?\"<>|\\u0000-\\u001f\\u007f\\u202a-\\u202e\\u2066-\\u2069]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private void assignCloudBillingOwner(Project project, Long userId) {
        if (!localMode && cloudStorageQuota != null && cloudStorageQuota.isEnabled()) {
            project.setCloudBillingOwnerId(userId);
            project.setCloudOwnership("PERSONAL");
        }
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProjectService.class);

    /**
     * 删项目时必须一并清掉的项目级实体。
     *
     * 这些表全部只存一个裸 Long 的 projectId（没有 JPA 关联），而各 profile 都是
     * hibernate ddl-auto=update——裸 Long 列不会生成外键，数据库层也就没有
     * ON DELETE CASCADE。级联只能在这里手写，漏一张表就是一批永久孤儿行。
     * 新增项目级实体时同步往这里加一条；没有项目编号的子表写进 {@link #PROJECT_CONTENT}。
     * 漏了 {@code ProjectDeleteCoverageTest} 会红；确实要留的，在 {@link ProjectDeletionRetention#KEPT} 写明理由。
     */
    private static final List<String> PROJECT_SCOPED_ENTITIES = List.of(
            "ProjectTranscriptVocabulary", "ProjectTranscriptConsent",
            "MeetingTranscriptOriginal", "MeetingTranscriptAttempt", "MeetingRecording", "ProjectMember", "ProjectFile", "HandDeletedFile", "RememberedAiMark", "ProjectVariable", "ProjectProfileField",
            "ProjectMemory", "ProjectInvitation", "ProjectHandoverRequest", "ProjectRemote", "ProjectTask",
            "ProjectAiMessage", "EvidenceLink", "WorkSession", "TencentMeetingRecord",
            "ContractReviewRun", "ContractReviewStandard", "DdSubmission", "DdNotification", "DdAiJob", "DdMaterialMirror", "DdRequest",
            // The client assistant, the row its own code locks last at the end. What it cost stays (ProjectDeletionRetention).
            "ClientAgentMessage", "ClientAgentEscalation", "ClientAgent",
            // dev-board#3020: the work done in the case.
            "DocFileLink", "DocInsightFinding", "DocInsightEntity", "DocInsightRun", "ExtractionCell",
            "PluginDoc", "PluginAgentSession", "PluginJob", "TabularBatchSnapshot", "TabularCellComment",
            "TabularRowAssignment", "TabularTableShare", "TabularTemplate", "Tag", "ShareholderMeetingCheck",
            "AssistantAssignment", "UserAssistantMatter", "ImageAssetGeneration",
            "ProjectObjectLocalOnly", "ProjectObjectPlan",
            // Append-only only while the case exists; that the case was deleted is in the firm's own audit log.
            "TabularAuditEvent", "CollabEvent", "MessageCenterNotice");

    /**
     * 项目建好了（dev-board#438）。{@code VersionLifecycleService} 监听它自动开启版本记录——
     * 事务提交之后再异步开，绝不占用建项目这次请求的线程。
     */
    public record ProjectCreatedEvent(long projectId, Long userId) {}

    /** 删除事务已提交，本地监听不得再为这个 ID 注册或响应迟到的打开事件。 */
    public record ProjectDeletedEvent(long projectId) {}

    /** 带幂等键的重复建项目：返回此前已建出的项目（没有则空）。 */
    public java.util.Optional<Project> findCreatedByRequestId(ProjectCreateRequest request, Long userId) {
        if (request == null || userId == null || !StringUtils.hasText(request.getClientRequestId())) return java.util.Optional.empty();
        return projectRepository.findFirstByUserIdAndCreateRequestId(userId, request.getClientRequestId().strip());
    }

    @Transactional
    public Project createProject(ProjectCreateRequest request, Long userId) {
        if (Project.LOOSE_FILES.equals(request.getProjectType()) || Project.SCRATCH.equals(request.getProjectType())
                || Project.ASSISTANT.equals(request.getProjectType())) {
            throw new IllegalArgumentException(LangText.of("不支持的项目类型", "Unsupported project type"));
        }
        if (!StringUtils.hasText(request.getProjectType())) {
            throw new IllegalArgumentException(LangText.of("项目类型不能为空", "Project type must not be empty"));
        }

        // 如果不是空白项目，则校验公司名称
        boolean isBlankProject = "BLANK".equalsIgnoreCase(request.getProjectType());
        if (!isBlankProject) {
            if (!StringUtils.hasText(request.getListedCompanyName())) {
                // 部分项目类型可能不需要标的公司，但目前大多数都需要上市公司
                 throw new IllegalArgumentException(LangText.of("上市公司名称不能为空", "Listed company name must not be empty"));
            }
            // 某些类型可能不需要标的公司，这里暂时保持原有逻辑，或者根据类型判断
            // if (!StringUtils.hasText(request.getTargetCompanyName())) {
            //    throw new IllegalArgumentException("标的公司名称不能为空");
            // }
        }

        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("用户 ID 不能为空", "User ID must not be empty"));
        }
        if (projectCreationPolicy != null) {
            projectCreationPolicy.assertRoleAllowedIfPresent(userId);
        }

        Project project = new Project();

        String name = request.getName();
        if (!StringUtils.hasText(name)) {
            if (isBlankProject) {
                name = LangText.of("未命名项目", "Untitled Project");
            } else {
                // 默认项目名：{上市公司名称} - {标的公司名称} 项目
                String target = request.getTargetCompanyName();
                name = request.getListedCompanyName() + (StringUtils.hasText(target) ? " - " + target : "") + LangText.of(" 项目", " Project");
            }
        }

        project.setName(name);
        project.setProjectType(request.getProjectType());
        // 公司名列为 NOT NULL：空白项目（或未提供公司名）时请求里可能为 null，默认空串避免插入抛
        // DataIntegrityViolation 导致创建接口 500（前端目前发空串，此处兜底更健壮）。
        project.setListedCompanyName(request.getListedCompanyName() != null ? request.getListedCompanyName() : "");
        project.setTargetCompanyName(request.getTargetCompanyName() != null ? request.getTargetCompanyName() : "");
        project.setUserId(userId);
        if (StringUtils.hasText(request.getClientRequestId())) {
            project.setCreateRequestId(request.getClientRequestId().strip());
        }
        assignCloudBillingOwner(project, userId);
        // 只认名录查到的律所，不认请求里带的；查不到就留空，不挡建项目（dev-board#2715）。此时还没有加任何行锁。
        if (caseLibrary && lawFirmAuthority != null) project.setFirmId(lawFirmAuthority.firmOf(userId).firmId());

        if (request.getListedCompanyInfo() != null) {
            project.setListedCompanyInfoJson(JSONUtil.toJsonStr(request.getListedCompanyInfo()));
        }
        if (request.getTargetCompanyInfo() != null) {
            project.setTargetCompanyInfoJson(JSONUtil.toJsonStr(request.getTargetCompanyInfo()));
        }

        LocalDateTime now = LocalDateTime.now();
        project.setCreatedAt(now);
        project.setUpdatedAt(now);

        Project savedProject = projectRepository.save(project);
        telemetryService.record("project.created",
                java.util.Map.of("kind", "managed", "reused", false, "importedCount", 0));

        // Add creator as ADMIN member
        ProjectMember member = new ProjectMember();
        member.setProjectId(savedProject.getId());
        member.setUserId(userId);
        member.setRole("ADMIN");
        projectMemberRepository.save(member);

        // Fetch and save Tushare variables for listed company
        if (!isBlankProject && StringUtils.hasText(request.getListedCompanyName())) {
            try {
                List<ProjectVariable> vars = tushareService.fetchAndCreateVariables(savedProject.getId(), request.getListedCompanyName());
                for (ProjectVariable var : vars) {
                    projectVariableService.createOrUpdateVariable(var);
                }
            } catch (Exception e) {
                log.warn("上市公司资料取回失败: project={}", savedProject.getId(), LogSafe.trace(e));
            }
        }

        eventPublisher.publishEvent(new ProjectCreatedEvent(savedProject.getId(), userId));
        return savedProject;
    }

    /**
     * 更新项目名称
     */
    public Project updateProjectName(Long id, String newName) {
        if (!StringUtils.hasText(newName)) {
            throw new IllegalArgumentException(LangText.of("项目名称不能为空", "Project name must not be empty"));
        }
        Project project = getProject(id);
        project.setName(newName);
        project.setUpdatedAt(LocalDateTime.now());
        return projectRepository.save(project);
    }


    /**
     * 获取用户的项目列表（包括创建的和加入的）
     */
    public List<Project> getUserProjects(Long userId) {
        return accessibleProjects(userId).stream()
                .filter(p -> !p.isHiddenWorkspace())
                .collect(Collectors.toList());
    }

    /**
     * 事项、日程与提醒的项目范围：{@link #getUserProjects} 加上本人自己的临时项目（SCRATCH）
     * 与独立文件工作区（LOOSE_FILES）。这两种工作区不进项目列表，但用户在里面建的事项要出现在
     * 「我的待办」、日程标签与 /api/calendar 里，提醒也要按时到。
     *
     * <p>只收 {@code userId} 本人建的隐藏工作区：别人的临时项目即使出于某种原因带了成员行也不算进来。
     * 助理工作区（ASSISTANT）仍不收——它是助理对话的落点，不是用户记事项的地方。
     * 列项目的地方（侧栏、切换器、欢迎页、/api/projects/my）继续用 {@link #getUserProjects}。
     */
    public List<Project> getTaskVisibleProjects(Long userId) {
        return accessibleProjects(userId).stream()
                .filter(p -> !p.isHiddenWorkspace()
                        || ((p.isScratchWorkspace() || p.isLooseFileWorkspace()) && userId.equals(p.getUserId())))
                .collect(Collectors.toList());
    }

    /** 创建的 ∪ 成员项目，按创建时间倒序，不做隐藏工作区过滤。 */
    private List<Project> accessibleProjects(Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("用户 ID 不能为空", "User ID must not be empty"));
        }

        // 1. Created projects
        List<Project> createdProjects = projectRepository.findByUserIdOrderByCreatedAtDesc(userId);

        // 2. Member projects
        List<Long> memberProjectIds = projectMemberRepository.findByUserId(userId).stream()
                .map(ProjectMember::getProjectId)
                .collect(Collectors.toList());

        List<Project> memberProjects = projectRepository.findAllById(memberProjectIds);

        // Combine and dedup
        Set<Project> allProjects = new HashSet<>(createdProjects);
        allProjects.addAll(memberProjects);

        return allProjects.stream()
                .sorted((p1, p2) -> {
                     if (p1.getCreatedAt() == null || p2.getCreatedAt() == null) return 0;
                     return p2.getCreatedAt().compareTo(p1.getCreatedAt());
                })
                .collect(Collectors.toList());
    }

    /**
     * 获取用户的项目列表（DTO版，包含角色和负责人信息）
     */
    public List<ProjectCardDTO> getUserProjectCardDTOs(Long userId) {
        List<Project> projects = getUserProjects(userId);

        // 「最近修改」：一次 group by 拿全部项目的最近文件活动时间。
        // 不能用 Project.updatedAt——那一列只在建项目与改项目名时写过（见 DTO 注释）。
        Map<Long, LocalDateTime> lastActivity = new HashMap<>();
        if (!projects.isEmpty()) {
            List<Long> ids = projects.stream().map(Project::getId).collect(Collectors.toList());
            for (Object[] row : projectFileRepository.findLastActivityByProjectIds(ids)) {
                if (row != null && row.length >= 2 && row[0] != null && row[1] != null) {
                    lastActivity.put((Long) row[0], (LocalDateTime) row[1]);
                }
            }
        }

        // 项目档案：一次 IN 取完，内存里按项目分组。列表页的「客户」列与「详情」
        // 开关里那四项都从这里来。逐项目调 ProjectProfileService.getProfile 会把
        // 五个字段各查一遍，给已经 N+1 的列表页再加一层。
        Map<Long, Map<String, String>> profiles = new HashMap<>();
        if (!projects.isEmpty()) {
            List<Long> ids = projects.stream().map(Project::getId).collect(Collectors.toList());
            for (com.checkba.model.entity.ProjectProfileField row : profileFieldRepository.findByProjectIdIn(ids)) {
                String v = row.getFieldValue();
                if (v == null || v.isBlank()) continue;   // 只带已填的，未填的键直接不出现
                profiles.computeIfAbsent(row.getProjectId(), k -> new HashMap<>()).put(row.getFieldKey(), v);
            }
        }

        boolean accountClient = userRepository.findById(userId).map(u -> "CLIENT".equalsIgnoreCase(u.getRole())).orElse(false);
        // Batch fetch managers to avoid N+1 (optimization for later, simple loop for now)
        return projects.stream().map(p -> {
            ProjectCardDTO dto = new ProjectCardDTO();
            BeanUtils.copyProperties(p, dto);
            // 一个文件都没有的空项目回落到项目自身的 updatedAt，不留空
            dto.setLastActivityAt(lastActivity.getOrDefault(p.getId(), p.getUpdatedAt()));
            // 一个字段都没填过就是空 map，由前端决定回落到推断值还是整条不渲染
            dto.setProfile(profiles.getOrDefault(p.getId(), Map.of()));
            
            // Determine Role
            // 1. Check if owner
            if (p.getUserId().equals(userId)) {
                dto.setMyRole("OWNER");
            } else {
                // 2. Check member role
                projectMemberRepository.findByProjectIdAndUserId(p.getId(), userId)
                        .ifPresent(m -> dto.setMyRole(m.getRole()));
            }

            // 「下一步」、本机文件夹位置与负责人只给律师看
            if (accountClient || (dto.getMyRole() != null && dto.getMyRole().startsWith("CLIENT"))) {
                Map<String, String> shown = new HashMap<>(dto.getProfile());
                shown.keySet().removeAll(ProjectProfileService.STAFF_ONLY_KEYS);
                dto.setProfile(shown);
                return dto;
            }

            // Determine Manager info
            // Owner is the manager
            userRepository.findById(p.getUserId()).ifPresentOrElse(u -> {
                dto.setManagerId(u.getId());
                // local-mode 下 owner 可能是库里存了中文哨兵值的本机用户，按界面语言本地化
                // （项目列表页「Lead: {name}」提示读的就是这个字段）
                dto.setManagerName(LocalIdentityService.displayNameOf(u.getDisplayName()));
                dto.setManagerAvatarUrl(u.getAvatarUrl());
            }, () -> dto.setManagerName(com.checkba.service.account.AccountNames.shown(accountNames, p.getUserId(), null)));

            return dto;
        }).collect(Collectors.toList());
    }

    public Project getProject(Long id) {
        return projectRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("项目不存在: ", "Project not found: ") + id));
    }

    /**
     * 随手工作区（dev-board#1479，Chat/Scratch Mode）：每用户至多一个的隐藏 SCRATCH 项目。
     * 幂等：已存在即复用，不存在才建。versionOptOut=true——聊天草稿不该被版本记录搅扰。
     */
    public record ScratchResult(Project project, boolean created) {}

    @Transactional
    public Project getOrCreateScratchProject(Long userId) {
        return ensureScratchProject(userId).project();
    }

    @Transactional
    public ScratchResult ensureScratchProject(Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        userRepository.lockStorageOwner(userId).orElseThrow(() ->
                new IllegalArgumentException(LangText.of("用户不存在", "User not found")));
        Project existing = projectRepository.findFirstByUserIdAndProjectTypeOrderByIdAsc(userId, Project.SCRATCH).orElse(null);
        if (existing != null) return new ScratchResult(existing, false);
        return new ScratchResult(createHiddenWorkspace(userId, Project.SCRATCH, LangText.of("临时项目", "Temporary project")), true);
    }

    /** 助理的自有工作区（dev-board#2588）：做法同随手工作区，但每个助理一个，由 AssistantService 在建助理的事务里调用。 */
    @Transactional
    public Project createAssistantWorkspace(Long userId) {
        return createHiddenWorkspace(userId, Project.ASSISTANT, LangText.of("助理工作区", "Assistant workspace"));
    }

    private Project createHiddenWorkspace(Long userId, String type, String name) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType(type);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(userId);
        assignCloudBillingOwner(p, userId);
        p.setVersionOptOut(true);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        Project saved = projectRepository.save(p);
        ProjectMember member = new ProjectMember();
        member.setProjectId(saved.getId());
        member.setUserId(userId);
        member.setRole("ADMIN");
        projectMemberRepository.save(member);
        return saved;
    }

    /**
     * 随手工作区就地转正（dev-board#1479）：SCRATCH → 正式项目（默认 BLANK），
     * 转正后开始计入「我的项目」并允许版本记录；下一次 getOrCreateScratchProject 会另建新的。
     */
    @Transactional
    public Project promoteScratchProject(Long projectId, String name, String targetProjectType, Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        userRepository.lockStorageOwner(userId).orElseThrow(() ->
                new IllegalArgumentException(LangText.of("用户不存在", "User not found")));
        Project p = getProject(projectId);
        if (!userId.equals(p.getUserId())) {
            throw new IllegalArgumentException(LangText.of("无权操作此项目", "Permission denied"));
        }
        if (!p.isScratchWorkspace()) {
            throw new IllegalArgumentException(LangText.of("该项目不是随手工作区", "Project is not a scratch workspace"));
        }
        String resolvedName = (name != null && !name.trim().isEmpty())
                ? name.trim()
                : LangText.of("未命名项目", "Untitled Project");
        String resolvedType = (targetProjectType != null && !targetProjectType.trim().isEmpty()
                && !Project.SCRATCH.equals(targetProjectType.trim())
                && !Project.LOOSE_FILES.equals(targetProjectType.trim())
                && !Project.ASSISTANT.equals(targetProjectType.trim()))
                ? targetProjectType.trim()
                : "BLANK";
        p.setName(resolvedName);
        p.setProjectType(resolvedType);
        p.setVersionOptOut(false);
        p.setUpdatedAt(LocalDateTime.now());
        Project saved = projectRepository.save(p);
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new ProjectCreatedEvent(saved.getId(), userId));
        }
        return saved;
    }

    /**
     * 删除项目：连带清掉项目级的库行与磁盘目录。
     *
     * 「删除项目」对律师意味着这个项目的材料不再留存，所以文档目录、版本记录仓库、
     * 记忆仓库（裸库 + 物化工作树）都要一并抹掉，不能只删 project 行。
     */
    @Transactional
    public void deleteProject(Long id) {
        workSessions.runProjectDeletion(id, () -> deleteProjectLocked(id));
    }

    private static final String IN_CONVERSATIONS = ".conversationId in (select m.conversationId from ProjectAiMessage m where m.projectId = :pid)";
    private static final String IN_FILES = ".fileId in (select f.id from ProjectFile f where f.projectId = :pid)";
    private static final String IN_EXTRACTIONS = ".runId in (select r.id from ExtractionRun r where r.projectId = :pid)";
    /**
     * 抽取运行的行留着核对花费（{@link ProjectDeletionRetention}），问题和范围这些内容清空；没跑完的就此结束，
     * 不再占着发起人「同时最多几个」的名额。
     */
    public static final String CLOSE_EXTRACTION_RUNS = com.checkba.repository.ExtractionRunRepository.CLOSE_WITHOUT_CONTENT + "where r.projectId = :pid";
    /**
     * 助理交办的运行同样只留花费：正文、文件名和触发去重用的键清掉，没跑完的就此结束，不再被当作排队或在跑。
     * 会话与运行编号不动，没结清的费用之后还要靠它们结清。
     */
    public static final String CLOSE_ASSIGNMENT_RUNS = "update AssistantAssignmentRun r set r.triggerDetail = null, r.failureMessage = null, r.did = null, "
            + "r.needs = null, r.remarks = null, r.title = null, r.entryTag = null, r.idempotencyKey = concat('deleted:', cast(r.id as string)), "
            + "r.finishedAt = case when r.status in ('QUEUED', 'RUNNING') then :now else r.finishedAt end, "
            + "r.status = case when r.status in ('QUEUED', 'RUNNING') then 'FAILED' else r.status end "
            + "where r.projectId = :pid";
    /**
     * 对话与文件的内容（dev-board#2588 起只管助理工作区，dev-board#3020 起所有项目都删）：没有项目编号、或只删一部分的行。
     * 都在消息、文件行还在的时候删。token_usage 不在内：那是花费记录，没有内容。
     */
    private static final List<String> PROJECT_CONTENT = List.of(
            "ProjectAiMessageAttachment e where e.messageId in (select m.id from ProjectAiMessage m where m.projectId = :pid)",
            "ConversationSummary e where e.projectId = :pid or e" + IN_CONVERSATIONS,
            "ConversationFileChange e where e.projectId = :pid or e" + IN_CONVERSATIONS,
            // 待办清单没有项目编号；晚写的那条可能没有留下消息，再按运行记录认会话（所以排在它前面）
            "AgentTodoList e where e" + IN_CONVERSATIONS + " or e.conversationId in (select r.conversationId from AgentRunRecord r where r.projectId = :pid)",
            "AgentRunRecord e where e.projectId = :pid or e" + IN_CONVERSATIONS,
            "AgentInboxItem e where e.projectId = :pid",
            "MemoryEntry e where e.projectId = :pid and (e.scope is null or e.scope in ('project', 'file', 'conversation'))",
            "ProjectFileReviewComment e where e.reviewId in (select r.id from ProjectFileReview r where r.projectId = :pid)",
            "ProjectFileReview e where e.projectId = :pid",
            "PendingRevision e where e.projectId = :pid",
            "ProjectFileTextCache e where e" + IN_FILES,
            "FileVariable e where e" + IN_FILES,
            "FileTag e where e" + IN_FILES + " or e.tagId in (select t.id from Tag t where t.projectId = :pid)",
            "ExtractionFile e where e" + IN_EXTRACTIONS,
            "ExtractionRunColumn e where e" + IN_EXTRACTIONS,
            "PluginDocEntry e where e.docId in (select d.id from PluginDoc d where d.projectId = :pid)",
            "AssistantAssignmentSeenFile e where e.assignmentId in (select a.id from AssistantAssignment a where a.projectId = :pid)",
            // 律师改成「对我所有案件生效」的那几条属于本人，留着
            "HarnessEvolutionEntry e where e.projectId = :pid and (e.scope is null or e.scope <> 'user')");

    /**
     * 助理删掉时，连同它的自有工作区（对话、附件、它写的文件与磁盘目录）一起删。只认助理工作区，别的项目一律拒绝；
     * 用户接口删不了助理工作区（ProjectController），只有删助理会走到这里。工作区已经不在了就什么都不做。
     */
    @Transactional
    public void deleteAssistantWorkspace(Long id) {
        Project workspace = projectRepository.findById(id).orElse(null);
        if (workspace == null) return;
        if (!workspace.isAssistantWorkspace()) throw new IllegalStateException("Not an assistant workspace: " + id);
        workSessions.runProjectDeletion(id, () -> deleteProjectLocked(id));
    }

    /**
     * 删除期间才起跑的那一轮，可能赶在提交之前写下几行；提交之后再清一次。之后的写入由
     * {@code ProjectAiMessageService}、{@code AgentRunStateService} 与 {@code TodoListService} 自己拦（项目已不在就不写）。
     */
    @Transactional
    public void purgeDeletedAssistantWorkspace(Long id) {
        if (projectRepository.existsById(id)) return;
        for (String rows : PROJECT_CONTENT) {
            entityManager.createQuery("delete from " + rows).setParameter("pid", id).executeUpdate();
        }
        entityManager.createQuery("delete from ProjectAiMessage m where m.projectId = :pid").setParameter("pid", id).executeUpdate();
    }

    /** Called only after the account authority granted an irreversible cleanup item. */
    @Transactional
    public void deleteOwnedCloudProject(Long id, Long ownerId, String expectedUid) {
        deleteOwnedCloudProject(id, ownerId, expectedUid, false);
    }

    /** Reconciles a completed authority receipt without issuing any physical delete. */
    @Transactional
    public void reconcileCompletedCloudProject(Long id, Long ownerId, String expectedUid) {
        deleteOwnedCloudProject(id, ownerId, expectedUid, true);
    }

    private void deleteOwnedCloudProject(Long id, Long ownerId, String expectedUid, boolean metadataOnly) {
        if (localMode || cloudStorageQuota == null || !cloudStorageQuota.isEnabled())
            throw new IllegalStateException("Cloud cleanup is unavailable on this deployment");
        workSessions.runProjectDeletion(id, () -> {
            userRepository.lockStorageOwner(ownerId).orElseThrow();
            Project project = entityManager.find(Project.class, id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            if (project == null) return; // Retry after a completed deletion.
            if (!java.util.Objects.equals(expectedUid, project.getUid())
                    || !java.util.Objects.equals(ownerId, project.getUserId())
                    || !java.util.Objects.equals(ownerId, project.getCloudBillingOwnerId())
                    || !"PERSONAL".equals(project.getCloudOwnership())
                    || StringUtils.hasText(project.getLocalRoot())
                    || cloudProjectRemotes.findByProjectId(id).isPresent()
                    || projectMemberRepository.findByProjectId(id).stream().anyMatch(m -> !ownerId.equals(m.getUserId())))
                throw new IllegalStateException("Cloud ownership requires review");
            requireCloudPath(storageResolver.projectRoot(id));
            // Never follow a persisted storage key into another project or the local filesystem.
            for (var file : projectFileRepository.findByProjectId(id)) {
                if (Boolean.TRUE.equals(file.getIsFolder())) continue;
                String key = StringUtils.hasText(file.getFilePath()) ? file.getFilePath() : file.getWpsFileId();
                if (StringUtils.hasText(key) && (!key.startsWith("projects/" + id + "/")
                        || java.util.Arrays.asList(key.split("/")).contains("..") || key.contains("\\")))
                    throw new IllegalStateException("Cloud storage key requires review");
                if (StringUtils.hasText(key)) requireCloudPath(storageResolver.globalRoot().resolve(key));
            }
            cloudStorageQuota.storageChanging(ownerId);
            deleteProjectLocked(id, true, metadataOnly);
        });
    }

    /**
     * What came of deleting a project of a closed account.
     *
     * @param done  the project is gone; false when it no longer is plainly that person's alone, and nothing was touched
     * @param left  under the kept copies of this number, what is not known to be this project's (relative to the storage root)
     */
    public record ClosureDeletion(boolean done, List<String> left) {}

    /**
     * Deletes one project of an account that is already gone (dev-board#2715), after checking everything once more under
     * the project's lock. There is no account row and no quota to settle any more.
     *
     * @param untouched whether still nobody else has had to do with the project; asked inside the same transaction
     */
    @Transactional
    public ClosureDeletion deleteForClosedAccount(Long id, Long ownerId, String expectedUid, java.util.function.BooleanSupplier untouched) {
        ClosureDeletion[] result = {new ClosureDeletion(false, List.of())};
        workSessions.runProjectDeletion(id, () -> {
            Project project = entityManager.find(Project.class, id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            if (project == null) {
                result[0] = new ClosureDeletion(true, List.of());
                return;
            }
            if (!java.util.Objects.equals(expectedUid, project.getUid()) || !ownerId.equals(project.getUserId())
                    || !Project.OWNER_UNVERIFIED.equals(project.getOwnerState()) || StringUtils.hasText(project.getLocalRoot())
                    || !project.isHiddenWorkspace() && project.getFirmId() != null
                    || !untouched.getAsBoolean() || !storedInItsOwnFolder(id)) return;
            boolean ownsHistory = projectRepoService.ownsRepository(id);
            String memoryRepoKey = com.checkba.version.memory.MemoryRealm.project(id).repoKey();
            for (Path path : List.of(storageResolver.projectRoot(id), projectRepoService.gitDir(id), projectRepoService.objects().projectRoot(id),
                    memoryRepoService.gitDir(memoryRepoKey), memoryRepoService.workTree(memoryRepoKey))) requireCloudPath(path);
            List<String> only = new java.util.ArrayList<>(), left = new java.util.ArrayList<>();
            sortKeptCopies(id, ownerId, only, left);
            sortPluginFiles(project, only, left);
            if (!ownsHistory) left.add("repos/project-" + id + ".git");
            cleanups.begin(id);
            cleanups.register(id, true, ownsHistory, false, true, List.of(), only);
            deleteRows(id);
            projectRepository.deleteById(id);
            storageResolver.invalidate(id);
            result[0] = new ClosureDeletion(true, left);
        });
        return result[0];
    }

    /** Never follow a persisted storage key into another project or out of the storage root. */
    private boolean storedInItsOwnFolder(Long id) {
        return projectFileRepository.findByProjectId(id).stream().map(ProjectService::storageKey).filter(java.util.Objects::nonNull)
                .allMatch(key -> key.startsWith("projects/" + id + "/") && !key.contains("\\")
                        && !java.util.Arrays.asList(key.split("/")).contains(".."));
    }

    /**
     * The two folders of kept copies are named after the project's number only, and numbers start over with a new
     * database. The names inside follow from this project's own files; anything else there is not known to be its.
     */
    private void sortKeptCopies(Long id, Long ownerId, List<String> own, List<String> others) {
        java.util.Set<String> files = new java.util.HashSet<>(), inputs = new java.util.HashSet<>(), mirrors = new java.util.HashSet<>();
        for (var file : projectFileRepository.findByProjectId(id)) {
            if (StringUtils.hasText(file.getUid())) {
                files.add(sha256(file.getUid()));
                inputs.add(sha256(ownerId + ":" + file.getUid()));
            }
            String key = storageKey(file);
            if (key == null) continue;
            mirrors.add(com.checkba.service.mobile.DocumentMirrorWriter.keptKey(id, key));
            mirrors.add(com.checkba.service.mobile.DocumentMirrorWriter.stateKey(id, key));
        }
        String mirror = com.checkba.service.mobile.DocumentMirrorWriter.KEPT_ROOT + "/" + id, kept = "retained-originals/" + id;
        for (String name : names(mirror)) (mirrors.contains(mirror + "/" + name) ? own : others).add(mirror + "/" + name);
        for (String name : names(kept)) {
            String path = kept + "/" + name;
            if (name.equals("drafts")) {
                for (String actor : names(path)) for (String file : names(path + "/" + actor))
                    (files.contains(file) ? own : others).add(path + "/" + actor + "/" + file);
            } else if (name.equals("input-recovery")) {
                for (String input : names(path)) (inputs.contains(input) ? own : others).add(path + "/" + input);
            } else if (!name.equals(".lock")) {
                java.util.regex.Matcher file = KEPT_ORIGINAL.matcher(name);
                (file.matches() && files.contains(file.group(1)) ? own : others).add(path);
            }
        }
    }

    /**
     * A plugin's folder is named after the person's and the project's number, and both start over with a new database:
     * it is this project's when it is the owner's and nothing in it is older than the project.
     */
    private void sortPluginFiles(Project project, List<String> own, List<String> others) {
        Path data = com.checkba.brand.BrandConfig.get().dataDir();
        try {
            for (Path dir : com.checkba.service.plugin.PluginCaseFiles.of(data, project.getId())) {
                // u7/p12, or users/7/projects/12
                Path in = dir.getParent();
                String person = in.getFileName().toString().equals("projects") ? "u" + in.getParent().getFileName() : in.getFileName().toString();
                boolean mine = person.equals("u" + project.getUserId()) && project.getCreatedAt() != null;
                if (mine) try (var all = Files.walk(dir)) {
                    // File clocks run a little behind the one createdAt comes from.
                    java.time.Instant created = project.getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().minusSeconds(1);
                    for (Path path : all.toList())
                        mine &= !Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(created);
                }
                if (mine) own.add(dir.toString()); else others.add(data.relativize(dir).toString().replace('\\', '/'));
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** One file's kept original, a damaged copy of it, or the note that it was put back. */
    private static final java.util.regex.Pattern KEPT_ORIGINAL =
            java.util.regex.Pattern.compile("(?:\\.damaged-|\\.restored-)?([0-9a-f]{64})(?:-[0-9a-f-]{36})?");

    private List<String> names(String directory) {
        Path dir = storageResolver.globalRoot().resolve(directory);
        if (!Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return List.of();
        requireCloudPath(dir);
        if (!Files.isDirectory(dir)) return List.of("");
        try (var entries = Files.list(dir)) {
            return entries.map(p -> p.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void deleteProjectLocked(Long id) { deleteProjectLocked(id, false, false); }

    private void deleteProjectLocked(Long id, boolean cloudCleanup, boolean metadataOnly) {
        boolean officialCloud = cloudStorageQuota != null && cloudStorageQuota.isEnabled();
        if (officialCloud) cloudStorageQuota.lockProjectForWrite(id);
        Project project = entityManager.find(Project.class, id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (project == null) {
            throw new IllegalArgumentException(LangText.of("项目不存在: ", "Project not found: ") + id);
        }

        // 物理路径必须在删行之前算：localRoot 存在 Project 行上，行没了就解析不出来。
        // IDE 化本地文件夹项目的目录是用户自己的文件夹，只解绑不删。
        Path projectDir = storageResolver.hasLocalRoot(id) ? null : storageResolver.projectRoot(id);
        // 本机文件夹案卷在应用自己的目录里本来没有东西，除非两者重叠：那就一个字节都不碰。
        boolean ownsFiles = projectDir != null || !overlaps(storageResolver.projectRoot(id),
                storageResolver.globalRoot().resolve("projects").resolve(Long.toString(id)));
        Path gitDir = projectRepoService.gitDir(id);
        // dev-board#2204：同号的版本库目录可能是另一份数据库留下的历史；不是本项目的就不删它和它的版本对象。
        // 必须在删行之前判（要读本项目的 uid）。
        boolean ownsHistory = projectRepoService.ownsRepository(id);
        // 记忆仓库是独立于文档仓库的第二套目录（裸库 + 可弃的物化工作树），
        // 既不在 projectDir 下也不在 gitDir 下，得单独算、单独删。
        String memoryRepoKey = com.checkba.version.memory.MemoryRealm.project(id).repoKey();
        Path memoryGitDir = memoryRepoService.gitDir(memoryRepoKey);
        Path memoryWorkTree = memoryRepoService.workTree(memoryRepoKey);

        if (cloudCleanup) {
            requireCloudPath(projectDir);
            requireCloudPath(gitDir);
            requireCloudPath(memoryGitDir);
            requireCloudPath(memoryWorkTree);
            requireCloudPath(projectRepoService.objects().projectRoot(id));
            if (metadataOnly) {
                for (Path path : java.util.List.of(projectDir, gitDir, memoryGitDir, memoryWorkTree, projectRepoService.objects().projectRoot(id))) {
                    if (Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        throw new IllegalStateException("Completed cleanup still has cloud bytes; requires review");
                }
                for (var file : projectFileRepository.findByProjectId(id)) {
                    String key = StringUtils.hasText(file.getFilePath()) ? file.getFilePath() : file.getWpsFileId();
                    if (StringUtils.hasText(key) && storageServiceFactory.getStorageService().exists(key))
                        throw new IllegalStateException("Completed cleanup still has cloud objects; requires review");
                }
            }
        }

        cleanups.begin(id);
        if (!metadataOnly) {
            cleanups.register(id, ownsFiles, ownsHistory, localMode && !cloudCleanup, cloudCleanup,
                    officialCloud ? storedOutsideTheCase(id) : List.of());
        }
        // The account authority is told the bytes are gone as soon as this commits, so here they go first and strictly:
        // a failure keeps the project row for retry. An ordinary deletion touches no byte before its commit
        // (ProjectCleanupService), so a failure halfway loses nothing.
        if (cloudCleanup && !metadataOnly) {
            // Evidence references would keep the storage layer from deleting the originals.
            deleteWhere("DdSubmission e where e.projectId = :pid", id);
            for (var file : projectFileRepository.findByProjectId(id)) {
                String key = storageKey(file);
                if (key != null) storageServiceFactory.getStorageService().delete(key);
            }
            deleteDirectoryStrictly(projectDir);
            cleanups.otherDirectories(id).forEach(this::deleteDirectoryStrictly);
            if (ownsHistory) {
                try {
                    projectRepoService.objects().deleteProject(id);
                } catch (IOException e) {
                    throw new IllegalStateException(LangText.of("版本文件未能完整删除，请重试", "Version files could not be fully deleted; please retry"), e);
                }
                deleteDirectoryStrictly(gitDir);
            } else {
                log.warn("版本库目录属于另一个项目，删除项目时保留: project={}, gitDir={}", id, gitDir);
            }
            deleteDirectoryStrictly(memoryGitDir);
            deleteDirectoryStrictly(memoryWorkTree);
        }
        deleteRows(id);
        projectRepository.deleteById(id);
        storageResolver.invalidate(id);
    }

    private static String storageKey(com.checkba.model.entity.ProjectFile file) {
        if (Boolean.TRUE.equals(file.getIsFolder())) return null;
        String key = StringUtils.hasText(file.getFilePath()) ? file.getFilePath() : file.getWpsFileId();
        return StringUtils.hasText(key) ? key : null;
    }

    /** 不在 {@code projects/<编号>/} 下的旧存储对象；键指向别的案卷的、别的案卷也在用的，都不算本案卷的。 */
    private List<String> storedOutsideTheCase(Long id) {
        List<String> keys = new java.util.ArrayList<>(projectFileRepository.findByProjectId(id).stream().map(ProjectService::storageKey)
                .filter(key -> key != null && !key.matches("projects/\\d+/.*")).distinct().toList());
        java.util.Set<String> shared = new java.util.HashSet<>();
        for (int from = 0; from < keys.size(); from += 500)
            projectFileRepository.findOtherProjectsFilesStoredAt(id, keys.subList(from, Math.min(keys.size(), from + 500)))
                    .forEach(file -> shared.add(storageKey(file)));
        keys.removeAll(shared);
        return List.copyOf(keys);
    }

    private void deleteWhere(String rows, Long id) {
        entityManager.createQuery("delete from " + rows).setParameter("pid", id).executeUpdate();
    }

    /**
     * 案卷在库里的全部内容，不含案卷行本身。删除时跑一遍，之后 {@link ProjectCleanupService} 清扫晚到的行时再跑，
     * 所以重复执行必须没有副作用。
     */
    void deleteRows(Long id) {
        deleteWhere("DdSubmission e where e.projectId = :pid", id);
        deleteWhere("DdComment c where c.ddItemId in (select i.id from DdItem i where i.ddRequestId in (select r.id from DdRequest r where r.projectId = :pid))", id);
        deleteWhere("DdItem i where i.ddRequestId in (select r.id from DdRequest r where r.projectId = :pid)", id);
        // evidence_link_target 没有 project_id 列，只能先按 link id 级联，再删 evidence_link 本身。
        deleteWhere("EvidenceLinkTarget t where t.linkId in (select l.id from EvidenceLink l where l.projectId = :pid)", id);
        // project_task_file（dev-board#895）同理：没有 project_id 列，按所属事项子查询删，必须在删 project_task 之前。
        deleteWhere("ProjectTaskFile f where f.taskId in (select t.id from ProjectTask t where t.projectId = :pid)", id);
        // Suggestion feedback has no project_id; remove it while the conversation messages still exist.
        // The "AI changes withdrawn" marks are kept per matter under project-<id> (ChatSuggestionService).
        entityManager.createQuery(
                        "delete from ChatSuggestion s where s.conversationId in (select m.conversationId from ProjectAiMessage m where m.projectId = :pid) or s.conversationId = :mark")
                .setParameter("pid", id).setParameter("mark", "project-" + id)
                .executeUpdate();
        // dev-board#484: transcripts of its recordings may have been copied into other cases
        ProjectFileAccessService.aiBlockedFiles(id, projectFileRepository)
                .forEach(file -> ProjectFileAccessService.beforePurge(file, projectFileRepository));
        for (String rows : PROJECT_CONTENT) deleteWhere(rows, id);
        for (String close : List.of(CLOSE_EXTRACTION_RUNS, CLOSE_ASSIGNMENT_RUNS))
            entityManager.createQuery(close).setParameter("pid", id).setParameter("now", LocalDateTime.now()).executeUpdate();
        // client_agent_doc（dev-board#3020）只存助手编号，趁 client_agent 还在先删。
        deleteWhere("ClientAgentDoc d where d.agentId in (select a.id from ClientAgent a where a.projectId = :pid)", id);
        deleteConversations(id);
        rememberDeletedMeetings(id);
        for (String entity : PROJECT_SCOPED_ENTITIES) deleteWhere(entity + " e where e.projectId = :pid", id);
        entityManager.createQuery("delete from MemoryDocument d where d.spaceId in (select s.id from MemoryDocumentSpace s where s.scope = 'project' and s.ownerKey = :owner)")
                .setParameter("owner",String.valueOf(id)).executeUpdate();
        entityManager.createQuery("delete from MemoryDocumentSpace s where s.scope = 'project' and s.ownerKey = :owner")
                .setParameter("owner",String.valueOf(id)).executeUpdate();
        // 传进云端案卷的影像；电脑上案卷的那些由 MobileRelayStoreService.removeDirectoryEntry 删
        entityManager.createQuery("delete from MobileCaptureOrganization c where c.deviceId = 'cloud' and c.projectKey = :owner")
                .setParameter("owner",String.valueOf(id)).executeUpdate();
        // memory_remote 按 repoKey 建索引、没有 projectId 列，上面那套
        // 「delete from E where e.projectId = :pid」批量语句吃不到它。
        memoryRemoteRepository.findByRepoKey(com.checkba.version.memory.MemoryRealm.project(id).repoKey()).ifPresent(memoryRemoteRepository::delete);
        // addin_git_repo_link 的列叫 cloud_project_id，也不在上面那套里；行里有成员各自的访问令牌（加密存放）
        deleteWhere("AddinGitRepoLink l where l.cloudProjectId = :pid", id);
        completionEntryRepository.deleteByScopeKey("p:" + id);
        // 按案卷存的设置：键里带案卷编号
        List<String> keys = new java.util.ArrayList<>(com.checkba.service.clientagent.ClientAgentBuilderService.settingKeys(id));
        keys.add(com.checkba.service.meeting.MeetingAutoInterviewService.SETTING_PREFIX + id);
        keys.add(com.checkba.service.ai.skill.BuiltinWorkflowVersionService.KEY_PROJECT_SELECT_PREFIX + id);
        entityManager.createQuery("delete from SystemSetting s where s.key in (:keys) or s.key like :plugins")
                .setParameter("keys", keys).setParameter("plugins", "plugin-project." + id + ".%").executeUpdate();
    }

    private static boolean overlaps(Path a, Path b) {
        Path x = a.toAbsolutePath().normalize(), y = b.toAbsolutePath().normalize();
        return x.startsWith(y) || y.startsWith(x);
    }

    /**
     * 项目群和助手私聊（dev-board#3032）。先锁会话行：正在发送的消息要么已经提交、随下面一起删，
     * 要么等删完后发现会话不在。附件正文就在 im_attachment 里，没有另存的文件。
     */
    private void deleteConversations(Long id) {
        var ids = entityManager.createQuery("select c from ImConversation c where c.projectId = :pid or c.agentProjectId = :pid order by c.id",
                        com.checkba.model.entity.ImConversation.class)
                .setParameter("pid", id).setLockMode(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                .getResultList().stream().map(com.checkba.model.entity.ImConversation::getId).toList();
        if (ids.isEmpty()) return;
        for (String entity : java.util.List.of("ImMessage", "ImAttachment", "ImAgentTurn", "ImInvitation", "ImMember")) {
            entityManager.createQuery("delete from " + entity + " e where e.conversationId in :ids").setParameter("ids", ids).executeUpdate();
        }
        entityManager.createQuery("delete from ImConversation c where c.id in :ids").setParameter("ids", ids).executeUpdate();
    }

    /** 逐字稿随案卷删，记下会议编号，之后的同步不再把它导回来（dev-board#3032）。 */
    private void rememberDeletedMeetings(Long id) {
        for (Object[] row : entityManager.createQuery("select distinct r.userId, r.recordFileId from TencentMeetingRecord r "
                        + "where r.projectId = :pid and not exists "
                        + "(select d.id from TencentMeetingDeletion d where d.userId = r.userId and d.recordFileId = r.recordFileId)", Object[].class)
                .setParameter("pid", id).getResultList()) {
            var deletion = new com.checkba.model.entity.TencentMeetingDeletion();
            deletion.setUserId((Long) row[0]);
            deletion.setRecordFileId((String) row[1]);
            deletion.setDeletedAt(java.time.LocalDateTime.now());
            entityManager.persist(deletion);
        }
    }

    private void requireCloudPath(Path path) {
        if (path == null) throw new IllegalStateException("Missing cloud storage path");
        Path root = storageResolver.globalRoot().toAbsolutePath().normalize();
        Path candidate = path.toAbsolutePath().normalize();
        if (candidate.equals(root) || !candidate.startsWith(root))
            throw new IllegalStateException("Cloud storage path escapes its root");
        for (Path cursor = candidate; cursor != null && cursor.startsWith(root); cursor = cursor.getParent()) {
            if (Files.isSymbolicLink(cursor)) throw new IllegalStateException("Cloud cleanup does not follow symbolic links");
        }
    }

    private void deleteDirectoryStrictly(Path dir) {
        // A link whose target is gone still has to go: ask about the entry itself, not where it leads.
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (var walk = Files.walk(dir)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException e) {
            throw new IllegalStateException("Cloud project deletion failed; retaining its storage records", e);
        }
    }
}
