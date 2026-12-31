// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.service.SystemSettingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/** 知识库方案 A（dev-board#2472）：已核 / 待核、存入人不能自核、客户名称替换、问知识库。 */
class VaultReviewTest {

    @TempDir
    Path tmp;

    private final Map<String, String> store = new HashMap<>();
    private VaultService vault;
    private VaultReviewService review;
    private String oldHome;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        store.put("vault.scope", "team:7\n争议解决组");
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        vault = new VaultService(settings, mock(ObjectProvider.class), mock(VaultEventService.class));
        review = new VaultReviewService(vault, mock(ObjectProvider.class));
    }

    @AfterEach
    void tearDown() {
        vault.shutdown();
        System.setProperty("user.home", oldHome);
    }

    // ---------------------------------------------------------------- front-matter

    @Test
    void propsAreAddedWithoutTouchingTheBodyOrOtherProperties() {
        String text = "---\ntags:\n  - nda\nsource: \"a.docx\"\n---\n\n# 标题\n正文\n";
        Map<String, String> set = new LinkedHashMap<>();
        set.put(VaultReview.REVIEW, "checked");
        set.put(VaultReview.CHECKED_BY_NAME, "林 \"律师\"");
        String out = VaultReview.withProps(text, set);
        assertTrue(out.startsWith("---\ntags:\n  - nda\nsource: \"a.docx\"\n"), out);
        assertTrue(out.endsWith("---\n\n# 标题\n正文\n"), out);
        Map<String, String> p = VaultReview.props(out);
        assertEquals("checked", p.get(VaultReview.REVIEW));
        assertEquals("林 \"律师\"", p.get(VaultReview.CHECKED_BY_NAME));
        assertEquals("a.docx", p.get("source"));
        // 再写一次是替换，不是追加
        set.put(VaultReview.REVIEW, "pending");
        String again = VaultReview.withProps(out, set);
        assertEquals(1, again.split("awd-review:", -1).length - 1, again);
    }

    @Test
    void aNoteWithoutFrontMatterGetsOneAndIsPendingUntilChecked() {
        assertFalse(VaultReview.isChecked(VaultReview.props("# 只有正文\n")));
        String out = VaultReview.withProps("# 只有正文\n", Map.of(VaultReview.REVIEW, "checked"));
        assertEquals("---\nawd-review: \"checked\"\n---\n# 只有正文\n", out);
        assertTrue(VaultReview.isChecked(VaultReview.props(out)));
    }

    /** dev-board#2018: saving an AI answer to the vault must not leave a leading blank line before line 1 of the body. */
    @Test
    void stripLeadingBlankLinesRemovesLeadingEmptyLinesBeforeSaving() {
        assertEquals("# 诉讼流程\n1. 起诉\n", VaultReview.stripLeadingBlankLines("\n\n# 诉讼流程\n1. 起诉\n"));
        assertEquals("正文第一行\n\n第二段", VaultReview.stripLeadingBlankLines("  \r\n\t\n正文第一行\n\n第二段"));
        assertEquals("    indented code\n", VaultReview.stripLeadingBlankLines("    indented code\n"));
        assertEquals("---\ntags:\n  - a\n---\n# 标题\n",
                VaultReview.stripLeadingBlankLines("---\ntags:\n  - a\n---\n\n\n# 标题\n"));
        String saved = VaultReview.withProps(VaultReview.stripLeadingBlankLines("\n\n# 诉讼流程\n内容\n"),
                Map.of(VaultReview.REVIEW, "pending"));
        assertEquals("---\nawd-review: \"pending\"\n---\n# 诉讼流程\n内容\n", saved);
    }

    @Test
    void categoryComesFromThePropertyThenFromTheTopFolder() {
        assertEquals("guide", VaultReview.category("范本/x.md", Map.of(VaultReview.CATEGORY, "guide")));
        assertEquals("template", VaultReview.category("范本/x.md", Map.of()));
        assertEquals("template", VaultReview.category("Templates/x.md", Map.of()));
        assertEquals("guide", VaultReview.category("办案指引/x.md", Map.of()));
        assertEquals("memo", VaultReview.category("备忘录/x.md", Map.of()));
        assertEquals("other", VaultReview.category("x.md", Map.of()));
    }

    // ---------------------------------------------------------------- 谁能标已核

    @Test
    void inATeamVaultOnlyAdminsCanCheckAndNeverTheirOwnSave() {
        Map<String, String> mine = Map.of(VaultReview.SAVED_BY, "acc-zhou");
        assertFalse(VaultReview.canCheck(true, "ADMIN", "acc-zhou", mine), "the saver cannot check their own note");
        assertFalse(VaultReview.canCheck(true, "OWNER", "acc-zhou", mine), "not even as owner");
        assertTrue(VaultReview.canCheck(true, "ADMIN", "acc-lin", mine));
        assertTrue(VaultReview.canCheck(true, "owner", "acc-lin", mine));
        assertFalse(VaultReview.canCheck(true, "MEMBER", "acc-lin", mine), "members are not reviewers");
        assertFalse(VaultReview.canCheck(true, "ADMIN", null, mine), "unknown identity cannot check");
        assertFalse(VaultReview.canCheck(true, "ADMIN", "acc-lin",
                Map.of(VaultReview.SAVED_BY, "acc-zhou", VaultReview.REVIEW, "checked")), "already checked");
    }

    @Test
    void inAPersonalVaultTheOwnerMayCheckTheirOwnNotes() {
        assertTrue(VaultReview.canCheck(false, null, "acc-zhou", Map.of(VaultReview.SAVED_BY, "acc-zhou")));
        assertTrue(VaultReview.canCheck(false, null, null, Map.of()));
    }

    @Test
    void markCheckedRefusesTheSaverAndRecordsTheReviewer() throws Exception {
        vault.create("范本/保密协议（接收方版）.md", VaultReview.withProps("# NDA\n",
                Map.of(VaultReview.SAVED_BY, "acc-zhou", VaultReview.REVIEW, "pending")), false);
        review.setTeamForTest(new VaultReviewService.Team(true, "争议解决组", "启衡律所", 12, "ADMIN", "acc-zhou", "周律师"));
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class,
                () -> review.markChecked("范本/保密协议（接收方版）.md"));
        assertEquals("self_check", e.code());
        assertFalse(review.meta("范本/保密协议（接收方版）.md").checked());

        review.setTeamForTest(new VaultReviewService.Team(true, "争议解决组", "启衡律所", 12, "MEMBER", "acc-wang", "王律师"));
        assertEquals("forbidden", assertThrows(VaultService.VaultException.class,
                () -> review.markChecked("范本/保密协议（接收方版）.md")).code());

        review.setTeamForTest(new VaultReviewService.Team(true, "争议解决组", "启衡律所", 12, "ADMIN", "acc-lin", "林律师"));
        VaultReviewService.NoteMeta m = review.markChecked("范本/保密协议（接收方版）.md");
        assertTrue(m.checked());
        assertEquals("林律师", m.checkedByName());
        assertNotNull(m.checkedAt());
        assertTrue(vault.read("范本/保密协议（接收方版）.md").content().endsWith("---\n# NDA\n"), "body untouched");
    }

    @Test
    void homeListsEveryNoteWithItsStatus() throws Exception {
        vault.create("范本/a.md", "# a\n", false);
        vault.create("备忘录/b.md", VaultReview.withProps("# b\n", Map.of(VaultReview.REVIEW, "checked")), false);
        review.setTeamForTest(new VaultReviewService.Team(true, "组", "", 3, "ADMIN", "acc-lin", "林"));
        VaultReviewService.Home home = review.home();
        assertEquals(2, home.total());
        Map<String, Boolean> checked = new HashMap<>();
        for (VaultReviewService.NoteMeta m : home.notes()) checked.put(m.path(), m.checked());
        assertEquals(Map.of("范本/a.md", false, "备忘录/b.md", true), checked);
    }

    // ---------------------------------------------------------------- 客户名称

    @Test
    void partiesAndTheirShortNamesAreFoundAndReplacedConsistently() {
        String text = "甲方：东岳电子科技有限公司（以下简称“东岳电子”）\n乙方：星河精密制造股份有限公司（以下简称“星河精密”）\n"
                + "本协议由东岳电子科技有限公司与星河精密制造股份有限公司签订。东岳电子应当保密，星河精密有权要求返还。\n";
        List<VaultClientNames.Party> parties = VaultClientNames.detect(text, List.of());
        assertEquals(2, parties.size(), parties.toString());
        assertEquals("东岳电子科技有限公司", parties.get(0).name());
        assertEquals(List.of("东岳电子"), parties.get(0).aliases());
        assertEquals("星河精密制造股份有限公司", parties.get(1).name());
        String out = VaultClientNames.replace(text, parties, false);
        assertFalse(out.contains("东岳"), out);
        assertFalse(out.contains("星河"), out);
        assertTrue(out.contains("甲方：〔甲方名称〕（以下简称“〔甲方名称〕”）"), out);
        assertTrue(out.contains("〔乙方名称〕有权要求返还"), out);
    }

    @Test
    void englishEntitiesAndProjectNamesAreFound() {
        String text = "This Agreement is between Eastpeak Electronics Co., Ltd. (hereinafter \"Eastpeak\") and Galaxy Precision Limited. "
                + "Contact 北辰控股 for details.";
        List<VaultClientNames.Party> parties = VaultClientNames.detect(text, List.of("北辰控股", "不在文中的公司"));
        List<String> names = parties.stream().map(VaultClientNames.Party::name).toList();
        assertTrue(names.contains("Eastpeak Electronics Co., Ltd."), names.toString());
        assertTrue(names.contains("Galaxy Precision Limited"), names.toString());
        assertTrue(names.contains("北辰控股"), names.toString());
        assertFalse(names.contains("不在文中的公司"));
        String out = VaultClientNames.replace(text, parties, true);
        assertFalse(out.contains("Eastpeak"), out);
        assertTrue(out.contains("[Party A name]"), out);
    }

    @Test
    void shortFormsFromFileNamesAreReplacedToo() {
        List<VaultClientNames.Party> parties = VaultClientNames.withShortForms(
                VaultClientNames.detect("甲方：东岳电子科技股份有限公司\n乙方：星河精密制造（苏州）有限公司", List.of()));
        assertEquals("〔甲方名称〕-保密协议-对方稿", VaultClientNames.replace("东岳电子-保密协议-对方稿", parties, false));
        assertEquals("〔乙方名称〕意见稿", VaultClientNames.replace("星河精密意见稿", parties, false));
        // 来源标签（项目 / 文件名）写进团队库属性前也走同一次替换
        assertEquals("NDA审阅 / 〔甲方名称〕-保密协议-对方稿.docx",
                VaultClientNames.replace("NDA审阅 / 东岳电子-保密协议-对方稿.docx", parties, false));
    }

    @Test
    void teamVaultKeepsOnlyTheScrubbedFileNameAsSourceEvenWhenNoPartyIsInTheText() {
        // 空白模板：正文里没有当事人，但项目名、文件夹名、文件名都带客户简称（独立复核 #2376 的阻断项）
        VaultClientNames.Scrubbed s = VaultClientNames.scrub("甲方：________\n乙方：________", "东岳电子-保密协议",
                "东岳电子-保密协议.docx", "东岳电子 IPO / 东岳电子-尽调 / 东岳电子-保密协议.docx",
                List.of(), List.of("东岳电子科技股份有限公司"), true, false, false);
        assertEquals("〔甲方名称〕-保密协议.docx", s.source());
        assertEquals("〔甲方名称〕-保密协议", s.name());
        assertFalse(s.source().contains("IPO") || s.source().contains("尽调"), s.source());
        assertEquals("甲方：________\n乙方：________", s.markdown());
        assertFalse(s.replaced());
    }

    @Test
    void shortFormsSkipPlaceNamesButStillCoverTheBody() {
        List<VaultClientNames.Party> parties = VaultClientNames.detect("甲方：北京市海淀区星辰科技有限公司", List.of());
        VaultClientNames.Scrubbed s = VaultClientNames.scrub("甲方：北京市海淀区星辰科技有限公司。管辖：北京市海淀区人民法院。",
                "北京市海淀区星辰科技有限公司-合同", "合同.docx", "项目 / 合同.docx", parties, List.of(), true, true, false);
        assertEquals("甲方：〔甲方名称〕。管辖：北京市海淀区人民法院。", s.markdown());
        assertEquals("〔甲方名称〕-合同", s.name());
        // 字号在地名之后：简称取「星辰科技」；地名里带「州」的字号（常州天合）照样算简称
        assertEquals(List.of("星辰科技"), VaultClientNames.withShortForms(parties).get(0).aliases());
        assertEquals(List.of("常州天合"), VaultClientNames.withShortForms(List.of(new VaultClientNames.Party("常州天合光能股份有限公司", List.of()))).get(0).aliases());
        assertEquals(List.of("苏州东岳"), VaultClientNames.withShortForms(List.of(new VaultClientNames.Party("苏州东岳电子科技有限公司", List.of()))).get(0).aliases());
        assertEquals(List.of("滨江智联"), VaultClientNames.withShortForms(List.of(new VaultClientNames.Party("浙江省杭州市滨江智联科技有限公司", List.of()))).get(0).aliases());
        assertEquals("〔甲方名称〕-年报", VaultClientNames.scrub("", "常州天合-年报", "f", "s",
                List.of(new VaultClientNames.Party("常州天合光能股份有限公司", List.of())), List.of(), true, true, false).name());
        // 不是地名的 4 字简称在正文里也要换：标题常写「东岳电子保密协议」，全称只在落款
        VaultClientNames.Scrubbed t = VaultClientNames.scrub("东岳电子保密协议\n……\n甲方（盖章）：东岳电子科技股份有限公司",
                "NDA", "NDA.docx", "p / NDA.docx", VaultClientNames.detect("甲方（盖章）：东岳电子科技股份有限公司", List.of()),
                List.of(), true, true, false);
        assertEquals("〔甲方名称〕保密协议\n……\n甲方（盖章）：〔甲方名称〕", t.markdown());
    }

    @Test
    void personalVaultWithoutReplacementKeepsEverything() {
        VaultClientNames.Scrubbed s = VaultClientNames.scrub("甲方：东岳电子科技股份有限公司", "东岳电子-保密协议",
                "东岳电子-保密协议.docx", "NDA审阅 / 东岳电子-保密协议.docx",
                VaultClientNames.detect("甲方：东岳电子科技股份有限公司", List.of()), List.of(), false, false, false);
        assertEquals("NDA审阅 / 东岳电子-保密协议.docx", s.source());
        assertEquals("东岳电子-保密协议", s.name());
        assertFalse(s.replaced());
    }

    @Test
    void summaryGoesAfterAnExistingFrontMatterNotAboveIt() {
        String withFm = VaultReview.withProps("---\ntags:\n  - nda\n---\n\n# 正文\n", Map.of(VaultReview.REVIEW, "pending"));
        String out = VaultReview.insertAfterProps(withFm, "> **AI 摘要**：一句话");
        assertTrue(out.startsWith("---\n"), out);
        assertTrue(out.substring(0, out.indexOf("> **AI")).contains("tags:\n  - nda"), out);
        assertEquals("pending", VaultReview.props(out).get(VaultReview.REVIEW));
        int fmEnd = out.indexOf("\n---\n", 4) + 5;
        assertEquals("> **AI 摘要**：一句话\n\n# 正文\n", out.substring(fmEnd));
        assertEquals("> 摘要\n\n正文", VaultReview.insertAfterProps("正文", "> 摘要"));
    }

    @Test
    void genericWordsAreNotParties() {
        assertTrue(VaultClientNames.detect("本公司与对方公司约定，银行另行通知。", List.of()).isEmpty());
    }

    // ---------------------------------------------------------------- 问知识库

    @Test
    void askReadsTheWholeSmallVaultAndListsOnlyNotesTheAnswerUsed() throws Exception {
        vault.create("范本/保密协议（接收方版）.md", VaultReview.withProps("# 接收方版\n第六条 赔偿直接损失，以约定金额为上限。\n",
                Map.of(VaultReview.REVIEW, "checked", VaultReview.CHECKED_BY_NAME, "林律师")), false);
        vault.create("备忘录/团建.md", "# 团建\n周五聚餐。\n", false);
        review.setTeamForTest(new VaultReviewService.Team(true, "组", "", 3, "ADMIN", "acc-lin", "林"));
        String[] seen = new String[2];
        VaultAskService asker = new VaultAskService(vault, mock(VaultKnowledgeService.class), review, VaultAiMarksTest.nothing(), (u, sys, user) -> {
            seen[0] = sys;
            seen[1] = user;
            return "```json\n{\"answer\":\"代表接收方时赔偿直接损失、以约定金额为上限。\",\"used\":[{\"path\":\"范本/保密协议（接收方版）.md\",\"where\":\"第六条\"},"
                    + "{\"path\":\"不存在.md\"}],\"missing\":\"知识库里没有涉外合同的违约金立场。\"}\n```";
        });
        VaultAskService.Answer a = asker.ask(1L, "保密协议里我们对赔偿上限的一贯立场？");
        assertEquals(2, a.total());
        assertEquals(2, a.read());
        assertTrue(a.readAll());
        assertEquals(1, a.sources().size(), "made-up paths are dropped");
        assertTrue(a.sources().get(0).checked());
        assertEquals("林律师", a.sources().get(0).checkedByName());
        assertEquals("第六条", a.sources().get(0).quote());
        assertEquals("知识库里没有涉外合同的违约金立场。", a.missing());
        assertTrue(seen[1].contains("status=\"checked\""), seen[1]);
        assertTrue(seen[1].contains("status=\"pending\""), seen[1]);
        assertFalse(seen[1].contains("awd-review"), "front-matter is not sent to the model");
    }

    /** Counted but not read, so the answer says one note was left out (dev-board#2801). */
    @Test
    void askLeavesOutACopyOfAFileKeptFromTheAi() throws Exception {
        vault.create("范本/a.md", VaultReview.withProps("# 甲\n正文甲\n", Map.of(VaultReview.SOURCE_UID, "u1")), false);
        vault.create("范本/b.md", "# 乙\n正文乙\n", false);
        String[] seen = new String[1];
        VaultAskService asker = new VaultAskService(vault, mock(VaultKnowledgeService.class), review, VaultAiMarksTest.keeping("u1"),
                (u, sys, user) -> { seen[0] = user; return "{\"answer\":\"乙\",\"used\":[{\"path\":\"范本/a.md\"}]}"; });
        VaultAskService.Answer a = asker.ask(1L, "正文写了什么？");
        assertFalse(seen[0].contains("正文甲") || seen[0].contains("a.md"), seen[0]);
        assertTrue(seen[0].contains("正文乙"));
        assertEquals(2, a.total());
        assertEquals(1, a.read());
        assertEquals(0, a.sources().size());
    }

    @Test
    void askOnAnEmptyVaultDoesNotCallTheModel() throws Exception {
        VaultAskService asker = new VaultAskService(vault, mock(VaultKnowledgeService.class), review, VaultAiMarksTest.nothing(),
                (u, s, q) -> { throw new AssertionError("no model call"); });
        assertEquals(0, asker.ask(1L, "随便问").total());
    }

    @Test
    void aSummaryFailureDoesNotBlockSaving() {
        VaultAskService asker = new VaultAskService(vault, mock(VaultKnowledgeService.class), review, VaultAiMarksTest.nothing(),
                (u, s, q) -> { throw new IllegalStateException("offline"); });
        assertNull(asker.summary(1L, "# 文件\n内容", "模板"));
    }

    /** dev-board#2669: a question does not wait for the website; what it hears in the background counts from the next one on. */
    @Test
    @SuppressWarnings("unchecked")
    void aQuestionUsesTheLastKnownTeamAndLooksItUpInTheBackground() throws Exception {
        com.checkba.service.account.AccountService account = mock(com.checkba.service.account.AccountService.class);
        ObjectProvider<com.checkba.service.account.AccountService> accounts = mock(ObjectProvider.class);
        when(accounts.getIfAvailable()).thenReturn(account);
        org.springframework.test.util.ReflectionTestUtils.setField(vault, "account", accounts);
        vault.create("规矩.md", "律师函落款写律所全称。", false);
        List<String> sent = new java.util.ArrayList<>();
        VaultAskService asker = new VaultAskService(vault, mock(VaultKnowledgeService.class), new VaultReviewService(vault, accounts), VaultAiMarksTest.nothing(), (u, sys, user) -> {
            sent.add(user);
            return "{}";
        });
        Map<String, Object> left = new LinkedHashMap<>();
        left.put("team", null);
        left.put("invites", List.of());
        var release = new java.util.concurrent.CountDownLatch(1);
        when(account.fetchTeam()).thenAnswer(call -> {
            release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            return left;
        });
        try {
            for (int i = 0; i < 2; i++) assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> asker.ask(1L, "落款怎么写"));
        } finally {
            release.countDown();
        }
        assertEquals(2, sent.size(), "answered from the last known team while the website is slow");
        assertTrue(sent.get(1).contains("律所全称"));
        for (int i = 0; i < 100 && !"personal".equals(vault.scope()); i++) Thread.sleep(50);
        assertEquals("personal", vault.scope());
        verify(account, times(1)).fetchTeam(); // one at a time
        asker.ask(1L, "落款怎么写");
        assertEquals(2, sent.size(), "nothing to read any more, so the model is not asked");
    }

    @Test
    void aQuestionSoonAfterAnAnswerDoesNotAskAgain() {
        vault.teamAnswered(vault.askTeam(), new TeamAnswer("team:7", "争议解决组"), false);
        assertFalse(vault.teamAnswerOlderThan(VaultService.TEAM_REFRESH_MILLIS));
        assertTrue(vault.teamAnswerOlderThan(0));
    }

    /** Review of #2577: the website may say "you left" while the request is being prepared; the old team's notes are not sent. */
    @Test
    void askNeverSendsTheNotesOfATeamLeftWhileTheRequestIsPrepared() throws Exception {
        vault.create("规矩.md", "律师函落款写律所全称。", false);
        com.checkba.service.ai.ChatModelFactory models = mock(com.checkba.service.ai.ChatModelFactory.class);
        Map<String, Object> left = new LinkedHashMap<>();
        left.put("team", null);
        left.put("invites", List.of());
        doAnswer(call -> {
            vault.teamAnswered(vault.askTeam(), TeamAnswer.ofAccount(left), false); // arrives between the last check and the send
            return null;
        }).when(models).ensurePaidAccess(1L);
        List<String> sent = new java.util.ArrayList<>();
        dev.langchain4j.model.chat.ChatLanguageModel model = mock(dev.langchain4j.model.chat.ChatLanguageModel.class);
        when(model.generate(anyList())).thenAnswer(call -> {
            sent.add(String.valueOf(call.getArgument(0, List.class)));
            return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("{\"answer\":\"x\",\"used\":[]}"));
        });
        when(models.getChatModel(any(), any(java.time.Duration.class))).thenReturn(model);
        VaultAskService asker = new VaultAskService(vault, mock(VaultKnowledgeService.class), review, VaultAiMarksTest.nothing(), models,
                mock(com.checkba.service.ai.TokenUsageService.class), mock(com.checkba.service.ai.LocalModelCheck.class));

        VaultAskService.Answer a = asker.ask(1L, "落款怎么写");

        assertEquals("personal", vault.scope());
        assertTrue(sent.stream().noneMatch(m -> m.contains("律所全称")), "the departed team's note reached the AI request: " + sent);
        assertEquals(0, a.total(), "asked again in the knowledge base chosen now");
    }

    /** Review of #2577: a knowledge base that keeps changing is tried a few times, not until the stack runs out. */
    @Test
    void askGivesUpWhenTheKnowledgeBaseKeepsChanging() throws Exception {
        vault.create("规矩.md", "律师函落款写律所全称。", false);
        VaultService flapping = spy(vault);
        doReturn(false).when(flapping).isSelected(anyLong());
        List<String> sent = new java.util.ArrayList<>();
        VaultAskService asker = new VaultAskService(flapping, mock(VaultKnowledgeService.class), review, VaultAiMarksTest.nothing(),
                (u, sys, user) -> { sent.add(user); return "{}"; });
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class, () -> asker.ask(1L, "落款怎么写"));
        assertEquals("vault_changed", e.code());
        assertTrue(sent.isEmpty());
        verify(flapping, atMost(VaultService.SELECTION_TRIES)).tree();
    }

    @Test
    void askAnswersOnceTheKnowledgeBaseSettles() throws Exception {
        vault.create("规矩.md", "律师函落款写律所全称。", false);
        VaultService settling = spy(vault);
        doReturn(false, true).when(settling).isSelected(anyLong());
        List<String> sent = new java.util.ArrayList<>();
        VaultAskService asker = new VaultAskService(settling, mock(VaultKnowledgeService.class), review, VaultAiMarksTest.nothing(),
                (u, sys, user) -> { sent.add(user); return "{\"answer\":\"写全称\",\"used\":[]}"; });
        assertEquals("写全称", asker.ask(1L, "落款怎么写").answer());
        assertEquals(1, sent.size());
    }

    @Test
    void homeGivesUpWhenTheKnowledgeBaseKeepsChanging() throws Exception {
        vault.create("范本/a.md", "# a\n", false);
        VaultService flapping = spy(vault);
        doReturn(false).when(flapping).isSelected(anyLong());
        VaultReviewService flappingReview = new VaultReviewService(flapping, mock(ObjectProvider.class));
        flappingReview.setTeamForTest(new VaultReviewService.Team(true, "组", "", 3, "ADMIN", "acc-lin", "林"));
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class, flappingReview::home);
        assertEquals("vault_changed", e.code());
        verify(flapping, atMost(VaultService.SELECTION_TRIES)).tree();
    }

    @Test
    void homeListsTheNotesOnceTheKnowledgeBaseSettles() throws Exception {
        vault.create("范本/a.md", "# a\n", false);
        VaultService settling = spy(vault);
        doReturn(false, true).when(settling).isSelected(anyLong());
        VaultReviewService settlingReview = new VaultReviewService(settling, mock(ObjectProvider.class));
        settlingReview.setTeamForTest(new VaultReviewService.Team(true, "组", "", 3, "ADMIN", "acc-lin", "林"));
        assertEquals(1, settlingReview.home().total());
    }
}
