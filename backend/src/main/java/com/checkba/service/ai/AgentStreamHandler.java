// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.EvalTranscript;
import com.checkba.util.LogSafe;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.data.message.AiMessage;

import java.util.UUID;

/**
 * 负责将 LLM 的流式回调转换为前端 SSE 协议事件。
 * 并收集最终完整的回复用于存储和计费。
 */
public class AgentStreamHandler implements ReasoningStreamingHandler {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentStreamHandler.class);

    private final SseEmitterService sseEmitterService;
    private final String conversationId;
    private final TokenUsageService tokenUsageService;
    private final String projectId;
    private final Long userId;
    private final String modelId;
    // 调用方在本轮开始时记下的 SSE 连接代次，close() 收尾时原样带回
    // （见 SseEmitterService.close 的注释：防止误杀期间重连建立的新连接）
    private final long connectionEpoch;
    /**
     * 本轮是否仍是该会话的当前轮次（dev-board#533）。
     *
     * <p>一个 conversationId 只有一条 SseEmitter，而被新一轮取代的旧轮次<b>还在继续跑</b>
     *（工具副作用已经发生，强杀不比跑完安全）。编排器那一侧的终态事件早已由
     * {@code isCurrentRun} 把关，但流式增量是本类直发的：不加这道闸，旧轮次的
     * text_delta / reasoning_delta / bubble_start 会一个字一个字地混进新一轮的气泡里。
     *
     * <p>闸只管<b>往 emitter 上发什么</b>：本轮的内容累积、看门狗、终态幂等、
     * 回调（onToken / onEditorStream / onComplete / onError）一概不受影响——
     * 旧轮次照常跑到自己的终态、落自己的库，只是对 SSE 完全静默。
     */
    private final java.util.function.BooleanSupplier currentRunGate;

    private final StringBuilder fullContentBuilder = new StringBuilder();
    /** Q24：本轮计费标记，编排器建好 handler 后设置；平台通道请求据此带 X-AWD-Turn。 */
    private volatile String turnTag;

    /** Set just before the request is sent, so this is also who pays for it (dev-board#2632). */
    private volatile String billedTo;

    public void setTurnTag(String turnTag) {
        this.turnTag = turnTag;
        this.billedTo = tokenUsageService == null ? null : tokenUsageService.billingAccountOrNull();
    }
    /** Q24：本轮 runId（本机 UUID，不含内容）；随 token_usage 给前端查本轮费用。 */
    private volatile String runId;

    public void setRunId(String runId) { this.runId = runId != null && runId.matches("[A-Za-z0-9-]{1,64}") ? runId : null; }

    @Override
    public String turnTag() { return turnTag; }

    private volatile String promptSession;
    public void setPromptSession(String promptSession) { this.promptSession = promptSession; }
    @Override
    public String promptSession() { return promptSession; }

    private volatile int lastingMessages = Integer.MAX_VALUE;
    public void setLastingMessages(int lastingMessages) { this.lastingMessages = lastingMessages; }
    @Override
    public int lastingMessages() { return lastingMessages; }
    private boolean isBubbleStarted = false;
    private String currentBubbleId;

    private final StringBuilder buffer = new StringBuilder();
    /**
     * 计划审阅（dev-board#1022）：本次 LLM 往返已发出 create 事件的 artifact（id, type），按出现顺序。
     * 编排器落盘时按类型取第一个，让 saved 事件与流式卡片对上同一个 id。
     * 本实例每次 runLoop 新建，所以不会串到下一次往返。
     */
    private final java.util.List<String[]> streamedArtifacts =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());

    private static final int MAX_BUFFER_SIZE = 50; // Buffer for XML tag detection

    // ==================== 终态幂等 + 无活动看门狗（治"跑一半停了"F-01/F-03） ====================
    // 终态只允许进入一次：看门狗超时与真实回调可能竞争，double-terminal 会重复关流/重复清理
    private final java.util.concurrent.atomic.AtomicBoolean terminated =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * 本轮的正文、思考与收尾排成一队，一次只走一件；{@code steps} 同时是这几个字段的锁。
     * 流线程与看门狗线程会撞在一起：终态判断和入队在锁内一起做，收尾一入队就不再收别的，
     * 所以收尾总在最后，它看到的快照就是全部已发内容。
     * <b>锁内只碰队列</b>：真正的处理（SSE、落库、编排器回调）都在锁外，由先到的那条线程依次跑完；
     * 后到的放进队就走，不等——看门狗是全进程一条线程，不许被某个慢客户端拖住。
     */
    private final java.util.ArrayDeque<Runnable> steps = new java.util.ArrayDeque<>();
    private boolean stepping = false;

    private void inTurn(boolean last, Runnable step) {
        synchronized (steps) {
            if (terminated.get()) return;
            if (last) terminated.set(true);
            steps.add(step);
            if (stepping) return;
            stepping = true;
        }
        Throwable failure = null;
        while (true) {
            Runnable next;
            synchronized (steps) {
                next = steps.poll();
                if (next == null) {
                    stepping = false;
                    break;
                }
            }
            try {
                next.run();
            } catch (Throwable t) {
                // 一段正文处理失败不能让排在后面的收尾落空；跑完再抛回去
                if (failure == null) failure = t;
            }
        }
        if (failure instanceof RuntimeException e) throw e;
        if (failure instanceof Error e) throw e;
    }

    // 是否已有 token 流出（重试决策依据：零 token 的失败轮可安全重放，不会给用户看重复内容）
    private volatile boolean streamedAnyToken = false;
    // 是否已有思考增量流出（思考型模型）。刻意与 streamedAnyToken 分开：
    //  - 看门狗选时限时两者任一为真都算「流已开始」，改用停滞时限（思考几分钟是正常的）；
    //  - 编排器判「可安全重放」仍只看 streamedAnyToken——思考文本重放一遍用户只是再看一次
    //    思考卡，正文重放才会出现重复内容。
    private volatile boolean streamedAnyReasoning = false;
    // 最近一次流活动时间（onNext / onReasoning / onKeepAlive 刷新），看门狗据此判定"流停滞"
    private volatile long lastActivityNanos = System.nanoTime();
    // 最近一次「真字节」（非空正文、非空思考、原生工具参数增量）的时间。流开始之后看门狗只认它：
    // OpenRouter 的保活注释和空 content 分片在供应商中途断供时照样每几秒一行，若也算活动，
    // 停滞时限永远到不了，会话一直转圈直到用户手动停止（dev-board#2213）。
    private volatile long lastByteNanos = System.nanoTime();
    // 是否收到过原生工具参数增量：与正文/思考一样算「流已开始」（只影响时限选择，不影响可否重放）
    private volatile boolean streamedAnyToolCall = false;
    // 本轮请求发出的时刻（armInactivityWatchdog 设定）与「首字已记过账」闩，用于 TTFT 日志
    private volatile long roundStartNanos = 0L;
    private volatile boolean ttftLogged = false;
    // 本轮实际承接的上游供应商（OpenRouter 分片顶层的 provider，dev-board#1061）；只进诊断日志
    private volatile String upstreamProvider = null;

    // ==================== 首字节前排队换家（dev-board#1061） ====================
    // 保活注释只证明「连接活着」，不证明「模型开始干活」：OpenRouter 把请求排在某家供应商的队里时，
    // 保活照样每几秒一行，lastActivityNanos 被刷新、首字节时限永远到不了，用户看着「思考中」干等。
    // 这里单独记「真字节」：从上弦起只收到保活、没有任何正文/思考超过 requeueAfterSeconds，
    // 就调通道交来的换家动作重发一次（一轮只一次），之后仍按原有链路走。
    private volatile boolean keepAliveSeen = false;
    private volatile java.util.function.BooleanSupplier providerRequeue = null;
    private volatile int requeueAfterSeconds = 0;
    private final java.util.concurrent.atomic.AtomicBoolean requeueFired =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    // 出字后停滞换家（dev-board#2233）：只在一次回合的第一轮由编排器放行；一轮只换一次；
    // 正文里出现过任何非空白字符（聊天、编辑器流、隐藏标签都算）就不换——重发会让用户或文档里出现两遍。
    private volatile java.util.function.BooleanSupplier stallRequeue = null;
    private volatile boolean stallRequeueAllowed = false;
    private final java.util.concurrent.atomic.AtomicBoolean stallRequeueFired =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicInteger contentCharsSeen = new java.util.concurrent.atomic.AtomicInteger();
    // 窗口内提前换家（dev-board#2233 后续）：只发过空白正文、没有思考也没有工具参数增量时，静默这么多秒就先试换家，
    // 不必等满停滞时限。0 = 关。它只触发换家、从不报错：换不成照旧等到停滞时限再报。
    private volatile int preTextStallSeconds = 0;
    // 本轮看门狗的一次判定（与定时任务跑的是同一个），测试直接调，不必真等 5 秒一次的轮询
    private volatile Runnable watchdogTick = () -> { };
    // 可注入时钟：测试不真睡 30 秒
    private volatile java.util.function.LongSupplier nanoClock = System::nanoTime;

    private long now() {
        return nanoClock.getAsLong();
    }

    /** 立即跑一次看门狗判定（测试用；配合 {@link #setClockForTest} 拨时钟）。 */
    void runWatchdogTickForTest() {
        watchdogTick.run();
    }

    void setClockForTest(java.util.function.LongSupplier clock) {
        this.nanoClock = clock;
    }

    boolean checkKeepAliveSeenForTest() {
        return keepAliveSeen;
    }
    private volatile java.util.concurrent.ScheduledFuture<?> watchdogFuture;

    // 守护线程调度器：进程退出不被它拖住；全局单线程足够（只做轻量检查）
    private static final java.util.concurrent.ScheduledExecutorService WATCHDOG =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "llm-stream-watchdog");
                t.setDaemon(true);
                return t;
            });

    public boolean hasStreamedTokens() {
        return streamedAnyToken;
    }

    /** 已流出过看得见的正文；只有空白不算（{@link #hasStreamedTokens()} 连空白也算）。 */
    boolean hasStreamedVisibleText() {
        return contentCharsSeen.get() > 0;
    }

    /**
     * 启动流式看门狗：无任何 token 到达即主动以超时错误终止本轮
     * （走 onError 路径，可被编排器的瞬时错误重试接住）。
     * 背景：langchain4j 0.36 的单一 timeout 是整通调用墙钟上限；把它调大之后，
     * "流悄悄断了但既不 onComplete 也不 onError"的场景需要这层兜底，否则会话永久 RUNNING。
     *
     * <p><b>两条时限是分开的，别合成一个值</b>：
     * <ul>
     *   <li>{@code firstTokenSeconds} —— 一个 token 都还没到过。流式端点上零字节静默这么久基本等于已经死了，
     *       没必要陪着等满整个停滞时限（用户体感就是"点了发送什么都没有"）。这条只在
     *       {@link #streamedAnyToken} 为 false 时生效，而这恰好就是编排器判定"可安全重放"的条件，
     *       所以误杀的代价上限是白跑一轮，不会让用户看到重复或半截内容。</li>
     *   <li>{@code inactivitySeconds} —— 已经在吐了但中途断供。这条必须给足：模型生成长工具参数时
     *       中间静默几十秒是正常的，砍短了会误杀正常轮次。</li>
     * </ul>
     */
    public void armInactivityWatchdog(int firstTokenSeconds, int inactivitySeconds) {
        lastActivityNanos = now();
        lastByteNanos = lastActivityNanos;
        // TTFT 的零点（dev-board#729 ⑥）：看门狗上弦的位置正好是「工具准备与本地压缩都做完、
        // 马上要发请求」那一刻，与 runLoop 里 generate 的调用点只隔几行，是最诚实的起算点。
        roundStartNanos = lastActivityNanos;
        ttftLogged = false;
        // 看门狗跑在自己的调度线程上，本轮的 AppLanguageScope 跟不过来：不带上的话，到点终止的错误文案、
        // 换家提示和编排器在 onError 里落库的中断标记都会退回全局语言（英文会话里出现中文，dev-board#2213）
        final String turnLanguage = com.checkba.service.AppLanguageScope.current();
        Runnable tick = () -> {
            if (terminated.get()) return;
            if (checkProviderRequeue()) return;
            boolean started = streamedAnyToken || streamedAnyReasoning || streamedAnyToolCall;
            // 首字节前认保活（排队、静默思考都正常，换家由 checkProviderRequeue 处理）；开始之后只认真字节
            long idleSec = (now() - (started ? lastByteNanos : lastActivityNanos)) / 1_000_000_000L;
            int limitSec = started ? inactivitySeconds : firstTokenSeconds;
            if (idleSec < limitSec && inPreTextStallWindow() && idleSec >= preTextStallSeconds) {
                checkStallRequeue(idleSec);
                return;
            }
            if (idleSec >= limitSec) {
                if (started && checkStallRequeue(idleSec)) return;
                log.warn("Stream {} for {}s (limit {}s) for {} (provider={}, content chars={}), terminating round via watchdog",
                        started ? "stalled" : "produced no token", idleSec, limitSec, conversationId,
                        LogSafe.provider(providerForLog()), contentCharsSeen.get());
                onError(new java.util.concurrent.TimeoutException(started
                        ? com.checkba.service.LangText.of(
                                "流式响应停滞超过 " + limitSec + " 秒",
                                "Streaming response stalled for more than " + limitSec + " seconds")
                        : com.checkba.service.LangText.of(
                                "模型 " + limitSec + " 秒内没有返回任何内容",
                                "Model returned nothing within " + limitSec + " seconds")));
            }
        };
        watchdogTick = () -> com.checkba.service.AppLanguageScope.run(turnLanguage, tick);
        watchdogFuture = WATCHDOG.scheduleWithFixedDelay(
                () -> com.checkba.service.AppLanguageScope.run(turnLanguage, tick),
                5, 5, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * 首字节到达时间（TTFT，dev-board#729 ⑥）：每轮只打一条 info。
     *
     * <p>本机实测一条消息的墙钟中位 80 秒、其中 91% 花在 LLM 推理上，但「推理」到底是
     * 等首字节（prompt 太大、服务商排队）还是生成本身慢，日志里一直看不出来。
     * 看门狗早就在维护 {@code lastActivityNanos}，这里只是把上弦时刻到首字节的差值写出来。
     *
     * <p>{@code kind} 区分 token 与 reasoning：思考型模型的首字节是思考增量，
     * 两者混在一起看会把「思考了 4 秒就开始吐」误读成「正文 4 秒就出来了」。
     */
    private void noteFirstByte(String kind) {
        if (ttftLogged || roundStartNanos == 0L) return;
        ttftLogged = true;
        log.info("Stream TTFT conv={} model={} provider={} kind={} ms={}",
                conversationId, modelId, LogSafe.provider(providerForLog()), kind, (now() - roundStartNanos) / 1_000_000L);
    }

    private void cancelWatchdog() {
        java.util.concurrent.ScheduledFuture<?> f = watchdogFuture;
        if (f != null) f.cancel(false);
    }

    /**
     * 无轮次概念的调用方（单次响应、各单元测试）用这个：闸恒开，行为与加闸之前完全一致。
     * 编排器<b>必须</b>走带闸的那个重载，否则旧轮次的增量会打到新一轮的气泡上。
     */
    public AgentStreamHandler(SseEmitterService sseEmitterService, String conversationId, TokenUsageService tokenUsageService, String projectId, Long userId, String modelId, long connectionEpoch) {
        this(sseEmitterService, conversationId, tokenUsageService, projectId, userId, modelId, connectionEpoch,
                () -> true);
    }

    public AgentStreamHandler(SseEmitterService sseEmitterService, String conversationId, TokenUsageService tokenUsageService, String projectId, Long userId, String modelId, long connectionEpoch,
                              java.util.function.BooleanSupplier currentRunGate) {
        this.sseEmitterService = sseEmitterService;
        this.conversationId = conversationId;
        this.tokenUsageService = tokenUsageService;
        this.projectId = projectId;
        this.userId = userId;
        this.modelId = modelId;
        this.connectionEpoch = connectionEpoch;
        this.currentRunGate = currentRunGate;
    }

    /**
     * 取走第一个类型为 {@code type} 的已流出 artifact 的 id（取走即移除）；没有返回空串。
     * 模型可能先流别的类型（如 code）再流计划，按序号取会拿错 id。
     */
    public String takeStreamedArtifactId(String type) {
        synchronized (streamedArtifacts) {
            for (java.util.Iterator<String[]> it = streamedArtifacts.iterator(); it.hasNext(); ) {
                String[] entry = it.next();
                if (entry[1].equals(type)) {
                    it.remove();
                    return entry[0];
                }
            }
            return "";
        }
    }

    /** 本轮所有会话级 SSE 事件的唯一出口：不是当前轮次就静默丢弃。 */
    private void sendSse(String eventName, Object payload) {
        if (!currentRunGate.getAsBoolean()) return;
        sseEmitterService.send(conversationId, eventName, payload);
    }

    /**
     * 本轮是否已被用户停止（计划 K4 ②）。默认恒 false——不设闸的调用方
     * （既有单测、回放评测）行为一字不变。
     *
     * <p>为什么光掐断 HTTP 请求不够：okhttp 的 {@code call.cancel()} 不是瞬时的，
     * 在途那一段响应体已经在本机缓冲里，取消之后 {@code onNext} 还会被回调几次。
     * 闸不加在这里的话，这几段会继续打进用户的气泡、继续进断线恢复快照、
     * 继续往文档里流式写——用户点了停止，画面却还在动。
     */
    private volatile java.util.function.BooleanSupplier cancellationCheck = () -> false;

    public void setCancellationCheck(java.util.function.BooleanSupplier cancellationCheck) {
        this.cancellationCheck = cancellationCheck == null ? () -> false : cancellationCheck;
    }

    private boolean cancelled() {
        return cancellationCheck.getAsBoolean();
    }

    // Callback for each token generated (for real-time tracking)
    private java.util.function.Consumer<String> onToken;
    private java.util.function.Consumer<String> onEditorStream;

    public void setOnToken(java.util.function.Consumer<String> onToken) {
        this.onToken = onToken;
    }

    // 思考增量回调（dev-board#1060）：编排器据此记恢复日志与落库的思考全文
    private java.util.function.Consumer<String> onReasoning;

    public void setOnReasoning(java.util.function.Consumer<String> onReasoning) {
        this.onReasoning = onReasoning;
    }

    public void setOnEditorStream(java.util.function.Consumer<String> onEditorStream) {
        this.onEditorStream = onEditorStream;
    }

    @Override
    public void onNext(String token) {
        log.trace("Token for {}: {}", conversationId, LogSafe.chars(token));
        // 终态后到达的迟到 token 丢弃（看门狗已终止本轮时，底层流可能还在吐）；
        // 用户停止之后同理——在途缓冲里那几段不该再往前端、快照与文档里走
        if (terminated.get() || cancelled()) return;
        inTurn(false, () -> next(token));
    }

    private void next(String token) {
        if (cancelled()) return;
        lastActivityNanos = now();
        if (token != null && !token.isEmpty()) {
            lastByteNanos = lastActivityNanos;
            streamedAnyToken = true;
            noteFirstByte("token");
            if (!token.isBlank()) contentCharsSeen.addAndGet(token.strip().length());
        }
        if (token != null) {
            if (forms != null) token = forms.feed(token);
            if (token.isEmpty()) return;
            // 模型自己写的 <tool_output> 与写在调用之后的 <final> 不进聊天流与快照（dev-board#1975/#1981）；
            // 编辑器流本来就隐藏这些标签，照旧吃原始 token。星期先核对再拦，与落库同一个次序
            String visible = resultFilter.feed(weekdays == null ? token : weekdays.feed(token));
            // Notify token callback for real-time state tracking
            if (onToken != null && !visible.isEmpty()) {
                onToken.accept(visible);
            }
            
            // Process for editor filtered stream
            processEditorStream(token);
            
            if (!visible.isEmpty()) processBuffer(visible);
        }
    }

    /** 律师记下的字面写法（dev-board#2816）：在最前面改好，屏幕、存档、写进文档的和回给模型的都是同一份字。 */
    private com.checkba.service.ai.keep.KeptForms keptForms = com.checkba.service.ai.keep.KeptForms.NONE;
    private com.checkba.service.ai.keep.KeptForms.Stream forms;

    public void setKeptForms(com.checkba.service.ai.keep.KeptForms keptForms) {
        if (keptForms == null || keptForms.isEmpty()) return;
        this.keptForms = keptForms;
        this.forms = keptForms.stream();
    }

    private Response<AiMessage> inKeptForms(Response<AiMessage> response) {
        AiMessage said = response == null ? null : response.content();
        if (forms == null || said == null || said.text() == null) return response;
        String text = keptForms.apply(said.text());
        if (text.equals(said.text())) return response;
        return new Response<>(said.hasToolExecutionRequests() ? AiMessage.from(text, said.toolExecutionRequests()) : AiMessage.from(text),
                response.tokenUsage(), response.finishReason());
    }

    private final ModelAuthoredResultFilter resultFilter = new ModelAuthoredResultFilter();
    /** 日期后面括号里的星期（dev-board#2662）；null = 不核对（往文档里写正文的那几轮）。编辑器流不经过它。 */
    private volatile WeekdayFix weekdays;

    void setWeekdays(WeekdayFix.Sources sources) {
        weekdays = sources == null ? null : new WeekdayFix(sources);
    }

    /** 流结束：压着的那一句按整段判断后放出，用户看到的与落库的是同一份；出错或停止时原样放出。 */
    private void release(boolean complete) {
        // 记下的写法也压着几个字：先写法、后星期，与出字时和落库时同一个次序
        String tail = forms == null ? "" : forms.flush();
        if (complete && !tail.isEmpty()) processEditorStream(tail);
        String rest = resultFilter.feed(weekdays == null ? tail
                : complete && !cancelled() ? weekdays.feed(tail) + weekdays.flush() : weekdays.abandon() + tail);
        if (complete) rest += resultFilter.flush();
        if (rest.isEmpty()) return;
        if (onToken != null) onToken.accept(rest);
        processBuffer(rest);
    }

    /** 本轮模型正文里是否有被拦下的自写工具结果 / 抢答。 */
    public boolean droppedModelAuthoredResults() {
        return resultFilter.droppedAny();
    }
    
    /**
     * 思考增量（dev-board#364）：原样转发成 SSE {@code reasoning_delta}，前端实时渲染进思考卡。
     *
     * <p>刻意不进 {@link #fullContentBuilder}、不进编辑器流、不过标签解析：思考文本不是模型正文，
     * 不回喂模型（契约 D：模型只看 content），也不该被写进文档。它经 {@link #setOnReasoning}
     * 交给编排器，只进断线恢复日志与 {@code ProjectAiMessage.reasoning} 这一列（dev-board#1060）。
     */
    @Override
    public void onReasoning(String reasoningDelta) {
        if (terminated.get() || cancelled() || reasoningDelta == null || reasoningDelta.isEmpty()) return;
        inTurn(false, () -> reason(reasoningDelta));
    }

    private void reason(String reasoningDelta) {
        if (cancelled()) return;
        lastActivityNanos = now();
        lastByteNanos = lastActivityNanos;
        streamedAnyReasoning = true;
        noteFirstByte("reasoning");
        if (onReasoning != null) {
            onReasoning.accept(reasoningDelta);
        }
        sendSse("reasoning_delta", "{\"content\":\"" + escapeJson(reasoningDelta) + "\"}");
    }

    /**
     * 传输层保活注释：只刷新看门狗，不产生任何事件。
     *
     * <p>取消之后不再刷新——这一轮正在收尾，没有理由再替它续命。
     */
    @Override
    public void onToolCallDelta() {
        if (terminated.get() || cancelled()) return;
        lastActivityNanos = now();
        lastByteNanos = lastActivityNanos;
        streamedAnyToolCall = true;
    }

    @Override
    public void onKeepAlive() {
        if (terminated.get() || cancelled()) return;
        lastActivityNanos = now();
        keepAliveSeen = true;
    }

    @Override
    public void bindProviderRequeue(int afterSeconds, java.util.function.BooleanSupplier requeue) {
        this.requeueAfterSeconds = afterSeconds;
        this.providerRequeue = requeue;
    }

    @Override
    public void bindStallRequeue(java.util.function.BooleanSupplier requeue) {
        this.stallRequeue = requeue;
    }

    /** 窗口内提前换家的静默秒数；0 = 关（编排器从 {@code ai.stream.pre-text-stall-seconds} 传入）。 */
    public void setPreTextStallSeconds(int seconds) {
        this.preTextStallSeconds = Math.max(0, seconds);
    }

    /**
     * 提前换家的窗口：开关打开、本轮允许且还没换过、已有正文增量但全是空白、没有任何思考或工具参数增量。
     * 思考型模型长时间静默思考、生成长工具参数中途静默都不在窗口内，照旧按停滞时限。
     */
    private boolean inPreTextStallWindow() {
        return preTextStallSeconds > 0 && stallRequeue != null && stallRequeueAllowed && !stallRequeueFired.get()
                && streamedAnyToken && !streamedAnyReasoning && !streamedAnyToolCall && contentCharsSeen.get() == 0;
    }

    /** 编排器按轮次放行「出字后停滞换家」：只有一次回合的第一轮为 true（dev-board#2233）。 */
    public void setStallRequeueAllowed(boolean allowed) {
        this.stallRequeueAllowed = allowed;
    }

    /**
     * 出字后停滞判定（看门狗到时限时调；测试直接调）。命中且通道确实重发了返回 true，看门狗不再报错。
     *
     * <p>条件缺一不可：编排器放行（第一轮）、通道给了动作、本轮还没换过、正文没出过非空白字符。
     * 思考增量不拦：重发后思考卡会再出一段，只是多看一遍，不会写进正文或文档。
     */
    boolean checkStallRequeue(long idleSec) {
        java.util.function.BooleanSupplier action = stallRequeue;
        if (action == null || !stallRequeueAllowed || stallRequeueFired.get()) return false;
        if (terminated.get() || cancelled() || contentCharsSeen.get() > 0) return false;
        if (!stallRequeueFired.compareAndSet(false, true)) return false;
        String from = providerForLog();
        if (!action.getAsBoolean()) return false;
        log.warn("Stream conv={} model={} provider={} stalled for {}s with no content shown, requeued on another provider",
                conversationId, modelId, from, idleSec);
        lastActivityNanos = now();
        lastByteNanos = lastActivityNanos;
        upstreamProvider = null;
        sendSse("provider_retry", "{\"from\":\"" + escapeJson(from) + "\"}");
        return true;
    }

    /**
     * 首字节前排队判定（看门狗每 5 秒调一次；测试直接调）。命中且通道确实重发了返回 true。
     *
     * <p>条件缺一不可：通道给了换家动作、本轮还没换过、一个真字节（正文或思考）都没到、
     * 至少收到过一次保活（连不上的情形交给首字节时限，不在这里换家）、从上弦起已过阈值。
     */
    boolean checkProviderRequeue() {
        java.util.function.BooleanSupplier action = providerRequeue;
        if (action == null || requeueAfterSeconds <= 0 || requeueFired.get()) return false;
        if (terminated.get() || cancelled() || streamedAnyToken || streamedAnyReasoning || streamedAnyToolCall || !keepAliveSeen) return false;
        if (roundStartNanos == 0L) return false;
        long waitedSec = (now() - roundStartNanos) / 1_000_000_000L;
        if (waitedSec < requeueAfterSeconds) return false;
        if (!requeueFired.compareAndSet(false, true)) return false;
        String from = providerForLog();
        if (!action.getAsBoolean()) return false;
        log.warn("Stream conv={} model={} provider={} got only keep-alive for {}s before first byte, requeued on another provider",
                conversationId, modelId, from, waitedSec);
        // 重发的那一次重新起算首字节时限；TTFT 仍从最初上弦算（用户真实等待）
        lastActivityNanos = now();
        keepAliveSeen = false;
        upstreamProvider = null;
        sendSse("provider_retry", "{\"from\":\"" + escapeJson(from) + "\"}");
        return true;
    }

    /**
     * 提示缓存命中情况：打一条 info 日志，并记下来在本轮 {@code recordUsage} 时随 {@code token_usage} 行落库
     * （{@code cachedTokens / cacheWriteTokens}，供评测与成本分析用），<b>不参与计费</b>。
     *
     * <p>BYOK 的成本估算仍按 {@link AllowedModels} 的单价表算全价，命中缓存的轮次会偏高
     * （已知偏差，见 {@code TokenUsageService.calculateCost} 的注释）；平台通道走真实扣费对账，
     * 天然精确。把缓存读价建模进单价表是另一张卡，这里只提供「到底有没有命中」的判据——
     * 没有它，system prompt 里任何一个每轮变化的字节都会让缓存永久不命中而无人知晓。
     */
    @Override
    public void onCacheUsage(int promptTokens, int cachedTokens, int cacheWriteTokens) {
        this.cachedTokens = cachedTokens;
        this.cacheWriteTokens = cacheWriteTokens;
        log.info("Prompt cache conv={} model={} provider={} promptTokens={} cachedTokens={} cacheWriteTokens={}",
                conversationId, modelId, LogSafe.provider(providerForLog()), promptTokens, cachedTokens, cacheWriteTokens);
    }

    /** 本轮上游回报的缓存读/写 token 数；null = 上游没回缓存字段。handler 每轮新建，不需跨轮清零。 */
    private volatile Integer cachedTokens;
    private volatile Integer cacheWriteTokens;
    /** OpenRouter 回报的本次实扣（美元）；null = 没回或不是 OpenRouter 通道（dev-board#2512）。 */
    private volatile java.math.BigDecimal providerCost;

    @Override
    public void onProviderCost(java.math.BigDecimal costUsd) {
        this.providerCost = costUsd;
    }

    /** 交办运行的花费闸（编排器设）：换家重发之前再判一次。 */
    private volatile java.util.function.BooleanSupplier resendCheck;

    public void setResendCheck(java.util.function.BooleanSupplier check) {
        this.resendCheck = check;
    }

    @Override
    public boolean mayResend() {
        java.util.function.BooleanSupplier check = resendCheck;
        return check == null || check.getAsBoolean();
    }

    /**
     * 上游供应商：同一个模型在 OpenRouter 上可能有十几家供应商，首字慢/断流常常只是某一家在排队。
     * 只进诊断日志，不进埋点、不落库。
     */
    @Override
    public void onProvider(String provider) {
        if (provider != null && !provider.isBlank()) upstreamProvider = provider;
    }

    /** 日志里的供应商名；本轮没拿到（Ollama、脚本模型、上游没带）写 unknown。 */
    String providerForLog() {
        String p = upstreamProvider;
        return p == null ? "unknown" : p;
    }

    public boolean hasStreamedReasoning() {
        return streamedAnyReasoning;
    }

    // ==================== Editor Stream Filtering Logic（过滤后实时写入编辑器文档；SSE 事件名 doc_stream_data，见 AgentOrchestrator） ====================
    
    // Buffer for editor stream parser to handle split tags
    private final StringBuilder editorStreamBuffer = new StringBuilder();
    // Set of tags that should be hidden from the editor stream (but content might be hidden too?)
    // Protocol:
    // <thinking>...</thinking> -> Hide ALL
    // <process>...</process> -> Hide ALL
    // <tool_code>...</tool_code> -> Hide ALL
    // <tool_output>...</tool_output> -> Hide ALL
    // <question>...</question> -> Hide ALL
    // <walkthrough>...</walkthrough> -> Hide ALL
    // <title>...</title> -> Hide ALL
    // <artifact>...</artifact> -> Hide ALL
    // <final>Content</final> -> Chat summary only; hide from the document stream.
    
    // We maintain a stack of open hidden tags.
    // If stack is empty, we are in "Display Mode" (mostly). 
    // Final reports use the same hidden-block rule as other chat-only content.
    
    private boolean isInsideHiddenTag = false;
    private String currentHiddenTagName = null;
    
    // Tags that should hide their content completely
    private static final java.util.Set<String> HIDDEN_CONTENT_TAGS = java.util.Set.of(
        "thinking", "process", "tool_code", "tool_output", 
        "question", "walkthrough", "title", "artifact", "final",
        "bubble_type" // Also hide bubble control tags
    );
    
    /**
     * 整段文本里编辑器可见的部分：与 {@link #processEditorStream} 同一套隐藏标签（块整段去掉，未闭合的去到结尾），
     * 其余原样。用 indexOf 扫描，不用正则剥标签。
     */
    static String editorVisible(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            int lt = text.indexOf('<', i);
            if (lt < 0) {
                out.append(text, i, text.length());
                break;
            }
            out.append(text, i, lt);
            int gt = text.indexOf('>', lt);
            if (gt < 0) {
                out.append(text, lt, text.length());
                break;
            }
            String inner = text.substring(lt + 1, gt).trim();
            boolean closing = inner.startsWith("/");
            String name = (closing ? inner.substring(1) : inner).split("[\\s/]", 2)[0];
            if (!HIDDEN_CONTENT_TAGS.contains(name)) {
                out.append('<');
                i = lt + 1;
                continue;
            }
            if (closing || inner.endsWith("/")) {
                i = gt + 1;
                continue;
            }
            int end = text.indexOf("</" + name + ">", gt);
            i = end < 0 ? text.length() : end + name.length() + 3;
        }
        return out.toString();
    }

    private void processEditorStream(String token) {
        if (onEditorStream == null) return;
        
        editorStreamBuffer.append(token);
        
        while (editorStreamBuffer.length() > 0) {
            // If we are NOT inside a hidden tag, we look for start of ANY tag
            if (!isInsideHiddenTag) {
                int ltIndex = editorStreamBuffer.indexOf("<");
                if (ltIndex == -1) {
                    // No tags in buffer, safe to emit all
                    String text = editorStreamBuffer.toString();
                    emitEditorText(text);
                    editorStreamBuffer.setLength(0);
                    return;
                } else {
                    // Valid text before the tag
                    if (ltIndex > 0) {
                        emitEditorText(editorStreamBuffer.substring(0, ltIndex));
                        editorStreamBuffer.delete(0, ltIndex);
                        // Now buffer starts with '<'
                    }
                    
                    // Check if we have enough chars to identify the tag
                    // Need at least "<x" or "</x"
                    if (editorStreamBuffer.length() < 2) {
                        return; // Wait for more data
                    }
                    
                    // Determine if it's a start tag or end tag
                    boolean isEndTag = editorStreamBuffer.charAt(1) == '/';
                    
                    // Try to find the closing '>'
                    int gtIndex = editorStreamBuffer.indexOf(">");
                    if (gtIndex == -1) {
                        // Tag not fully received yet
                        // Safety cap: if buffer gets too huge without '>', force flush?
                         if (editorStreamBuffer.length() > 1000) {
                             // Something wrong, just flush to avoid memory issues, though it might break protocol.
                             // But for the editor stream, better to show garbage than crash.
                             emitEditorText(editorStreamBuffer.toString());
                             editorStreamBuffer.setLength(0);
                         }
                        return; // Wait for more data
                    }
                    
                    // We have a full tag: <...>
                    String fullTag = editorStreamBuffer.substring(0, gtIndex + 1);
                    String tagName = extractTagName(fullTag);
                    
                    if (HIDDEN_CONTENT_TAGS.contains(tagName)) {
                        if (!isEndTag) {
                            // Start of a hidden block
                            isInsideHiddenTag = true;
                            currentHiddenTagName = tagName;
                        }
                        // If it's an end tag of a hidden block, typically we shouldn't see it if we are not inside one?
                        // Unless it's unbalanced. Just ignore/strip it.
                    } else {
                        // Unknown tag (maybe <b> or markdown formatting?)
                        // If it's not a protocol tag, we might want to keep it?
                        // But System Prompt says "Output RAW XML tags directly". 
                        // It usually means specific control tags. 
                        // Ideally, we should strip ALL xml-like tags that look like protocol, 
                        // but keep things that might be part of the document (though Markdown doc shouldn't have HTML).
                        // Safety: Strip it if it looks like our protocol tags. 
                        // Let's rely on HIDDEN_CONTENT_TAGS + final.
                        // If it's truly unknown (e.g. <br>), let's pass it through?
                        // Actually, for a .docx, raw HTML tags might appear as text.
                        // Let's pass unknown tags through as text.
                        if (!"final".equals(tagName) && !HIDDEN_CONTENT_TAGS.contains(tagName)) {
                            emitEditorText(fullTag); 
                        }
                    }
                    
                    // Remove the processed tag from buffer
                    editorStreamBuffer.delete(0, gtIndex + 1);
                }
            } else {
                // Inside Hidden Tag -> Look for the specific closing tag </tagName>
                // OR self-closing />? (Protocol uses full tags mostly, except bubble_type/artifact sometimes?)
                // Assuming standard </name>
                
                String closeTag = "</" + currentHiddenTagName + ">";
                int closeIndex = editorStreamBuffer.indexOf(closeTag);
                
                if (closeIndex == -1) {
                    // Check for self-closing if strictly required? 
                    // <bubble_type ... />
                    if ("bubble_type".equals(currentHiddenTagName)) {
                         int selfClose = editorStreamBuffer.indexOf("/>");
                         if (selfClose != -1) {
                             editorStreamBuffer.delete(0, selfClose + 2);
                             isInsideHiddenTag = false;
                             currentHiddenTagName = null;
                             return;
                         }
                    }
                    
                    // Not found, discard all buffer content (it's hidden!)
                    // BUT be careful about partial tags at the end.
                    // We can safely discard everything UP TO the last '<' to be safe?
                    // Or just keep a small window?
                    // To be safe: discard everything except the last few chars that might start the closing tag.
                    if (editorStreamBuffer.length() > closeTag.length() * 2) {
                        editorStreamBuffer.delete(0, editorStreamBuffer.length() - closeTag.length());
                    }
                    return; // Wait for more data
                } else {
                    // Found closing tag!
                    // Discard everything up to and including the closing tag
                    editorStreamBuffer.delete(0, closeIndex + closeTag.length());
                    isInsideHiddenTag = false;
                    currentHiddenTagName = null;
                }
            }
        }
    }
    
    private String extractTagName(String tag) {
        // Remove <, </, > and attributes
        String content = tag.startsWith("</") ? tag.substring(2) : tag.substring(1);
        if (content.endsWith(">")) content = content.substring(0, content.length() - 1);
        
        // Handle <name attr="..."> or <name>
        int spaceIdx = content.indexOf(' ');
        if (spaceIdx != -1) {
            return content.substring(0, spaceIdx);
        }
        return content;
    }

    private void emitEditorText(String text) {
        if (onEditorStream != null && text != null && !text.isEmpty()) {
            onEditorStream.accept(text);
        }
    }
    
    private void processBuffer(String token) {
        // Accumulate full response for final saving
        fullContentBuilder.append(token);
        
        buffer.append(token);
        
        String content = buffer.toString();
        
        // 1. Check for complete <bubble_type ... /> tag
        if (content.contains("<bubble_type")) {
             int start = content.indexOf("<bubble_type");
             int end = content.indexOf("/>", start);
             
             if (end != -1) {
                  // Captured full tag
                  String tag = content.substring(start, end + 2);
                  
                  // Extract mode
                  String mode = "chat"; 
                  if (tag.contains("mode=\"execution\"")) mode = "execution";
                  else if (tag.contains("mode=\"plan\"")) mode = "plan";
                  else if (tag.contains("mode=\"chat\"")) mode = "chat";
                  
                  if (!isBubbleStarted) {
                      startBubble(mode);
                  }
                  
                  // Flush content BEFORE the tag if any
                  if (start > 0) {
                      emitText(content.substring(0, start));
                  }
                  
                  // Remove tag from buffer
                  buffer.delete(0, end + 2);
                  
                  // Flush remainder immediately
                  if (buffer.length() > 0) {
                      emitText(buffer.toString());
                      buffer.setLength(0);
                  }
                  return;
             }
        }
        
        // 2. Check for complete <artifact ...>...</artifact> tag
        // We need to support content inside artifact, so it has start and end tag
        if (content.contains("<artifact") && content.contains("</artifact>")) {
             int start = content.indexOf("<artifact");
             int end = content.indexOf("</artifact>", start);
             
             if (end != -1) {
                  // Captured full artifact block
                  int endTagLen = 11; // </artifact>
                  String rawArtifact = content.substring(start, end + endTagLen);
                  
                  // Parse type
                  // <artifact type="task_list">...</artifact>
                  String type = "task_list"; // default
                  int typeStart = rawArtifact.indexOf("type=\"");
                  if (typeStart != -1) {
                      int typeEnd = rawArtifact.indexOf("\"", typeStart + 6);
                      if (typeEnd != -1) {
                          type = rawArtifact.substring(typeStart + 6, typeEnd);
                      }
                  }
                  
                  // Extract content
                  // Find end of opening tag
                  int openTagEnd = rawArtifact.indexOf(">");
                  String innerContent = "";
                  if (openTagEnd != -1) {
                       innerContent = rawArtifact.substring(openTagEnd + 1, rawArtifact.length() - endTagLen);
                  }
                  
                  // Emit Artifact Event
                  // We treat this as a "create" operation
                  String artifactId = UUID.randomUUID().toString();
                  streamedArtifacts.add(new String[] {artifactId, type});
                  // Clean content a bit? keep newlines
                  String jsonContent = escapeJson(innerContent);
                  
                  // Spec v1.7 Artifact Event Structure
                  String artifactEvent = String.format(
                      "{\"operation\":\"create\", \"id\":\"%s\", \"type\":\"%s\", \"status\":\"draft\", \"data\":{\"content\":\"%s\"}}",
                      artifactId, type, jsonContent
                  );
                  // 合并窗口里可能还攒着这一段之前的正文，必须先发出去再发 artifact，
                  // 否则前端会看到「产物先到、它前面那句话后到」
                  flushPendingText();
                  sendSse("artifact", artifactEvent);
                  
                  // Flush text before artifact
                  if (start > 0) emitText(content.substring(0, start));
                  
                  // Remove artifact from buffer
                  buffer.delete(0, end + endTagLen);
                  
                  // Flush remainder
                  if (buffer.length() > 0) {
                      emitText(buffer.toString());
                      buffer.setLength(0);
                  }
                  return;
             }
        }

        // 3. Check for potential start of ANY tag (<)
        int firstLT = buffer.indexOf("<");
        
        if (firstLT == -1) {
            // No tag start present. Safe to flush EVERYTHING.
            if (!isBubbleStarted) startBubble("chat");
            emitText(buffer.toString());
            buffer.setLength(0);
            return;
        }
        
        // 4. Flush text before tag
        if (firstLT > 0) {
            if (!isBubbleStarted) startBubble("chat");
            emitText(buffer.substring(0, firstLT));
            buffer.delete(0, firstLT);
            // Buffer now starts with '<'
        }
        
        // 5. Buffer starts with <. Check if it matches known prefixes.
        String currentBuffer = buffer.toString();
        boolean potentialMatch = false;
        
        // Check alignment with <bubble_type
        if (checkPrefix(currentBuffer, "<bubble_type")) potentialMatch = true;
        // Check alignment with <artifact
        else if (checkPrefix(currentBuffer, "<artifact")) potentialMatch = true;
        // Check alignment with </artifact (if split across chunks)
        else if (checkPrefix(currentBuffer, "</artifact")) potentialMatch = true;
        
        if (!potentialMatch) {
            // Not a control tag, just text (e.g. <div>)
            if (!isBubbleStarted) startBubble("chat");
            emitText(currentBuffer);
            buffer.setLength(0);
            return;
        }

        // 6. It matches a prefix. Wait for more data?
        // If buffer is too huge, we might have to flush even if incomplete to avoid OOM or hang
        // Artifacts can be large, so we might need a larger buffer OR a streaming state machine for artifacts.
        // For now, let's bump buffer size just for artifacts or assume they fit in memory? 
        // Actually, if artifact is huge, waiting for </artifact> in a single String buffer is risky.
        // But user asked for "show TDlist", usually small. 
        // Let's cap at larger limit (e.g. 2KB) or implement streaming artifact?
        // For MVP, lets just bump header buffer detection to 50, but we allow buffer to grow for artifact?
        // Risky. But let's keep it simple for now as requested.
        
        if (buffer.length() > 2000) {
             // Too large, probably not a control tag or we can't buffer it all. Flush.
             if (!isBubbleStarted) startBubble("chat");
             emitText(buffer.toString());
             // We lost the parsing capability for this large chunk, but avoided crash.
             buffer.setLength(0); 
        }
    }
    
    private boolean checkPrefix(String buffer, String prefix) {
        int len = Math.min(buffer.length(), prefix.length());
        return buffer.substring(0, len).equals(prefix.substring(0, len));
    }

    // ==================== text_delta 合流（dev-board#812 K32 ⑨，审查 C-14） ====================
    // 通道层对每个模型 token 回调一次 onNext，于是一条 3000 token 的回答 =
    // 3000 次 JSON 转义 + 3000 次重放缓冲入队/裁剪 + 3000 个 HTTP chunk，
    // 前端再对应 3000 次事件分派与 3000 次响应式写入。单条成本很低，但这是整条链路上
    // 被放大倍数最高的一段，也是前端那几条性能问题的乘数。
    //
    // **选后端合并而不是前端合并**：前端合并只省 Vue 那一半，后端这三笔照付，
    // 而且 SSE 重放缓冲的条数（按条裁剪）一点都降不下来——断线重连要补发的量还是那么大。
    // 后端合并两头都省，前端一个字都不用改（事件语义没变，仍然是「把 content 追加上去」）。
    //
    // **第一条不进窗口**：首字节的感知速度绝不能因为省钱而变慢，所以本轮第一段文本立即发。
    // 之后按「16ms 窗口或累计 200 字符，谁先到」合并。

    /** 合流窗口。16ms ≈ 一帧：比它更细的推送前端也渲染不出来。 */
    private static final long COALESCE_WINDOW_MS = 16;
    /** 窗口没到但已经攒够这么多字符就先发，免得大 chunk 被硬压成 16ms 一拍。 */
    private static final int COALESCE_MAX_CHARS = 200;

    /**
     * 兜底 flush 的调度器。
     *
     * <p><b>刻意不复用 {@link #WATCHDOG}</b>：那条单线程跑的是「判流有没有死」的轻量检查，
     * 而 flush 里要做 {@code emitter.send}——写 servlet 输出流，慢客户端上会阻塞。
     * 混在一起的话一个卡住的浏览器就能把全进程的流看门狗拖停，
     * 那正是看门狗本身要防的故障。
     *
     * <p>绝大多数 flush 其实不走这里：合并主要由生产者线程（OkHttp 回调）上的
     * 字符数/时间判断触发，也就是今天每个 token 发送所在的同一条线程。
     * 这个调度器只负责「停了、但缓冲里还剩一小截」那一种尾巴。
     */
    private static final java.util.concurrent.ScheduledExecutorService COALESCE_FLUSHER =
            java.util.concurrent.Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "sse-text-coalesce");
                t.setDaemon(true);
                return t;
            });

    private final StringBuilder pendingText = new StringBuilder();
    /** 本轮是否已经发过第一条 text_delta（第一条不进窗口）。 */
    private boolean firstTextEmitted = false;
    /** 当前这批 pending 文本里第一个字符入队的时刻。 */
    private long pendingSinceNanos = 0L;
    private java.util.concurrent.ScheduledFuture<?> coalesceFuture;

    private void emitText(String text) {
        if (text == null || text.isEmpty()) return;
        synchronized (pendingText) {
            if (!firstTextEmitted) {
                // 首字节的感知速度不许因为省钱而变慢
                firstTextEmitted = true;
                sendTextDeltaNow(text);
                return;
            }
            if (pendingText.length() == 0) {
                pendingSinceNanos = System.nanoTime();
            }
            pendingText.append(text);
            boolean windowElapsed =
                    System.nanoTime() - pendingSinceNanos >= COALESCE_WINDOW_MS * 1_000_000L;
            if (pendingText.length() >= COALESCE_MAX_CHARS || windowElapsed) {
                // 生产者线程上就地发——与改造前每个 token 的发送落在同一条线程上
                flushPendingTextLocked();
                return;
            }
            if (coalesceFuture == null) {
                coalesceFuture = COALESCE_FLUSHER.schedule(this::flushPendingText,
                        COALESCE_WINDOW_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
    }

    /**
     * 把攒着的文本发出去。
     *
     * <p><b>每一个会改变事件顺序的地方都必须先调它</b>：artifact、token_usage、bubble_end、
     * error 与编排器的终态处置都排在 text_delta 之后，漏掉一处就会出现
     * 「气泡已经结束了，正文才姗姗来迟」——而且只在合并窗口恰好没到期时偶发。
     */
    void flushPendingText() {
        synchronized (pendingText) {
            flushPendingTextLocked();
        }
    }

    private void flushPendingTextLocked() {
        java.util.concurrent.ScheduledFuture<?> f = coalesceFuture;
        if (f != null) {
            f.cancel(false);
            coalesceFuture = null;
        }
        if (pendingText.length() == 0) return;
        String merged = pendingText.toString();
        pendingText.setLength(0);
        sendTextDeltaNow(merged);
    }

    private void sendTextDeltaNow(String text) {
        sendSse("text_delta", "{\"content\":\"" + escapeJson(text) + "\"}");
    }

    @Override
    public void onComplete(Response<AiMessage> response) {
        // 终态幂等：看门狗可能已抢先终止本轮
        inTurn(true, () -> complete(response));
    }

    private void complete(Response<AiMessage> response) {
        cancelWatchdog();
        release(true);
        response = inKeptForms(response);
        // Flush remaining buffer
        if (buffer.length() > 0) {
            emitText(buffer.toString());
        }
        
        // Flush remaining editor stream buffer
        if (editorStreamBuffer.length() > 0) {
            // If we are left with something in buffer, it might be incomplete tag or content
            // Emit it if not inside hidden tag
            if (!isInsideHiddenTag) {
                emitEditorText(editorStreamBuffer.toString());
            }
        }
        
        reportUsage(response.tokenUsage());

        // Callback if supplied (for Loop)
        // 注意：如果有回调，说明可能还有后续循环（工具调用），不要在这里发送 bubble_end
        // bubble_end 应该在整个循环真正结束时由 AgentOrchestrator 发送
        if (onCompleteCallback != null) {
            log.info("Response completed for {} ({} chars)", conversationId, fullContentBuilder.length());
            EvalTranscript.write("Response completed for {}. Full content:\n{}", conversationId, fullContentBuilder);
            flushPendingText();
            onCompleteCallback.accept(response);
        } else {
            // 没有回调，说明是简单的单次响应，发送 bubble_end
            flushPendingText();
            sendSse("bubble_end", "{\"status\":\"finished\"}");
        }
    }

    /** 本次请求的用量：发给前端并记账。每个 handler 只有一个终态（terminated），所以至多记一次。 */
    private void reportUsage(dev.langchain4j.model.output.TokenUsage usage) {
        // Emit Token Usage to Frontend
        if (usage != null) {
            int promptTokens = usage.inputTokenCount() != null ? usage.inputTokenCount() : 0;
            int completionTokens = usage.outputTokenCount() != null ? usage.outputTokenCount() : 0;
            int totalTokens = usage.totalTokenCount() != null ? usage.totalTokenCount() : (promptTokens + completionTokens);
            
            // platform：平台通道按余额（¥）扣费，token 数对律师没有意义，前端改给「查看用量」（Q24）
            boolean platform = tokenUsageService != null && tokenUsageService.isPlatformChannel();
            String usageJson = String.format(
                "{\"promptTokens\":%d,\"completionTokens\":%d,\"totalTokens\":%d,\"platform\":%b%s}",
                promptTokens, completionTokens, totalTokens, platform,
                platform && runId != null ? ",\"runId\":\"" + runId + "\"" : ""
            );
            flushPendingText();
            sendSse("token_usage", usageJson);
        }
        
        // Record Usage
        if (usage != null) {
            // This runs on the HTTP client's thread, before the turn's scope is set up again
            PlatformTurnScope.run(turnTag, () -> TokenUsageService.billedTo(billedTo, () -> tokenUsageService.recordUsage(
                Long.parseLong(projectId), userId, modelId, usage, conversationId,
                cachedTokens, cacheWriteTokens, providerCost
            )));
        }
    }

    /** 这一轮没有给出回答、但编排器有现成的话可说（只写说明的那一轮，dev-board#2281）：当成空回答走正常收尾。 */
    void completeWithoutAnswer() {
        onCompleteCallback.accept(Response.from(AiMessage.from("")));
    }
    
    // Callback Interface
    private java.util.function.Consumer<Response<AiMessage>> onCompleteCallback;
    public void setOnComplete(java.util.function.Consumer<Response<AiMessage>> callback) {
        this.onCompleteCallback = callback;
    }

    // 错误回调（由 AgentOrchestrator 注入，用于在流式出错时清理编排器状态并关闭 emitter）
    private java.util.function.Consumer<Throwable> onErrorCallback;
    public void setOnError(java.util.function.Consumer<Throwable> callback) {
        this.onErrorCallback = callback;
    }

    @Override
    public void onError(Throwable error) {
        // 终态幂等：真实回调与看门狗超时可能竞争，只允许第一个进入。
        // 看门狗的收尾可能轮到流线程来跑，本轮的语言要跟过去
        String language = com.checkba.service.AppLanguageScope.current();
        inTurn(true, () -> com.checkba.service.AppLanguageScope.run(language, () -> fail(error)));
    }

    private void fail(Throwable error) {
        cancelWatchdog();
        release(false);
        log.error("Stream error for {} model={} provider={}", conversationId, modelId, LogSafe.provider(providerForLog()), LogSafe.trace(error));
        // 没有给出回答的请求照样计费（dev-board#2894）：按给出空回答的这个模型记账，之后换不换模型都不影响
        var empty = LlmErrorClassifier.emptyAnswer(error);
        if (empty != null) {
            try {
                reportUsage(empty.tokenUsage());
            } catch (RuntimeException e) {
                log.warn("Usage of an empty answer was not recorded for {}: {}", conversationId, LogSafe.why(e));
            }
        }
        // 有编排器回调时把错误处置完全交给它：瞬时错误可能走自动重试，
        // 此时不能先发 error 事件（前端会渲染"执行中断"），是否发由回调决定。
        if (onErrorCallback != null) {
            flushPendingText();
            onErrorCallback.accept(error);
        } else {
            // 无回调（单次响应）：保持旧行为——发 error 并关流，
            // 否则 SSE 连接会挂到 30 分钟超时、前端永久显示加载态。
            flushPendingText();
            sendSse("error", "Stream Error: " + error.getMessage());
            if (currentRunGate.getAsBoolean()) {
                sseEmitterService.close(conversationId, connectionEpoch);
            }
        }
    }
    
    private void startBubble(String type) {
        this.isBubbleStarted = true;
        this.currentBubbleId = UUID.randomUUID().toString();
        // Send bubble_start
        sendSse("bubble_start", "{\"bubbleId\":\"" + currentBubbleId + "\", \"type\":\"" + type + "\"}");
    }
    
    /**
     * SSE 载荷是手工拼的 JSON 串，这里必须把 JSON 规范要求的字符全转义掉。
     *
     * <p>此前只处理了 {@code \ " \n \r}：模型正文里出现一个真制表符（写 Makefile /
     * Go / 缩进代码块时是常态）就会拼出非法 JSON，前端 text_delta 解析失败后回落成
     * 「把整段 {"content":"..."} 信封当正文渲染」，artifact 事件则被整条丢弃。
     * U+0000..U+001F 全区间都要转义，规范如此。
     */
    static String escapeJson(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
