// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** A3（dev-board#1998）：团队知识库的自动检索与 vault 工具背后的检索。真实磁盘上的 vault。 */
class VaultKnowledgeServiceTest {

    @TempDir
    Path tmp;

    private final Map<String, String> store = new HashMap<>();
    private VaultService vault;
    private VaultKnowledgeService knowledge;
    private String oldHome;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        store.put("vault.scope", "team:7\n启衡律所 · 争议解决一组");
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        vault = new VaultService(settings, mock(ObjectProvider.class), mock(VaultEventService.class));
        knowledge = new VaultKnowledgeService(vault, VaultAiMarksTest.nothing());
        knowledge.setLocalModeForTest(true);
    }

    @AfterEach
    void tearDown() {
        vault.shutdown();
        System.setProperty("user.home", oldHome);
    }

    private void seed() throws Exception {
        vault.create("范本/律师函模板.md", "# 律师函模板\n\n## 落款\n律师函落款写律所全称和承办律师姓名，加盖律所公章，日期用中文大写。\n", false);
        vault.create("经验/诉前保全.md", "# 诉前保全\n\n申请诉前保全时担保一律用保险公司保函，费率约千分之一。\n", false);
        vault.create("周会/2026-11-30.md", "# 周会记录\n\n本周讨论了团建安排和年终总结。\n", false);
    }

    @Test
    void picksTheNoteAQuestionIsAboutAndCitesIt() throws Exception {
        seed();
        List<VaultKnowledgeService.Excerpt> hits = knowledge.relevant("这封律师函的落款要注意什么？");
        assertEquals(1, hits.size(), hits.toString());
        assertEquals("范本/律师函模板.md", hits.get(0).path());
        assertEquals("[[律师函模板]]", hits.get(0).cite());
        assertTrue(hits.get(0).text().contains("加盖律所公章"));

        String block = knowledge.contextBlock("这封律师函的落款要注意什么？", false);
        assertTrue(block.contains("# 团队知识库"), block);
        assertTrue(block.contains("<vault_note path=\"范本/律师函模板.md\" cite=\"[[律师函模板]]\">"), block);
        assertTrue(block.contains("参考团队知识库："), "the block tells the model how to cite");
        assertTrue(block.contains("vault_search"), "the block nudges the model to search the vault itself");
        assertFalse(block.contains("<vault_note path=\"经验/诉前保全.md\""), "unrelated notes get no excerpt");
    }

    @Test
    void unrelatedQuestionsGetNoExcerptsButStillTheNudge() throws Exception {
        seed();
        assertTrue(knowledge.relevant("你好").isEmpty());
        assertTrue(knowledge.relevant("帮我翻译这段英文").isEmpty());
        // 只沾一个「什么」之类的虚词不算相关
        assertTrue(knowledge.relevant("什么是合同？").isEmpty());
        // 只共享一个常见词（「合同」）的笔记不捎带
        vault.create("行政/用印登记.md", "# 用印登记\n\n合同用印前在登记表上签字。\n", false);
        assertTrue(knowledge.relevant("这份合同的违约金怎么算").isEmpty(), "one shared word is not relevance");
        String block = knowledge.contextBlock("你好", false);
        assertTrue(block.contains("共 4 篇"), block);
        assertFalse(block.contains("<vault_note"), block);
        // 关键词接不住的口语问题：目录让模型按语义自己挑笔记去读
        assertTrue(block.contains("- 经验/诉前保全.md [[诉前保全]] [pending] — 申请诉前保全时担保一律用保险公司保函，费率约千分之一。"), block);
        assertTrue(block.contains("vault_read"), block);
    }

    @Test
    void seesNotesThatArriveLaterFromSyncOrObsidian() throws Exception {
        seed();
        assertTrue(knowledge.relevant("财产保全担保怎么办").stream().anyMatch(e -> e.path().equals("经验/诉前保全.md")));
        assertTrue(knowledge.relevant("仲裁条款怎么写").isEmpty());
        vault.create("范本/仲裁条款.md", "# 仲裁条款\n\n仲裁条款写明仲裁委员会全称，约定北京仲裁委员会。\n", false);
        List<VaultKnowledgeService.Excerpt> hits = knowledge.relevant("仲裁条款怎么写");
        assertEquals("范本/仲裁条款.md", hits.get(0).path());
    }

    @Test
    void searchFindsLiteralAndScoredHits() throws Exception {
        seed();
        List<VaultKnowledgeService.Excerpt> hits = knowledge.search("保函", 8);
        assertEquals("经验/诉前保全.md", hits.get(0).path());
        assertEquals("[[诉前保全]]", hits.get(0).cite());
        assertTrue(knowledge.search("没有这个词", 8).isEmpty());
    }

    @Test
    void doesNothingWithoutAVaultAndNeverCreatesTheFolder() throws Exception {
        assertFalse(knowledge.available());
        assertEquals("", knowledge.contextBlock("律师函落款", false));
        assertFalse(Files.exists(tmp.resolve("home/AI WorkDeck Vault")), "asking must not create the vault folder");
    }

    @Test
    void serverModeNeverReadsAVault() throws Exception {
        seed();
        knowledge.setLocalModeForTest(false);
        assertFalse(knowledge.available());
        assertEquals("", knowledge.contextBlock("这封律师函的落款要注意什么？", false));
    }
}
