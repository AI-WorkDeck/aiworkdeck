// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.maintenance;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.DuplicateFileRows;
import com.checkba.service.ProjectFileAccessService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 启动期对账：修 {@code project_file.parent_id = 0} 留下的孤儿行与它们催生的重复节点
 * （dev-board#457）。
 *
 * <h3>坏数据是怎么来的</h3>
 * Agent 的 {@code create_folder} 把「放项目根目录」写成 {@code parentFolderId=0}
 * （LLM 的惯用写法），而服务层此前不校验父节点，于是落了一批 {@code parent_id=0} 的行——
 * 库里并没有 id=0 这一行。前端 {@code normalizeParentId} 把 0 当根画出来，看着像普通根文件夹；
 * 后端的同名查重却把 0 与 NULL 当两个不同的父节点。本地文件夹对账器随后按
 * {@code rowKey("root/名字")} 找不到这条孤儿行，就再建一条真正的根行——资源管理器顶部
 * 于是多出一个重复节点，刷新、重启都在。写入侧的闸已经补上
 * （{@code ProjectFileService.resolveParentId}），但**存量行救不回来**：那批行就躺在
 * 每一台已经让 Agent 整理过文件的机器上。本仓没有 SQL 迁移框架（ddl-auto: update），
 * 所以照 {@code MediaFileTypeReconciler} 的成例做成启动期对账。
 *
 * <h3>做三件事，都只动数据库、一个字节都不碰磁盘</h3>
 * <ol>
 *   <li><b>归位</b>：{@code parent_id=0} 的行，根下没有同名同类的存活行时，直接把
 *       parent_id 改成 null——它本来要的就是「根」；</li>
 *   <li><b>并档</b>：根下已经有同名文件夹（那条正是对账器补出来的重复节点）时，两个文件夹留 id 小的那个，
 *       另一个的子项挂过去，子项同名时同样留 id 小的，最后软删除空掉的那个；</li>
 *   <li><b>去重</b>：同一项目内 file_path 相同的多条存活文件行只留 id 最小的一条，
 *       其余软删除——它们指向同一份字节，留着改名/删除任何一条都会伤到另一条。</li>
 * </ol>
 * 留最早那条，编号不变；其余几条的标记、设置与各处引用都并过去（{@link DuplicateFileRows}，dev-board#3044）。
 *
 * <p><b>为什么不用搬文件</b>：孤儿行的物理路径在缺失的父节点处就断链了
 * （{@code buildPhysicalPath} 查不到 id=0 便 break），算出来的正是「根 / 文件夹名 / 文件名」，
 * 与并档目标那条根行算出的字符串逐字相同。归位与并档因此都不改变任何一行的 file_path，
 * 磁盘上的目录与文件原封不动。
 *
 * <p><b>回收站里的孤儿只归位不并档</b>：它们已经是删除态，界面上看不见，没有并档的必要；
 * 但把 0 归成 null 能保证律师从回收站还原它时不会又得到一条谁也点不开的孤儿行。
 * 根下已有同名存活行时连归位也不做——那属于还原时才该让用户看见的普通重名。
 *
 * <p>幂等：跑完一遍之后 parent_id=0 的行与重复路径都不存在了，之后每次启动都是 0 条，
 * 健康安装里连一条 INFO 都不会打。失败只 warn，不拖垮启动。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class OrphanParentReconciler {

    /** 模型/前端表达「项目根」的另一种写法，库里并没有这一行。 */
    private static final long ORPHAN_PARENT_ID = 0L;

    private final ProjectFileRepository projectFileRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.version.WorkSessionService contentLocks;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DuplicateFileRows duplicates;
    /** 并一个项目的行与改指引用要么都做，要么都不做：行进了回收站、引用没改，下次就再也找不到它们。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactions;
    @org.springframework.beans.factory.annotation.Value("${desktop.local-core.enabled:false}")
    private boolean localCoreEnabled;
    private boolean startupAttempted;
    private boolean startupSucceeded;

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        prepareForDocumentRequests();
    }

    /** The local document gate may require this repair earlier in the same Ready event. */
    public synchronized boolean prepareForDocumentRequests() {
        if (startupAttempted) return startupSucceeded;
        startupAttempted = true;
        try {
            reconcile();
            startupSucceeded = true;
        } catch (RuntimeException e) {
            // 对账是顺手活，读不到文件表不该拦住启动
            log.warn("孤儿父节点对账跳过：{}", e.toString());
        }
        return startupSucceeded;
    }

    /** @return 被改写（含软删除）的行数，供测试与日志用 */
    public int reconcile() {
        if (localCoreEnabled && contentLocks == null) throw new IllegalStateException("Content lock service is unavailable");
        var projects = new java.util.TreeSet<Long>();
        for (var file : projectFileRepository.findByParentId(ORPHAN_PARENT_ID)) projects.add(file.getProjectId());
        for (var group : projectFileRepository.findDuplicateLiveFilePaths()) projects.add((Long) group[0]);
        int changed = 0;
        for (long projectId : projects) {
            int[] now = {0};
            if (localCoreEnabled) contentLocks.runLocked(projectId, () -> now[0] = reconcileProject(projectId));
            else now[0] = reconcileProject(projectId);
            changed += now[0];
        }
        if (changed > 0) {
            log.info("孤儿父节点对账完成：共处理 {} 行", changed);
        }
        return changed;
    }

    private int reconcileProject(Long projectId) {
        if (transactions == null) return healProject(projectId);
        return new org.springframework.transaction.support.TransactionTemplate(transactions).execute(tx -> healProject(projectId));
    }

    private int healProject(Long projectId) {
        List<DuplicateFileRows.Joined> joined = new ArrayList<>();
        int changed = healOrphanRows(projectId, joined) + dedupeByFilePath(projectId, joined);
        if (duplicates != null) duplicates.repoint(joined);
        return changed;
    }

    // ---- (a)(b) parent_id = 0 的孤儿行 ----

    private int healOrphanRows(Long projectId, List<DuplicateFileRows.Joined> joined) {
        int changed = 0;
        for (ProjectFile orphan : projectFileRepository.findByProjectIdAndParentId(projectId, ORPHAN_PARENT_ID)) {
            ProjectFile twin = liveRootTwinOf(orphan);
            if (Boolean.TRUE.equals(orphan.getIsDeleted())) {
                if (twin == null) {
                    changed += moveToRoot(orphan, "回收站行");
                }
                continue;
            }
            if (twin == null) {
                changed += moveToRoot(orphan, "根下无同名行");
                continue;
            }
            // 两条的物理路径相同（路径断链后算出的是同一个字符串），留早的，字节不动
            boolean orphanStays = orphan.getId() < twin.getId();
            if (orphanStays) changed += moveToRoot(orphan, "比根下同名的那条早");
            changed += join(orphanStays ? orphan : twin, orphanStays ? twin : orphan, joined);
        }
        return changed;
    }

    /** 根下同名同类（文件夹对文件夹、文件对文件）的存活行。 */
    private ProjectFile liveRootTwinOf(ProjectFile orphan) {
        List<ProjectFile> rootRows =
                projectFileRepository.findByProjectIdAndParentIdOrderBySortOrderAsc(orphan.getProjectId(), null);
        for (ProjectFile r : rootRows) {
            if (!r.getId().equals(orphan.getId())
                    && r.getName() != null && r.getName().equals(orphan.getName())
                    && Boolean.TRUE.equals(r.getIsFolder()) == Boolean.TRUE.equals(orphan.getIsFolder())) {
                return r;
            }
        }
        return null;
    }

    private int moveToRoot(ProjectFile orphan, String why) {
        orphan.setParentId(null);
        orphan.setUpdatedAt(LocalDateTime.now());
        projectFileRepository.save(orphan);
        log.info("孤儿父节点对账：{} {} parent_id 0 → null（{}）",
                Boolean.TRUE.equals(orphan.getIsFolder()) ? "文件夹" : "文件",
                orphan.getId(), why);
        return 1;
    }

    /**
     * 把 {@code dropped} 并进 {@code kept}：标记、设置并过去；文件夹还要把子项改挂过去，同名的再逐个并。
     * 两条同名，物理路径不变，不搬任何文件。最后软删除 {@code dropped}。
     */
    private int join(ProjectFile kept, ProjectFile dropped, List<DuplicateFileRows.Joined> joined) {
        int changed = 0;
        if (Boolean.TRUE.equals(kept.getIsFolder())) {
            // 复制一份：下面 add 进来的是「刚改挂过去的子项」，要参与后续同名判断
            List<ProjectFile> keptChildren = new ArrayList<>(projectFileRepository.findByParentId(kept.getId()).stream()
                    .filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).toList());
            for (ProjectFile child : projectFileRepository.findByParentId(dropped.getId())) {
                if (Boolean.TRUE.equals(child.getIsDeleted())) continue;
                ProjectFile twin = keptChildren.stream().filter(t -> t.getName() != null && t.getName().equals(child.getName())
                        && Boolean.TRUE.equals(t.getIsFolder()) == Boolean.TRUE.equals(child.getIsFolder())).findFirst().orElse(null);
                if (twin != null && twin.getId() < child.getId()) {
                    changed += join(twin, child, joined);
                    continue;
                }
                child.setParentId(kept.getId());
                child.setUpdatedAt(LocalDateTime.now());
                projectFileRepository.save(child);
                keptChildren.add(child);
                changed++;
                log.info("孤儿父节点对账：{}（{}）从文件夹 {} 改挂到同名文件夹 {}",
                        Boolean.TRUE.equals(child.getIsFolder()) ? "文件夹" : "文件",
                        child.getId(), dropped.getId(), kept.getId());
                if (twin != null) {
                    keptChildren.remove(twin);
                    changed += join(child, twin, joined);
                }
            }
        }
        return changed + absorb(kept, List.of(dropped), joined);
    }

    /** 标记和设置并进留下的那条，其余进回收站。它们也带上标记：从回收站还原出来指向的是同一份字节。 */
    private int absorb(ProjectFile kept, List<ProjectFile> dropped, List<DuplicateFileRows.Joined> joined) {
        DuplicateFileRows.mergeFields(projectFileRepository, kept, dropped);
        int changed = 0;
        for (ProjectFile f : dropped) {
            if (ProjectFileAccessService.isAiMarked(kept)) {
                ProjectFileAccessService.inheritAiBlock(projectFileRepository, f, kept);
            }
            ProjectFileAccessService.mergeSources(f, List.of(kept), projectFileRepository);
            changed += softDelete(f, "与 " + kept.getId() + " 是同一个位置的重复登记");
            joined.add(new DuplicateFileRows.Joined(kept, f));
        }
        return changed;
    }

    // ---- (c) 同一项目内重复的 file_path ----

    private int dedupeByFilePath(Long projectId, List<DuplicateFileRows.Joined> joined) {
        int changed = 0;
        for (Object[] row : projectFileRepository.findDuplicateLiveFilePaths()) {
            if (!projectId.equals(row[0])) continue;
            List<ProjectFile> rows = new ArrayList<>(
                    projectFileRepository.findByProjectIdAndFilePathAndIsDeletedFalse(projectId, (String) row[1]));
            rows.removeIf(f -> Boolean.TRUE.equals(f.getIsFolder()));
            if (rows.size() < 2) continue;
            rows.sort(DuplicateFileRows.OLDEST_FIRST);
            changed += absorb(rows.get(0), rows.subList(1, rows.size()), joined);
        }
        return changed;
    }

    // ---- 软删除（只翻标志位，磁盘文件保留，用户可从回收站还原）----

    private int softDelete(ProjectFile row, String why) {
        if (Boolean.TRUE.equals(row.getIsDeleted())) return 0;
        row.setIsDeleted(true);
        row.setDeletedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        projectFileRepository.save(row);
        log.info("孤儿父节点对账：{}（{}）移入回收站（{}）；磁盘文件保留",
                Boolean.TRUE.equals(row.getIsFolder()) ? "文件夹" : "文件", row.getId(), why);
        return 1;
    }
}
