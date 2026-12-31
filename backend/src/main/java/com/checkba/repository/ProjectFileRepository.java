// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ProjectFile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface ProjectFileRepository extends JpaRepository<ProjectFile, Long> {
    /** Content publication must not merge a stale path/deletion state back over a concurrent move. */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ProjectFile p SET p.fileSize = COALESCE(:size, p.fileSize), p.updatedAt = COALESCE(:modifiedAt, p.updatedAt) "
            + "WHERE p.id = :id AND p.projectId = :projectId AND p.filePath = :path AND p.isDeleted = false")
    int updateContentMetadataIfCurrent(Long id, Long projectId, String path, Long size, java.time.LocalDateTime modifiedAt);

    Optional<ProjectFile> findFirstByProjectIdAndExternalPathAndIsDeletedFalse(Long projectId, String externalPath);

    Optional<ProjectFile> findFirstByExternalPathAndIsDeletedFalse(String externalPath);

    boolean existsByUid(String uid);

    /** Whether the file with this uid is kept from the AI in any project; for copies that only know the uid. */
    @Query("SELECT COUNT(f) > 0 FROM ProjectFile f WHERE f.uid = :uid AND (f.aiBlocked = true OR f.sensitiveMapping = true)")
    boolean isAiBlockedUid(@org.springframework.data.repository.query.Param("uid") String uid);

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("UPDATE ProjectFile p SET p.uid = :uid WHERE p.id = :id AND ((:previous IS NULL AND p.uid IS NULL) OR p.uid = :previous)")
    int assignCatalogUidIfUnchanged(Long id, String previous, String uid);

    @org.springframework.data.jpa.repository.Query("SELECT p.uid FROM ProjectFile p WHERE p.id = :id")
    String readCatalogUid(Long id);

    /**
     * 根据项目 ID 查询所有文件（包含已删除），用于文件树清单采集
     */
    List<ProjectFile> findByProjectId(Long projectId);

    /** Rows that carry an AI mark or depend on a transcript's sources, recycle bin included; ProjectFileAccessService.canAiRead decides (dev-board#2801). */
    @Query("SELECT f FROM ProjectFile f WHERE f.projectId = :projectId AND (f.aiBlocked = true OR f.sensitiveMapping = true "
            + "OR f.transcriptSources IS NOT NULL OR f.transcriptRecordings IS NOT NULL)")
    List<ProjectFile> findAiBlockedCandidates(@org.springframework.data.repository.query.Param("projectId") Long projectId);

    /** The same in every project: the team vault belongs to none of them. */
    @Query("SELECT f FROM ProjectFile f WHERE f.aiBlocked = true OR f.sensitiveMapping = true "
            + "OR f.transcriptSources IS NOT NULL OR f.transcriptRecordings IS NOT NULL")
    List<ProjectFile> findAllAiBlockedCandidates();

    @Query("SELECT DISTINCT f.projectId FROM ProjectFile f WHERE f.aiBlocked = true AND f.aiBlockedAt >= :since")
    List<Long> findProjectsMarkedSince(@org.springframework.data.repository.query.Param("since") java.time.LocalDateTime since);

    /**
     * The only way the AI mark of a stored row changes (dev-board#2801); saving the row leaves it alone.
     * With {@code undecidedOnly} a row somebody has already set either way stays as it is.
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ProjectFile f SET f.aiBlocked = :blocked, f.aiBlockedAt = :at, f.aiRedactedFileId = :copyId, f.aiBlockGuessed = :guessed "
            + "WHERE f.id = :id AND (:undecidedOnly = false OR f.aiBlocked IS NULL)")
    int updateAiBlock(Long id, Boolean blocked, java.time.LocalDateTime at, Long copyId, Boolean guessed, boolean undecidedOnly);

    /** The mark of this row came from a restored file (dev-board#2801); never cleared, it only picks the words. */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ProjectFile f SET f.aiBlockRestored = TRUE WHERE f.id = :id")
    int markAiBlockRestored(Long id);

    /** The only way the transcript sources of a stored row change (dev-board#484). */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ProjectFile f SET f.transcriptSources = :sources, f.transcriptRecordings = :recordings WHERE f.id = :id")
    int updateTranscriptSources(Long id, String sources, String recordings);

    /** This project's files that hold words of a transcript, recycle bin included. */
    @Query("SELECT f FROM ProjectFile f WHERE f.projectId = :projectId AND (f.transcriptSources IS NOT NULL OR f.transcriptRecordings IS NOT NULL)")
    List<ProjectFile> findMadeFromTranscripts(Long projectId);

    @Query("SELECT f FROM ProjectFile f WHERE f.uid = :uid AND (f.transcriptSources IS NOT NULL OR f.transcriptRecordings IS NOT NULL)")
    List<ProjectFile> findMadeFromTranscriptsByUid(String uid);

    /** Marks what was written from a recording, in every project. {@code recording} is the id in a pattern: %,id,% */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ProjectFile f SET f.aiBlocked = true, f.aiBlockedAt = :at WHERE f.transcriptRecordings IS NOT NULL "
            + "AND CONCAT(',', f.transcriptRecordings, ',') LIKE :recording AND (f.aiBlocked IS NULL OR f.aiBlocked = false)")
    int keepMadeFromRecording(String recording, java.time.LocalDateTime at);

    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE MeetingRecording m SET m.audioKeptFromAi = true WHERE m.audioFileId = :audioFileId")
    int keepTranscriptsOfRecording(Long audioFileId);

    /** Whether a recording that has no row any more was kept from the AI when it was deleted. */
    @Query("SELECT COUNT(m) > 0 FROM MeetingRecording m WHERE m.audioFileId = :audioFileId AND m.audioKeptFromAi = true")
    boolean wasRecordingKeptFromAi(Long audioFileId);

    /**
     * 根据项目 ID 和父文件夹 ID 查询文件列表（按排序序号排序，排除已删除）
     */
    List<ProjectFile> findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(Long projectId, Long parentId);
    
    // Legacy support: alias to above (implicit filter)
    // FIX: Use IS NULL check for null parentId, otherwise = comparison
    @org.springframework.data.jpa.repository.Query("SELECT pf FROM ProjectFile pf WHERE pf.projectId = :projectId AND (:parentId IS NULL AND pf.parentId IS NULL OR pf.parentId = :parentId) AND pf.isDeleted = false ORDER BY pf.sortOrder ASC")
    List<ProjectFile> findByProjectIdAndParentIdOrderBySortOrderAsc(Long projectId, Long parentId);

    /**
     * 根据项目 ID 和父文件夹 ID 查询文件列表（按排序序号排序，包含已删除）
     * 用于彻底删除和还原时查找所有子文件
     */
    @org.springframework.data.jpa.repository.Query("SELECT pf FROM ProjectFile pf WHERE pf.projectId = :projectId AND (:parentId IS NULL AND pf.parentId IS NULL OR pf.parentId = :parentId) ORDER BY pf.sortOrder ASC")
    List<ProjectFile> findByProjectIdAndParentId(Long projectId, Long parentId);

    /**
     * 根据项目 ID 查询所有文件（排除已删除）
     */
    List<ProjectFile> findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(Long projectId);

    /** 每个项目有几份文件（不含文件夹与已删除）、最近一份进来或更新的时间：[projectId, count, 最晚 createdAt, 最晚 updatedAt]。 */
    @Query("select f.projectId, count(f), max(f.createdAt), max(f.updatedAt) from ProjectFile f where f.projectId in :projectIds and f.isDeleted = false "
            + "and (f.isFolder is null or f.isFolder = false) group by f.projectId")
    List<Object[]> countFilesByProjectIds(@org.springframework.data.repository.query.Param("projectIds") java.util.Collection<Long> projectIds);

    /** 只要名字（文件与文件夹），不加载整行：建议语核对文件名用（dev-board#2821）。 */
    @Query("select f.name from ProjectFile f where f.projectId = :projectId and f.isDeleted = false order by f.id desc")
    List<String> findNames(@org.springframework.data.repository.query.Param("projectId") Long projectId, org.springframework.data.domain.Pageable page);

    /** 少量标签恢复只读取给定 ID，不加载完整项目文件清单。 */
    List<ProjectFile> findByProjectIdAndIdInAndIsDeletedFalse(Long projectId, List<Long> fileIds);

    /** 对账落库前重查：这些名字里已经登记过的在用行（文件与文件夹）。 */
    List<ProjectFile> findByProjectIdAndNameInAndIsDeletedFalse(Long projectId, java.util.Collection<String> names);

    /** 交办的新文件扫描（dev-board#2509）：某时刻之后进项目、未删除的文件行。 */
    List<ProjectFile> findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndCreatedAtAfter(
            Long projectId, java.time.LocalDateTime after);

    /** 同上，按行号水位：设立时记下的最大 id 之后新建的行；不受系统时钟回拨影响。 */
    List<ProjectFile> findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndIdGreaterThan(Long projectId, Long afterId);

    /** 项目里当前最大的文件行 id（含已删除），交办设立时作新文件水位；空项目返回 null。 */
    @Query("SELECT MAX(pf.id) FROM ProjectFile pf WHERE pf.projectId = :projectId")
    Long maxIdInProject(@org.springframework.data.repository.query.Param("projectId") Long projectId);

    @org.springframework.data.jpa.repository.Query("SELECT pf FROM ProjectFile pf WHERE pf.projectId = :projectId AND pf.isDeleted = false ORDER BY pf.sortOrder ASC")
    List<ProjectFile> findByProjectIdOrderBySortOrderAsc(Long projectId);

    /**
     * 某用户名下未删除的文件数（本机身份候选的「数据量」信号之一，见 LocalIdentityService）
     */
    long countByUserIdAndIsDeletedFalse(Long userId);

    /**
     * 根据父文件夹 ID 查询子文件数量（排除已删除）
     */
    long countByParentIdAndIsDeletedFalse(Long parentId);
    
    @org.springframework.data.jpa.repository.Query("SELECT COUNT(pf) FROM ProjectFile pf WHERE pf.parentId = :parentId AND pf.isDeleted = false")
    long countByParentId(Long parentId);

    /**
     * 检查同一父文件夹下是否存在同名文件/文件夹（排除已删除）
     */
    boolean existsByProjectIdAndParentIdAndNameAndIdNotAndIsDeletedFalse(Long projectId, Long parentId, String name, Long excludeId);
    
    @org.springframework.data.jpa.repository.Query("SELECT COUNT(pf) > 0 FROM ProjectFile pf WHERE pf.projectId = :projectId AND (:parentId IS NULL AND pf.parentId IS NULL OR pf.parentId = :parentId) AND pf.name = :name AND pf.id <> :excludeId AND pf.isDeleted = false")
    boolean existsByProjectIdAndParentIdAndNameAndIdNot(Long projectId, Long parentId, String name, Long excludeId);

    /**
     * 同名查重的「含回收站」变体：不过滤 isDeleted。RENAME 策略用它——软删只翻 isDeleted
     * 不动磁盘，回收站那份同名文件的字节仍在按名字算出的物理路径上，必须算冲突。
     * 只差大小写也算同名：Mac / Windows 的磁盘不分大小写，项目又会在不同系统之间同步。
     */
    @org.springframework.data.jpa.repository.Query("SELECT COUNT(pf) > 0 FROM ProjectFile pf WHERE pf.projectId = :projectId AND (:parentId IS NULL AND pf.parentId IS NULL OR pf.parentId = :parentId) AND LOWER(pf.name) = LOWER(:name)")
    boolean existsByProjectIdAndParentIdAndNameIncludingDeleted(Long projectId, Long parentId, String name);

    /**
     * 根据 WPS 文件 ID 查询文件
     */
    List<ProjectFile> findByWpsFileId(String wpsFileId);

    /** doc_file_link 迁移用：按 (projectId, wpsFileId) 反查报告文件。 */
    Optional<ProjectFile> findFirstByProjectIdAndWpsFileId(Long projectId, String wpsFileId);

    /**
     * 根据项目 ID、父文件夹 ID 和名称查询文件 (排除已删除)
     */
    Optional<ProjectFile> findByProjectIdAndParentIdAndNameAndIsDeletedFalse(Long projectId, Long parentId, String name);
    
    @org.springframework.data.jpa.repository.Query("SELECT pf FROM ProjectFile pf WHERE pf.projectId = :projectId AND (:parentId IS NULL AND pf.parentId IS NULL OR pf.parentId = :parentId) AND pf.name = :name AND pf.isDeleted = false")
    Optional<ProjectFile> findByProjectIdAndParentIdAndName(Long projectId, Long parentId, String name);

    /**
     * 某父文件夹下当前最大排序序号（排除已删除），无子项时返回 null。
     * 新建文件/文件夹此前靠拉整个同级列表在内存里求 max（每次新建都是一次 O(同级文件数)
     * 的读取），同一文件夹下连续新建 N 个就是累计 O(N^2)——300 张截图落进同一目录时
     * 累计读取达数万行。改成单条聚合查询后单次新建是一次索引扫描。
     * 拆成 root（parent_id IS NULL）和 child（parent_id = :parentId）两条查询，避免
     * (:parentId IS NULL AND ... OR ...) 导致 H2 优化器无法命中 (project_id, parent_id) 复合索引而退化为全表扫描。
     */
    @org.springframework.data.jpa.repository.Query("SELECT MAX(pf.sortOrder) FROM ProjectFile pf WHERE pf.projectId = :projectId AND pf.parentId IS NULL AND pf.isDeleted = false")
    Integer maxRootSortOrder(Long projectId);

    @org.springframework.data.jpa.repository.Query("SELECT MAX(pf.sortOrder) FROM ProjectFile pf WHERE pf.projectId = :projectId AND pf.parentId = :parentId AND pf.isDeleted = false")
    Integer maxChildSortOrder(Long projectId, Long parentId);

    default Integer maxSortOrder(Long projectId, Long parentId) {
        return parentId == null ? maxRootSortOrder(projectId) : maxChildSortOrder(projectId, parentId);
    }

    /**
     * 一批项目各自的「最近一次文件活动时间」（排除已删除），返回 [projectId, maxUpdatedAt]。
     *
     * 项目列表要显示「最近修改」，而 Project.updatedAt 只在建项目与改项目名时写过，
     * 拿它当修改时间会得到一个永远等于创建日期的列（假数据）。真正的活动落在文件行上：
     * 新建/改名/移动/删除/覆盖保存都会写 ProjectFile.updatedAt。
     *
     * 一次 group by 拿全部，不给已经是 N+1 的列表页再加一层每项一查。
     */
    @org.springframework.data.jpa.repository.Query("SELECT pf.projectId, MAX(pf.updatedAt) FROM ProjectFile pf WHERE pf.projectId IN :projectIds AND pf.isDeleted = false GROUP BY pf.projectId")
    List<Object[]> findLastActivityByProjectIds(List<Long> projectIds);

    /**
     * 计算项目文件总大小（排除已删除）
     */
    @org.springframework.data.jpa.repository.Query("SELECT SUM(pf.fileSize) FROM ProjectFile pf WHERE pf.projectId = :projectId AND pf.isDeleted = false")
    Long sumSizeByProjectId(Long projectId);

    /** With the trash: it takes up space until its bytes are gone. */
    @org.springframework.data.jpa.repository.Query("SELECT COALESCE(SUM(pf.fileSize), 0) FROM ProjectFile pf WHERE pf.projectId = :projectId AND pf.isFolder = false")
    long sumStoredSizeByProjectId(Long projectId);

    // Include soft-deleted rows: trash still occupies physical storage until bytes are deleted.
    @org.springframework.data.jpa.repository.Query("SELECT pf FROM ProjectFile pf WHERE pf.isFolder = false AND pf.projectId IN (SELECT p.id FROM Project p WHERE p.userId = :userId)")
    List<ProjectFile> findCloudFilesByOwner(Long userId);

    /**
     * 根据物理文件路径查询
     */
    Optional<ProjectFile> findByFilePath(String filePath);

    /**
     * 查询回收站文件（已删除）
     */
    List<ProjectFile> findByProjectIdAndIsDeletedTrueOrderByDeletedAtDesc(Long projectId);

    /**
     * 项目文件树骨架（排除软删除）：只取统计需要的四列，不 hydrate 实体、不传文件内容。
     * 行形状 [id(Long), parentId(Long), isFolder(Boolean), name(String)]。
     *
     * 概览页统计条要剔除 __staging_area__ 与 AI Assistant Files 的整棵子树，
     * 派生 count 方法做不到递归，因此一次取回骨架、由服务层在内存里走一遍，
     * 对外仍然只发两个整数。不要拿它当文件树接口用。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT pf.id, pf.parentId, pf.isFolder, pf.name FROM ProjectFile pf "
            + "WHERE pf.projectId = :projectId AND pf.isDeleted = false")
    List<Object[]> findTreeSkeletonByProjectId(
            @org.springframework.data.repository.query.Param("projectId") Long projectId);

    /**
     * 按 fileType 精确取文件行（不含文件夹与软删除）。
     *
     * <p>只有一个用处：{@code MediaFileTypeReconciler} 修 dev-board#417 留下的存量脏行
     * （file_type 被写成 image/video/audio 这类 mediaType 而不是扩展名）。
     * fileType 是扩展名，正常值里不可能出现这三个词，所以按它取行既精确又不会误伤。
     */
    List<ProjectFile> findByFileTypeInAndIsFolderFalseAndIsDeletedFalse(List<String> fileTypes);

    /**
     * 按父节点 ID 取行（含软删除）。给 {@code OrphanParentReconciler} 用：
     * 取 parent_id=0 的孤儿行（dev-board#457），以及取某个孤儿文件夹下的子项。
     * 注意与上面那些 {@code (:parentId IS NULL AND ...)} 的查询不同，这里的
     * parentId 必须是非 null 的具体值。
     */
    List<ProjectFile> findByParentId(Long parentId);

    /**
     * 同一项目内被多条存活文件行共用的物理路径，返回 [projectId, filePath]。
     *
     * <p>正常情况下路径由「父链 + 文件名」算出来，不可能撞；撞了就说明某条父链断了
     * （dev-board#457 的 parent_id=0 孤儿就是这样：路径解析在缺失的父节点处断链、
     * 落回项目根，与根下那条真行算出同一个路径），两条行从此指向同一份字节，
     * 改名/删除任何一条都会影响另一条。用聚合查询挑出来，不整表 hydrate。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT pf.projectId, pf.filePath FROM ProjectFile pf "
            + "WHERE pf.isFolder = false AND pf.isDeleted = false AND pf.filePath IS NOT NULL "
            + "GROUP BY pf.projectId, pf.filePath HAVING COUNT(pf.id) > 1")
    List<Object[]> findDuplicateLiveFilePaths();

    /** 上一条挑出来的路径对应的那几行（存活的文件行）。 */
    List<ProjectFile> findByProjectIdAndFilePathAndIsDeletedFalse(Long projectId, String filePath);

    /** 本项目里有没有一份文件的来源元数据带着这段内容（PPT 服务项目号的归属）。 */
    boolean existsByProjectIdAndMetaJsonContaining(Long projectId, String fragment);

    /** 别的项目里可能也存在这些键上的文件行（含回收站）；键是路径还是编号由调用方按行再判。 */
    @org.springframework.data.jpa.repository.Query("SELECT pf FROM ProjectFile pf WHERE pf.projectId <> :projectId "
            + "AND (pf.filePath IN :keys OR pf.wpsFileId IN :keys)")
    List<ProjectFile> findOtherProjectsFilesStoredAt(@org.springframework.data.repository.query.Param("projectId") Long projectId,
            @org.springframework.data.repository.query.Param("keys") java.util.Collection<String> keys);
}
