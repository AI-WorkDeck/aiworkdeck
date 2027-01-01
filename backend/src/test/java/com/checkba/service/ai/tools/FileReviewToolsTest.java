// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.FileReadLedger;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.file.ProjectFileTextExtractor;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * review_files（dev-board#2467，走查 AG1）：范围内每一份都要有结论；漏答的单独重问；打不开的记为未读；
 * 回执第一行是覆盖情况，没读全时明确不许说「共 N 份」。模型用一个按正文判断的假核查员代替。
 */
class FileReviewToolsTest {

    private final ProjectFileRepository repo = Mockito.mock(ProjectFileRepository.class);
    private final ProjectFileTextExtractor extractor = Mockito.mock(ProjectFileTextExtractor.class);
    private final ChatModelFactory models = Mockito.mock(ChatModelFactory.class);
    private final TokenUsageService usage = Mockito.mock(TokenUsageService.class);
    private final FileReviewTools tools = new FileReviewTools(repo, extractor, models, usage);

    @AfterEach
    void clear() {
        ProjectContextHolder.clear();
    }

    private static ProjectFile row(long id, String name, Long parentId, boolean folder) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setName(name);
        f.setParentId(parentId);
        f.setProjectId(7L);
        f.setIsFolder(folder);
        f.setFileType(folder ? "folder" : "docx");
        return f;
    }

    /** 假核查员：正文里有「实际控制人保持不变」或「控制权」就判命中，并原样摘出那一句。dropFirst 时第一次漏答包里第一份。 */
    private static ChatLanguageModel judge(AtomicBoolean dropFirst, List<String> prompts) {
        return new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                String prompt = ((UserMessage) messages.get(0)).singleText();
                synchronized (prompts) { prompts.add(prompt); }
                Matcher m = Pattern.compile("<<<([0-9a-f]+#(\\d+))>>> [^\\n]*\\n([^<]*)").matcher(prompt);
                List<String> out = new ArrayList<>();
                boolean drop = dropFirst.getAndSet(false);
                while (m.find()) {
                    int k = Integer.parseInt(m.group(2));
                    if (drop && k == 1) continue;
                    String body = m.group(3);
                    // 实测 qwen3.7-flash 会把分隔行整段抄成编号（"k":"<tag>#3"）：单号照这样写，双号写数字
                    String kv = k % 2 == 1 ? "\"" + m.group(1) + "\"" : String.valueOf(k);
                    Matcher q = Pattern.compile("[^。\\n]*(?:实际控制人保持不变|控制权)[^。\\n]*").matcher(body);
                    out.add(q.find()
                            ? "{\"k\":" + kv + ",\"found\":true,\"clause\":\"第3条\",\"quote\":\"" + q.group() + "\",\"note\":\"可解除\"}"
                            : "{\"k\":" + kv + ",\"found\":false,\"clause\":\"\",\"quote\":\"\",\"note\":\"\"}");
                }
                return Response.from(AiMessage.from("[" + String.join(",", out) + "]"));
            }
        };
    }

    private Map<Long, String> dataroom() throws IOException {
        Map<Long, String> texts = new LinkedHashMap<>();
        texts.put(11L, "第3条 控制权变更\n如甲方实际控制人发生变更，乙方有权解除。");
        texts.put(12L, "第5条 其他约定\n甲方承诺实际控制人保持不变；如有变化，视为根本违约。");
        texts.put(13L, "第5条 保密\n双方应保密。");
        texts.put(14L, "不动产权证书 苏(2024)第001号");
        List<ProjectFile> rows = new ArrayList<>();
        rows.add(row(1L, "01-重大合同", null, true));
        rows.add(row(11L, "XH-HT-012.docx", 1L, false));
        rows.add(row(12L, "XH-HT-020.docx", 1L, false));
        rows.add(row(13L, "XH-HT-021.docx", 1L, false));
        rows.add(row(14L, "不动产权证书-007.docx", null, false));
        rows.add(row(15L, "加密.docx", null, false));
        when(repo.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(rows);
        when(extractor.extractText(any())).thenAnswer(inv -> {
            ProjectFile f = inv.getArgument(0);
            if (f.getId() == 15L) throw new IOException(new org.apache.tika.exception.EncryptedDocumentException("locked"));
            return texts.get(f.getId());
        });
        when(models.modelIdOf(any())).thenReturn("aux");
        return texts;
    }

    @Test
    @DisplayName("每份都读、都有结论：换了说法的条款也找到；打不开的记为未读，覆盖句写「已读 4 / 5 份」且不许说共 N 份")
    void everyFileReadAndCoverageIsHonest() throws Exception {
        dataroom();
        ProjectContextHolder.setProjectId("7");
        List<String> prompts = new ArrayList<>();
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(judge(new AtomicBoolean(false), prompts));

        String out = tools.review_files("控制权变更条款", null);

        assertTrue(out.startsWith("已读 4 / 5 份，1 份没能读"), out);
        assertTrue(out.contains("不能写「共 N 份」"), out);
        assertTrue(out.contains("有相关内容的 2 份"), out);
        assertTrue(out.contains("01-重大合同/XH-HT-012.docx (fileId=11)"), out);
        assertTrue(out.contains("01-重大合同/XH-HT-020.docx (fileId=12)"), "实际控制人保持不变也算：" + out);
        assertTrue(out.contains("未发现相关内容的 2 份"), out);
        assertTrue(out.contains("加密.docx (fileId=15)：文件已加密"), out);
        assertTrue(prompts.get(0).contains("实际控制人保持不变"), "同义说法要交给核查员：" + prompts.get(0));
    }

    @Test
    @DisplayName("助理对话的可读范围跟到读取与核查两个线程池里（dev-board#2588）")
    void readableProjectsFollowTheWorkerThreads() throws Exception {
        dataroom();
        java.util.function.LongPredicate readable = id -> id == 7L;
        List<Object> seen = java.util.Collections.synchronizedList(new ArrayList<>());
        Mockito.doAnswer(inv -> {
            seen.add(ProjectContextHolder.getReadableProjects() == readable);
            return "第3条 控制权变更";
        }).when(extractor).extractText(any());
        ChatLanguageModel judge = judge(new AtomicBoolean(false), new ArrayList<>());
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                seen.add(ProjectContextHolder.getReadableProjects() == readable);
                return judge.generate(messages);
            }
        });
        ProjectContextHolder.setProjectId("7");
        ProjectContextHolder.setReadableProjects(readable);

        tools.review_files("控制权变更条款", null);

        assertTrue(seen.size() > 5, "五份文件加至少一次核查：" + seen);
        assertFalse(seen.contains(false), seen.toString());
    }

    @Test
    @DisplayName("每份一行可列成表：结论与要做单独成栏，字段里的竖线和换行不拆行；未读排在未发现名单之前")
    void eachHitIsOneTableRowWithResultAndTodo() throws Exception {
        dataroom();
        ProjectContextHolder.setProjectId("7");
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                String prompt = ((UserMessage) messages.get(0)).singleText();
                Matcher m = Pattern.compile("<<<[0-9a-f]+#(\\d+)>>> [^\\n]*\\n([^<]*)").matcher(prompt);
                List<String> out = new ArrayList<>();
                while (m.find()) {
                    boolean hit = m.group(2).contains("控制权");
                    out.add(hit
                            ? "{\"k\":" + m.group(1) + ",\"found\":true,\"clause\":\"第3条｜控制权\",\"quote\":\"控制权\",\"note\":\"乙方可\\n解除\",\"result\":\"可解除\",\"todo\":\"交割前取得乙方书面同意\"}"
                            : "{\"k\":" + m.group(1) + ",\"found\":false}");
                }
                return Response.from(AiMessage.from("[" + String.join(",", out) + "]"));
            }
        });

        String out = tools.review_files("控制权变更条款", null);

        String row = out.lines().filter(l -> l.contains("(fileId=11)")).findFirst().orElseThrow();
        assertTrue(row.contains("｜结论：可解除｜第3条 控制权｜「控制权」｜乙方可 解除｜要做：交割前取得乙方书面同意"), row);
        assertTrue(out.indexOf("未读 1 份") < out.indexOf("未发现相关内容的"), "未读的原因不能排在长名单后面被截掉：" + out);
        // 英文界面：结论、说明、下一步要回英文（实测模型把问题写成中英混合，按问题语言判断不可靠）
        assertTrue(com.checkba.service.AppLanguageScope.call("en-US", FileReviewTools::answerLanguageLine).contains("in English"));
        assertEquals("", com.checkba.service.AppLanguageScope.call("zh-CN", FileReviewTools::answerLanguageLine));
        // 英文结论放得下（12 字上限曾把「Consent required」截成「Consent requ…」）
        ProjectFile f = new ProjectFile();
        f.setId(1L);
        f.setName("a.docx");
        FileReviewTools.Item item = new FileReviewTools.Item(f, "a.docx");
        item.record(new FileReviewTools.Part(item, "x", 0, 1), true, "c", "q", "n", "Consent required", "t");
        assertEquals("Consent required", item.result);
    }

    @Test
    @DisplayName("覆盖句跟界面语言走（dev-board#2460）：英文界面写英文，中文界面不变")
    void coverageLineFollowsInterfaceLanguage() {
        String full = com.checkba.service.AppLanguageScope.call("en-US", () -> FileReviewTools.coverageLine(200, 200, 0, 0, null));
        assertEquals("Read all 200 files one by one (200 / 200).", full);
        String folder = com.checkba.service.AppLanguageScope.call("en-US", () -> FileReviewTools.coverageLine(5, 5, 0, 0, "01-重大合同"));
        assertEquals("Read all 5 files in \u201c01-重大合同\u201d one by one (5 / 5).", folder);
        String partial = com.checkba.service.AppLanguageScope.call("en-US", () -> FileReviewTools.coverageLine(198, 200, 1, 1, null));
        assertEquals("Read 198 / 200 files; 1 could not be read (see Unread below); 1 more was over the per-run limit and not read; "
                + "the findings below exclude unread files.", partial);
        assertEquals("已逐份读完全部 200 份文件（200 / 200）。",
                com.checkba.service.AppLanguageScope.call("zh-CN", () -> FileReviewTools.coverageLine(200, 200, 0, 0, null)));
    }

    @Test
    @DisplayName("只查一个文件夹且读全：覆盖句写「已逐份读完」，可以说共 N 份")
    void folderScopeFullyRead() throws Exception {
        dataroom();
        ProjectContextHolder.setProjectId("7");
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(judge(new AtomicBoolean(false), new ArrayList<>()));

        String out = tools.review_files("控制权变更条款", "/01-重大合同/");

        assertTrue(out.startsWith("已逐份读完「01-重大合同」里全部 3 份文件（3 / 3）。"), out);
        assertTrue(out.contains("可以说「共 2 份」"), out);
        assertFalse(out.contains("不动产权证书"), out);
    }

    @Test
    @DisplayName("打包里漏答的那份单独重问，不会被悄悄算成「未发现」")
    void missingVerdictIsRetriedAlone() throws Exception {
        dataroom();
        ProjectContextHolder.setProjectId("7");
        List<String> prompts = new ArrayList<>();
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(judge(new AtomicBoolean(true), prompts));

        String out = tools.review_files("控制权变更条款", "01-重大合同");

        assertEquals(2, prompts.size(), "一包 + 一次单独重问");
        assertTrue(out.contains("有相关内容的 2 份"), out);
        assertTrue(out.contains("（3 / 3）"), out);
    }

    @Test
    @DisplayName("核查员一直不给结论：记为未读，不算进已读")
    void noVerdictMeansUnread() throws Exception {
        dataroom();
        ProjectContextHolder.setProjectId("7");
        ChatLanguageModel silent = messages -> Response.from(AiMessage.from("抱歉"));
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(silent);

        String out = tools.review_files("控制权变更条款", "01-重大合同");

        assertTrue(out.startsWith("已读 0 / 3 份，3 份没能读"), out);
        assertTrue(out.contains("核查未完成"), out);
    }

    @Test
    @DisplayName("摘录在原文里找不到时如实标出")
    void fabricatedQuoteIsFlagged() throws Exception {
        dataroom();
        ProjectContextHolder.setProjectId("7");
        ChatLanguageModel liar = messages -> Response.from(AiMessage.from(
                "[{\"k\":1,\"found\":true,\"clause\":\"第9条\",\"quote\":\"本合同不存在的一句话\",\"note\":\"\"},"
                        + "{\"k\":2,\"found\":false},{\"k\":3,\"found\":false}]"));
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(liar);

        String out = tools.review_files("控制权变更条款", "01-重大合同");

        assertTrue(out.contains("摘录未能在原文中逐字找到"), out);
    }

    @Test
    @DisplayName("不存在的文件夹给可行动的错误")
    void unknownFolder() throws Exception {
        dataroom();
        ProjectContextHolder.setProjectId("7");
        assertTrue(tools.review_files("控制权变更条款", "09-不存在").startsWith("Error: no folder"));
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(judge(new AtomicBoolean(false), new ArrayList<>()));
        assertTrue(tools.review_files("控制权变更条款", ".").startsWith("已读 4 / 5 份"), "「.」是整个项目（实测模型这样传）");
    }

    @Test
    @DisplayName("同义说法只在问题相关时附上")
    void synonymsOnlyWhenRelevant() {
        assertTrue(FileReviewTools.guidanceFor("哪些合同有控制权变更条款").contains("股东结构或股权结构发生（重大）变化视为转让"));
        assertTrue(FileReviewTools.guidanceFor("Which contracts have a change of control clause?").contains("控制权变动"));
        assertEquals("", FileReviewTools.guidanceFor("哪些合同约定了仲裁"));
    }

    @Test
    @DisplayName("读超时的文件记为未读，不算「读过、没发现」；图片不逐张识别，也记为未读")
    void timedOutReadAndImagesAreUnread() throws Exception {
        List<ProjectFile> rows = new ArrayList<>();
        rows.add(row(21L, "快.docx", null, false));
        rows.add(row(22L, "慢.docx", null, false));
        ProjectFile img = row(23L, "照片.jpg", null, false);
        img.setFileType("jpg");
        rows.add(img);
        when(repo.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(rows);
        when(extractor.extractText(any())).thenAnswer(inv -> {
            ProjectFile f = inv.getArgument(0);
            if (f.getId() == 22L) Thread.sleep(5_000);
            return "第1条 双方应保密。";
        });
        when(models.modelIdOf(any())).thenReturn("aux");
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(judge(new AtomicBoolean(false), new ArrayList<>()));
        ProjectContextHolder.setProjectId("7");
        tools.readBudgetMs = 300;

        String out = tools.review_files("控制权变更条款", null);

        assertTrue(out.startsWith("已读 1 / 3 份，2 份没能读"), out);
        assertTrue(out.contains("慢.docx (fileId=22)：读取超时，未读"), out);
        assertTrue(out.contains("照片.jpg (fileId=23)：图片，未逐张识别"), out);
        assertTrue(out.contains("未发现相关内容的 1 份：快.docx"), out);
        Mockito.verify(extractor, Mockito.never()).extractText(img);
    }

    @Test
    @DisplayName("核查员超时：这一包记为「核查未完成」，迟到的结论不再写入")
    void judgeTimeoutLeavesFilesUnfinished() throws Exception {
        dataroom();
        ProjectContextHolder.setProjectId("7");
        ChatLanguageModel slow = new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                try { Thread.sleep(5_000); } catch (InterruptedException e) { /* 被取消后照样交回，验证不会写入 */ }
                return judge(new AtomicBoolean(false), new ArrayList<>()).generate(messages);
            }
        };
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(slow);
        tools.judgeBudgetMs = 300;

        String out = tools.review_files("控制权变更条款", null);
        Thread.sleep(300); // 让被取消的线程把迟到的结论交回来

        assertTrue(out.startsWith("已读 0 / 5 份"), out);
        assertTrue(out.contains("核查未完成"), out);
        assertTrue(out.contains("有相关内容的 0 份"), "迟到的结论不得写入：" + out);
    }

    /** 固定住先后：调用线程中断了核查员、还没汇总时，核查员已经交回结论。两包、单线程核查，第二包开跑即第一包写完。 */
    @Test
    @DisplayName("核查员一被中断就交回结论：抢在汇总之前也不写入，也不为已超时的文件再问一次")
    void aVerdictHandedBackBetweenTheInterruptAndTheSummaryIsDropped() throws Exception {
        List<ProjectFile> rows = new ArrayList<>();
        for (long i = 1; i <= FileReviewTools.PACK_FILES + 1; i++) rows.add(row(i, "合同" + i + ".docx", null, false));
        when(repo.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(rows);
        when(extractor.extractText(any())).thenReturn("第1条 控制权变更须经同意。");
        when(models.modelIdOf(any())).thenReturn("aux");
        CountDownLatch interruptSeen = new CountDownLatch(1);
        CountDownLatch firstPackDone = new CountDownLatch(1);
        AtomicReference<Thread> judging = new AtomicReference<>();
        List<String> prompts = java.util.Collections.synchronizedList(new ArrayList<>());
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(new ChatLanguageModel() {
            @Override
            public Response<AiMessage> generate(List<ChatMessage> messages) {
                prompts.add(((UserMessage) messages.get(0)).singleText());
                Thread me = Thread.currentThread();
                boolean first = judging.compareAndSet(null, me);
                while (!me.isInterrupted()) LockSupport.parkNanos(1_000_000);
                if (!first) throw new IllegalStateException("interrupted");
                while (interruptSeen.getCount() > 0) Thread.onSpinWait(); // 保留中断标记，等调用线程看见
                Thread.interrupted(); // 模型客户端吃掉了中断标记
                return judge(new AtomicBoolean(false), new ArrayList<>()).generate(messages);
            }
        });
        String conversation = "assign-run-late-verdict";
        Thread caller = Thread.currentThread();
        ToolContext ctx = new ToolContext(7L, conversation, 7L, null, List.of(), null, null, null, () -> {
            Thread worker = judging.get();
            if (Thread.currentThread() == worker) {
                firstPackDone.countDown();
            } else if (Thread.currentThread() == caller && worker != null && worker.isInterrupted()) {
                interruptSeen.countDown();
                try {
                    assertTrue(firstPackDone.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            return false;
        });
        FileReadLedger.arm(conversation); // 交办运行：逐包串行核查
        ToolContextHolder.set(ctx);
        ProjectContextHolder.setProjectId("7");
        tools.judgeBudgetMs = 300;
        try {
            String out = tools.review_files("控制权变更条款", null);

            assertEquals(0, interruptSeen.getCount(), "the late verdict was handed back before the summary");
            assertTrue(out.startsWith("已读 0 / 9 份"), out);
            assertTrue(out.contains("有相关内容的 0 份"), out);
            assertEquals(1, prompts.stream().filter(p -> p.contains("合同1.docx")).count(), "not paid for again after the time limit");
        } finally {
            ToolContextHolder.clear();
            FileReadLedger.forget(conversation);
        }
    }

    @Test
    @DisplayName("超过 300 字的真实摘录截短后仍算逐字存在，不误标「未能逐字找到」")
    void longQuoteIsNotFlaggedAfterCapping() {
        String clause = "如甲方控股股东或实际控制人发生变更".repeat(30);
        FileReviewTools.Item it = new FileReviewTools.Item(row(31L, "长条款.docx", null, false), "长条款.docx");
        it.text = "第3条\n" + clause + "。";
        it.split();
        it.record(it.parts.get(0), true, "第3条", clause, "可解除");
        it.settle();
        assertTrue(it.quote.endsWith("…"), it.quote);
        assertTrue(!it.quoteUnverified);
    }

    @Test
    @DisplayName("复审 16 R16-2：交办运行里整个项目的核查只读这次运行给的文件——以前的 AI 草稿、恢复包、映射表一个不读、一个不记")
    void anAssignmentRunReviewsOnlyItsOwnFileSet() throws Exception {
        List<ProjectFile> rows = new ArrayList<>();
        rows.add(row(1L, "AI Assistant Files", null, true));
        rows.add(row(2L, "交办", 1L, true));
        rows.add(row(21L, "上次的摘要 2026-12-17.docx", 2L, false));       // our own earlier draft
        rows.add(row(31L, "起诉状.docx", null, false));
        ProjectFile kit = row(32L, "合同.awd-recovery", null, false);       // recovery kit
        rows.add(kit);
        ProjectFile mapping = row(33L, "脱敏映射表.xlsx", null, false);       // mapping row
        mapping.setSensitiveMapping(true);
        rows.add(mapping);
        when(repo.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(rows);
        when(repo.findTreeSkeletonByProjectId(7L)).thenReturn(List.of(
                new Object[]{1L, null, true, "AI Assistant Files"}, new Object[]{2L, 1L, true, "交办"},
                new Object[]{21L, 2L, false, "上次的摘要 2026-12-17.docx"}, new Object[]{31L, null, false, "起诉状.docx"},
                new Object[]{32L, null, false, "合同.awd-recovery"}, new Object[]{33L, null, false, "脱敏映射表.xlsx"}));
        List<Long> extracted = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(extractor.extractText(any())).thenAnswer(inv -> { ProjectFile f = inv.getArgument(0); extracted.add(f.getId()); return "第3条 控制权变更"; });
        when(models.modelIdOf(any())).thenReturn("aux");
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(judge(new AtomicBoolean(false), new ArrayList<>()));
        ProjectContextHolder.setProjectId("7");
        com.checkba.service.ai.FileReadLedger.arm("conv-r162");
        ToolContextHolder.set(new ToolContext(7L, "conv-r162", 1L, null, List.of(), java.util.Set.of(), null, java.util.Set.of(), null, null, null));
        try {
            tools.review_files("控制权变更条款", null);
        } finally {
            ToolContextHolder.clear();
        }
        assertEquals(List.of(31L), extracted, "only the matter's own file is read");
        com.checkba.service.ai.FileReadLedger.Reads reads = com.checkba.service.ai.FileReadLedger.of("conv-r162");
        assertEquals(java.util.Set.of(31L), reads.read());
        assertTrue(reads.failed().isEmpty(), "nothing excluded is named as unread either");
    }

    @Test
    @DisplayName("复审 17 R17-2 A：交办运行里逐份核查每一包之前过花费闸；挡住后不再发，没核查的文件不记成读过")
    void anAssignmentRunReviewStopsAtTheSpendGuard() throws Exception {
        List<ProjectFile> rows = new ArrayList<>();
        for (long id = 41; id <= 52; id++) rows.add(row(id, "合同" + id + ".docx", null, false));   // 12 files → two packs of ≤ 8
        when(repo.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(rows);
        when(repo.findTreeSkeletonByProjectId(7L)).thenReturn(List.of());
        when(extractor.extractText(any())).thenReturn("第3条 控制权变更");
        when(models.modelIdOf(any())).thenReturn("aux");
        java.util.concurrent.atomic.AtomicInteger judged = new java.util.concurrent.atomic.AtomicInteger();
        ChatLanguageModel inner = judge(new AtomicBoolean(false), new ArrayList<>());
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(new ChatLanguageModel() {
            @Override public Response<AiMessage> generate(List<ChatMessage> messages) { judged.incrementAndGet(); return inner.generate(messages); }
        });
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        tools.setSpendGuard((conv, prompt, out, model) -> checks.getAndIncrement() == 0
                ? com.checkba.service.ai.AssignmentSpendGuard.Verdict.GO : com.checkba.service.ai.AssignmentSpendGuard.Verdict.STOP);
        ProjectContextHolder.setProjectId("7");
        com.checkba.service.ai.FileReadLedger.arm("conv-r17a");
        ToolContextHolder.set(new ToolContext(7L, "conv-r17a", 1L, null, List.of(), java.util.Set.of(), null, java.util.Set.of(), null, null, null));
        String out;
        try {
            out = tools.review_files("控制权变更条款", null);
        } finally {
            ToolContextHolder.clear();
        }
        assertEquals(1, judged.get(), "one pack judged, no further helper call");
        com.checkba.service.ai.FileReadLedger.Reads reads = com.checkba.service.ai.FileReadLedger.of("conv-r17a");
        assertTrue(reads.read().size() > 0 && reads.read().size() < 12, reads.read().toString());
        assertTrue(reads.failed().isEmpty(), "files not reviewed are not 'could not read': they count as not read this time");
        assertTrue(com.checkba.service.ai.FileReadLedger.stopped("conv-r17a"), "G4: the entry says the run did not read everything");
        assertTrue(out.contains("本次运行已到花费上限，未核查"), out);
    }

    @Test
    @DisplayName("复审 17 跟进：交办运行里核查包一包一包地发（同一时刻最多一包在途），普通对话照旧并行")
    void anAssignmentRunJudgesOnePackAtATime() throws Exception {
        assertEquals(1, maxPacksInFlight("conv-serial", true), "an assignment run never has two packs in flight");
        assertTrue(maxPacksInFlight("conv-parallel", false) > 1, "ordinary chat keeps its parallel packs");
    }

    private int maxPacksInFlight(String conv, boolean assignment) throws Exception {
        List<ProjectFile> rows = new ArrayList<>();
        for (long id = 61; id <= 84; id++) rows.add(row(id, "合同" + id + ".docx", null, false));   // 24 files → three packs
        when(repo.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(rows);
        when(repo.findTreeSkeletonByProjectId(7L)).thenReturn(List.of());
        when(extractor.extractText(any())).thenReturn("第3条 控制权变更");
        when(models.modelIdOf(any())).thenReturn("aux");
        java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger max = new java.util.concurrent.atomic.AtomicInteger();
        ChatLanguageModel inner = judge(new AtomicBoolean(false), new ArrayList<>());
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(new ChatLanguageModel() {
            @Override public Response<AiMessage> generate(List<ChatMessage> messages) {
                max.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                try {
                    Thread.sleep(150);
                    return inner.generate(messages);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                } finally {
                    inFlight.decrementAndGet();
                }
            }
        });
        tools.setSpendGuard((c, prompt, out, model) -> com.checkba.service.ai.AssignmentSpendGuard.Verdict.GO);
        ProjectContextHolder.setProjectId("7");
        if (assignment) com.checkba.service.ai.FileReadLedger.arm(conv);
        ToolContextHolder.set(new ToolContext(7L, conv, 1L, null, List.of(), java.util.Set.of(), null, java.util.Set.of(), null, null, null));
        try {
            tools.review_files("控制权变更条款", null);
        } finally {
            ToolContextHolder.clear();
        }
        return max.get();
    }

    @Test
    @DisplayName("核查调用失败：日志不带服务商的报错正文")
    void aFailedJudgeCallIsLoggedWithoutItsMessage() throws Exception {
        dataroom();
        ProjectContextHolder.setProjectId("7");
        ChatLanguageModel failing = messages -> { throw new dev.ai4j.openai4j.OpenAiHttpException(400, com.checkba.util.CapturedLogs.MARK); };
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(failing);
        try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
            tools.review_files("控制权变更条款", "01-重大合同");
            logs.assertClean("review_files judge call failed", "HTTP 400");
        }
    }

    @Test
    @DisplayName("a file kept from the AI is listed as unread and its text is never taken")
    void aFileKeptFromTheAiIsNotRead() throws Exception {
        dataroom();
        List<ProjectFile> rows = repo.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L);
        ProjectFile kept = rows.stream().filter(f -> f.getId() == 12L).findFirst().orElseThrow();
        kept.setAiBlocked(true);
        ProjectContextHolder.setProjectId("7");
        List<String> prompts = new ArrayList<>();
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(judge(new AtomicBoolean(false), prompts));

        String out = tools.review_files("控制权变更条款", null);

        assertTrue(out.contains("已设为不给 AI 看"), out);
        assertFalse(out.contains("实际控制人保持不变") || String.join("", prompts).contains("甲方承诺实际控制人保持不变"), out);
        Mockito.verify(extractor, Mockito.never()).extractText(kept);
        kept.setAiBlocked(false);
        assertTrue(tools.review_files("控制权变更条款", null).contains("实际控制人保持不变"));
    }

    private interface FakeGatewayChatModel extends ChatLanguageModel, com.checkba.service.ai.WebsiteGatewayModel {}

    @Test
    @DisplayName("dev-board#3172 Item 6：多文件核查走网站网关时打包失败直接停（4 份文件 1 次调用），未答文件显式标未核查；直连仍逐份补问（5 次）")
    void websiteGatewayPackedFailureStopsWithoutPerFileFallbackWhileDirectKeepsPerFileRetry() throws Exception {
        List<ProjectFile> rows = List.of(
                row(101L, "合同A.docx", null, false),
                row(102L, "合同B.docx", null, false),
                row(103L, "合同C.docx", null, false),
                row(104L, "合同D.docx", null, false));
        when(repo.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(rows);
        when(repo.findTreeSkeletonByProjectId(7L)).thenReturn(List.of());
        when(extractor.extractText(any())).thenReturn("第3条 控制权变更条款正文。");
        when(models.modelIdOf(any())).thenReturn("aux");
        ProjectContextHolder.setProjectId("7");

        // 1) Website gateway + 503 -> 1 packed call only (NOT 5), all 4 files visibly listed as unread
        var gwCalls = new java.util.concurrent.atomic.AtomicInteger();
        FakeGatewayChatModel gw503 = msgs -> {
            gwCalls.incrementAndGet();
            throw new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":\"service_unavailable\"}");
        };
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(gw503);
        String gwOut = tools.review_files("控制权变更条款", null);
        assertEquals(1, gwCalls.get(), "website gateway packed failure must stop at 1 call");
        for (String name : List.of("合同A.docx", "合同B.docx", "合同C.docx", "合同D.docx")) {
            assertTrue(gwOut.contains(name), "failed file must remain visible: " + name + "\n" + gwOut);
        }
        assertTrue(gwOut.contains("核查未完成") || gwOut.contains("not completed"), gwOut);

        // 2) Website gateway + blank answer -> 1 packed call only
        var gwBlankCalls = new java.util.concurrent.atomic.AtomicInteger();
        FakeGatewayChatModel gwBlank = msgs -> {
            gwBlankCalls.incrementAndGet();
            return Response.from(AiMessage.from(""));
        };
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(gwBlank);
        tools.review_files("控制权变更条款", null);
        assertEquals(1, gwBlankCalls.get(), "website gateway blank packed answer must stop at 1 call");

        // 3) Direct channel (non-gateway) + 503 -> still 1 packed + 4 per-file retries = 5 calls
        var directCalls = new java.util.concurrent.atomic.AtomicInteger();
        ChatLanguageModel direct503 = msgs -> {
            directCalls.incrementAndGet();
            throw new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":\"service_unavailable\"}");
        };
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(direct503);
        tools.review_files("控制权变更条款", null);
        assertEquals(5, directCalls.get(), "direct channel keeps per-file fallback (1 pack + 4 singles)");

        // 4) Direct channel + 502 -> the pack may have been answered and charged: 1 call, all 4 files listed as unread (dev-board#3198)
        var calls502 = new java.util.concurrent.atomic.AtomicInteger();
        ChatLanguageModel direct502 = msgs -> {
            calls502.incrementAndGet();
            throw new dev.ai4j.openai4j.OpenAiHttpException(502, "{\"error\":\"bad gateway\"}");
        };
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(direct502);
        String out502 = tools.review_files("控制权变更条款", null);
        assertEquals(1, calls502.get(), "a 502 must not be sent again file by file");
        for (String name : List.of("合同A.docx", "合同B.docx", "合同C.docx", "合同D.docx")) assertTrue(out502.contains(name), name + "\n" + out502);
        assertTrue(out502.contains("核查未完成") || out502.contains("not completed"), out502);
    }
}
