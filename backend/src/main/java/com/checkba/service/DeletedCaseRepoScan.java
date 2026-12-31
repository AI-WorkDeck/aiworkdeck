// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.repository.ProjectCleanupRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.storage.OwnedTree;
import com.checkba.storage.ProjectStorageResolver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 0.99.0 及更早在 Windows 上删案卷，版本库里只读的对象删不掉，又没有清理记录，只能到盘上去认（dev-board#3137）。
 *
 * <p>下面几条全部成立才删，有一条说不准就留着、记一行日志：
 * <ol>
 * <li>只剩删不掉的那部分：目录里除了 {@code objects} 什么都没有，剩下的文件全是只读。能打开的版本库都有 HEAD 和 config，
 * 不论是谁的都不碰；</li>
 * <li>本机库里没有这个案卷，也没有它的清理记录（有记录的归 {@link ProjectCleanupService}）；</li>
 * <li>本机库里留着这个编号的使用记录，它们在删案卷时不删：这份库确实有过这个案卷。换过、重建过、刚移走重开的库里没有；</li>
 * <li>这份库发出过这个编号：换库以后还开着的旧页面会把旧编号的记录写进新库。</li>
 * </ol>
 */
@Component
public class DeletedCaseRepoScan {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DeletedCaseRepoScan.class);
    private static final Pattern NAME = Pattern.compile("project-([1-9][0-9]{0,17})(-memory)?\\.git");
    /** 删案卷时保留的、带案卷编号的表。 */
    private static final List<String> KEPT = List.of("user_activity_log", "token_usage", "agent_run_record");

    private final ProjectStorageResolver storage;
    private final ProjectRepository projects;
    private final ProjectCleanupRepository records;
    private final JdbcTemplate jdbc;
    private final boolean localMode;
    /** 每个目录每次运行只记一次。 */
    private final Set<Path> reported = new HashSet<>();

    public DeletedCaseRepoScan(ProjectStorageResolver storage, ProjectRepository projects, ProjectCleanupRepository records,
                               JdbcTemplate jdbc, @Value("${security.local-mode:false}") boolean localMode) {
        this.storage = storage;
        this.projects = projects;
        this.records = records;
        this.jdbc = jdbc;
        this.localMode = localMode;
    }

    @Scheduled(initialDelay = 90_000, fixedDelay = 3_600_000)
    public synchronized void scan() {
        Path repos = storage.globalRoot().resolve("repos");
        if (!localMode || !Files.isDirectory(repos)) return;
        List<Path> found = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(repos, "project-*.git")) {
            stream.forEach(found::add);
        } catch (IOException | DirectoryIteratorException e) {
            log.warn("查不了已删除案卷留下的版本库，稍后再查: {}", e.toString());
            return;
        }
        for (Path dir : found) {
            Matcher name = NAME.matcher(dir.getFileName().toString());
            if (name.matches()) check(Long.parseLong(name.group(1)), dir);
        }
    }

    private void check(long id, Path dir) {
        try {
            if (!onlyWhatCouldNotBeDeleted(dir)) return;
            if (projects.existsById(id) || records.existsById(id)) return;
            if (!wasHere(id)) {
                if (reported.add(dir)) log.warn("只剩一部分的版本库，本机库里没有这个案卷删除过的凭据，留着: project={}, dir={}", id, dir);
                return;
            }
            OwnedTree.delete(dir);
            log.info("以前删除的案卷留下的版本库已清掉: project={}, dir={}", id, dir);
        } catch (IOException | DataAccessException e) {
            if (reported.add(dir)) log.warn("以前删除的案卷留下的版本库这次没清掉，会再试: project={}, dir={}", id, dir, e);
        }
    }

    private static boolean onlyWhatCouldNotBeDeleted(Path dir) throws IOException {
        if (!OwnedTree.realDirectory(dir)) return false;
        Path objects = dir.resolve("objects");
        // 先看最上面一层：完整的版本库不用往里读。
        try (var stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) if (!child.equals(objects)) return false;
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        for (Path path : OwnedTree.entries(dir)) {
            if (OwnedTree.realDirectory(path)) continue;
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !OwnedTree.readOnly(path)) return false;
        }
        return true;
    }

    private boolean wasHere(long id) {
        // identity_base 是 H2 的下一个编号；查不到（别的数据库）就当不知道。
        Long next = jdbc.queryForObject("select identity_base from information_schema.columns "
                + "where table_schema = 'public' and table_name = 'project' and column_name = 'id'", Long.class);
        if (next == null || id >= next) return false;
        for (String table : KEPT)
            if (jdbc.queryForObject("select count(*) from " + table + " where project_id = ?", Long.class, id) > 0) return true;
        return false;
    }
}
