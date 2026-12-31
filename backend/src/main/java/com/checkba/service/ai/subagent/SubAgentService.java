// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.subagent;

import com.checkba.util.LogSafe;
import cn.hutool.json.JSONUtil;
import com.checkba.dto.ai.TaskProgressEvent;
import com.checkba.service.LangText;
import com.checkba.service.ai.AllowedModels;
import com.checkba.service.ai.AuxModelResolver;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.XmlToolCallParser;
import com.checkba.service.ai.tools.ToolContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 子 Agent 服务（Phase 3C 多智能体协作第一阶段）。
 *
 * 一个子 Agent = 独立消息栈（不进主会话历史）+ 受限工具集 + 独立模型
 * + 轮数上限 + token 预算。它是主循环（AgentOrchestrator.runLoop）的极简版：
 * 同样支持原生 function calling 与 XML &lt;tool_code&gt; 双协议，
 * 但**不复用**主循环的 SSE 推流与消息持久化——中间过程对主会话不可见，
 * 只把最终结构化结果（{@link SubAgentResult}）返回给调用方。
 *
 * 约束（见 docs/AI_ARCHITECTURE.md「子 Agent（Phase 3C）」）：
 * - 复用 {@link ToolRegistry} 分发工具、{@link ChatModelFactory} 建模型；
 * - 身份继承（不变式 3）：工具调用的 ToolContext 继承主会话的
 *   projectId/conversationId/userId，LLM 无法伪造；
 * - 防递归：子 Agent 工具集排除 dispatch_subtask，且分发前二次拦截；
 * - 并行度/轮数/预算/超时全部来自 {@link SubAgentProperties}（不变式 5）；
 * - 模型：system_setting {@code ai.subagentModel} → yml {@code ai.subagent.model} → 辅助模型
 *   （{@link AuxModelResolver}）。<b>默认便宜模型而不是继承父会话</b>——长程任务的子任务
 *   跟着主模型跑最烧钱；非白名单一律拒绝派发并给可读提示，不静默回落；
 * - 记账：每轮的 tokenUsage 都落 token_usage（归属主会话的 project/conversation/user）；
 * - 子任务开始/结束向主会话 SSE 发送 subtask_progress 事件（新增事件，向后兼容）。
 */
@Service
@Slf4j
public class SubAgentService {

    /** 委派工具名（防递归拦截用，与 SubAgentTools#dispatch_subtask 方法名一致） */
    public static final String DISPATCH_TOOL_NAME = "dispatch_subtask";

    /** 标记当前线程正在运行子 Agent 循环（防递归的第二道防线） */
    private static final ThreadLocal<Boolean> IN_SUB_AGENT = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static boolean inSubAgent() {
        return Boolean.TRUE.equals(IN_SUB_AGENT.get());
    }

    private final ToolRegistry toolRegistry;
    private final ChatModelFactory chatModelFactory;
    private final XmlToolCallParser xmlToolCallParser;
    private final SseEmitterService sseEmitterService;
    private final SubAgentProperties props;
    private final AuxModelResolver auxModelResolver;
    private final TokenUsageService tokenUsageService;
    private final ExecutorService executor;

    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.ai.EditorBridgeService editorBridgeService;

    /**
     * 正在跑的子任务登记簿：subtaskId → 句柄。只服务于「任务级取消」，
     * {@link #dispatch} 返回前一定移除（finally），不做过期清理。
     */
    private final Map<String, RunningSubtask> running = new ConcurrentHashMap<>();
    /** Q24：子任务的模型调用算进父轮次的费用（同一个计费标记）；手工装配的测试里为 null。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.telemetry.InstallIdentityService installIdentity;

    /** 收费服务的价格与「看过没有」（dev-board#2827）；手工装配的测试里为 null，不问。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.platform.PaidServicePrices paidServicePrices;

    /**
     * 一个在跑的子任务。conversationId 一并记下来是为了鉴权：
     * 取消端点只允许停「自己会话里的」子任务，光凭一个 subtaskId 不足以授权。
     */
    private record RunningSubtask(String conversationId, String runId, Future<SubAgentResult> future,
                                  Progress progress) {
        void cancel() {
            progress.cancelled.set(true);
            future.cancel(true);
        }
    }

    /**
     * runLoop 在子线程里边跑边写、dispatch() 在超时/中断/取消/异常分支读的跨线程进度快照
     * （审计条目：「Timeout/interrupted/cancelled failure results always report toolsUsed=[]
     * and rounds=0, discarding real partial progress the child made」）。
     *
     * <p>{@code future.get()} 超时/被中断/被取消时拿不到 runLoop 的返回值——被取消的 Future
     * 连正常返回值都读不到——此前 dispatch() 只能在这些分支里硬编 {@code toolsUsed=List.of()}、
     * {@code rounds=0}，哪怕子 Agent 已经真实执行过几轮、可能有副作用的工具调用。父级因此无法
     * 判断"什么都还没发生"和"已经做了不少工作后死掉"，这对是否安全重试同一个子任务
     * （幂等性）与如何跟用户解释失败都有影响。
     *
     * <p>{@link #toolsUsedList()} 与 runLoop 内部循环用的是同一个列表引用（{@code CopyOnWriteArrayList}，
     * 天然支持"一边被子线程 add、一边被 dispatch 线程读取/复制"），{@link #roundStarted} 在每轮
     * 循环开头调用，记录"这一刻已经完整跑完的轮数"，与 runLoop 自己失败分支里 {@code round - 1}
     * 的口径保持一致。
     */
    /** 记为「实际读过某份材料」的工具：按 fileId 读全文。检索摘要与读当前稿都不算读过底稿。 */
    /**
     * 收尾核验员（mustConsult）最多查材料的轮数；之后一轮 tool_choice=none，只许依据已读材料作答。
     * W6 staging：不设上限时 qwen3.8-max 一轮读一个文件，12 个文件 14 轮，每轮重发整段上下文。
     */
    public static final int MAX_CONSULT_ROUNDS = 4;
    static final java.util.Set<String> READ_FILE_TOOLS = java.util.Set.of("extract_file_text", "read_document");

    static final class Progress {
        Long activeFileId;
        private final List<String> toolsUsed = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<SubAgentResult.FileChange> fileChanges = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** 读文件工具成功读过的文件 ID（去重、按首次读取顺序）。 */
        private final List<Long> filesRead = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** 这个子任务真正写进文件的有哪几处，同主编排器。 */
        final com.checkba.service.ai.TurnWrites writes = new com.checkba.service.ai.TurnWrites();
        private final AtomicInteger completedRounds = new AtomicInteger(0);
        private final AtomicBoolean cancelled = new AtomicBoolean();
        volatile boolean websiteGateway;

        boolean isCancelled(ToolContext parentCtx) {
            return cancelled.get() || Thread.currentThread().isInterrupted()
                    || (parentCtx != null && parentCtx.isCancelled());
        }

        List<String> toolsUsedList() {
            return toolsUsed;
        }

        /** 第 round 轮开始执行前调用：此刻已完整跑完的轮数是 round - 1（本轮才刚开始，还不算数）。 */
        void roundStarted(int round) {
            completedRounds.set(round - 1);
        }

        List<String> toolsUsedSnapshot() {
            return List.copyOf(toolsUsed);
        }

        int roundsCompleted() {
            return completedRounds.get();
        }
    }

    public SubAgentService(ToolRegistry toolRegistry,
                           ChatModelFactory chatModelFactory,
                           XmlToolCallParser xmlToolCallParser,
                           SseEmitterService sseEmitterService,
                           SubAgentProperties props,
                           AuxModelResolver auxModelResolver,
                           TokenUsageService tokenUsageService) {
        this.toolRegistry = toolRegistry;
        this.chatModelFactory = chatModelFactory;
        this.xmlToolCallParser = xmlToolCallParser;
        this.sseEmitterService = sseEmitterService;
        this.props = props;
        this.auxModelResolver = auxModelResolver;
        this.tokenUsageService = tokenUsageService;
        AtomicInteger seq = new AtomicInteger();
        // 专用线程池：与主循环的 taskExecutor 隔离，池大小 = 子任务并行度上限
        this.executor = new ThreadPoolExecutor(
                props.getMaxParallel(), props.getMaxParallel(),
                60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "sub-agent-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        ((ThreadPoolExecutor) this.executor).allowCoreThreadTimeOut(true);
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /**
     * 委派一个子任务并阻塞等待其结构化结果（带超时保护，不挂死主循环）。
     *
     * @param taskDescription 子任务的完整独立描述
     * @param expectedOutput  期望产出的描述
     * @param toolScope       子 Agent 可用工具名（空 = 全部工具）；dispatch_subtask 恒被排除
     * @param parentCtx       主会话工具上下文——projectId/conversationId/userId 由此继承（不变式 3）
     */
    public SubAgentResult dispatch(String taskDescription, String expectedOutput,
                                   List<String> toolScope, ToolContext parentCtx) {
        return dispatch(taskDescription, expectedOutput, toolScope, parentCtx, null);
    }

    /**
     * modelOverride 非空时用它代替配置的子 Agent 模型（仍走同一道可用清单校验）。
     * 收尾核验用主轮次的模型（W6：flash 档核验员会编造不存在的来源文件）。
     */
    public SubAgentResult dispatch(String taskDescription, String expectedOutput,
                                   List<String> toolScope, ToolContext parentCtx, String modelOverride) {
        return dispatch(taskDescription, expectedOutput, toolScope, parentCtx, modelOverride, false);
    }

    /**
     * @param mustConsult 子 Agent 第一次想交卷时一次工具都没调过，就在同一对话里顶回一次、要求先查材料
     *                    （收尾核验用：staging 实测 qwen3.8-max 拿着可用的读文件工具、一轮就写了 1.3 万字结论，
     *                    一份底稿都没读）。只顶一次；还是不查就照常交卷，由调用方按「未查阅」处理。
     */
    public SubAgentResult dispatch(String taskDescription, String expectedOutput,
                                   List<String> toolScope, ToolContext parentCtx, String modelOverride,
                                   boolean mustConsult) {
        String subtaskId = "subtask-" + UUID.randomUUID().toString().substring(0, 8);
        // started/结束事件必须成对发出（前端的子任务卡按 taskId 配对渲染），
        // 所以模型校验失败那条路径也走"先 started 再 failed"，不能只发一个 failed
        sendProgress(parentCtx, subtaskId, "started", 0,
                com.checkba.service.LangText.of("子任务开始：", "Subtask started: ") + brief(taskDescription));

        // 模型在提交线程解析，非白名单在起跑前就拒绝：ChatModelFactory 对非白名单的处置是
        // 静默回落默认模型——failover 链踩过的同一个坑（看着「配了便宜模型」，实际跑的是主模型，
        // 账单要到月底才看得出来）。这里给出可读提示，让模型与面板都能看到原因。
        // dev-board#2280：父会话模型在零留存名单上时，子 Agent 只能跑零留存模型——指定的模型（如核验员的主模型）
        // 本身在名单上就照用，否则与未指定时一样改走零留存辅助模型
        String parentModel = parentCtx == null ? null : parentCtx.modelId();
        boolean overridden = modelOverride != null && !modelOverride.isBlank();
        // dev-board#2863: on the user's own account a subtask stays on that account (its small model, or the
        // named model when the account has it). The configured sub-agent model is an official model id.
        boolean ownAccount = chatModelFactory.usesOwnAccount();
        String zdrHelper = ownAccount ? null : chatModelFactory.zdrHelperFor(parentModel);
        String configuredModel = ownAccount
                ? (overridden ? modelOverride : chatModelFactory.auxModelIdInEffect())
                : zdrHelper != null
                ? (overridden ? chatModelFactory.namedHelperModelId(modelOverride, parentModel) : zdrHelper)
                : overridden ? modelOverride : auxModelResolver.subAgentModelId(props.getModel());
        String modelId = ownAccount || chatModelFactory.usesProviderCatalog()
                ? chatModelFactory.resolveEffectiveModelId(configuredModel) : configuredModel;
        if (!ownAccount && !(chatModelFactory.usesProviderCatalog() ? chatModelFactory.isAvailableModel(modelId) : AllowedModels.isAllowed(modelId))) {
            log.warn("子 Agent 模型 '{}' 不在可用模型清单内，子任务 {} 未派发", modelId, subtaskId);
            SubAgentResult rejected = SubAgentResult.failure(subtaskId,
                    com.checkba.service.LangText.of(
                            "子 Agent 模型「" + modelId + "」不在可用模型清单内，本次子任务没有执行。"
                                    + "到设置页的 AI 供应商里把子 Agent 模型换成清单内的模型，"
                                    + "或清空该项让它跟随辅助模型。",
                            "Sub-agent model \"" + modelId + "\" is not in the allowed model list, so this subtask was not executed. "
                                    + "In Settings > AI Provider, switch the sub-agent model to one from the list, "
                                    + "or clear the field to follow the auxiliary model."),
                    List.of(), 0);
            sendProgress(parentCtx, subtaskId, "failed", 100,
                    com.checkba.service.LangText.of("子任务失败：", "Subtask failed: ") + brief(rejected.error()));
            return rejected;
        }

        // 跨线程提交：子 Agent 的模型调用也按主会话身份计费（平台通道 per-user），显式重放。
        // 身份优先取 parentCtx.userId()（ToolRegistry 分发时已按它重建过作用域），
        // 不指望「提交线程恰好有作用域」——流式回调线程/子 Agent 线程都不继承请求线程的 ThreadLocal，
        // 缺身份在云多租户下会被 PlatformAiChannel 判成「未携带用户身份」直接抛 AccountException。
        Long scopedUser = parentCtx != null && parentCtx.userId() != null
                ? parentCtx.userId()
                : PlatformAiUserScope.current();
        // 跨线程进度快照：超时/中断/取消时子 Agent 可能已经真实跑过几轮工具调用，
        // 但 future.get() 抛异常时拿不到 runLoop 的返回值（被取消的 Future 连正常返回值都读不到）。
        // 没有这个快照的话，下面几条 catch 只能硬编 toolsUsed=空/rounds=0——即便子 Agent
        // 已经执行过真实的、可能有副作用的工具调用，父级也完全看不出来（审计条目）。
        Progress progress = new Progress();
        // Q24：子任务里的一切平台调用（含非流式回退与工具内的辅助调用）都算进父轮次
        final String parentTurnTag = turnTag(parentCtx);
        Callable<SubAgentResult> task = () -> PlatformAiUserScope.call(scopedUser, () -> com.checkba.service.ai.PlatformTurnScope.call(parentTurnTag, () -> {
            IN_SUB_AGENT.set(Boolean.TRUE);
            String previousConversation = editorBridgeService == null ? null
                    : editorBridgeService.getCurrentConversationId();
            try {
                if (editorBridgeService != null) {
                    editorBridgeService.setCurrentConversationId(parentCtx == null ? null : parentCtx.conversationId());
                }
                return runLoop(subtaskId, taskDescription, expectedOutput, toolScope, parentCtx, modelId, progress, mustConsult);
            } finally {
                if (editorBridgeService != null) {
                    if (previousConversation == null) editorBridgeService.clearCurrentConversationId();
                    else editorBridgeService.setCurrentConversationId(previousConversation);
                }
                IN_SUB_AGENT.remove();
            }
        }));
        // 先登记完整句柄再起线程，父轮取消与提交竞态由持久 checker 补齐。
        FutureTask<SubAgentResult> future = new FutureTask<>(task);
        RunningSubtask handle = new RunningSubtask(
                parentCtx != null ? parentCtx.conversationId() : null,
                parentCtx != null ? parentCtx.runId() : null, future, progress);
        running.put(subtaskId, handle);

        SubAgentResult result;
        boolean cancelledByUser = false;
        try {
            if (progress.isCancelled(parentCtx)) handle.cancel();
            else executor.execute(future);
            if (progress.isCancelled(parentCtx)) handle.cancel();
            result = future.get(props.getTimeoutSeconds(), TimeUnit.SECONDS);
            if (progress.isCancelled(parentCtx)) throw new CancellationException();
        } catch (TimeoutException e) {
            handle.cancel();
            result = SubAgentResult.failure(subtaskId,
                    "sub-agent timed out after " + props.getTimeoutSeconds() + "s",
                    progress.toolsUsedSnapshot(), progress.roundsCompleted());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            handle.cancel();
            result = SubAgentResult.failure(subtaskId, "sub-agent interrupted",
                    progress.toolsUsedSnapshot(), progress.roundsCompleted());
        } catch (CancellationException e) {
            handle.cancel();
            // 用户点了「停止子任务」（见 cancel）。回喂给模型的文案必须点明「是用户停的、不要自动重派」：
            // 只说 failed 的话模型下一轮会立刻再 dispatch 一次，用户看到的是「点了停止反而又跑起来」。
            cancelledByUser = true;
            result = SubAgentResult.failure(subtaskId,
                    "sub-agent was stopped by the user. Do NOT dispatch this subtask again automatically; "
                            + "tell the user it stopped and ask how to proceed.",
                    progress.toolsUsedSnapshot(), progress.roundsCompleted());
        } catch (Exception e) {
            log.error("Sub-agent {} failed unexpectedly", subtaskId, LogSafe.trace(e));
            result = SubAgentResult.failure(subtaskId,
                    "sub-agent failed: " + e.getMessage(),
                    progress.toolsUsedSnapshot(), progress.roundsCompleted());
        } finally {
            running.remove(subtaskId);
        }

        // 停止走的仍是 failed 这个 stage（前端按 stage=='started' 二分 loading/done，
        // 新造一个 stage 值只会多一处待同步的字面量），区别体现在给用户看的文案上
        sendProgress(parentCtx, subtaskId,
                result.success() ? "succeeded" : "failed", 100,
                result.success() ? com.checkba.service.LangText.of("子任务完成", "Subtask completed")
                        : cancelledByUser ? com.checkba.service.LangText.of("子任务已停止", "Subtask stopped")
                        : com.checkba.service.LangText.of("子任务失败：", "Subtask failed: ") + brief(result.error()));
        return result.withFileChanges(progress.fileChanges).withFilesRead(progress.filesRead)
                .withWebsiteGateway(progress.websiteGateway);
    }

    /**
     * 任务级取消：停掉一个正在跑的子任务（「长任务可控」的一半——另一半是后台任务取消）。
     *
     * <p><b>只承诺「正在停止」，不承诺「立即停止」</b>：{@code cancel(true)} 打不断已经发出去的
     * HTTP 读可能不响应 interrupt；持久取消位会在回包后、每次工具执行前拦截后续动作。
     * 已经开始的工具仍需依靠自己的取消机制。
     *
     * @param subtaskId      dispatch 时生成、随 subtask_progress 事件下发给前端的子任务 ID
     * @param conversationId 调用方声明的会话；必须与该子任务登记的会话一致
     * @return true = 已请求停止；false = 没有这个正在跑的子任务，或它不属于该会话
     */
    public boolean cancel(String subtaskId, String conversationId) {
        if (subtaskId == null || conversationId == null) {
            return false;
        }
        RunningSubtask handle = running.get(subtaskId);
        // 控制器只验证了「调用方能用这个会话」，这里再验「这个子任务属于这个会话」：
        // 两道合起来才挡得住「拿自己的会话 ID + 猜到的 subtaskId 去停别人的子任务」
        if (handle == null || !conversationId.equals(handle.conversationId())) {
            return false;
        }
        handle.cancel();
        log.info("子任务 {} 收到停止请求（会话 {}）", subtaskId, conversationId);
        return true;
    }

    /** 只取消发起该轮的子任务；同会话的新轮次和其它会话不受影响。 */
    public void cancelParentRun(String conversationId, String runId) {
        if (conversationId == null || runId == null) return;
        running.values().stream()
                .filter(handle -> conversationId.equals(handle.conversationId()) && runId.equals(handle.runId()))
                .forEach(RunningSubtask::cancel);
    }

    /**
     * 子 Agent 循环：主循环的极简版（Thought→Action→Observation，双协议），
     * 无 SSE 推流、无消息持久化、无 artifact/title 等主会话专属分支。
     *
     * @param modelId 已解析并校验过白名单的子 Agent 模型（见 {@link #dispatch}）
     * @param progress 跨线程进度快照（见 {@link Progress}），dispatch() 在超时/中断/取消分支读取
     */
    SubAgentResult runLoop(String subtaskId, String taskDescription, String expectedOutput,
                           List<String> toolScope, ToolContext parentCtx, String modelId, Progress progress) {
        return runLoop(subtaskId, taskDescription, expectedOutput, toolScope, parentCtx, modelId, progress, false);
    }

    SubAgentResult runLoop(String subtaskId, String taskDescription, String expectedOutput,
                           List<String> toolScope, ToolContext parentCtx, String modelId, Progress progress,
                           boolean mustConsult) {
        boolean consultNudged = false;
        String promptSession = UUID.randomUUID().toString();
        // 子 Agent 继承主会话的客户端能力（不变式 3 同款思路）：
        // office 会话派生的子 Agent 同样不该看到 doc_*/sheet_* 死路径工具
        String parentConversationId = parentCtx != null ? parentCtx.conversationId() : null;
        // 助理对话派出的子 Agent 用同一份工具名单（dev-board#2588）
        boolean assistantChat = parentCtx != null && toolRegistry.isAssistantChat(parentCtx.projectId());
        // 远程一轮派出的子 Agent 同样只读（dev-board#1918）
        boolean remote = parentCtx != null && parentCtx.remoteReadOnly();
        List<ToolSpecification> session = remote ? toolRegistry.remoteTurnSpecifications(parentConversationId, assistantChat)
                : assistantChat ? toolRegistry.assistantChatSpecifications(parentConversationId)
                : toolRegistry.getAllSpecifications(parentConversationId);
        Set<String> allowed = resolveScope(toolScope, session, assistantChat, remote);
        List<ToolSpecification> specs = session.stream()
                .filter(s -> allowed.contains(s.name()))
                .toList();

        // 继承会话身份和取消 checker；父 runId 只留在取消句柄，不能把父技能状态当作子消息栈已有上下文。
        progress.activeFileId = parentCtx == null ? null : parentCtx.activeFileId();
        ToolContext subCtx = parentCtx == null
                ? new ToolContext(null, null, null, modelId, specs, allowed, null, null,
                        () -> progress.isCancelled(null))
                : new ToolContext(parentCtx.projectId(), parentCtx.conversationId(), parentCtx.userId(), modelId,
                        specs, allowed, null, null, () -> progress.isCancelled(parentCtx), parentCtx.defaultOutputFolderId(), parentCtx.activeFileId(), parentCtx.fileChangeListener())
                        .withRemoteReadOnly(remote);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from(buildSystemPrompt(expectedOutput, allowed, mustConsult)));
        messages.add(UserMessage.from(taskDescription));

        // 与 progress 共用同一个列表引用：executeScoped 往这里 add，dispatch() 的超时/中断/
        // 取消分支能看到跑到一半时真实已经执行过的工具（见 Progress 类注释）。
        List<String> toolsUsed = progress.toolsUsedList();
        long charBudget = (long) (props.getTokenBudget() * props.getCharsPerToken());

        int round = 0;
        while (true) {
            round++;
            // 记「已完整跑完 round-1 轮」：本轮才刚开始，还不算数——与下面各分支自己返回的
            // round - 1 保持同一个口径。
            progress.roundStarted(round);
            if (progress.isCancelled(parentCtx)) {
                return SubAgentResult.failure(subtaskId, "sub-agent interrupted", toolsUsed, round - 1);
            }
            if (estimateChars(messages) > charBudget) {
                return SubAgentResult.failure(subtaskId,
                        "sub-agent token budget exceeded (" + props.getTokenBudget() + " tokens)",
                        toolsUsed, round - 1);
            }

            Response<AiMessage> response;
            Integer[] cacheUsage = new Integer[2];
            try {
                // Recheck account/balance and key ownership before every paid round.
                // 优先走与主循环同一个流式通道（W6）：它给 system 打提示缓存断点、并回报 cached_tokens；
                // 非流式 OpenAiChatModel 两样都没有——核验员 10 轮调用全部按全价算、cached 一栏全是空。
                dev.langchain4j.model.chat.StreamingChatLanguageModel streaming = chatModelFactory.getStreamingChatModel(modelId);
                // 只有平台/OpenRouter 和用户自己账户的流式实现支持带工具的三参 generate 并回报缓存；Ollama 等走原路
                // mustConsult 第一轮：强制先调一次检索/读取工具（tool_choice 具名函数），之后回到 auto
                String choice = mustConsult && !specs.isEmpty() ? consultToolChoice(round, toolsUsed.isEmpty(), specs) : null;
                if (choice != null && !"auto".equals(choice)) log.info("[SubAgent] {} round {} tool_choice {}", subtaskId, round, choice);
                if (streaming instanceof com.checkba.service.ai.CancellableStreamingChatModel orm && choice != null) {
                    if (ChatModelFactory.isWebsiteGateway(orm)) progress.websiteGateway = true;
                    response = generateBlocking(orm, messages, specs, choice, cacheUsage, turnTag(parentCtx), promptSession);
                } else if (streaming instanceof com.checkba.service.ai.CancellableStreamingChatModel) {
                    if (ChatModelFactory.isWebsiteGateway(streaming)) progress.websiteGateway = true;
                    response = generateBlocking(streaming, messages, specs, cacheUsage, turnTag(parentCtx), promptSession);
                } else {
                    ChatLanguageModel model = chatModelFactory.getChatModel(modelId);
                    if (ChatModelFactory.isWebsiteGateway(model)) progress.websiteGateway = true;
                    response = specs.isEmpty() ? model.generate(messages) : model.generate(messages, specs);
                }
            } catch (Exception e) {
                log.warn("Sub-agent {} LLM call failed at round {}", subtaskId, round, LogSafe.trace(e));
                return SubAgentResult.failure(subtaskId,
                        "sub-agent LLM call failed: " + e.getMessage(), toolsUsed, round - 1);
            }
            recordUsage(response, modelId, parentCtx, cacheUsage[0], cacheUsage[1]);
            if (progress.isCancelled(parentCtx)) throw new CancellationException();
            AiMessage aiMessage = response.content();
            messages.add(aiMessage);

            // 读取轮次用完后仍要调工具（tool_choice=none 被忽略）：不再执行，按已读材料收尾；再犯一次判失败
            if (mustConsult && round > MAX_CONSULT_ROUNDS && aiMessage.hasToolExecutionRequests()) {
                if (round > MAX_CONSULT_ROUNDS + 1) {
                    return SubAgentResult.failure(subtaskId, "verifier kept requesting tools after its read budget", toolsUsed, round);
                }
                for (ToolExecutionRequest req : aiMessage.toolExecutionRequests()) {
                    messages.add(ToolExecutionResultMessage.from(req, com.checkba.service.LangText.of(
                            "读取轮次已用完，本次未执行。请依据已读材料作答，没读到来源的命题标为未核实。",
                            "Read budget used up; not executed. Answer from what you have read and mark unsourced propositions unverified.")));
                }
                continue;
            }
            // 协议 1：原生 function calling
            if (aiMessage.hasToolExecutionRequests()) {
                log.info("[SubAgent] {} round {} tool requests: {}", subtaskId, round,
                        aiMessage.toolExecutionRequests().stream().map(ToolExecutionRequest::name).toList());
                for (ToolExecutionRequest req : aiMessage.toolExecutionRequests()) {
                    String output = executeScoped(req.name(), req.arguments(), allowed, subCtx, toolsUsed, progress);
                    messages.add(ToolExecutionResultMessage.from(req, output));
                }
                continue;
            }

            String text = aiMessage.text() == null ? "" : aiMessage.text();

            // 协议 2：XML <tool_code> 兜底
            if (xmlToolCallParser.containsToolCall(text)) {
                boolean executed = false;
                for (XmlToolCallParser.ParsedCall call : xmlToolCallParser.parse(text)) {
                    String output = call.parseError() != null ? call.parseError()
                            : executeScoped(call.toolName(), call.argsJson(), allowed, subCtx, toolsUsed, progress);
                    messages.add(UserMessage.from("[Tool Execution Result]\nTool: " + call.rawCode()
                            + "\nOutput: " + output));
                    executed = true;
                }
                if (executed) {
                    continue;
                }
            }

            // 无工具调用 = 最终答案
            if (progress.isCancelled(parentCtx)) throw new CancellationException();
            if (mustConsult && toolsUsed.isEmpty() && !consultNudged && !specs.isEmpty()) {
                consultNudged = true;
                log.info("[SubAgent] {} tried to finish at round {} without consulting any tool; asking once to read the materials first",
                        subtaskId, round);
                messages.add(UserMessage.from(com.checkba.service.LangText.of(
                        "你还没有查阅任何材料就给出了结论。没有读过来源材料的结论会被系统判为无效。"
                                + "请先用可用的读取/检索工具（extract_file_text、search_project_content 等）读取与各命题相关的材料，"
                                + "再按要求逐槽给出引文与判定。",
                        "You gave conclusions without consulting any material. Conclusions not based on sources you "
                                + "actually read will be ruled invalid by the system. First read the materials relevant to each "
                                + "proposition with the available read/search tools (extract_file_text, search_project_content, ...), "
                                + "then give the per-slot quotes and verdicts as required.")));
                continue;
            }
            // W6：核验员一次工具都没调就交卷（没读过正文）以前只能靠推断，记下来
            // 只记形状不记正文：长度，以及正文里是否夹着本循环不解析的工具调用标记（如 Qwen 的 <tool_call>）
            // pushedBack：mustConsult 顶回过一次——日志里数它占收尾核验的比例，看模型多常需要被提醒
            log.info("[SubAgent] {} finished after {} round(s); tools offered={} used={}; pushedBack={}; answer chars={} toolMarkup={}",
                    subtaskId, round, specs.size(), toolsUsed, consultNudged, text.length(),
                    text.contains("<tool_call") || text.contains("<function") || text.contains("\"name\":") );
            return SubAgentResult.success(subtaskId, text.trim(), toolsUsed, round);
        }
    }

    /**
     * 子 Agent 每一轮的 token 记账。
     *
     * <p>此前 {@code response.tokenUsage()} 从未被读过：跑满 6 轮的子任务在 token_usage 里一行都没有，
     * 这些花费被整块折进下一条主循环记录——总额对，但逐条归属与逐模型分布是错的
     * （子 Agent 现在默认走便宜的辅助模型，不记就看不出省了多少）。
     *
     * <p>归属取主会话上下文（不变式 3：projectId/conversationId/userId 一律继承，模型可独立），
     * 记账失败绝不影响子任务结果。
     */
    /**
     * 流式通道的阻塞包装：等 onComplete/onError，把提示缓存读写数写进 cacheUsage[0..1]。
     * 被 dispatch 的超时/取消打断时 get() 抛 InterruptedException，与非流式一样按失败返回。
     */
    /**
     * 收尾核验员这一轮的 tool_choice：第一轮还没查过材料→强制检索/读取；查满 {@link #MAX_CONSULT_ROUNDS} 轮→none；其余 auto。
     */
    static String consultToolChoice(int round, boolean nothingConsulted, List<ToolSpecification> specs) {
        if (round > MAX_CONSULT_ROUNDS) return "none";
        if (round == 1 && nothingConsulted) {
            String forced = forcedConsultTool(specs);
            if (forced != null) return forced;
        }
        return "auto";
    }

    private String turnTag(ToolContext parentCtx) {
        if (installIdentity == null || parentCtx == null) return null;
        return installIdentity.turnTag(parentCtx.conversationId(), parentCtx.runId());
    }

    /** 收尾核验第一轮强制调用的工具：优先全文检索（模型自己定查什么），没有就读文件。 */
    static String forcedConsultTool(List<ToolSpecification> specs) {
        for (String name : List.of("search_project_content", "extract_file_text", "read_document")) {
            if (specs.stream().anyMatch(s -> name.equals(s.name()))) return name;
        }
        return null;
    }

    static Response<AiMessage> generateBlocking(com.checkba.service.ai.CancellableStreamingChatModel model,
                                                List<ChatMessage> messages, List<ToolSpecification> specs,
                                                String toolChoice, Integer[] cacheUsage, String turnTag,
                                                String promptSession) throws Exception {
        java.util.concurrent.CompletableFuture<Response<AiMessage>> done = new java.util.concurrent.CompletableFuture<>();
        com.checkba.service.ai.ReasoningStreamingHandler handler = new com.checkba.service.ai.ReasoningStreamingHandler() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> response) { done.complete(response); }
            @Override public void onError(Throwable error) { done.completeExceptionally(error); }
            @Override public void onCacheUsage(int promptTokens, int cachedTokens, int cacheWriteTokens) {
                cacheUsage[0] = cachedTokens;
                cacheUsage[1] = cacheWriteTokens;
            }
            @Override public String turnTag() { return turnTag; }
            @Override public String promptSession() { return promptSession; }
        };
        model.consultRound(messages, specs, toolChoice, handler);
        try {
            return done.get();
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) throw ex;
            throw e;
        }
    }

    static Response<AiMessage> generateBlocking(dev.langchain4j.model.chat.StreamingChatLanguageModel model,
                                                List<ChatMessage> messages,
                                                List<dev.langchain4j.agent.tool.ToolSpecification> specs,
                                                Integer[] cacheUsage, String turnTag,
                                                String promptSession) throws Exception {
        java.util.concurrent.CompletableFuture<Response<AiMessage>> done = new java.util.concurrent.CompletableFuture<>();
        com.checkba.service.ai.ReasoningStreamingHandler handler = new com.checkba.service.ai.ReasoningStreamingHandler() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> response) { done.complete(response); }
            @Override public void onError(Throwable error) { done.completeExceptionally(error); }
            @Override public void onCacheUsage(int promptTokens, int cachedTokens, int cacheWriteTokens) {
                cacheUsage[0] = cachedTokens;
                cacheUsage[1] = cacheWriteTokens;
            }
            @Override public String turnTag() { return turnTag; }
            @Override public String promptSession() { return promptSession; }
        };
        if (specs == null || specs.isEmpty()) model.generate(messages, handler);
        else model.generate(messages, specs, handler);
        try {
            return done.get();
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) throw ex;
            throw e;
        }
    }

    private void recordUsage(Response<AiMessage> response, String modelId, ToolContext parentCtx) {
        recordUsage(response, modelId, parentCtx, null, null);
    }

    private void recordUsage(Response<AiMessage> response, String modelId, ToolContext parentCtx,
                             Integer cachedTokens, Integer cacheWriteTokens) {
        if (response == null || response.tokenUsage() == null) {
            return;
        }
        try {
            Long projectId = parentCtx != null ? parentCtx.projectId() : null;
            Long userId = parentCtx != null && parentCtx.userId() != null
                    ? parentCtx.userId()
                    : PlatformAiUserScope.current();
            String conversationId = parentCtx != null ? parentCtx.conversationId() : null;
            if (cachedTokens == null && cacheWriteTokens == null) {
                tokenUsageService.recordUsage(projectId, userId, modelId, response.tokenUsage(), conversationId);
            } else {
                tokenUsageService.recordUsage(projectId, userId, modelId, response.tokenUsage(), conversationId,
                        cachedTokens, cacheWriteTokens);
            }
        } catch (Exception e) {
            log.warn("子 Agent token 记账失败（不影响子任务结果）: {}", LogSafe.why(e));
        }
    }

    /** 受限分发：先别名解析，再做防递归与工具域校验，最后经 ToolRegistry 执行 */
    private String executeScoped(String rawName, String argsJson, Set<String> allowed,
                                 ToolContext subCtx, List<String> toolsUsed, Progress progress) {
        if (subCtx.isCancelled()) throw new CancellationException();
        String resolved = ToolRegistry.TOOL_NAME_ALIASES.getOrDefault(rawName, rawName);
        if (DISPATCH_TOOL_NAME.equals(resolved)) {
            return "Error: dispatch_subtask is not available inside a sub-agent (nested delegation refused).";
        }
        // 事项由主 Agent 建（dev-board#2895）：用户有没有要求记日程、要不要出确认卡，只有那里判得了
        if (com.checkba.service.ai.ScheduleConfirmation.TOOL.equals(resolved)) {
            return "Error: " + LangText.of("子 Agent 不能创建日程事项。请在结果里列出事项和日期，由主 Agent 处理。",
                    "A sub-agent cannot create schedule items. List the items and dates in your result; the main agent will handle them.");
        }
        // ask_user 会结束「本轮」并等用户回答——子 Agent 既没有用户可问，也停不了父轮次（dev-board#868）
        if (com.checkba.service.ai.AskUserQuestion.TOOL_NAME.equals(resolved)) {
            return "Error: ask_user is not available inside a sub-agent. Finish with what you have and "
                    + "state the open question in your result; the main agent will ask the user.";
        }
        // 需要用户确认的工具（destructive / confirm:always）：子 Agent 没有确认卡可出，交回主 Agent 走确认闸
        if (toolRegistry.requiresConfirmation(resolved)) {
            return "Error: " + LangText.of(
                    "工具 '" + resolved + "' 需要用户确认，不能在子 Agent 中使用。请说明需要执行的操作，由主 Agent 征得用户确认后执行。",
                    "tool '" + resolved + "' needs the user's confirmation and is not available inside a sub-agent. "
                            + "Report what should be done; the main agent will ask the user and run it.");
        }
        if (!allowed.contains(resolved)) {
            log.info("[SubAgent] refused out-of-scope tool '{}' (scope {})", resolved, allowed);
            return "Error: tool '" + resolved + "' is outside this sub-agent's tool scope.";
        }
        // 用户还没看过价格的收费服务：子 Agent 出不了价格卡，交回主 Agent 先给价格（dev-board#2827）
        String service = com.checkba.service.platform.PaidServicePrices.serviceOfTool(resolved);
        String payer = service == null || paidServicePrices == null ? null : paidServicePrices.payer();
        if (service != null && paidServicePrices != null
                && !paidServicePrices.toAsk(Set.of(service), subCtx.userId()).isEmpty()) {
            return "Error: " + LangText.of(
                    "工具 '" + resolved + "' 按次收费，用户还没有看过价格，没有调用，也没有扣费。请在结果里写明要查什么，由主 Agent 调用。",
                    "tool '" + resolved + "' is charged per use and the user has not seen its price yet. Nothing was called or charged. "
                            + "Say in your result what needs to be looked up; the main agent will call it.");
        }
        toolsUsed.add(resolved);
        // 只能花刚核对过的那个账户的余额；期间换了账户，请求发不出去
        ToolRegistry.ToolResult result = com.checkba.service.platform.PaidCallScope.call(payer,
                () -> toolRegistry.execute(rawName, argsJson, subCtx));
        com.checkba.service.ai.DateSources.noteText(subCtx.conversationId(), resolved, argsJson, result.output(), subCtx.activeFileId(),
                toolRegistry.runsPluginCode(resolved));
        // 子 Agent 查到的法条，主对话照着写时有出处（dev-board#2969）
        if (result.success()) com.checkba.service.ai.FileReadLedger.noteLookup(subCtx.conversationId(), resolved, argsJson, result.output());
        if (result.success() && READ_FILE_TOOLS.contains(resolved)) {
            try {
                var id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(argsJson).path("fileId");
                long value = id.isIntegralNumber() || (id.isTextual() && id.asText().matches("\\d+")) ? Long.parseLong(id.asText()) : 0;
                if (value > 0 && !progress.filesRead.contains(value)) progress.filesRead.add(value);
            } catch (Exception ignored) { /* 读不出 fileId 就不算读过 */ }
        }
        if (result.success() && result.fileChanged()) {
            if ("doc_open_file".equals(resolved) || "doc_start_stream".equals(resolved)) {
                try { progress.activeFileId = Long.parseLong(new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(argsJson).path("fileId").asText()); } catch (Exception ignored) { progress.activeFileId = null; }
            }
            var generated = com.checkba.service.ai.tools.GeneratedFileLocation.createdIds(resolved, result.output());
            if (!generated.isEmpty() && java.util.Set.of("doc_start_stream", "sheet_create_file", "pdf_to_word").contains(resolved)) {
                progress.activeFileId = generated.get(0);
            }
            for (Long id : generated) reportFileChange(progress, subCtx, id, "ADDED");
            if (generated.isEmpty() && result.tool() != null && result.tool().meta() != null
                    && "MODIFIED".equals(result.tool().meta().fileEffect())) {
                try {
                    var id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(argsJson).path("fileId");
                    long value = id.isIntegralNumber() || id.isTextual() ? Long.parseLong(id.asText())
                            : result.tool().meta().fileArg().isBlank() && progress.activeFileId != null
                                ? progress.activeFileId : 0;
                    if (value > 0) reportFileChange(progress, subCtx, value, "MODIFIED");
                } catch (Exception ignored) { /* No confirmed target identity. */ }
            }
        }
        progress.writes.note(resolved, argsJson, result, () -> null);
        String output = progress.writes.receipt(result.output());
        // 空输出归一（同主编排器）：ToolExecutionResultMessage.from 的 ensureNotBlank 会对空白
        // 抛异常，一个返回空串的工具就能把整个子任务打成 LLM call failed。两条协议分支共用这里。
        return output == null || output.isBlank()
                ? com.checkba.service.ai.AgentOrchestrator.BLANK_TOOL_OUTPUT : output;
    }

    /**
     * 解析 tool_scope 为别名解析后的可用工具名集合。
     * 空 scope = 全部已注册工具；dispatch_subtask 无条件排除（防递归第一道防线）。
     */
    private void reportFileChange(Progress progress, ToolContext context, Long fileId, String kind) {
        progress.fileChanges.add(new SubAgentResult.FileChange(fileId, kind));
        // May finish after dispatch timed out: the listener owns the original assistant segment.
        if (context.fileChangeListener() != null) {
            try { context.fileChangeListener().accept(fileId, kind); }
            catch (RuntimeException error) { log.warn("Could not report completed subtask file {}", fileId, LogSafe.trace(error)); }
        }
    }

    private Set<String> resolveScope(List<String> toolScope, List<ToolSpecification> session, boolean assistantChat,
                                     boolean remote) {
        Set<String> allowed = new LinkedHashSet<>();
        if (toolScope == null || toolScope.isEmpty()) {
            for (ToolSpecification spec : session) {
                allowed.add(spec.name());
            }
        } else {
            for (String name : toolScope) {
                if (name == null || name.isBlank()) {
                    continue;
                }
                allowed.add(ToolRegistry.TOOL_NAME_ALIASES.getOrDefault(name.trim(), name.trim()));
            }
        }
        allowed.remove(DISPATCH_TOOL_NAME);
        allowed.remove(com.checkba.service.ai.AskUserQuestion.TOOL_NAME);
        if (remote) allowed.retainAll(com.checkba.service.mobile.RemoteTurnPolicy.SUB_AGENT_TOOLS);
        if (assistantChat) allowed.retainAll(com.checkba.service.assistant.AssistantChatPolicy.SUB_AGENT_TOOLS);
        else allowed.removeAll(com.checkba.service.assistant.AssistantChatPolicy.ONLY_TOOLS);
        return allowed;
    }

    private String buildSystemPrompt(String expectedOutput, Set<String> allowed, boolean mustConsult) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是一个专注的子任务执行 Agent，只负责完成下面这一个子任务。\n");
        sb.append("规则：\n");
        sb.append("1. 需要外部信息时调用可用工具；不需要工具时直接给出答案。\n");
        sb.append("2. 完成后直接输出最终结果的纯文本，不要输出 <final> 等标签，不要闲聊。\n");
        sb.append("3. 你不能委派新的子任务（dispatch_subtask 不可用）。\n");
        if (expectedOutput != null && !expectedOutput.isBlank()) {
            sb.append("期望产出：").append(expectedOutput).append("\n");
        }
        if (!allowed.isEmpty()) {
            sb.append("可用工具：").append(String.join(", ", allowed)).append("\n");
        }
        if (mustConsult) {
            sb.append(com.checkba.service.LangText.of(
                    "4. 查材料最多 " + MAX_CONSULT_ROUNDS + " 轮：先检索，再把要读的文件在同一轮里一次性全部请求（多个并行工具调用），"
                            + "不要一轮只读一个；之后依据已读材料作答，没读到来源的命题标为未核实。\n",
                    "4. At most " + MAX_CONSULT_ROUNDS + " rounds of consulting: search first, then request every file you need "
                            + "in ONE round (several parallel tool calls), not one file per round; then answer from what you read "
                            + "and mark any proposition without a source you read as unverified.\n"));
        }
        return sb.toString();
    }

    private long estimateChars(List<ChatMessage> messages) {
        long total = 0;
        for (ChatMessage m : messages) {
            try {
                String text = m.text();
                if (text != null) {
                    total += text.length();
                }
            } catch (Exception ignored) {
                // 多模态等无纯文本表示的消息忽略
            }
        }
        return total;
    }

    /** 子任务开始/结束向主会话推送 subtask_progress（新增 SSE 事件，结构对齐 TaskProgressEvent） */
    private void sendProgress(ToolContext ctx, String subtaskId, String stage, int progress, String message) {
        if (ctx == null || ctx.conversationId() == null) {
            return;
        }
        try {
            TaskProgressEvent event = TaskProgressEvent.builder()
                    .taskId(subtaskId)
                    .taskType("SUBTASK")
                    .source("SUB_AGENT")
                    .progress(progress)
                    .message(message)
                    .stage(stage)
                    .timestamp(System.currentTimeMillis())
                    .build();
            sseEmitterService.send(ctx.conversationId(), "subtask_progress", JSONUtil.toJsonStr(event));
        } catch (Exception e) {
            log.warn("Failed to send subtask_progress for {}", subtaskId, LogSafe.trace(e));
        }
    }

    private String brief(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 60 ? oneLine.substring(0, 60) + "…" : oneLine;
    }
}
