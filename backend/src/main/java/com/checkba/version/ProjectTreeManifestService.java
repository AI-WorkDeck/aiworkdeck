// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.RememberedAiMark;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.RememberedAiMarkRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 文件树清单：把数据库里的文件树随版本一起存进仓库，
 * 使「退回到某一版」能同时还原目录结构、排序与回收站状态。
 */
@Service
public class ProjectTreeManifestService {

    public static final String MANIFEST_PATH = ".awd/tree.json";

    private final ProjectFileRepository projectFileRepository;
    private final ProjectRepoService repoService;
    private final ObjectMapper objectMapper;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    /** Null only where a test builds this service by hand. */
    private RememberedAiMarkRepository rememberedAiMarks;

    @Autowired
    public void setRememberedAiMarks(RememberedAiMarkRepository rememberedAiMarks) {
        this.rememberedAiMarks = rememberedAiMarks;
    }

    public ProjectTreeManifestService(ProjectFileRepository projectFileRepository,
                                      ProjectRepoService repoService,
                                      ObjectMapper objectMapper,
                                      UserRepository userRepository,
                                      ProjectRepository projectRepository) {
        this.projectFileRepository = projectFileRepository;
        this.repoService = repoService;
        this.objectMapper = objectMapper;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
    }

    /** 从数据库采集当前文件树（清单 v2）。软删除节点也收；存量行缺 uid 就地回填。 */
    @Transactional
    public TreeManifest capture(long projectId) {
        try {
            List<ProjectFile> files = projectFileRepository.findByProjectId(projectId)
                    .stream().sorted(Comparator.comparing(ProjectFile::getId)).toList();
            for (ProjectFile f : files) {
                if (f.getUid() == null || f.getUid().isBlank()) {
                    f.setUid(UUID.randomUUID().toString());
                    projectFileRepository.save(f);
                }
            }
            Map<Long, String> uidById = new HashMap<>();
            for (ProjectFile f : files) uidById.put(f.getId(), f.getUid());
            Map<Long, String> authorCache = new HashMap<>();
            List<TreeManifest.Node> nodes = files.stream()
                    .map(f -> new TreeManifest.Node(
                            null, null, f.getName(),
                            Boolean.TRUE.equals(f.getIsFolder()),
                            f.getFileType(), f.getSortOrder(), null,
                            Boolean.TRUE.equals(f.getIsDeleted()), null,
                            f.getUid(),
                            f.getParentId() == null ? null : uidById.get(f.getParentId()),
                            repoRelative(projectId, f.getFilePath()),
                            authorUsername(f.getUserId(), authorCache),
                            !ProjectFileAccessService.isAiMarked(f) ? null : Boolean.TRUE))
                    .toList();
            return new TreeManifest(TreeManifest.CURRENT_VERSION, nodes);
        } catch (Exception e) {
            throw new VersionException("采集文件树清单失败: project=" + projectId, e);
        }
    }

    private String authorUsername(Long userId, Map<Long, String> cache) {
        if (userId == null) return null;
        return cache.computeIfAbsent(userId, id ->
                userRepository.findById(id).map(User::getUsername).orElse(null));
    }

    public void writeToWorkTree(long projectId, TreeManifest manifest) {
        try {
            Path target = repoService.workTree(projectId).resolve(MANIFEST_PATH);
            Files.createDirectories(target.getParent());
            Files.writeString(target,
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new VersionException("写入文件树清单失败: project=" + projectId, e);
        }
    }

    /** 读取某一版的清单；该版没有清单（例如开启版本记录之前的历史）时返回 null。 */
    public TreeManifest readAtRef(long projectId, String ref) {
        byte[] bytes = repoService.readBlobAtCommit(projectId, ref, MANIFEST_PATH);
        if (bytes == null || bytes.length == 0) return null;
        try {
            return objectMapper.readValue(new String(bytes, StandardCharsets.UTF_8),
                    TreeManifest.class);
        } catch (Exception e) {
            throw new VersionException("解析文件树清单失败: project=" + projectId + " ref=" + ref, e);
        }
    }

    /**
     * Where the files kept from the AI (dev-board#2801) lie now and lay in the given versions, relative to the
     * repository. A rename leaves the earlier name in history, so the current paths alone are not enough.
     * Compare with {@link ProjectFileAccessService#pathKey}: that is how they are spelled here.
     */
    public Set<String> aiBlockedPaths(long projectId, String... refs) {
        Map<String, ProjectFile> byUid = new HashMap<>();
        Map<Long, ProjectFile> byId = new HashMap<>();
        Set<String> paths = new HashSet<>();
        for (ProjectFile f : projectFileRepository.findByProjectId(projectId)) {
            byId.put(f.getId(), f);
            if (f.getUid() != null) byUid.put(f.getUid(), f);
            if (!ProjectFileAccessService.canAiRead(f)) paths.add(ProjectFileAccessService.pathKey(repoRelative(projectId, f.getFilePath())));
        }
        Set<String> purged = purgedMarks(projectId).stream().map(RememberedAiMark::getFileUid).collect(Collectors.toSet());
        for (String ref : refs) {
            TreeManifest manifest = readAtRef(projectId, ref);
            if (manifest == null || manifest.nodes() == null) continue;
            for (TreeManifest.Node n : manifest.nodes()) {
                ProjectFile f = n.uid() != null ? byUid.get(n.uid()) : byId.get(n.id());
                // The row decides once a lawyer has set it either way. A file deleted for good, or a row that was
                // never set (a pushed version not applied here yet), leaves only what the version or the deletion noted
                if (f == null || f.getAiBlocked() == null ? Boolean.TRUE.equals(n.aiBlocked()) || f == null && purged.contains(n.uid())
                        : !ProjectFileAccessService.canAiRead(f)) {
                    paths.add(ProjectFileAccessService.pathKey(n.relPath() != null ? n.relPath() : repoRelative(projectId, n.filePath())));
                }
            }
        }
        paths.remove(null);
        return paths;
    }

    /**
     * 那一版里不给 AI 看的文件会落在哪（相对仓库的原写法），判定同 {@link #aiBlockedPaths}；行自己还没标的，现在的路径也算。
     * 那一版没有清单时回 null，清单读坏时抛 {@link VersionException}（dev-board#3044）。
     */
    public Set<String> keptFromAiAt(long projectId, String ref) {
        TreeManifest manifest = readAtRef(projectId, ref);
        if (manifest == null || manifest.nodes() == null) return null;
        Map<String, ProjectFile> byUid = new HashMap<>();
        Map<Long, ProjectFile> byId = new HashMap<>();
        for (ProjectFile f : projectFileRepository.findByProjectId(projectId)) {
            byId.put(f.getId(), f);
            if (f.getUid() != null) byUid.put(f.getUid(), f);
        }
        Set<String> purged = purgedMarks(projectId).stream().map(RememberedAiMark::getFileUid).collect(Collectors.toSet());
        Set<String> paths = new HashSet<>();
        for (TreeManifest.Node n : manifest.nodes()) {
            if (n.isFolder() || n.isDeleted()) continue;
            ProjectFile f = n.uid() != null ? byUid.get(n.uid()) : byId.get(n.id());
            boolean undecided = f == null || f.getAiBlocked() == null && !ProjectFileAccessService.isAiMarked(f);
            if (undecided ? !Boolean.TRUE.equals(n.aiBlocked()) && !(f == null && purged.contains(n.uid()))
                    : !ProjectFileAccessService.isAiMarked(f)) continue;
            paths.add(n.relPath() != null ? n.relPath() : repoRelative(projectId, n.filePath()));
            if (f != null && undecided && !Boolean.TRUE.equals(f.getIsDeleted())) paths.add(repoRelative(projectId, f.getFilePath()));
        }
        paths.remove(null);
        return paths;
    }

    /** The paths a manifest from a linked remote repository keeps from the AI; there are no rows to ask there. */
    public static Set<String> aiBlockedIn(byte[] manifest) throws IOException {
        Set<String> paths = new HashSet<>();
        if (manifest == null || manifest.length == 0) return paths;
        for (JsonNode n : new ObjectMapper().readTree(manifest).path("nodes")) {
            if (n.path("aiBlocked").asBoolean(false) && n.hasNonNull("relPath")) paths.add(ProjectFileAccessService.pathKey(n.get("relPath").asText()));
        }
        return paths;
    }

    public record SyncReport(int created, int updated, int softDeleted, int aiBlockedCount) {
        public SyncReport(int created, int updated, int softDeleted) {
            this(created, updated, softDeleted, 0);
        }
    }

    /** Marks seen in versions between the target ref and HEAD, for another computer that has no local RememberedAiMark rows. */
    public record HistoricalMarks(Set<String> uids, Set<String> paths) {
        public static final HistoricalMarks EMPTY = new HistoricalMarks(Set.of(), Set.of());
    }

    /**
     * Walks versions from {@code fromRef} up to {@code toRef} in chronological order so that a file marked and later
     * deleted on another computer still restores marked, while one explicitly switched back stays readable.
     */
    public HistoricalMarks aiBlockedSince(long projectId, String fromRef, String toRef) {
        List<String> refs = new ArrayList<>();
        try {
            List<VersionEntry> between = repoService.commitsBetween(projectId, fromRef, toRef, 200);
            if (between != null) {
                for (int i = between.size() - 1; i >= 0; i--) refs.add(between.get(i).sha());
            }
        } catch (RuntimeException ignored) {
            // tests with mocked repoService fall back to reading toRef alone
        }
        if (refs.isEmpty() && toRef != null) refs.add(toRef);
        Map<String, String> blockedByUid = new HashMap<>();
        Set<String> blockedWithoutUid = new HashSet<>();
        for (String sha : refs) {
            TreeManifest manifest = readAtRef(projectId, sha);
            if (manifest == null || manifest.nodes() == null) continue;
            for (TreeManifest.Node n : manifest.nodes()) {
                if (n.isFolder()) continue;
                String rel = n.relPath() != null ? n.relPath() : repoRelative(projectId, n.filePath());
                String pathKey = ProjectFileAccessService.pathKey(rel == null ? null : "projects/" + projectId + "/" + rel);
                if (Boolean.TRUE.equals(n.aiBlocked())) {
                    if (n.uid() != null && !n.uid().isBlank()) blockedByUid.put(n.uid(), pathKey);
                    else if (pathKey != null) blockedWithoutUid.add(pathKey);
                } else if (!n.isDeleted() && n.uid() != null) {
                    blockedByUid.remove(n.uid());
                }
            }
        }
        Set<String> paths = new HashSet<>(blockedWithoutUid);
        blockedByUid.values().stream().filter(Objects::nonNull).forEach(paths::add);
        return new HistoricalMarks(Set.copyOf(blockedByUid.keySet()), Set.copyOf(paths));
    }

    /**
     * 把清单描述的文件树同步进数据库。差异同步，不是删表重建——
     * 保证回退不会丢掉当前状态里的任何东西，且回退本身可以再回退。
     */
    @Transactional
    public SyncReport applyToDatabase(long projectId, TreeManifest manifest) {
        return apply(projectId, manifest, true, null, false, HistoricalMarks.EMPTY);
    }

    /**
     * {@link #applyToDatabase} for going back to an earlier version. That version may be older than a mark
     * (dev-board#2801): a file it brings back is also marked when a marked file lies, or lay, at the same path.
     */
    @Transactional
    public SyncReport restoreToDatabase(long projectId, TreeManifest manifest) {
        return apply(projectId, manifest, true, null, true, HistoricalMarks.EMPTY);
    }

    @Transactional
    public SyncReport restoreToDatabase(long projectId, TreeManifest manifest, HistoricalMarks historical) {
        return apply(projectId, manifest, true, null, true, historical == null ? HistoricalMarks.EMPTY : historical);
    }

    /**
     * 清单**并集**：把稿的清单叠加到当前数据库上，用于采纳一稿（spec 第 3 期）。
     * 无基线的两参版本——v1 语义原样不动，见 {@link #unionApply(long, TreeManifest, TreeManifest)}
     * 三参版本的三方基线判定。委托三参版本、base 传 null。
     *
     * 与 {@link #applyToDatabase} 共用同一个节点新建/更新内核，只差两条规则：
     * <ul>
     *   <li>数据库里有、稿的清单里没有的行**绝不动**——那是主线独有的文件，
     *       采纳一稿不该让它们消失。这正是「并集」与「同步」的分水岭。</li>
     *   <li>并集只加不减：已有的行不会被稿的清单从「在用」改成「回收站」。
     *       理由是切线协议本身会污染稿的清单——切到稿上时，主线独有的行会被
     *       {@link #applyToDatabase} 判成回收站状态，稿上随后的任何一次自动存档
     *       都会把这个状态写进稿的清单。照单执行就会在采纳后把主线自己的文件
     *       从文件树里抹掉。代价是稿上"删进回收站"这个动作不会随采纳带过来
     *       （软删除不动磁盘文件，律师再删一次即可），比起丢文件这是划算的一边。</li>
     * </ul>
     */
    @Transactional
    public SyncReport unionApply(long projectId, TreeManifest manifest) {
        return apply(projectId, manifest, false, null, false, HistoricalMarks.EMPTY);
    }

    /**
     * 清单并集 + 三方基线：DB 行已在回收站、清单节点显示 active 时（「复活」），
     * 只有当**对方相对合并基线真的做过复活动作**才放行，否则保留 DB 现有的回收站状态。
     * 判定矩阵（uid 匹配）：
     * <ul>
     *   <li>基线里该节点是 deleted、清单是 active——对方真复活了，放行。</li>
     *   <li>基线里没有这个节点——对方新增（比如稿上新建的文件，切回主线时被
     *       {@link #applyToDatabase} 机械软删），基线自然不认识它，放行——这是
     *       v1 就有的关键场景，不能因为加了基线判定反而堵死。</li>
     *   <li>基线里该节点也是 active（对方没动过删除状态）——不放行，DB 现有的
     *       回收站状态保持不变。这正是本条判定要堵住的口子：本方在这段工作/这一稿
     *       里亲手把文件软删掉，对方那一侧只是清单陈旧地显示 active，并集不该把
     *       这次亲手删除误判成"需要复活"。</li>
     * </ul>
     * {@code base} 为 null 或 {@code version() < 2}（旧历史分叉点，跨不出 uid 身份）
     * 时判定不可用，整体退回两参版本的 v1 行为（放行）——保守兼容，升级期不炸。
     * 「active → deleted 绝不发生」的既有并集守卫（见 {@link #applyAttributes}）
     * 一字不动，这里只收紧「deleted → active」这一半。
     */
    @Transactional
    public SyncReport unionApply(long projectId, TreeManifest manifest, TreeManifest base) {
        return apply(projectId, manifest, false, base, false, HistoricalMarks.EMPTY);
    }

    /**
     * applyToDatabase / unionApply 共用的内核。{@code syncDeletions} 为 true 是同步语义
     * （清单里没有的行进回收站，已有的行也照清单可增可减），为 false 是并集语义
     * （这两种「减」都不做）。{@code base} 只在并集语义下起作用，见
     * {@link #unionApply(long, TreeManifest, TreeManifest)} 的判定矩阵。
     */
    private SyncReport apply(long projectId, TreeManifest manifest, boolean syncDeletions, TreeManifest base,
                             boolean goingBack, HistoricalMarks historical) {
        try {
            Map<Long, ProjectFile> current = new HashMap<>();
            for (ProjectFile f : projectFileRepository.findByProjectId(projectId)) {
                current.put(f.getId(), f);
            }

            // 清单节点按「父先于子」排序，保证建父节点时 parentId 已可解析
            List<TreeManifest.Node> effective = manifest.version() >= 2
                    ? normalizeV2(projectId, manifest.nodes()) : manifest.nodes();
            List<TreeManifest.Node> ordered = topoSort(effective);

            Map<String, TreeManifest.Node> baseByUid = (base != null && base.version() >= 2)
                    ? baseByUid(base) : null;

            List<RememberedAiMark> purged = purgedMarks(projectId);
            Map<String, ProjectFile> markedByPath = goingBack ? markedByPath(projectId, current.values(), purged, historical) : new HashMap<>();
            Set<String> unblockedUids = new HashSet<>();
            for (ProjectFile f : current.values()) {
                if (Boolean.FALSE.equals(f.getAiBlocked()) && !Boolean.TRUE.equals(f.getIsDeleted())
                        && !ProjectFileAccessService.isAiMarked(f) && f.getUid() != null) {
                    unblockedUids.add(f.getUid());
                }
            }

            // 并集时可以沿用的行：在用、有路径、清单里没有哪个节点已经认它（dev-board#3044）
            Map<String, ProjectFile> registeredByPath = new HashMap<>();
            Map<Long, Map<String, ProjectFile>> foldersByParent = new HashMap<>(); // 根下的父是 null
            if (!syncDeletions) {
                Set<Long> claimed = new HashSet<>();
                for (TreeManifest.Node n : ordered) {
                    ProjectFile f = current.get(n.id());
                    if (f != null && sameNode(f, n)) claimed.add(f.getId());
                }
                for (ProjectFile f : current.values()) {
                    if (Boolean.TRUE.equals(f.getIsDeleted()) || claimed.contains(f.getId())) continue;
                    if (!Boolean.TRUE.equals(f.getIsFolder())) {
                        if (f.getFilePath() != null) registeredByPath.put(f.getFilePath(), f);
                    } else if (!ProjectFileService.isRootStagingFolder(f)) {
                        foldersByParent.computeIfAbsent(f.getParentId(), k -> new HashMap<>()).putIfAbsent(f.getName(), f);
                    }
                }
            }

            Map<Long, Long> remap = new LinkedHashMap<>();
            int created = 0, updated = 0;

            // 根级文件缓存区是工作台懒建的运行时结构，不是版本内容（dev-board#1021）：
            // 清单只管它名下的文件，它自己的存废、改名一律不跟清单走。
            ProjectFile liveStaging = current.values().stream()
                    .filter(f -> ProjectFileService.isRootStagingFolder(f) && !Boolean.TRUE.equals(f.getIsDeleted()))
                    .findFirst().orElse(null);

            for (TreeManifest.Node node : ordered) {
                Long targetParentId = node.parentId() == null
                        ? null : remap.getOrDefault(node.parentId(), node.parentId());

                ProjectFile existing = current.get(node.id());
                boolean idTakenByOther = existing != null && !sameNode(existing, node);

                if (existing != null && !idTakenByOther && ProjectFileService.isRootStagingFolder(existing)) {
                    // 已有的缓存区行（活着的或回收站里的旧壳）原样不动：
                    // 复活旧壳会多出第二个活缓存区，软删活的会让工作台再懒建一个
                    current.remove(node.id());
                    continue;
                }
                if (existing == null && liveStaging != null && isRootStagingNode(node)) {
                    // 清单记着的旧缓存区行已经没了：不新建第二个，它名下的文件挂到现在这个下面
                    remap.put(node.id(), liveStaging.getId());
                    continue;
                }

                if (existing != null && !idTakenByOther) {
                    boolean keepDbLocation =
                            !syncDeletions && mainlineLocationWins(projectId, existing, node);
                    boolean mayRevive = syncDeletions || reviveAllowed(baseByUid, node);
                    boolean wasInUse = !Boolean.TRUE.equals(existing.getIsDeleted());
                    String pathBefore = existing.getFilePath();
                    if (applyAttributes(existing, node,
                            keepDbLocation ? existing.getParentId() : targetParentId,
                            syncDeletions, keepDbLocation, mayRevive)) {
                        projectFileRepository.save(existing);
                        updated++;
                    }
                    ProjectFile marked = markedByPath.get(ProjectFileAccessService.pathKey(existing.getFilePath()));
                    if (marked == null && goingBack && existing.getUid() != null
                            && historical.uids().contains(existing.getUid()) && !unblockedUids.contains(existing.getUid())) {
                        marked = historicalMarker(projectId, existing.getFilePath());
                    }
                    if (marked != null && existing.getAiBlocked() == null && !Boolean.TRUE.equals(existing.getIsDeleted())
                            && !(wasInUse && Objects.equals(pathBefore, existing.getFilePath()))) {
                        ProjectFileAccessService.inheritAiBlock(projectFileRepository, existing, marked);
                    }
                    current.remove(node.id());
                    continue;
                }

                // 创建者优先取清单自带的 userId；清单也没有时才回退到数据库里同 id 的旧记录。
                // 两边都没有就宁可让它是 null（下面会抛异常），也不能静默把节点判给别人。
                Long userId = node.userId() != null
                        ? node.userId() : (existing != null ? existing.getUserId() : null);
                if (userId == null) {
                    throw new VersionException(
                            "清单缺少创建者信息，无法新建节点: project=" + projectId + " nodeId=" + node.id());
                }

                // 新行一律走 IDENTITY 生成 id，清单 id 只经 remap 映射。不能把清单 id 塞进新实体：
                // Hibernate 6.6 起 merge 一个库里不存在的生成型 id 会抛 StaleObjectState；
                // 若该 id 恰是别的项目的行，merge 还会把那一行改写到本项目名下。
                // 合并先写盘再写清单，文件夹对账可能已经登记了同一路径：沿用那一条，不另建（dev-board#3044）
                ProjectFile onDisk = node.isDeleted() ? null : !node.isFolder() ? registeredByPath.remove(node.filePath())
                        : foldersByParent.getOrDefault(targetParentId, new HashMap<>()).remove(node.name());
                Boolean markBefore = onDisk == null ? null : onDisk.getAiBlocked();
                ProjectFile fresh = onDisk != null ? onDisk : new ProjectFile();
                fresh.setProjectId(projectId);
                fresh.setUserId(userId);
                if (onDisk == null) fresh.setCreatedAt(LocalDateTime.now());
                // 新建的行本来就不存在，照清单原样落地（含回收站状态），
                // 「并集只加不减」只约束已经存在的行，复活守卫同理不适用。
                for (RememberedAiMark mark : purged) {
                    if (node.uid() == null || !node.uid().equals(mark.getFileUid())) continue;
                    ProjectFileAccessService.inheritAiBlock(fresh, asFile(mark));
                    rememberedAiMarks.delete(mark); // the row carries it again, and a lawyer decides there
                }
                if (goingBack && fresh.getAiBlocked() == null && node.uid() != null
                        && historical.uids().contains(node.uid()) && !unblockedUids.contains(node.uid())) {
                    ProjectFileAccessService.inheritAiBlock(fresh, historicalMarker(projectId, node.filePath()));
                }
                applyAttributes(fresh, node, targetParentId, true, false, true);
                if (fresh.getAiBlocked() == null && !Boolean.TRUE.equals(fresh.getIsFolder())) {
                    ProjectFileAccessService.inheritAiBlock(fresh, markedByPath.get(ProjectFileAccessService.pathKey(fresh.getFilePath())));
                }
                ProjectFile saved = projectFileRepository.save(fresh);
                if (onDisk != null) {
                    if (!Objects.equals(markBefore, fresh.getAiBlocked())) ProjectFileAccessService.storeAiBlock(fresh, projectFileRepository);
                    current.remove(onDisk.getId());
                }
                if (!Objects.equals(saved.getId(), node.id())) {
                    remap.put(node.id(), saved.getId());
                }
                created++;
                current.remove(node.id());
            }

            int softDeleted = 0;
            if (syncDeletions) {
                for (ProjectFile leftover : current.values()) {
                    if (Boolean.TRUE.equals(leftover.getIsDeleted())) continue;
                    if (ProjectFileService.isRootStagingFolder(leftover)) continue; // dev-board#1021
                    leftover.setIsDeleted(true);
                    leftover.setDeletedAt(LocalDateTime.now());
                    projectFileRepository.save(leftover);
                    softDeleted++;
                }
            }

            int aiBlockedCount = 0;
            if (goingBack) {
                for (ProjectFile f : projectFileRepository.findByProjectId(projectId)) {
                    if (!Boolean.TRUE.equals(f.getIsDeleted()) && !Boolean.TRUE.equals(f.getIsFolder())
                            && ProjectFileAccessService.isAiMarked(f)) {
                        aiBlockedCount++;
                    }
                }
            }
            return new SyncReport(created, updated, softDeleted, aiBlockedCount);
        } catch (VersionException e) {
            throw e;
        } catch (Exception e) {
            throw new VersionException("同步文件树清单回数据库失败: project=" + projectId, e);
        }
    }

    private List<RememberedAiMark> purgedMarks(long projectId) {
        return rememberedAiMarks == null ? List.of() : rememberedAiMarks.findByProjectIdAndFileUidIsNotNull(projectId);
    }

    private static ProjectFile asFile(RememberedAiMark mark) {
        ProjectFile file = new ProjectFile();
        file.setProjectId(mark.getProjectId());
        file.setFilePath(mark.getFilePath());
        file.setAiBlocked(true);
        file.setAiBlockedAt(mark.getBlockedAt());
        file.setAiRedactedFileId(mark.getRedactedFileId());
        return file;
    }

    private static ProjectFile historicalMarker(long projectId, String filePath) {
        ProjectFile file = new ProjectFile();
        file.setProjectId(projectId);
        file.setFilePath(filePath);
        file.setAiBlocked(true);
        file.setAiBlockedAt(LocalDateTime.now());
        return file;
    }

    /** A path where a lawyer lets the AI read the file in use is left out, whatever lay there before. */
    private static Map<String, ProjectFile> markedByPath(long projectId, Collection<ProjectFile> rows,
                                                         List<RememberedAiMark> purged, HistoricalMarks historical) {
        Map<String, ProjectFile> marked = new HashMap<>();
        if (historical != null) {
            for (String pathKey : historical.paths()) {
                if (pathKey != null) marked.put(pathKey, historicalMarker(projectId, pathKey));
            }
        }
        for (RememberedAiMark mark : purged) marked.put(ProjectFileAccessService.pathKey(mark.getFilePath()), asFile(mark));
        for (ProjectFile f : rows) {
            if (ProjectFileAccessService.isAiMarked(f)) marked.put(ProjectFileAccessService.pathKey(f.getFilePath()), f);
        }
        for (ProjectFile f : rows) {
            if (Boolean.FALSE.equals(f.getAiBlocked()) && !Boolean.TRUE.equals(f.getIsDeleted()) && !ProjectFileAccessService.isAiMarked(f)) {
                marked.remove(ProjectFileAccessService.pathKey(f.getFilePath()));
            }
        }
        marked.remove(null);
        return marked;
    }

    /**
     * C33（dev-board#1866）：把「在提交里、却不在文件树里」的文件补成行。
     *
     * <p>清单只从数据库采集，库里没有行的磁盘文件（比如有人在托管目录里直接写盘，再被自动存档
     * 收进提交）会进提交、却不进 .awd/tree.json；托管项目的克隆 / 取回又只照清单建树，
     * 这份文件在新设备上就永远看不见。这里在应用清单之后按 {@code ref} 实际跟踪的文件补行：
     * <ul>
     *   <li>只补库里任何一行（含回收站里的）都对不上的路径——律师删进回收站的不复活；</li>
     *   <li>跳过以点开头的路径段（{@code .awd/} 清单与内部文件、{@code .gitattributes} 等）；</li>
     *   <li>本机文件夹项目（localRoot 非空）不管：它的对账会把磁盘上的新文件导进来。</li>
     * </ul>
     * 新行与清单新建的行同形（名字、类型、filePath、创建者 = 项目负责人），缺的父文件夹按路径补齐。
     *
     * @return 新补的文件行数
     */
    @Transactional
    public int indexTrackedFilesMissingFromTree(long projectId, String ref) {
        Project project = projectRepository.findById(projectId).orElse(null);
        if (project == null || (project.getLocalRoot() != null && !project.getLocalRoot().isBlank())) return 0;
        Long ownerId = project.getUserId();
        if (ownerId == null) return 0;
        String prefix = "projects/" + projectId + "/";

        List<ProjectFile> rows = new ArrayList<>(projectFileRepository.findByProjectId(projectId));
        Set<String> knownFiles = new HashSet<>();
        Map<String, ProjectFile> liveFolders = new HashMap<>();   // "parentId/name" → 在用的文件夹
        for (ProjectFile f : rows) {
            if (!Boolean.TRUE.equals(f.getIsFolder())) {
                if (f.getFilePath() != null && f.getFilePath().startsWith(prefix)) {
                    knownFiles.add(f.getFilePath().substring(prefix.length()));
                }
            } else if (!Boolean.TRUE.equals(f.getIsDeleted())) {
                liveFolders.putIfAbsent(f.getParentId() + "/" + f.getName(), f);
            }
        }

        Map<String, ProjectFile> marked = markedByPath(projectId, rows, purgedMarks(projectId), HistoricalMarks.EMPTY);
        Set<String> blockedRelPaths = aiBlockedPaths(projectId, ref, "HEAD");
        int created = 0;
        for (String path : repoService.listPaths(projectId, ref)) {
            if (knownFiles.contains(path) || !WorkSessionService.isSafeRepoRelativePath(path)) continue;
            String[] parts = path.split("/");
            boolean hidden = false;
            for (String part : parts) if (part.startsWith(".")) { hidden = true; break; }
            if (hidden) continue;

            Long parentId = null;
            for (int i = 0; i < parts.length - 1; i++) {
                String key = parentId + "/" + parts[i];
                ProjectFile folder = liveFolders.get(key);
                if (folder == null) {
                    folder = newRow(projectId, ownerId, parentId, parts[i], true, null, null, null);
                    liveFolders.put(key, folder);
                }
                parentId = folder.getId();
            }
            String name = parts[parts.length - 1];
            int dot = name.lastIndexOf('.');
            String type = dot > 0 && dot < name.length() - 1 ? name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT) : null;
            String fullPath = prefix + path;
            ProjectFile marker = marked.get(ProjectFileAccessService.pathKey(fullPath));
            if (marker == null && blockedRelPaths.contains(ProjectFileAccessService.pathKey(path))) {
                marker = historicalMarker(projectId, fullPath);
            }
            newRow(projectId, ownerId, parentId, name, false, type, fullPath, marker);
            knownFiles.add(path);
            created++;
        }
        return created;
    }

    private ProjectFile newRow(long projectId, Long ownerId, Long parentId, String name, boolean folder,
                               String fileType, String filePath, ProjectFile aiMarker) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(projectId);
        f.setParentId(parentId);
        f.setName(name);
        f.setIsFolder(folder);
        f.setFileType(fileType);
        f.setFilePath(filePath);
        f.setIsDeleted(false);
        f.setSortOrder(0);
        f.setUserId(ownerId);
        f.setUid(UUID.randomUUID().toString());
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(LocalDateTime.now());
        if (!folder && aiMarker != null) ProjectFileAccessService.inheritAiBlock(f, aiMarker);
        return projectFileRepository.save(f);
    }

    private static boolean isRootStagingNode(TreeManifest.Node node) {
        return node.isFolder() && node.parentId() == null
                && ProjectFileService.STAGING_FOLDER_NAME.equals(node.name());
    }

    private Map<String, TreeManifest.Node> baseByUid(TreeManifest base) {
        Map<String, TreeManifest.Node> out = new HashMap<>();
        for (TreeManifest.Node n : base.nodes()) {
            if (n.uid() != null) out.put(n.uid(), n);
        }
        return out;
    }

    /**
     * 三方基线判定矩阵的核心：{@code baseByUid} 为 null 表示基线不可得，整体放行
     * （回退 v1 行为）。节点没有 uid（v1 清单）同样无法定位基线节点，放行。
     * 其余见 {@link #unionApply(long, TreeManifest, TreeManifest)} 的判定矩阵。
     */
    private boolean reviveAllowed(Map<String, TreeManifest.Node> baseByUid, TreeManifest.Node node) {
        if (baseByUid == null || node.uid() == null) return true;
        TreeManifest.Node baseNode = baseByUid.get(node.uid());
        if (baseNode == null) return true; // 基线没有这个节点：对方新增，允许
        return baseNode.isDeleted(); // 基线里也是 deleted，对方才是真的复活了它
    }

    /**
     * 同类型（文件夹/文件）即认为是同一个节点，改名、移动、改路径都算属性更新；
     * 类型都对不上，说明这个 id 已经被别的记录占用了，只能新建。
     * 不用 name 参与判断——改名恰恰是清单要更新的属性之一，用它做身份判据会把
     * 每一次改名都误判成「id 被占用」。
     */
    private boolean sameNode(ProjectFile f, TreeManifest.Node n) {
        return Boolean.TRUE.equals(f.getIsFolder()) == n.isFolder();
    }

    /**
     * 并集语义下的现实校验：稿的清单说这份文件在 A，但合并后的工作区里 A 根本不存在、
     * 数据库现有的 B 却真实存在——说明主线在稿开出去之后把这份文件改名/移了位，
     * git 的三方合并已经按主线那一侧落了盘。这时数据库要跟随磁盘现实保留 B，不能照抄
     * 稿的旧位置，否则文件树里会留下一行指向不存在路径的幽灵，律师双击就是打不开。
     * 其余情况仍然是 draft-wins（spec 的缺省）。
     *
     * 判断本身失败（路径不在本项目前缀下、文件系统异常）一律返回 false 退回缺省：
     * 清单同步是保险，不能因为多出来的这层校验反而改变原有行为。
     */
    private boolean mainlineLocationWins(long projectId, ProjectFile existing, TreeManifest.Node n) {
        try {
            String draftRel = repoRelative(projectId, n.filePath());
            String dbRel = repoRelative(projectId, existing.getFilePath());
            if (draftRel == null || dbRel == null || draftRel.equals(dbRel)) return false;
            Path work = repoService.workTree(projectId);
            return !Files.exists(work.resolve(draftRel)) && Files.exists(work.resolve(dbRel));
        } catch (Exception e) {
            return false;
        }
    }

    /** {@code projects/{id}/xxx} → {@code xxx}；不在本项目前缀下（含文件夹的 null）返回 null。 */
    private String repoRelative(long projectId, String filePath) {
        String prefix = "projects/" + projectId + "/";
        if (filePath == null || !filePath.startsWith(prefix)
                || filePath.length() <= prefix.length()) {
            return null;
        }
        return filePath.substring(prefix.length());
    }

    /**
     * v2 → v1 形状：uid 命中本地行的节点换成该行真实 id；未命中的分配互不相同的
     * 合成负 id（走「清单有、库无」路径，save 时被 IDENTITY 重新分配 + remap 修
     * parentId——v1 既有机制）；relPath 加回本机前缀；author 三级回退解析 userId。
     */
    private List<TreeManifest.Node> normalizeV2(long projectId, List<TreeManifest.Node> nodes) {
        Map<String, ProjectFile> byUid = new HashMap<>();
        for (ProjectFile f : projectFileRepository.findByProjectId(projectId)) {
            if (f.getUid() != null) byUid.put(f.getUid(), f);
        }
        Long ownerId = projectRepository.findById(projectId)
                .map(Project::getUserId).orElse(null);
        Map<String, Long> idByUid = new HashMap<>();
        long synthetic = -1;
        for (TreeManifest.Node n : nodes) {
            if (n.uid() == null || n.uid().isBlank()) {
                // v2 契约要求每个节点必有 uid——多个 null/blank 键会在 idByUid 里互相
                // 覆盖，让 topoSort 的去重把后来者当重复静默丢弃（节点不落库、无异常无
                // 日志）。capture 自产的清单必回填 uid 不会触发；.awd/tree.json 是仓库里
                // 外部可编辑的文件，宁可显式失败，不能静默丢数据。
                throw new VersionException(
                        "清单 v2 节点缺少身份标识(uid): project=" + projectId + " name=" + n.name());
            }
            // .awd/tree.json 是仓库里外部可编辑（且随 push 跨机器传播）的文件，relPath 不可信：
            // 恶意成员写 "../{别的项目 id}/x.docx"，落库的 filePath 会指向别人项目的文件，
            // 下载端点按行上的 projectId 放行即打穿项目隔离（IDOR）。null 放行 = 文件夹节点。
            if (n.relPath() != null && !WorkSessionService.isSafeRepoRelativePath(n.relPath())) {
                throw new VersionException(
                        "清单 v2 节点路径不合法: project=" + projectId + " relPath=" + n.relPath());
            }
            ProjectFile match = byUid.get(n.uid());
            idByUid.put(n.uid(), match != null ? match.getId() : synthetic--);
        }
        Map<String, Long> userIdCache = new HashMap<>();
        List<TreeManifest.Node> out = new ArrayList<>();
        for (TreeManifest.Node n : nodes) {
            ProjectFile match = n.uid() == null ? null : byUid.get(n.uid());
            Long userId = null;
            if (n.author() != null) {
                userId = userIdCache.computeIfAbsent(n.author(), name ->
                        userRepository.findByUsername(name).map(User::getId).orElse(null));
            }
            if (userId == null && match != null) userId = match.getUserId();
            if (userId == null) userId = ownerId;
            out.add(new TreeManifest.Node(
                    idByUid.get(n.uid()),
                    n.parentUid() == null ? null : idByUid.get(n.parentUid()),
                    n.name(), n.isFolder(), n.fileType(), n.sortOrder(),
                    n.relPath() == null ? null : "projects/" + projectId + "/" + n.relPath(),
                    n.isDeleted(), userId,
                    n.uid(), n.parentUid(), n.relPath(), n.author(), n.aiBlocked()));
        }
        return out;
    }

    /**
     * 返回 true 表示确实改动了字段。{@code maySoftDelete} 为 false 时禁止把一条
     * 「在用」的行改成「回收站」（并集只加不减，见 {@link #unionApply}）。
     * {@code mayRevive} 为 false 时反过来禁止把一条「回收站」的行改成「在用」——
     * 三方基线判定认定这不是对方真的复活，见 {@link #unionApply(long, TreeManifest, TreeManifest)}。
     * 两个方向互不影响，分别对应「active → deleted 绝不发生」与「deleted → active
     * 需要基线证据」两条独立的守卫。{@code keepLocation} 为 true 时不动
     * name/filePath/parentId——主线的改名/移动胜出，见 {@link #mainlineLocationWins}。
     */
    private boolean applyAttributes(ProjectFile f, TreeManifest.Node n, Long parentId,
                                    boolean maySoftDelete, boolean keepLocation, boolean mayRevive) {
        boolean changed = false;
        if (!keepLocation) {
            if (!Objects.equals(f.getParentId(), parentId)) { f.setParentId(parentId); changed = true; }
            if (!Objects.equals(f.getName(), n.name())) { f.setName(n.name()); changed = true; }
        }
        // dev-board#2801: the mark travels with the tree but only onto rows where nobody has decided yet,
        // so going back to an older version neither removes a mark nor undoes a lawyer's switch.
        if (Boolean.TRUE.equals(n.aiBlocked()) && f.getAiBlocked() == null) {
            f.setAiBlocked(true); f.setAiBlockedAt(LocalDateTime.now()); changed = true;
            if (f.getId() != null) {
                projectFileRepository.updateAiBlock(f.getId(), true, f.getAiBlockedAt(), f.getAiRedactedFileId(), null, true);
            }
        }
        if (f.getIsFolder() == null || f.getIsFolder() != n.isFolder()) {
            f.setIsFolder(n.isFolder()); changed = true;
        }
        if (!Objects.equals(f.getFileType(), n.fileType())) { f.setFileType(n.fileType()); changed = true; }
        if (n.uid() != null && !Objects.equals(f.getUid(), n.uid())) { f.setUid(n.uid()); changed = true; }
        if (!Objects.equals(f.getSortOrder(), n.sortOrder())) { f.setSortOrder(n.sortOrder()); changed = true; }
        if (!keepLocation && !Objects.equals(f.getFilePath(), n.filePath())) {
            f.setFilePath(n.filePath()); changed = true;
        }
        boolean targetDeleted = n.isDeleted();
        if (!maySoftDelete && targetDeleted && !Boolean.TRUE.equals(f.getIsDeleted())) {
            targetDeleted = false;
        }
        if (!mayRevive && !targetDeleted && Boolean.TRUE.equals(f.getIsDeleted())) {
            targetDeleted = true;
        }
        if (Boolean.TRUE.equals(f.getIsDeleted()) != targetDeleted) {
            f.setIsDeleted(targetDeleted);
            f.setDeletedAt(targetDeleted ? LocalDateTime.now() : null);
            changed = true;
        }
        if (changed) f.setUpdatedAt(LocalDateTime.now());
        return changed;
    }

    /**
     * 父节点排在子节点之前；环或悬空父节点按原顺序兜底附加。
     *
     * 用显式递归的私有方法代替 brief 里 Consumer[] 数组自引用的写法——
     * 语义等价（先访问父节点再把自己放进结果，visiting 集合防环），
     * 但不需要那个数组技巧，也没有 unchecked 警告。
     */
    private List<TreeManifest.Node> topoSort(List<TreeManifest.Node> nodes) {
        Map<Long, TreeManifest.Node> byId = new LinkedHashMap<>();
        for (TreeManifest.Node n : nodes) byId.put(n.id(), n);

        List<TreeManifest.Node> out = new ArrayList<>();
        Set<Long> placed = new HashSet<>();
        Set<Long> visiting = new HashSet<>();

        for (TreeManifest.Node n : nodes) visitForTopoSort(n, byId, placed, visiting, out);
        for (TreeManifest.Node n : nodes) if (!placed.contains(n.id())) out.add(n);
        return out;
    }

    private void visitForTopoSort(TreeManifest.Node node, Map<Long, TreeManifest.Node> byId,
                                   Set<Long> placed, Set<Long> visiting, List<TreeManifest.Node> out) {
        if (node == null || placed.contains(node.id()) || !visiting.add(node.id())) return;
        if (node.parentId() != null) visitForTopoSort(byId.get(node.parentId()), byId, placed, visiting, out);
        visiting.remove(node.id());
        if (placed.add(node.id())) out.add(node);
    }
}
