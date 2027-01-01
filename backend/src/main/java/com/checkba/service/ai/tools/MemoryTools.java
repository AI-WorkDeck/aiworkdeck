// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.MemoryEntry;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.memory.AgenticRetriever;
import com.checkba.service.ai.memory.MemoryManager;
import com.checkba.service.ai.memory.MemoryTier;
import com.checkba.service.ai.memory.ProjectMemoryExtractor;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryFileView;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 增强版记忆工具
 * 提供结构化的长期记忆存储和检索能力
 * 
 * 工具列表：
 * 1. save_memory - 保存重要信息到项目记忆
 * 2. query_memory - 查询项目记忆（三档算法由 depth 参数选，见下）
 * 3. update_project_info - 更新项目信息
 *
 * <p><b>「从记忆里找东西」只剩一个工具</b>（dev-board#807，审计 A13）。此前
 * query_memory / search_knowledge_base / deep_search 三个的入参几乎一样，
 * 三段描述里关于「什么时候用我」的话又只有「回顾之前的决策」「结合关键词和语义理解」
 * 「需要更全面的信息时」——模型没有可操作的判据，实测就是随机挑一个，召回质量因此
 * 不可预期；更糟的是它往往连着调两三个，把步数预算和 token 一起花掉，而 deep_search
 * 每次还要额外起一次辅助模型做查询扩展（真实的时延与费用）。
 *
 * <p>现在三档算法收敛成 {@code query_memory} 的一个 {@code depth} 参数：
 * quick（关键词，今天 query_memory 的行为）/ hybrid（RRF 融合，原 search_knowledge_base）/
 * deep（Agentic 多轮召回，原 deep_search）。「要不要多花一次 LLM」从一道选工具的谜题
 * 变成一个模型能明确判断的参数。两个旧名兼容入口（search_knowledge_base / deep_search）
 * 及 get_user_profile / get_project_context / get_conversation_summary 三个只登记不下发的
 * 工具已在 tool-system-v2 V3 删除。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class MemoryTools implements AgentToolComponent {

    private final MemoryManager memoryManager;
    private final ProjectMemoryExtractor projectMemoryExtractor;
    private final AgenticRetriever agenticRetriever;

    private com.checkba.service.ProjectMemberService projectMembers;

    @Autowired
    public void setProjectMembers(com.checkba.service.ProjectMemberService projectMembers) {
        this.projectMembers = projectMembers;
    }

    @Autowired(required = false)
    private MemoryDocumentService memoryDocumentService;

    private com.checkba.service.ai.memory.MatterNames matterNames;

    @Autowired(required = false)
    public void setMatterNames(com.checkba.service.ai.memory.MatterNames matterNames) {
        this.matterNames = matterNames;
    }

    /** 这个用户已有的同一标题的个人记忆；没有就是 null。查失败照常抛出，由 save_memory 报错、什么都不存（dev-board#2669）。 */
    private MemoryEntry existingPersonal(Long userId, String key) {
        java.util.Optional<MemoryEntry> found = memoryManager.findPersonalEntry(userId, key);
        return found == null ? null : found.orElse(null);
    }

    /** 查不了已有的个人记忆：分不清是改个人记忆还是新存，这一步不执行（dev-board#2669）。 */
    private static String personalLookupFailed() {
        return "Error: " + com.checkba.service.LangText.of(
                "暂时查不到你已有的个人记忆，没法确定这条该改哪一条、存在哪里。这一步没有执行，什么都没有保存。"
                        + "请如实告诉用户这次没有保存，稍后再试一次。",
                "Your existing personal memory could not be checked just now, so it is unclear which note this changes and where it belongs. "
                        + "This step was not run and nothing was saved. Tell the user it was not saved and to try again shortly.");
    }

    /** 要写进个人记忆的话里属于本案的词（dev-board#2816）；没有就是空。 */
    private java.util.Optional<String> onlyThisMatter(String text, String before) {
        return matterNames == null ? java.util.Optional.empty()
                : matterNames.foundIn(ProjectContextHolder.getProjectIdAsLong(), text, before);
    }

    private static String keptInMatter(String word) {
        return "\n" + com.checkba.service.LangText.of(
                "内容里有本案的「" + word + "」，所以没有存进个人记忆，改存在本项目：只在本案有效，别的案件不会用到，项目里除客户外的其他成员都能看到。"
                        + "回复用户时必须说明：这条已存在本项目，项目里除客户外的其他成员都能看到；不要说以后所有案件都这样。"
                        + "如果其中也有对所有案件都成立的写法，去掉本案的名称与编号后另存一条。",
                "It mentions \"" + word + "\" from this matter, so it was not saved to personal memory but in this project: "
                        + "it applies only to this matter, other matters will not use it, and the other members of the project, except clients, can see it. "
                        + "When you reply, tell the user it was saved in this project and that the other project members, except clients, can see it; "
                        + "do not say it now applies to all matters. If part of it holds for every matter, save that part again without the matter's names and numbers.");
    }

    /** 改已有的个人记忆、加进了本案的名称：留在个人记忆，不替用户移到本项目；要移先问。 */
    private static String keptPersonalAsk(String word) {
        return "\n" + com.checkba.service.LangText.of(
                "新内容里有本案的「" + word + "」。这条仍留在个人记忆，没有移到本项目：移到项目笔记后，项目成员都能看到，"
                        + "只有用户明确同意才可以移。要移就先用 ask_user 问用户并说明这一点；用户不同意或没有回答，就留在个人记忆。"
                        + "回复用户时不要说已经存进本项目。",
                "The new text mentions \"" + word + "\" from this matter. It stays in personal memory and was not moved to this project: "
                        + "in the project notes, project members can see it, so move it only if the user clearly agrees. "
                        + "To move it, first ask the user with ask_user and say this; if the user says no or does not answer, leave it in personal memory. "
                        + "Do not tell the user it was saved in this project.");
    }

    /** 带本案名称的个人记忆要改存本项目，而当前用户在本项目只能读（dev-board#2673）。 */
    private static String matterRuleReadOnly(String word) {
        return "Error: " + com.checkba.service.LangText.of(
                "内容里有本案的「" + word + "」，所以这条不能存进个人记忆，要存进本项目；而你在本项目只能读，不能写入。"
                        + "这一步没有执行，什么都没有保存。请把这个原因如实告诉用户；需要保存时请项目管理员调整权限，"
                        + "或去掉本案的名称与编号后再存进个人记忆。",
                "It mentions \"" + word + "\" from this matter, so it cannot go into personal memory and would have to be saved in this project, "
                        + "but you have read-only access to this project. This step was not run and nothing was saved. "
                        + "Tell the user this reason as it is; to save it, ask a project admin to change the access, "
                        + "or remove the matter's names and numbers and save it to personal memory.");
    }

    /**
     * 保存结构化记忆
     */
    @Tool("把需要长期保留的关键决策、结论、事实、法条引用、用户偏好存入记忆；与 query_memory 是「记一条 / 找一条」的默认入口。\n"
            + "何时用：用户说「记住/帮我记一下/以后都…/remember…」时必须调用本工具落盘，不能只口头答复已记录；用户表达了跨项目的个人偏好、称谓、行文风格 → type=preference；用户拍板了项目决策，或经底稿/法规核实了核心事实、关键金额/日期 → scope=project 或 file，法条、金额、日期、拍板结论设 isProtected=true。\n"
            + "全组都要守的规矩（「我们组 / 团队以后都…」「写进团队记忆」）→ scope=team，全组的 AI 自动加载；全所规定 → scope=firm；拿不准先问。\n"
            + "何时不用：未经核实的单方陈述、闲聊、与既有记忆重复的内容。"
            + "记忆只记事实和回答方式上的偏好；要你以后每当某事发生、或按固定时间去做一件事的，不是要记住的偏好。"
            + "没有调用本工具（或其他记忆写入工具）成功，绝不说「已记下」「已记住」。整理或编辑记忆文件本身（含团队/律所共享）用 memory_list / memory_read / memory_write。\n"
            + "value 首行写一句高密度结论摘要（成为 remember.md 总表钩子），换行写依据与适用条件。")
    @ToolMeta(displayName = "保存记忆", category = "memory")
    public String save_memory(
            @P("decision（决策）/ conclusion（结论）/ fact（事实）/ reference（法律引用）/ preference（偏好）") String type,
            @P("记忆标题或关键词，用于检索和 remember.md 总表标题") String key,
            @P("首行一句话结论摘要，换行写依据与适用规则") String value,
            @P("法条引用、金额、日期等关键信息设 true，压缩时不丢") boolean isProtected,
            @P(value = "可选。user（preference 缺省）/ project（其余缺省）/ conversation / file（需 sourceFileId）/ global / team（团队规矩）/ firm（全所规定）", required = false) String scope,
            @P(value = "可选。来源文件 ID，scope=file 时必填", required = false) Long sourceFileId
    ) {
        log.info("Tool: save_memory called type={}, key={}, protected={}, scope={}", LogSafe.choice(type), LogSafe.chars(key), isProtected, LogSafe.choice(scope));

        String shared = scope == null ? "" : scope.trim().toLowerCase();
        if ("team".equals(shared) || "firm".equals(shared)) {
            return saveSharedMemory(shared, key, value);
        }

        Long projectId = ProjectContextHolder.getProjectIdAsLong();
        String conversationId = ProjectContextHolder.getConversationId();
        Long userId = ProjectContextHolder.getUserId();

        // 归一化作用域：未传 scope 且 type=preference 时自动归入 user（L3），非法显式值回落到 project（L2）
        String normalizedScope = MemoryTier.resolveDefaultScope(scope, type, userId);

        // 用户级/通用知识不强依赖项目上下文，其余作用域必须有项目ID
        boolean projectFree = MemoryEntry.MemoryScope.USER.equals(normalizedScope)
                || MemoryEntry.MemoryScope.GLOBAL.equals(normalizedScope);
        // 再存一次已有的个人记忆：照旧原位改个人记忆，不另存一份到本项目；新加进来的本案名称只提醒要先问（dev-board#2669）。
        MemoryEntry personal;
        try {
            personal = MemoryEntry.MemoryScope.USER.equals(normalizedScope) && userId != null
                    ? existingPersonal(userId, key) : null;
        } catch (RuntimeException e) {
            log.warn("Personal memory lookup failed: {}", LogSafe.why(e));
            return personalLookupFailed();
        }
        String keptWord = personal == null ? null
                : onlyThisMatter(key + "\n" + value, personal.getMemoryKey() + "\n" + personal.getMemoryValue()).orElse(null);
        String matterWord = projectFree && personal == null ? onlyThisMatter(key + "\n" + value, null).orElse(null) : null;
        if (matterWord != null) {
            normalizedScope = MemoryEntry.MemoryScope.PROJECT;
            projectFree = false;
        }
        if (projectId == null && !projectFree) {
            return "错误：无法获取当前项目ID，请确保在项目上下文中使用此工具。";
        }
        if (MemoryEntry.MemoryScope.USER.equals(normalizedScope) && userId == null) {
            return "错误：无法获取当前用户ID，无法保存用户级记忆。";
        }
        if (MemoryEntry.MemoryScope.FILE.equals(normalizedScope) && sourceFileId == null) {
            return "错误：文件级记忆(scope=file)必须提供 sourceFileId。";
        }

        // 项目、对话、文件作用域都写进项目记忆：与 memory_write 一样要项目写权限
        if (!projectFree && projectMembers != null && !projectMembers.hasWritePermission(projectId, userId)) {
            return matterWord != null ? matterRuleReadOnly(matterWord) : ToolAccessPolicy.readOnly();
        }

        // 验证类型
        if (!isValidMemoryType(type)) {
            return "错误：无效的记忆类型。请使用: decision, conclusion, fact, reference, preference";
        }

        try {
            MemoryEntry entry = MemoryEntry.builder()
                    .projectId(projectId)
                    .userId(userId)
                    .conversationId(conversationId)
                    .memoryType(type.toLowerCase())
                    .memoryKey(key)
                    .memoryValue(value)
                    .isProtected(isProtected)
                    .importanceScore(isProtected ? 1.0 : 0.7)
                    .scope(normalizedScope)
                    .sourceFileId(sourceFileId)
                    .build();

            memoryManager.saveMemory(entry);
            MemoryTier tier = MemoryTier.fromScopeAndType(normalizedScope, type);

            return String.format("✓ 记忆已保存\n- 层级: %s (%s)\n- 类型: %s\n- 作用域: %s\n- 关键词: %s\n- 受保护: %s",
                    tier.code(), tier.labelZh(), type, normalizedScope, key, isProtected ? "是" : "否")
                    + (matterWord == null ? "" : keptInMatter(matterWord))
                    + (keptWord == null ? "" : keptPersonalAsk(keptWord));
        } catch (Exception e) {
            log.error("Failed to save memory: {}", LogSafe.why(e), LogSafe.trace(e));
            return "错误：保存记忆时出错: " + e.getMessage();
        }
    }

    /**
     * 团队 / 律所规矩写进共享 Markdown 记忆（dev-board#1992）：一条规矩一个主题文件，文件名取 key，
     * 首行是结论摘要（进 remember.md 总表，成员的 AI 每轮都能看到）。同名文件已存在时把新内容追加在后面，
     * 不覆盖别人写的。团队记忆在本机同步了团队知识库时就是 vault 的 AI Memory/ 文件夹。
     */
    private String saveSharedMemory(String scope, String key, String value) {
        if (key == null || key.isBlank() || value == null || value.isBlank()) return "错误：key 与 value 不能为空。";
        String what = "team".equals(scope) ? "团队记忆" : "律所记忆";
        try {
            MemorySpaceView space = resolveDocumentSpace(scope);
            requireWritable(space);
            String path = sharedFileName(key) + ".md";
            MemoryFileView current = null;
            try {
                current = memoryDocumentService.read(currentUser(), space.id(), path);
            } catch (RuntimeException notFound) {
                // 新规矩
            }
            String body = value.strip();
            String content;
            long revision;
            if (current == null) {
                content = "# " + key.strip() + "\n\n" + body + "\n";
                revision = 0;
            } else {
                if (current.content() != null && current.content().contains(body)) {
                    return "✓ " + what + "里已有这条：" + current.path() + "，无需重复写入。";
                }
                content = (current.content() == null ? "" : current.content().stripTrailing()) + "\n\n" + body + "\n";
                revision = current.revision();
            }
            MemoryFileView file = memoryDocumentService.write(currentUser(), space.id(), path, content, revision);
            return "✓ 已存入" + what + "：" + file.path()
                    + ("team".equals(scope)
                    ? "（团队知识库 AI Memory/ 文件夹）。团队知识库同步到其他成员的电脑后，他们的 AI 会在每轮对话里自动看到这条规矩的摘要，需要细节时会读全文。"
                    : "。律所成员的 AI 会在之后的对话里自动看到这条规定的摘要。");
        } catch (Exception e) {
            return documentError("保存" + what, e) + "。如果当前账号没有可写的" + what + "，告诉用户原因，并问是否改存为个人记忆（scope=user）。";
        }
    }

    /** key → 安全的文件名（去掉路径符号与会打断 Obsidian 链接的字符，最长 60 字）。 */
    static String sharedFileName(String key) {
        String name = key.strip().replaceAll("[\\\\/:*?\"<>|#^\\[\\]\\p{Cntrl}]+", " ").replaceAll("\\s+", " ").trim();
        while (name.startsWith(".")) name = name.substring(1).trim();
        if (name.length() > 60) name = name.substring(0, 60).trim();
        return name.isEmpty() ? "团队规矩" : name;
    }

    /**
     * 查询项目记忆
     */
    @Tool("在本项目记忆里找此前的决策、结论、事实与约定，与 save_memory 是「记一条 / 找一条」的默认入口。\n"
            + "何时不用：要按文件整理记忆（看有哪些文件、读或改某个文件）才改用 memory_list / memory_read 等 memory_* 工具。\n"
            + "depth 三档，别为同一问题换着档试：quick（默认）关键词精确召回，适合人名、公司名、条款名、金额；hybrid 关键词加语义，quick 没找到或用户换了说法时用；deep 多轮召回并额外调一次辅助模型（有时延与费用），仅前两档都没捞到且值得时用。\n"
            + "要可靠找回绑定过 file/conversation 作用域的记忆，传 scope（及 sourceFileId），否则只能靠相关性。")
    public String query_memory(
            @P("查询关键词") String query,
            @P(value = "可选。类型过滤：decision/conclusion/fact/reference/preference/all，默认 all", required = false) String type,
            @P(value = "可选。file（需 sourceFileId）或 conversation；不传则全项目按关键词检索", required = false) String scope,
            @P(value = "可选。来源文件 ID，scope=file 时必填", required = false) Long sourceFileId,
            @P(value = "可选。quick（默认）/ hybrid / deep", required = false) String depth,
            @P(value = "可选。返回条数 1-20，不传按档位取默认值", required = false) Integer limit
    ) {
        log.info("Tool: query_memory called query='{}', type='{}', scope='{}', depth='{}'", LogSafe.chars(query), LogSafe.choice(type), LogSafe.choice(scope), LogSafe.choice(depth));
        return retrieveWithDepth(query, type, scope, sourceFileId, depth, limit);
    }

    /**
     * 客户（账户或成员角色是客户）碰不到项目记忆。入口已经拦住客户，这里再拦一次；
     * 拿不到当前用户时不拦，律师的路径不受影响。
     */
    private boolean isClient(Long projectId) {
        Long userId = ProjectContextHolder.getUserId();
        return projectMembers != null && userId != null && projectMembers.isClient(projectId, userId);
    }

    private static String clientRefusal() {
        return "Error: " + com.checkba.service.LangText.of(
                "客户账号不能查看或修改项目记忆。这一步没有执行。",
                "Client accounts cannot view or change the project memory. This step was not run.");
    }

    /** 三档检索的唯一实现。depth 认不出来一律回落 quick——检索档位填错绝不该让整次调用失败。 */
    private String retrieveWithDepth(String query, String type, String scope, Long sourceFileId,
                                     String depth, Integer limit) {
        Long projectId = ProjectContextHolder.getProjectIdAsLong();

        if (projectId == null) {
            return "错误：无法获取当前项目ID。";
        }
        if (isClient(projectId)) {
            return clientRefusal();
        }

        String conversationId = ProjectContextHolder.getConversationId();
        String mode = depth == null ? "quick" : depth.trim().toLowerCase();
        try {
            if ("hybrid".equals(mode)) {
                return formatFlatList("混合检索结果 (RRF 融合，",
                        memoryManager.hybridSearch(projectId, query, boundedLimit(limit, 5), conversationId),
                        projectId, scope, sourceFileId, 200, false);
            }
            if ("deep".equals(mode)) {
                return formatFlatList("深度检索结果 (Agentic 多轮召回，",
                        agenticRetriever.agenticRetrieve(projectId, query, boundedLimit(limit, 10), conversationId),
                        projectId, scope, sourceFileId, 300, true);
            }
            String memoryType = "all".equalsIgnoreCase(type) || type == null ? null : type.toLowerCase();
            List<MemoryEntry> memories = memoryManager.retrieveMemories(
                    projectId, query, memoryType, boundedLimit(limit, 10), conversationId);
            memories = withScopedMemories(memories, projectId, scope, sourceFileId);

            if (memories.isEmpty()) {
                return "未找到相关记忆。可以先用 depth=hybrid 再试一次；"
                        + "仍然没有就用 save_memory 把这次的结论存下来。";
            }

            StringBuilder sb = new StringBuilder("找到 ").append(memories.size()).append(" 条相关记忆:\n\n");
            sb.append(memoryManager.formatAsEvidenceLedger(memories));

            return sb.toString();
        } catch (Exception e) {
            log.error("Failed to query memory (depth={}): {}", mode, LogSafe.why(e), LogSafe.trace(e));
            return "错误：查询记忆时出错: " + e.getMessage();
        }
    }

    /** limit 只在 1-20 之间取值，其余一律回落档位默认值（口径与改动前逐个工具里写的一致）。 */
    private int boundedLimit(Integer limit, int fallback) {
        return (limit == null || limit <= 0 || limit > 20) ? fallback : limit;
    }

    /** hybrid / deep 两档的平铺输出（形状与改动前 search_knowledge_base / deep_search 一致）。 */
    private String formatFlatList(String header, List<MemoryEntry> found, Long projectId,
                                  String scope, Long sourceFileId, int valueCap, boolean markProtected) {
        List<MemoryEntry> results = withScopedMemories(found, projectId, scope, sourceFileId);
        if (results.isEmpty()) {
            return "未在项目记忆中找到相关信息。可以换一组关键词，或用 save_memory 保存新信息。";
        }
        StringBuilder sb = new StringBuilder(header).append(results.size()).append(" 条):\n\n");
        int index = 1;
        for (MemoryEntry mem : results) {
            sb.append(index++).append(". ");
            sb.append("[").append(mem.getMemoryType().toUpperCase()).append("] ");
            if (mem.getMemoryKey() != null) {
                sb.append(markProtected ? "**" + mem.getMemoryKey() + "**" : mem.getMemoryKey()).append(": ");
            }
            String value = mem.getMemoryValue();
            if (value != null && value.length() > valueCap) {
                value = value.substring(0, valueCap) + "...";
            }
            sb.append(value);
            if (markProtected && Boolean.TRUE.equals(mem.getIsProtected())) {
                sb.append(" [受保护]");
            }
            sb.append("\n\n");
        }
        return sb.toString();
    }

    /**
     * 把"确定性按 scope 取值"的结果并入检索算法（关键词/RRF/Agentic）返回的结果，按 id 去重、
     * scope 命中的排在前面。
     *
     * <p>审计条目：query_memory / search_knowledge_base / deep_search 完全不认 save_memory 存下的
     * scope——file/conversation 作用域的记忆只能靠检索算法"运气好"才捞得到，
     * 不是保存时承诺的"绑定到这个文件/这次对话就一定找得回来"。这里不改动任何一条检索算法本身
     * （关键词 LIKE / RRF 混合 / Agentic 多轮都不动），只是在返回前，若调用方明确给了 scope，
     * 额外做一次按 scope 的确定性查找并合并进来——保证"明确要哪个作用域"时百分之百找得到，
     * 检索算法继续负责"泛泛地找相关内容"这一半职责。
     */
    private List<MemoryEntry> withScopedMemories(List<MemoryEntry> algorithmic, Long projectId,
                                                 String scope, Long sourceFileId) {
        if (scope == null || scope.isBlank()) {
            return algorithmic;
        }
        List<MemoryEntry> scoped;
        String normalized = scope.trim().toLowerCase();
        if (MemoryEntry.MemoryScope.FILE.equals(normalized)) {
            scoped = memoryManager.retrieveFileMemories(projectId, sourceFileId);
        } else if (MemoryEntry.MemoryScope.CONVERSATION.equals(normalized)) {
            scoped = memoryManager.retrieveConversationMemories(projectId, ProjectContextHolder.getConversationId());
        } else {
            // project/user/global：现有算法已经是按 projectId 全量检索，不额外加一条确定性通路
            return algorithmic;
        }
        if (scoped.isEmpty()) {
            return algorithmic;
        }
        java.util.LinkedHashMap<Long, MemoryEntry> merged = new java.util.LinkedHashMap<>();
        for (MemoryEntry m : scoped) {
            merged.put(m.getId(), m);
        }
        for (MemoryEntry m : algorithmic) {
            merged.putIfAbsent(m.getId(), m);
        }
        return new java.util.ArrayList<>(merged.values());
    }

    /**
     * 更新项目信息
     */
    @Tool("更新项目的核心信息，如项目名称、交易金额、关键日期等。")
    public String update_project_info(
            @P("要更新的字段: projectName/projectType/listedCompany/targetCompany/transactionStructure/transactionAmount") String field,
            @P("新的值") String value
    ) {
        log.info("Tool: update_project_info called field={}, value={}", LogSafe.choice(field), LogSafe.chars(value));
        
        Long projectId = ProjectContextHolder.getProjectIdAsLong();
        
        if (projectId == null) {
            return "错误：无法获取当前项目ID。";
        }
        if (isClient(projectId)) {
            return clientRefusal();
        }
        
        try {
            memoryManager.updateProjectField(projectId, field, value);
            return String.format("✓ 项目信息已更新\n- 字段: %s\n- 新值: %s", field, value);
        } catch (Exception e) {
            log.error("Failed to update project info: {}", LogSafe.why(e), LogSafe.trace(e));
            return "错误：更新项目信息时出错: " + e.getMessage();
        }
    }

    @Tool("列出 Markdown 长期记忆空间里的文件。\n"
            + "何时用：整理、批量改或按文件编辑记忆；只想记一条或找一条用 save_memory / query_memory。scope 取 user、project、team 或 firm，空间由当前用户和项目自动确定。")
    @ToolMeta(displayName = "列出记忆文件", category = "memory")
    public String memory_list(@P("记忆范围: user/project/team/firm") String scope) {
        try {
            MemorySpaceView space = resolveDocumentSpace(scope);
            List<MemoryFileView> files = memoryDocumentService.listFiles(currentUser(), space.id());
            if (files.isEmpty()) return "该记忆空间暂无文件。";
            StringBuilder result = new StringBuilder("# ").append(space.label()).append("\n");
            for (MemoryFileView file : files) {
                result.append("- ").append(file.path()).append(" | ")
                        .append(file.title()).append(" | revision=").append(file.revision()).append("\n");
            }
            return result.toString();
        } catch (Exception e) {
            return documentError("列出记忆文件", e);
        }
    }

    @Tool("读取一个 Markdown 长期记忆文件。\n"
            + "路径先用 memory_list 获取；scope 取 user、project、team 或 firm。只想记一条或找一条用 save_memory / query_memory。")
    @ToolMeta(displayName = "读取记忆文件", category = "memory")
    public String memory_read(@P("记忆范围: user/project/team/firm") String scope,
                              @P("相对 Markdown 路径，例如 remember.md 或 topics/style.md") String path) {
        try {
            MemorySpaceView space = resolveDocumentSpace(scope);
            MemoryFileView file = memoryDocumentService.read(currentUser(), space.id(), path);
            return "path=" + file.path() + " revision=" + file.revision() + "\n\n" + file.content();
        } catch (Exception e) {
            return documentError("读取记忆文件", e);
        }
    }

    @Tool("在一个 Markdown 长期记忆空间内搜索标题、路径和正文，返回文件路径与版本号。\n"
            + "路径和版本号（revision）供 memory_read / memory_edit 接着用。何时不用：只想找回某条决策或事实用 query_memory，它直接返回记忆内容。scope 取 user、project、team 或 firm。")
    @ToolMeta(displayName = "搜索记忆", category = "memory")
    public String memory_search(@P("记忆范围：user / project / team / firm") String scope,
                                @P("搜索词") String query) {
        try {
            MemorySpaceView space = resolveDocumentSpace(scope);
            List<MemoryFileView> files = memoryDocumentService.search(currentUser(), space.id(), query, 10);
            if (files.isEmpty()) return "未找到相关 Markdown 记忆。";
            StringBuilder result = new StringBuilder();
            for (MemoryFileView file : files) {
                result.append("- ").append(file.path()).append(" | ")
                        .append(file.title()).append(" | revision=").append(file.revision()).append("\n");
            }
            return result.toString();
        } catch (Exception e) {
            return documentError("搜索记忆", e);
        }
    }

    @Tool("创建或整篇更新 Markdown 长期记忆。更新前必须 memory_read 并传回读取到的 revision；新文件 expectedRevision 传 0。"
            + "主题文件推荐采用二级渐进披露结构：顶部可选 YAML frontmatter（description 写一句话高密度摘要与触发条件，系统会自动同步到 remember.md 总表索引的「— 一句话摘要」），"
            + "正文包含 `# 标题`、核心结论、`Why:`（背景/依据/判例）与 `How to apply:`（何时适用与具体执行方式）。"
            + "只是记下一条决策、事实或偏好时用 save_memory（不用管路径与 revision）；本工具用于整理或重写某个记忆文件。")
    @ToolMeta(displayName = "写入记忆文件", category = "memory")
    public String memory_write(@P("记忆范围: user/project/team/firm") String scope,
                               @P("相对 Markdown 路径，例如 topics/style.md") String path,
                               @P("完整 Markdown 正文（可在 frontmatter 的 description 字段或首段写一句话摘要供 remember.md 总表索引提取，正文展开结论、Why 与 How to apply）") String content,
                               @P("乐观锁版本；新文件为 0，更新为 memory_read 返回的 revision") long expectedRevision) {
        try {
            MemorySpaceView space = resolveDocumentSpace(scope);
            requireWritable(space);
            String existing;
            try {
                existing = "user".equals(space.scope()) ? existingText(space, path) : null;
            } catch (RuntimeException lookupFailed) {
                log.warn("Personal memory file lookup failed: {}", LogSafe.why(lookupFailed));
                return personalLookupFailed();
            }
            String word = "user".equals(space.scope()) ? onlyThisMatter(path + "\n" + content, existing == null ? "" : existing).orElse(null) : null;
            // 改已有的个人记忆：没得到用户同意就留在个人记忆。文件已在、却传了 revision 0，也按改原文件办：撞版本就报错，不另存到本项目
            if (word != null && (existing != null || expectedRevision > 0)) {
                MemoryFileView file = memoryDocumentService.write(currentUser(), space.id(), path, content, expectedRevision);
                return "✓ 记忆已保存: " + file.path() + " revision=" + file.revision() + keptPersonalAsk(word);
            }
            if (word != null) {
                space = resolveDocumentSpace("project");
                if (!space.writable()) return matterRuleReadOnly(word);
                path = freePath(space, path);
                expectedRevision = 0;
            }
            MemoryFileView file = memoryDocumentService.write(currentUser(), space.id(), path, content, expectedRevision);
            return "✓ 记忆已保存: " + file.path() + " revision=" + file.revision() + (word == null ? "" : keptInMatter(word));
        } catch (Exception e) {
            return documentError("写入记忆文件", e);
        }
    }

    @Tool("对 Markdown 长期记忆做一次精确文本替换。oldText 必须在当前正文中恰好出现一次，并需传入当前 revision。"
            + "管理记忆文件本身用本组 memory_* 工具；只想记一条或找一条时用 save_memory / query_memory。")
    @ToolMeta(displayName = "编辑记忆文件", category = "memory")
    public String memory_edit(@P("记忆范围: user/project/team/firm") String scope,
                              @P("相对 Markdown 路径") String path,
                              @P("正文中恰好出现一次的原文本") String oldText,
                              @P("替换后的新文本") String newText,
                              @P("memory_read 返回的当前 revision") long expectedRevision) {
        try {
            if (oldText == null || oldText.isEmpty()) return "错误：编辑记忆文件失败：oldText 不能为空。";
            MemorySpaceView space = resolveDocumentSpace(scope);
            requireWritable(space);
            MemoryFileView current = memoryDocumentService.read(currentUser(), space.id(), path);
            if (current.revision() != expectedRevision) {
                return "错误：编辑记忆文件失败：revision 已变化，请重新读取后重试。";
            }
            int first = current.content().indexOf(oldText);
            int second = first < 0 ? -1 : current.content().indexOf(oldText, first + oldText.length());
            if (first < 0 || second >= 0) return "错误：编辑记忆文件失败：oldText 必须在当前正文中恰好出现一次。";
            String replacement = newText == null ? "" : newText;
            String content = current.content().substring(0, first) + replacement
                    + current.content().substring(first + oldText.length());
            String word = "user".equals(space.scope()) ? onlyThisMatter(replacement, current.content()).orElse(null) : null;
            MemoryFileView updated = memoryDocumentService.write(
                    currentUser(), space.id(), path, content, expectedRevision);
            return "✓ 记忆已编辑: " + updated.path() + " revision=" + updated.revision() + (word == null ? "" : keptPersonalAsk(word));
        } catch (Exception e) {
            return documentError("编辑记忆文件", e);
        }
    }

    @Tool("删除一个 Markdown 长期记忆主题文件。remember.md 不能删除；必须传入当前 revision。"
            + "管理记忆文件本身用本组 memory_* 工具；只想记一条或找一条时用 save_memory / query_memory。")
    // access：删除长期记忆文件，用户无法从界面找回
    @ToolMeta(access = ToolMeta.Access.DESTRUCTIVE, displayName = "删除记忆文件", category = "memory")
    public String memory_delete(@P("记忆范围: user/project/team/firm") String scope,
                                @P("相对 Markdown 路径") String path,
                                @P("memory_read 返回的当前 revision") long expectedRevision) {
        try {
            MemorySpaceView space = resolveDocumentSpace(scope);
            requireWritable(space);
            memoryDocumentService.delete(currentUser(), space.id(), path, expectedRevision);
            return "✓ 记忆已删除: " + path;
        } catch (Exception e) {
            return documentError("删除记忆文件", e);
        }
    }

    private MemorySpaceView resolveDocumentSpace(String scope) {
        if (memoryDocumentService == null) throw new IllegalStateException("Markdown 记忆服务未启用");
        String normalized = scope == null ? "" : scope.trim().toLowerCase();
        if (!List.of("user", "project", "team", "firm").contains(normalized)) {
            throw new IllegalArgumentException("scope 必须是 user、project、team 或 firm");
        }
        return memoryDocumentService.listSpaces(currentUser(), ProjectContextHolder.getProjectIdAsLong()).stream()
                .filter(space -> normalized.equals(space.scope())).findFirst()
                .map(space -> {
                    if (!space.available() || !space.readable() || space.id() == null) {
                        throw new IllegalStateException(space.reason() == null ? "该记忆空间暂不可用" : space.reason());
                    }
                    return space;
                }).orElseThrow(() -> new IllegalStateException("该记忆空间暂不可用"));
    }

    /** 这个路径现在的正文；没有就是空串。 */
    private String currentText(MemorySpaceView space, String path) {
        String text = existingText(space, path);
        return text == null ? "" : text;
    }

    /** 文件在（没删）就给正文，不在给 null。别的读取失败照常抛出，不当成「没有这个文件」（dev-board#2669）。 */
    private String existingText(MemorySpaceView space, String path) {
        try {
            String text = memoryDocumentService.read(currentUser(), space.id(), path).content();
            return text == null ? "" : text;
        } catch (com.checkba.service.ai.memory.document.MemoryDocumentException notFound) {
            if (notFound.status() != 400) throw notFound;
            return null;
        }
    }

    /** 本案里同名的已经有了就换个名字，不覆盖原来的。 */
    private String freePath(MemorySpaceView space, String path) {
        java.util.Set<String> taken = memoryDocumentService.listFiles(currentUser(), space.id()).stream()
                .map(f -> f.path().toLowerCase(java.util.Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
        String stem = path.toLowerCase(java.util.Locale.ROOT).endsWith(".md") ? path.substring(0, path.length() - 3) : path;
        String free = path;
        for (int n = 2; taken.contains(free.toLowerCase(java.util.Locale.ROOT)); n++) free = stem + "-" + n + ".md";
        return free;
    }

    private static void requireWritable(MemorySpaceView space) {
        if (!space.writable()) throw new IllegalStateException("当前账号对该记忆空间只有读取权限");
    }

    private static Long currentUser() {
        Long userId = ProjectContextHolder.getUserId();
        if (userId == null) throw new IllegalStateException("无法获取当前用户ID");
        return userId;
    }

    private static String documentError(String action, Exception e) {
        return "错误：" + action + "失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
    }

    void setMemoryDocumentServiceForTest(MemoryDocumentService service) {
        this.memoryDocumentService = service;
    }

    /**
     * 验证记忆类型是否有效
     */
    private boolean isValidMemoryType(String type) {
        if (type == null) return false;
        String t = type.toLowerCase();
        return t.equals("decision") || t.equals("conclusion") || 
               t.equals("fact") || t.equals("reference") || t.equals("preference");
    }
}
