// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AI 计划的会话文件夹按 wpsFileId = conversationId 查找。查找不限项目时，同一个会话 id 出现在第二个项目
 * （conv-&lt;毫秒&gt; 撞车，或有人跨项目复用会话 id）就会把 B 项目的计划写进 A 项目的文件夹、
 * 或把 A 项目的文件夹改名——案卷之间的信息隔离被打穿。两处查找都必须只认本项目。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:conversation-folder-project-scope;MODE=PostgreSQL;"
                + "DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.license.dir=target/test-license-conversation-folder-scope",
        "security.local-mode=true"
})
@ActiveProfiles("desktop")
class ConversationFolderProjectScopeTest {

    private static final String SHARED_CONVERSATION = "conv-1765180800000";

    @org.springframework.test.context.DynamicPropertySource
    static void isolatedStorage(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path",
                () -> "target/test-storage-conversation-folder-scope-" + System.nanoTime());
    }

    @Autowired ProjectFileService projectFiles;
    @Autowired LocalProjectService localProjects;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired UserRepository users;
    @Autowired com.checkba.repository.ProjectAiMessageRepository aiMessages;
    @Autowired ProjectAiMessageService aiMessageService;
    @org.springframework.boot.test.mock.mockito.MockBean LocalRootWatchService watchService;

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir;

    @Test
    void aSharedConversationIdNeverCrossesProjects() {
        Long lawyerA = user("lawyer-a");
        Long lawyerB = user("lawyer-b");
        Long matterA = project("Matter A", lawyerA);
        Long matterB = project("Matter B", lawyerB);

        ProjectFile planA = projectFiles.saveArtifactFile(matterA, SHARED_CONVERSATION, "plan", "# A's plan\n", lawyerA);
        ProjectFile planB = projectFiles.saveArtifactFile(matterB, SHARED_CONVERSATION, "plan", "# B's plan\n", lawyerB);

        ProjectFile folderA = files.findById(planA.getParentId()).orElseThrow();
        ProjectFile folderB = files.findById(planB.getParentId()).orElseThrow();
        assertEquals(matterA, folderA.getProjectId());
        assertEquals(matterB, folderB.getProjectId(), "B's plan must land in B's own conversation folder");
        assertNotEquals(planA.getId(), planB.getId(), "B must not overwrite A's plan");
        assertEquals(matterB, planB.getProjectId());

        // dev-board#2117: updating conversation title or re-saving never renames either project's folder
        aiMessageService.saveMessage(String.valueOf(matterB), lawyerB, SHARED_CONVERSATION, "ASSISTANT",
                "<title>B title</title>\n<final>done</final>");
        aiMessageService.updateConversationTitle(SHARED_CONVERSATION, "B title");
        ProjectFile planB2 = projectFiles.saveArtifactFile(matterB, SHARED_CONVERSATION, "plan", "# B's plan v2\n", lawyerB);
        assertEquals(planB.getId(), planB2.getId(), "B's re-save updates B's own file");
        assertEquals(SHARED_CONVERSATION, files.findById(folderB.getId()).orElseThrow().getName(),
                "B's folder keeps its original name even after a title is given");
        assertEquals(SHARED_CONVERSATION, files.findById(folderA.getId()).orElseThrow().getName(),
                "A's folder keeps its name");
    }

    /** dev-board#2117: new conversation folders get readable names once and never rename on title edits or re-saves. */
    @Test
    void conversationFolderUsesReadableNameOnCreateAndNeverRenamesLater() {
        Long lawyer = user("lawyer-2117");
        Long matter = project("Matter 2117", lawyer);
        String conv1 = "conv-1796729108801-u3q1";
        String conv2 = "conv-1796729108802-u3q2";
        String legacyConv = "conv-1796729108803-legacy";

        // 1. New conversation gets a readable folder name derived from its first message
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, conv1, "USER", "帮我制定股权转让尽调工作计划");
        ProjectFile plan1 = projectFiles.saveArtifactFile(matter, conv1, "三步工作计划", "# Plan 1\n", lawyer);
        ProjectFile folder1 = files.findById(plan1.getParentId()).orElseThrow();
        assertEquals("帮我制定股权转让尽调工作计划", folder1.getName(), "initial folder uses human-readable prompt, not raw conv-id");
        assertEquals(conv1, folder1.getWpsFileId(), "linked by conversationId");

        // 2. Updating conversation title does NOT rename the existing folder (keeps historical paths valid)
        aiMessageService.updateConversationTitle(conv1, "股权转让尽调");
        assertEquals("帮我制定股权转让尽调工作计划", files.findById(folder1.getId()).orElseThrow().getName());
        String conv1PlanPath = "AI 助手文件/帮我制定股权转让尽调工作计划/三步工作计划.md";
        assertEquals(java.util.Optional.of(plan1.getId()),
                projectFiles.resolveByRelativePath(matter, conv1PlanPath).map(ProjectFile::getId));

        // 3. User-renamed folder is never overwritten by a later title edit
        projectFiles.rename(folder1.getId(), "用户自定义目录", lawyer);
        aiMessageService.updateConversationTitle(conv1, "自动生成的新标题");
        assertEquals("用户自定义目录", files.findById(folder1.getId()).orElseThrow().getName());

        // 4. Legacy conversation folder named by raw conv-id is never renamed when saving again
        ProjectFile legacyPlan1 = projectFiles.saveArtifactFile(matter, legacyConv, "Plan.md", "# v1\n", lawyer);
        assertEquals(legacyConv, files.findById(legacyPlan1.getParentId()).orElseThrow().getName());
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, legacyConv, "USER", "请起草租赁合同审查计划");
        ProjectFile legacyPlan2 = projectFiles.saveArtifactFile(matter, legacyConv, "Plan.md", "# v2\n", lawyer);
        assertEquals(legacyPlan1.getId(), legacyPlan2.getId());
        assertEquals(legacyConv, files.findById(legacyPlan2.getParentId()).orElseThrow().getName());
        assertEquals(java.util.Optional.of(legacyPlan1.getId()),
                projectFiles.resolveByRelativePath(matter, "AI 助手文件/" + legacyConv + "/Plan.md").map(ProjectFile::getId));

        // 5. Another conversation with the same first message gets disambiguated and never collides with conv1's old path
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, conv2, "USER", "帮我制定股权转让尽调工作计划");
        ProjectFile plan2 = projectFiles.saveArtifactFile(matter, conv2, "三步工作计划", "# Plan 2\n", lawyer);
        ProjectFile folder2 = files.findById(plan2.getParentId()).orElseThrow();
        assertEquals("帮我制定股权转让尽调工作计划 (2)", folder2.getName());
        assertNotEquals(folder1.getId(), folder2.getId());
        assertNotEquals(java.util.Optional.of(plan2.getId()),
                projectFiles.resolveByRelativePath(matter, conv1PlanPath).map(ProjectFile::getId),
                "conv1's historical path must never resolve to conv2's file");
    }

    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    /** 同一会话同时存两份成果只有一个夹；标题相同的另一个会话等在后面，拿到的是下一个空名（dev-board#3044）。 */
    @Test
    void simultaneousSavesNeverShareOrRepeatAConversationFolder() throws Exception {
        Long lawyer = user("lawyer-3044");
        Long matter = project("Matter 3044", lawyer);
        projectFiles.saveArtifactFile(matter, "conv-3044-first", "Plan.md", "# 0\n", lawyer);
        for (String conversation : new String[]{"conv-3044-a", "conv-3044-b"}) {
            aiMessageService.saveMessage(String.valueOf(matter), lawyer, conversation, "USER", "审查租赁合同");
        }
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var waiting = new java.util.ArrayList<java.util.concurrent.Future<ProjectFile>>();
            ProjectFile first = new org.springframework.transaction.support.TransactionTemplate(transactions).execute(tx -> {
                ProjectFile saved = projectFiles.saveArtifactFile(matter, "conv-3044-a", "Plan.md", "# 1\n", lawyer);
                waiting.add(pool.submit(() -> projectFiles.saveArtifactFile(matter, "conv-3044-a", "Memo.md", "# 2\n", lawyer)));
                waiting.add(pool.submit(() -> projectFiles.saveArtifactFile(matter, "conv-3044-b", "Plan.md", "# 3\n", lawyer)));
                try { Thread.sleep(800); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                return saved;
            });
            ProjectFile same = waiting.get(0).get(30, java.util.concurrent.TimeUnit.SECONDS);
            ProjectFile another = waiting.get(1).get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(first.getParentId(), same.getParentId(), "one conversation, one folder");
            assertEquals("审查租赁合同", files.findById(first.getParentId()).orElseThrow().getName());
            assertEquals("审查租赁合同 (2)", files.findById(another.getParentId()).orElseThrow().getName());
        } finally {
            pool.shutdownNow();
        }
    }

    /** dev-board#2117: trashed conversation folder names stay reserved against other conversations, and re-saving in the same conversation reuses one new live folder. */
    @Test
    void trashedConversationFolderNameIsReservedAndResaveReusesLiveFolder() {
        Long lawyer = user("lawyer-2117-trash");
        Long matter = project("Matter 2117 Trash", lawyer);
        String convA = "conv-trash-a";
        String convB = "conv-trash-b";

        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convA, "USER", "审查合同");
        ProjectFile planA1 = projectFiles.saveArtifactFile(matter, convA, "Plan.md", "# A1\n", lawyer);
        ProjectFile folderA1 = files.findById(planA1.getParentId()).orElseThrow();
        assertEquals("审查合同", folderA1.getName());

        // Move convA's folder to trash
        projectFiles.delete(folderA1.getId(), lawyer);

        // convB with the same prompt must NOT take the trashed folder's name, so convA's old path never opens convB's file
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convB, "USER", "审查合同");
        ProjectFile planB = projectFiles.saveArtifactFile(matter, convB, "Plan.md", "# B\n", lawyer);
        ProjectFile folderB = files.findById(planB.getParentId()).orElseThrow();
        assertEquals("审查合同 (2)", folderB.getName());
        assertTrue(projectFiles.resolveByRelativePath(matter, "AI 助手文件/审查合同/Plan.md").isEmpty(),
                "old hardcoded path from convA must not open convB's plan");

        // Re-saving in convA creates one new live folder and reuses it on subsequent saves
        ProjectFile planA2 = projectFiles.saveArtifactFile(matter, convA, "Plan.md", "# A2\n", lawyer);
        ProjectFile folderA2 = files.findById(planA2.getParentId()).orElseThrow();
        assertEquals("审查合同 (3)", folderA2.getName());

        ProjectFile planA3 = projectFiles.saveArtifactFile(matter, convA, "Plan.md", "# A3\n", lawyer);
        ProjectFile planA4 = projectFiles.saveArtifactFile(matter, convA, "Plan.md", "# A4\n", lawyer);
        assertEquals(folderA2.getId(), planA3.getParentId(), "subsequent saves reuse the live conversation folder");
        assertEquals(folderA2.getId(), planA4.getParentId(), "no duplicate folders on repeated saves");
        assertEquals(planA2.getId(), planA3.getId());
        assertEquals(planA2.getId(), planA4.getId());
    }

    /** dev-board#2117: sanitizeConversationFolderTitle strips illegal/control/bidi chars, truncates whole chars, and rejects reserved/dot names. */
    @Test
    void sanitizeConversationFolderTitleHandlesIllegalControlBidiEmojiAndReservedNames() {
        assertEquals("a b c d e f g h i j",
                ProjectFileService.sanitizeConversationFolderTitle("a/b\\c:d*e?f\"g<h>i|j"));
        assertEquals("名字", ProjectFileService.sanitizeConversationFolderTitle("名字..."));
        assertEquals("尾空格", ProjectFileService.sanitizeConversationFolderTitle("尾空格 ."));
        assertEquals("abc", ProjectFileService.sanitizeConversationFolderTitle("a\u0001b\u0000c"));
        assertEquals("标题", ProjectFileService.sanitizeConversationFolderTitle("标题\u007f"));
        assertEquals("xy", ProjectFileService.sanitizeConversationFolderTitle("x\u202Ey"));
        assertEquals("abc", ProjectFileService.sanitizeConversationFolderTitle("a\u200Eb\u2066c"));
        assertEquals("合同😀审查", ProjectFileService.sanitizeConversationFolderTitle("合同😀审查"));

        String emojiAt30 = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九😀后";
        String truncated = ProjectFileService.sanitizeConversationFolderTitle(emojiAt30);
        assertNotNull(truncated);
        assertFalse(truncated.chars().anyMatch(ch -> Character.isSurrogate((char) ch)),
                "must never leave a lone surrogate when truncating at 30 chars");
        assertEquals("一二三四五六七八九十一二三四五六七八九十一二三四五六七八九", truncated);

        for (String reservedOrHidden : new String[]{
                "CON", "nul", "COM1", "LPT9", "aux.txt", "PRN.", ".awd", ".git", ".", "..", "  / ", "\u200E.awd"}) {
            assertNull(ProjectFileService.sanitizeConversationFolderTitle(reservedOrHidden),
                    "expected fallback to conversationId (null) for: " + reservedOrHidden);
        }
    }

    /**
     * dev-board#2117: local-folder project — when user manually renames convA's folder,
     * convB with the same prompt must NOT claim convA's historical folder name referenced in convA's messages,
     * so convA's old link never opens convB's file.
     */
    @Test
    void localProjectUserRenamedFolderNameStaysReservedViaHistoricalMessages() throws Exception {
        Long lawyer = user("lawyer-2117-local-rename");
        Long matter = localProject("local-rename", lawyer);
        String convA = "conv-local-rename-a";
        String convB = "conv-local-rename-b";

        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convA, "USER", "审查合同");
        ProjectFile planA = projectFiles.saveArtifactFile(matter, convA, "Plan.md", "# A\n", lawyer);
        String oldPath = "AI 助手文件/审查合同/Plan.md";
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convA, "ASSISTANT",
                "已生成计划\n\n> 已保存到项目文件：" + oldPath);

        // User manually renames convA's folder on local-folder project (moves directory on disk + updates DB path)
        projectFiles.rename(planA.getParentId(), "我的夹", lawyer);

        // convB starts with the same first message
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convB, "USER", "审查合同");
        ProjectFile planB = projectFiles.saveArtifactFile(matter, convB, "Plan.md", "# B\n", lawyer);
        ProjectFile folderB = files.findById(planB.getParentId()).orElseThrow();

        assertEquals("审查合同 (2)", folderB.getName(),
                "convB must avoid convA's historically referenced folder name");
        assertTrue(projectFiles.resolveByRelativePath(matter, oldPath).isEmpty(),
                "convA's old path must never open convB's file");
    }

    /**
     * dev-board#2117: both managed and local-folder projects — after convA's folder is trashed AND permanently purged,
     * convB with the same prompt must NOT reuse the name referenced in convA's historical messages (both ZH and EN roots).
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void purgedFolderNameStaysReservedViaHistoricalMessagesInManagedAndLocalProjects(boolean local) throws Exception {
        Long lawyer = user("lawyer-2117-purge-" + local);
        Long matter = local ? localProject("local-purge-" + local, lawyer) : project("Managed Purge", lawyer);

        // Chinese root path in historical message
        String convA = "conv-purge-zh-a-" + local;
        String convB = "conv-purge-zh-b-" + local;
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convA, "USER", "审查合同");
        ProjectFile planA = projectFiles.saveArtifactFile(matter, convA, "Plan.md", "# A\n", lawyer);
        String oldZhPath = "AI 助手文件/审查合同/Plan.md";
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convA, "ASSISTANT",
                "> 已保存到项目文件：" + oldZhPath);

        projectFiles.delete(planA.getParentId(), lawyer);
        projectFiles.permDelete(planA.getParentId(), lawyer);

        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convB, "USER", "审查合同");
        ProjectFile planB = projectFiles.saveArtifactFile(matter, convB, "Plan.md", "# B\n", lawyer);
        assertEquals("审查合同 (2)", files.findById(planB.getParentId()).orElseThrow().getName());
        assertTrue(projectFiles.resolveByRelativePath(matter, oldZhPath).isEmpty(),
                "convA's purged ZH path must never open convB's file");

        // English root path in historical message (case-insensitive check)
        String convEnA = "conv-purge-en-a-" + local;
        String convEnB = "conv-purge-en-b-" + local;
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convEnA, "USER", "Lease_Review%1");
        ProjectFile planEnA = projectFiles.saveArtifactFile(matter, convEnA, "Plan.md", "# EN A\n", lawyer);
        String oldEnPath = "AI Assistant Files/Lease_Review%1/Plan.md";
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convEnA, "ASSISTANT",
                "> Saved to project file: " + oldEnPath);

        projectFiles.delete(planEnA.getParentId(), lawyer);
        projectFiles.permDelete(planEnA.getParentId(), lawyer);

        aiMessageService.saveMessage(String.valueOf(matter), lawyer, convEnB, "USER", "lease_review%1");
        ProjectFile planEnB = projectFiles.saveArtifactFile(matter, convEnB, "Plan.md", "# EN B\n", lawyer);
        assertEquals("lease_review%1 (2)", files.findById(planEnB.getParentId()).orElseThrow().getName());
        assertTrue(projectFiles.resolveByRelativePath(matter, oldEnPath).isEmpty(),
                "convEnA's purged EN path must never open convEnB's file");
    }

    /**
     * dev-board#2117: historical message matching checks exact complete first-level folder name,
     * escapes LIKE wildcards (% and _), and is scoped to the current project only.
     */
    @Test
    void historicalMessageMatchingIsExactSegmentEscapedAndProjectScoped() {
        Long lawyer = user("lawyer-2117-exact");
        Long matter1 = project("Matter Exact 1", lawyer);
        Long matter2 = project("Matter Exact 2", lawyer);

        // 1. Exact first-level folder name: "审查合同 (2)" or nested "外层/审查合同" must NOT reserve "审查合同"
        aiMessageService.saveMessage(String.valueOf(matter1), lawyer, "conv-other-1", "ASSISTANT",
                "> 已保存到项目文件：AI 助手文件/审查合同 (2)/Plan.md\n> 已保存到项目文件：AI 助手文件/外层/审查合同/Plan.md");
        aiMessageService.saveMessage(String.valueOf(matter1), lawyer, "conv-new-1", "USER", "审查合同");
        ProjectFile plan1 = projectFiles.saveArtifactFile(matter1, "conv-new-1", "Plan.md", "# 1\n", lawyer);
        assertEquals("审查合同", files.findById(plan1.getParentId()).orElseThrow().getName(),
                "exact first-level name '审查合同' must not be blocked by '审查合同 (2)' or nested segment");

        // 2. LIKE wildcards % and _ in candidate name must be escaped (must NOT falsely match arbitrary chars)
        aiMessageService.saveMessage(String.valueOf(matter1), lawyer, "conv-other-2", "ASSISTANT",
                "> Saved to project file: AI Assistant Files/LeaseXReviewABC1/Plan.md");
        aiMessageService.saveMessage(String.valueOf(matter1), lawyer, "conv-new-2", "USER", "Lease_Review%1");
        ProjectFile plan2 = projectFiles.saveArtifactFile(matter1, "conv-new-2", "Plan.md", "# 2\n", lawyer);
        assertEquals("Lease_Review%1", files.findById(plan2.getParentId()).orElseThrow().getName(),
                "escaped _ and % must not falsely match LeaseXReviewABC1");

        // 3. Project scoping: historical message in matter1 must NOT reserve folder names in matter2
        aiMessageService.saveMessage(String.valueOf(matter1), lawyer, "conv-other-3", "ASSISTANT",
                "> 已保存到项目文件：AI 助手文件/跨项目不干扰/Plan.md");
        aiMessageService.saveMessage(String.valueOf(matter2), lawyer, "conv-m2", "USER", "跨项目不干扰");
        ProjectFile planM2 = projectFiles.saveArtifactFile(matter2, "conv-m2", "Plan.md", "# M2\n", lawyer);
        assertEquals("跨项目不干扰", files.findById(planM2.getParentId()).orElseThrow().getName(),
                "historical messages from another project must not reserve names in this project");
    }

    /**
     * dev-board#2117: sibling folder names under AI Assistant Files are reserved even when no filePath
     * or historical message references them (e.g. an empty folder, or a user-renamed managed folder).
     */
    @Test
    void siblingEmptyFolderAndUserRenamedManagedFolderStayReserved() {
        Long lawyer = user("lawyer-2117-sibling");
        Long matter = project("Matter Sibling", lawyer);

        // Seed AI Assistant Files root via an unrelated conversation, then test empty folder + renamed managed folder
        ProjectFile seedPlan = projectFiles.saveArtifactFile(matter, "conv-seed", "Plan.md", "# seed\n", lawyer);
        Long aiRootId = files.findById(seedPlan.getParentId()).orElseThrow().getParentId();

        // 1. Empty folder directly under AI Assistant Files (no child files -> no filePath entry)
        ProjectFile emptyFolder = projectFiles.createFolder(matter, aiRootId, "空目录", lawyer);
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, "conv-empty-collide", "USER", "空目录");
        ProjectFile planEmpty = projectFiles.saveArtifactFile(matter, "conv-empty-collide", "Plan.md", "# E\n", lawyer);
        ProjectFile folderEmpty = files.findById(planEmpty.getParentId()).orElseThrow();
        assertEquals("空目录 (2)", folderEmpty.getName(), "empty sibling folder must reserve its name");
        assertNotEquals(emptyFolder.getId(), folderEmpty.getId());

        // 2. Managed-project folder renamed by user: DB folder name changes, child filePath still uses old name
        aiMessageService.saveMessage(String.valueOf(matter), lawyer, "conv-managed-a", "USER", "原始计划");
        ProjectFile planManagedA = projectFiles.saveArtifactFile(matter, "conv-managed-a", "Plan.md", "# MA\n", lawyer);
        projectFiles.rename(planManagedA.getParentId(), "用户改名夹", lawyer);

        aiMessageService.saveMessage(String.valueOf(matter), lawyer, "conv-managed-b", "USER", "用户改名夹");
        ProjectFile planManagedB = projectFiles.saveArtifactFile(matter, "conv-managed-b", "Plan.md", "# MB\n", lawyer);
        ProjectFile folderManagedB = files.findById(planManagedB.getParentId()).orElseThrow();
        assertEquals("用户改名夹 (2)", folderManagedB.getName(),
                "user-renamed managed sibling folder must reserve its current name");
        assertNotEquals(planManagedA.getParentId(), folderManagedB.getId());
    }

    private Long localProject(String slug, Long owner) throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createDirectories(tempDir.resolve(slug + "-" + System.nanoTime()));
        return localProjects.openLocalFolder(root.toString(), false, null, null, owner).project().getId();
    }

    private Long user(String name) {
        User u = new User();
        u.setUsername(name + "-" + System.nanoTime());
        u.setDisplayName(name);
        u.setPassword("synthetic");
        return users.save(u).getId();
    }

    private Long project(String name, Long owner) {
        Project p = new Project();
        p.setName(name + "-" + System.nanoTime());
        p.setListedCompanyName("Synthetic Co");
        p.setTargetCompanyName("Synthetic Target");
        p.setProjectType("litigation");
        p.setUserId(owner);
        return projects.save(p).getId();
    }
}
