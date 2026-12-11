// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.storage.StorageProperties;
import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.mobile.ProjectCatalogService;
import com.checkba.service.telemetry.InstallIdentityService;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * dev-board#2204：两份数据库共用一个存储根，各自都有「项目 1」，共用 repos/project-1.git。
 * 第二个项目不能接手第一个项目的版本库——否则「保存版本」把别人的文件合并进来，自己的文件被删掉。
 */
class RepoIdentityGuardTest {

    private static final long ID = 1L;

    /** 一份「数据库」：只有一个项目 1，本地文件夹项目，uid 固定。 */
    @SuppressWarnings("unchecked")
    private static ProjectRepoService instance(Path storageRoot, Path folder, String uid) {
        Project project = new Project();
        project.setId(ID);
        project.setUid(uid);
        project.setLocalRoot(folder.toString());
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.findById(ID)).thenReturn(Optional.of(project));

        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(storageRoot.toAbsolutePath().toString());
        ProjectRepoService repo = new ProjectRepoService(new ProjectStorageResolver(props, projects));

        ObjectProvider<ProjectRepository> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(projects);
        ObjectProvider<ProjectCatalogService> c = mock(ObjectProvider.class);
        ObjectProvider<InstallIdentityService> i = mock(ObjectProvider.class);
        repo.setIdentityGuardForTest(new RepoIdentityGuard(p, c, i));
        return repo;
    }

    private static Path folder(Path parent, String name, String file, String content) throws Exception {
        Path dir = Files.createDirectories(parent.resolve(name));
        Files.writeString(dir.resolve(file), content);
        return dir;
    }

    @Test
    void secondProjectWithSameIdCannotAdoptOrOverwriteTheFirstProjectsHistory(@TempDir Path tmp) throws Exception {
        Path storage = tmp.resolve("data");
        Path en = folder(tmp, "Harborline v Meridian", "Complaint.docx", "EN complaint");
        Path zh = folder(tmp, "华晟科技诉远航物流", "民事起诉状.docx", "ZH 起诉状");

        ProjectRepoService zhInstance = instance(storage, zh, "uid-zh");
        zhInstance.init(ID, "周明远", "zh@example.test");

        ProjectRepoService enInstance = instance(storage, en, "uid-en");
        VersionException refused = assertThrows(VersionException.class, () -> enInstance.init(ID, "Jordan Hale", "en@example.test"));
        assertTrue(refused.isUserFacing());
        assertTrue(refused.getMessage().contains(zhInstance.gitDir(ID).toString()), refused.getMessage());
        // Nothing that switches branches or merges can run either: every operation opens the repo first.
        assertThrows(VersionException.class, () -> enInstance.checkoutBranch(ID, enInstance.mainBranch()));

        assertEquals("EN complaint", Files.readString(en.resolve("Complaint.docx")));
        assertFalse(Files.exists(en.resolve("民事起诉状.docx")));
        // The other project's history is untouched and still opens for its owner.
        assertEquals(1, zhInstance.log(ID, zhInstance.mainBranch(), 10).size());
    }

    @Test
    void foreignHistoryIsNeverDeletedByTheWrongProject(@TempDir Path tmp) throws Exception {
        Path storage = tmp.resolve("data");
        Path en = folder(tmp, "en", "Complaint.docx", "EN");
        Path zh = folder(tmp, "zh", "民事起诉状.docx", "ZH");
        ProjectRepoService zhInstance = instance(storage, zh, "uid-zh");
        zhInstance.init(ID, "周明远", "zh@example.test");
        ProjectRepoService enInstance = instance(storage, en, "uid-en");

        assertFalse(enInstance.ownsRepository(ID));
        assertThrows(VersionException.class, () -> enInstance.deleteRepository(ID));
        assertTrue(zhInstance.isInitialized(ID));
        assertThrows(VersionException.class,
                () -> enInstance.cloneFromRemote(ID, "http://127.0.0.1:9/git/1.git", "u", "t"));
        assertTrue(zhInstance.isInitialized(ID));
        assertTrue(zhInstance.ownsRepository(ID));
    }

    /**
     * KW 部署手册「数据库恢复」：IT 移走 local.mv.db 以全新库启动，律师重新打开同一个案卷文件夹。
     * 新库给了新 uid，但文件夹是同一个：这是律师自己的历史，必须照常可用（改记新 uid），不能被当成别人的拦下。
     */
    @Test
    void databaseResetThenReopeningTheSameFolderKeepsItsOwnHistory(@TempDir Path tmp) throws Exception {
        Path storage = tmp.resolve("data");
        Path en = folder(tmp, "Harborline v Meridian", "Complaint.docx", "EN complaint");
        ProjectRepoService before = instance(storage, en, "uid-before-reset");
        before.init(ID, "Jordan Hale", "en@example.test");

        ProjectRepoService after = instance(storage, en, "uid-after-reset");
        assertTrue(after.ownsRepository(ID));
        assertEquals(1, after.log(ID, after.mainBranch(), 10).size());
        assertEquals("uid-after-reset", RepoIdentityGuard.readStamp(after.gitDir(ID)));
        // The old database (if restored) gets the same treatment: same folder, so it is still its history.
        assertEquals(1, instance(storage, en, "uid-before-reset").log(ID, before.mainBranch(), 10).size());
    }

    /** 同一个场景但重新打开的是另一个案卷文件夹：拿到同号的新项目不能接手旧历史。 */
    @Test
    void databaseResetThenOpeningADifferentFolderIsRefused(@TempDir Path tmp) throws Exception {
        Path storage = tmp.resolve("data");
        Path zh = folder(tmp, "华晟科技诉远航物流", "民事起诉状.docx", "ZH");
        instance(storage, zh, "uid-before-reset").init(ID, "周明远", "zh@example.test");

        Path en = folder(tmp, "Harborline v Meridian", "Complaint.docx", "EN");
        ProjectRepoService after = instance(storage, en, "uid-after-reset");
        assertFalse(after.ownsRepository(ID));
        assertThrows(VersionException.class, () -> after.log(ID, after.mainBranch(), 10));
        assertEquals("uid-before-reset", RepoIdentityGuard.readStamp(after.gitDir(ID)));
        assertEquals("EN", Files.readString(en.resolve("Complaint.docx")));
    }

    /** 再包装（catch Exception → new VersionException）不能把恢复办法吞成「请重试」。 */
    @Test
    void foreignRepositoryMessageSurvivesRewrapping(@TempDir Path tmp) throws Exception {
        Path storage = tmp.resolve("data");
        instance(storage, folder(tmp, "zh", "民事起诉状.docx", "ZH"), "uid-zh").init(ID, "周明远", "zh@example.test");
        ProjectRepoService en = instance(storage, folder(tmp, "en", "Complaint.docx", "EN"), "uid-en");
        // log() itself already re-wraps the refusal into a generic "读取历史失败" — exactly the case to survive.
        VersionException thrown = assertThrows(VersionException.class, () -> en.log(ID, en.mainBranch(), 10));
        VersionException wrapped = new VersionException("读取状态失败", new RuntimeException(thrown));

        for (VersionException e : new VersionException[]{thrown, wrapped}) {
            VersionException shown = VersionException.surfaceForeignRepository(e);
            assertTrue(shown.isUserFacing());
            assertEquals(VersionException.KIND_FOREIGN_REPOSITORY, shown.getKind());
            assertTrue(shown.getMessage().contains(en.gitDir(ID).toString()), shown.getMessage());
            // the frontend builds the sentence in the UI language; the folder comes separately
            assertEquals(en.gitDir(ID).toString(), shown.getRepoPath());
        }
        VersionException other = new VersionException("x");
        assertSame(other, VersionException.surfaceForeignRepository(other));
    }

    /** 设置页「更改存储位置」整棵复制存储根：同一个数据库、同一个 uid，版本记录照常可用，不误判为别人的。 */
    @Test
    void movedStorageRootKeepsItsOwnHistory(@TempDir Path tmp) throws Exception {
        Path folder = folder(tmp, "zh", "民事起诉状.docx", "ZH");
        Path oldRoot = tmp.resolve("data");
        instance(oldRoot, folder, "uid-zh").init(ID, "周明远", "zh@example.test");
        Path newRoot = tmp.resolve("moved");
        try (var walk = Files.walk(oldRoot)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path to = newRoot.resolve(oldRoot.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(to); else Files.copy(p, to);
            }
        }
        ProjectRepoService moved = instance(newRoot, folder, "uid-zh");
        assertTrue(moved.ownsRepository(ID));
        assertDoesNotThrow(() -> moved.log(ID, moved.mainBranch(), 10));
    }

    @Test
    void newRepositoryIsStampedWithTheProjectUid(@TempDir Path tmp) throws Exception {
        Path en = folder(tmp, "en", "Complaint.docx", "EN");
        ProjectRepoService repo = instance(tmp.resolve("data"), en, "uid-en");
        repo.init(ID, "Jordan Hale", "en@example.test");
        assertEquals("uid-en", RepoIdentityGuard.readStamp(repo.gitDir(ID)));
    }

    @Test
    void legacyUnstampedRepositoryIsStampedWhenItsHistoryMatchesTheFolder(@TempDir Path tmp) throws Exception {
        Path storage = tmp.resolve("data");
        Path en = folder(tmp, "en", "Complaint.docx", "EN");
        ProjectRepoService legacy = instance(storage, en, "uid-en");
        legacy.setIdentityGuardForTest(null); // a repo created before dev-board#2204
        legacy.init(ID, "Jordan Hale", "en@example.test");
        assertNull(RepoIdentityGuard.readStamp(legacy.gitDir(ID)));

        ProjectRepoService upgraded = instance(storage, en, "uid-en");
        assertEquals(1, upgraded.log(ID, upgraded.mainBranch(), 10).size());
        assertEquals("uid-en", RepoIdentityGuard.readStamp(upgraded.gitDir(ID)));
    }

    @Test
    void legacyUnstampedRepositoryOfAnotherFolderIsRefused(@TempDir Path tmp) throws Exception {
        Path storage = tmp.resolve("data");
        Path zh = folder(tmp, "zh", "民事起诉状.docx", "ZH");
        ProjectRepoService legacy = instance(storage, zh, "uid-zh");
        legacy.setIdentityGuardForTest(null);
        legacy.init(ID, "周明远", "zh@example.test");

        Path en = folder(tmp, "en", "Complaint.docx", "EN");
        ProjectRepoService enInstance = instance(storage, en, "uid-en");
        assertThrows(VersionException.class, () -> enInstance.log(ID, enInstance.mainBranch(), 10));
        assertNull(RepoIdentityGuard.readStamp(legacy.gitDir(ID)), "a refused repo must not be stamped");
        assertEquals("EN", Files.readString(en.resolve("Complaint.docx")));
    }

    @Test
    void legacyUnstampedRepositoryIsAdoptedByAnEmptyFolder(@TempDir Path tmp) throws Exception {
        Path storage = tmp.resolve("data");
        Path en = folder(tmp, "en", "Complaint.docx", "EN");
        ProjectRepoService legacy = instance(storage, en, "uid-en");
        legacy.setIdentityGuardForTest(null);
        legacy.init(ID, "Jordan Hale", "en@example.test");
        Files.delete(en.resolve("Complaint.docx")); // the lawyer cleared the folder and wants to restore from history

        ProjectRepoService upgraded = instance(storage, en, "uid-en");
        assertEquals(1, upgraded.log(ID, upgraded.mainBranch(), 10).size());
        assertEquals("uid-en", RepoIdentityGuard.readStamp(upgraded.gitDir(ID)));
    }
}
