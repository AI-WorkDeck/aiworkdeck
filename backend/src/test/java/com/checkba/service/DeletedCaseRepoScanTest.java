// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectCleanup;
import com.checkba.repository.ProjectCleanupRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.WindowsLikeDisk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 0.99.0 删过的案卷留下的只读版本库：确认是删掉的才清，说不准的一个字节不动（dev-board#3137）。 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:deleted-case-scan;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisabledOnOs(OS.WINDOWS) // 只读是用 POSIX 权限模拟的
class DeletedCaseRepoScanTest {
    @Autowired ProjectRepository projects;
    @Autowired ProjectCleanupRepository records;
    @Autowired JdbcTemplate jdbc;
    @TempDir Path root;
    private WindowsLikeDisk disk;
    private DeletedCaseRepoScan scan;

    @BeforeEach void setUp() {
        disk = new WindowsLikeDisk();
        scan = scan(projects, true);
    }

    @AfterEach void tearDown() {
        disk.close();
        records.deleteAll();
        projects.deleteAll();
        jdbc.update("delete from user_activity_log");
    }

    @Test void whatAnOlderVersionCouldNotDeleteGoesAndTheOtherCasesStayByteForByte() throws IOException {
        long gone = deletedCase(), alive = project();
        used(alive);
        Path history = leftover("project-" + gone + ".git"), memory = leftover("project-" + gone + "-memory.git");
        whole("project-" + alive + ".git");
        whole("project-" + alive + "-memory.git");
        leftover("project-" + alive + "0.git"); // 编号只是前面一样
        Map<String, String> before = content();
        before.keySet().removeIf(name -> name.startsWith("project-" + gone + ".git/") || name.startsWith("project-" + gone + "-memory.git/"));

        scan.scan();

        assertFalse(Files.exists(history));
        assertFalse(Files.exists(memory));
        assertEquals(before, content());
    }

    /** 上次删到一半，只剩空目录。 */
    @Test void emptyFoldersOfADeletedCaseGoToo() throws IOException {
        Path dir = Files.createDirectories(root.resolve("repos/project-" + deletedCase() + ".git/objects/ab"));
        scan.scan();
        assertFalse(Files.exists(dir.getParent().getParent()));
    }

    /** 换过或重建过本机库、库刚被移走重开：新库没有这个编号的使用记录。 */
    @Test void aDatabaseThatNeverSawTheCaseLeavesItAlone() throws IOException {
        long never = project();
        projects.deleteAll();
        kept(leftover("project-" + never + ".git"));
    }

    /** 换库以后还开着的旧页面，把旧编号的使用记录写进了新库。 */
    @Test void aNumberThisDatabaseNeverGaveOutIsNotEvidence() throws IOException {
        long foreign = project() + 1000;
        used(foreign);
        kept(leftover("project-" + foreign + ".git"));
    }

    /** 另一份数据库的同号版本库是完整的，哪怕本机库里这个编号的案卷确实删过。 */
    @Test void aWholeRepositoryIsNeverDeleted() throws IOException {
        long gone = deletedCase();
        kept(whole("project-" + gone + ".git"));
        Path half = leftover("project-" + gone + "-memory.git");
        Files.writeString(half.resolve("HEAD"), "ref");
        kept(half);
    }

    /** 里面有能写的文件或链接的，不是删剩下的那种。 */
    @Test void anythingThatDoesNotLookLikeALeftoverStays() throws IOException {
        long writable = deletedCase(), linked = deletedCase(), link = deletedCase();
        Path one = leftover("project-" + writable + ".git"), two = leftover("project-" + linked + ".git");
        Files.writeString(one.resolve("objects/ab/new"), "being written");
        Path outside = leftover("elsewhere");
        Files.createSymbolicLink(two.resolve("objects/cd"), outside);
        Path three = Files.createSymbolicLink(root.resolve("repos/project-" + link + ".git"), outside);
        for (Path dir : new Path[]{one, two, three, outside}) kept(dir);
    }

    /** 案卷还在，不管读不读得到它的内容。 */
    @Test void aCaseThatIsStillThereOrCannotBeLookedUpIsLeftAlone() throws IOException {
        long alive = project();
        used(alive);
        kept(leftover("project-" + alive + ".git"));

        Path unknown = leftover("project-" + deletedCase() + ".git");
        ProjectRepository broken = Mockito.mock(ProjectRepository.class);
        Mockito.when(broken.existsById(Mockito.anyLong())).thenThrow(new DataAccessResourceFailureException("closed"));
        scan(broken, true).scan();
        assertTrue(Files.exists(unknown.resolve("objects/ab/cd")));
        scan(projects, false).scan();
        assertTrue(Files.exists(unknown.resolve("objects/ab/cd")), "服务器上不扫");
    }

    /** 有清理记录的归每分钟的清扫，那边会核对归属。 */
    @Test void aCaseWithACleanupRecordIsLeftToTheSweep() throws IOException {
        long gone = deletedCase();
        ProjectCleanup row = new ProjectCleanup();
        row.setProjectId(gone);
        row.setPayload("{}");
        row.setCreatedAt(LocalDateTime.now());
        records.save(row);
        kept(leftover("project-" + gone + ".git"));
    }

    @Test void oneInUseIsTriedAgainLater() throws IOException {
        Path dir = leftover("project-" + deletedCase() + ".git");
        Path held = dir.resolve("objects/ab/cd");
        disk.inUse.add(held);
        scan.scan();
        assertTrue(Files.exists(held));
        disk.inUse.clear();
        scan.scan();
        assertFalse(Files.exists(dir));
    }

    private void kept(Path dir) throws IOException {
        Map<String, String> before = content();
        scan.scan();
        assertTrue(Files.exists(dir));
        assertEquals(before, content());
    }

    private DeletedCaseRepoScan scan(ProjectRepository projects, boolean local) {
        StorageProperties properties = new StorageProperties();
        properties.getLocal().setRootPath(root.toString());
        return new DeletedCaseRepoScan(new ProjectStorageResolver(properties, null), projects, records, jdbc, local);
    }

    private long project() {
        Project project = new Project();
        project.setName("synthetic"); project.setProjectType("BLANK"); project.setListedCompanyName(""); project.setTargetCompanyName("");
        project.setUserId(1L); project.setCreatedAt(LocalDateTime.now()); project.setUpdatedAt(LocalDateTime.now());
        return projects.saveAndFlush(project).getId();
    }

    private long deletedCase() {
        long id = project();
        used(id);
        projects.deleteById(id);
        return id;
    }

    private void used(long id) {
        jdbc.update("insert into user_activity_log (user_id, action_type, project_id, timestamp) values (1, 'OPEN_FILE', ?, now())", id);
    }

    private Path leftover(String name) throws IOException {
        Path dir = root.resolve("repos").resolve(name);
        for (String file : new String[]{"objects/ab/cd", "objects/pack/pack-1.pack"}) {
            Path path = dir.resolve(file);
            Files.createDirectories(path.getParent());
            Files.writeString(path, name + file);
            assertTrue(path.toFile().setReadOnly());
        }
        return dir;
    }

    private Path whole(String name) throws IOException {
        Path dir = leftover(name);
        Files.writeString(dir.resolve("HEAD"), "ref: refs/heads/master");
        Files.writeString(dir.resolve("config"), "[awd]");
        return dir;
    }

    private Map<String, String> content() throws IOException {
        Path repos = root.resolve("repos");
        Map<String, String> all = new TreeMap<>();
        try (var walk = Files.walk(repos)) {
            for (Path path : walk.filter(Files::isRegularFile).toList())
                all.put(repos.relativize(path).toString(), Files.readString(path) + " " + path.toFile().canWrite());
        }
        return all;
    }
}
