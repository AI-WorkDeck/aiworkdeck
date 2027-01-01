// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory.document;

import com.checkba.model.entity.MemoryDocument;
import com.checkba.model.entity.MemoryDocumentSpace;
import com.checkba.model.entity.MemoryEntry;
import com.checkba.model.entity.Project;
import com.checkba.repository.MemoryDocumentRepository;
import com.checkba.repository.MemoryDocumentSpaceRepository;
import com.checkba.repository.MemoryEntryRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.FirstCreate;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class MemoryDocumentService {
    public static final String INDEX_PATH = "remember.md";
    /** A link to the file of a memory entry: the folder and the id. No marker of a topic list fits in one. */
    public static final Pattern NOTE_LINK = Pattern.compile("\\]\\((legacy|conversation)/([^)/<>\\r\\n]{1,256})\\.md\\)");
    /** More characters than {@link #NOTE_LINK} or a marker of a topic list ever has. */
    public static final int MAX_LINK_CHARS = 300;
    public static final int MAX_INDEX_HOOK_CHARS = 120;
    private static final int MAX_CONTENT_CHARS = 128 * 1024;
    public static final String LINKS_START = "<!-- memory-topics:start -->";
    public static final String LINKS_END = "<!-- memory-topics:end -->";
    private static final Pattern HEADING = Pattern.compile("(?m)^#\\s+(.+?)\\s*$");
    private static final Pattern MARKDOWN_LINK = Pattern.compile("\\[[^\\]]*]\\(([^)]+)\\)");
    private static final Pattern INLINE_MARKDOWN_LINK = Pattern.compile("\\[([^\\]]+)]\\([^)]*\\)");
    private static final Pattern FRONTMATTER_DESCRIPTION = Pattern.compile("(?m)^description:\\s*(.+?)\\s*$");

    private final MemoryDocumentRepository documents;
    private final MemoryDocumentSpaceRepository spaces;
    private final MemoryEntryRepository legacyEntries;
    private final ProjectRepository projects;
    private final ProjectMemberService projectMembers;
    private final MemoryOrganizationGateway organizations;
    private final TransactionTemplate transactions;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.service.mobile.CloudStorageQuotaService cloudQuota;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.UserRepository cloudUsers;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.repository.ProjectMemoryRepository projectMemories;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.checkba.service.ProjectOwnershipGuard ownership;

    private final long organizationTimeoutMillis;
    private final ExecutorService organizationExecutor = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "memory-organization-context");
        thread.setDaemon(true);
        return thread;
    });

    public MemoryDocumentService(MemoryDocumentRepository documents,
                                 MemoryDocumentSpaceRepository spaces,
                                 MemoryEntryRepository legacyEntries,
                                 ProjectRepository projects,
                                 ProjectMemberService projectMembers,
                                 MemoryOrganizationGateway organizations,
                                 PlatformTransactionManager transactionManager,
                                 @Value("${memory.context.organization-timeout-ms:2000}") long organizationTimeoutMillis) {
        this.documents = documents;
        this.spaces = spaces;
        this.legacyEntries = legacyEntries;
        this.projects = projects;
        this.projectMembers = projectMembers;
        this.organizations = organizations;
        this.transactions = new TransactionTemplate(transactionManager);
        this.organizationTimeoutMillis = Math.max(50, organizationTimeoutMillis);
    }

    public List<MemorySpaceView> listSpaces(Long userId, Long projectId) {
        requireUser(userId);
        List<MemorySpaceView> result = required(FirstCreate.run(transactions, () -> listLocalSpaces(userId, projectId)));
        List<MemorySpaceView> org = organizations.listSpaces(userId);
        // Reasons on unavailable tabs are codes; the workbench words them in the UI language (dev-board#2139).
        result.add(findOrg(org, "team", LangText.of("团队记忆", "Team Memory"), "team_unavailable"));
        result.add(findOrg(org, "firm", LangText.of("律所记忆", "Law Firm Memory"), "firm_unavailable"));
        return result;
    }

    private List<MemorySpaceView> listLocalSpaces(Long userId, Long projectId) {
        List<MemorySpaceView> result = new ArrayList<>(4);
        lockMissingSpaceOwners(userId, projectId);
        MemoryDocumentSpace user = ensureSpace("user", String.valueOf(userId), personalMemoryLabel());
        result.add(view(user, true, true, true, null));

        if (projectId == null) {
            result.add(MemorySpaceView.unavailable("project", projectMemoryLabel(), "no_project"));
        } else {
            if (!projectMembers.hasReadPermission(projectId, userId)) {
                throw denied(LangText.of("无权访问该项目的记忆", "No permission to access this project's memory"));
            }
            // Project memory may contain extracts from private staff files. Keep personal
            // memory available without disclosing the project's space id or real label.
            if (projectMembers.isClient(projectId, userId)) {
                result.add(MemorySpaceView.unavailable("project", projectMemoryLabel(), "project_forbidden"));
                return result;
            }
            Project project = projects.findById(projectId)
                    .orElseThrow(() -> bad(LangText.of("项目不存在", "Project not found")));
            boolean ownerless = withoutOwner("project", String.valueOf(projectId));
            if (ownerless && spaces.findByScopeAndOwnerKey("project", String.valueOf(projectId)).isEmpty()) {
                result.add(MemorySpaceView.unavailable("project", projectMemoryLabel(), "project_ownerless"));
                return result;
            }
            MemoryDocumentSpace projectSpace = ensureSpace("project", String.valueOf(projectId),
                    project.getName() == null || project.getName().isBlank() ? projectMemoryLabel() : project.getName());
            // The label is set when the space is created; follow later renames so Settings and
            // the model's "## <matter> [project]" heading use the current name (patrol 1205-0310).
            if (!ownerless && project.getName() != null && !project.getName().isBlank()
                    && !project.getName().equals(projectSpace.getLabel())) {
                projectSpace.setLabel(project.getName());
                projectSpace = spaces.save(projectSpace);
            }
            result.add(view(projectSpace, true,
                    projectMembers.hasWritePermission(projectId, userId), true, null));
        }

        return result;
    }

    public List<MemoryFileView> listFiles(Long userId, String spaceId) {
        if (organizations.handles(spaceId)) return organizations.listFiles(requireUser(userId), spaceId);
        return required(FirstCreate.run(transactions, () -> {
            LocalAccess access = requireLocalAccess(userId, spaceId, false, true);
            if (!access.ownerless()) ensureIndex(access.space());
            return visibleDocuments(access.space()).stream()
                    .map(d -> toView(d, access.writable(), false)).toList();
        }));
    }

    public MemoryFileView read(Long userId, String spaceId, String path) {
        validatePath(path);
        if (organizations.handles(spaceId)) return organizations.read(requireUser(userId), spaceId, path);
        return required(FirstCreate.run(transactions, () -> {
            LocalAccess access = requireLocalAccess(userId, spaceId, false, INDEX_PATH.equals(path));
            if (INDEX_PATH.equals(path)) {
                if (access.ownerless() && documents.findBySpaceIdAndPath(spaceId, path).filter(d -> !d.isDeleted()).isEmpty())
                    return toView(emptyIndex(access.space(), new MemoryDocument()), false, true);
                if (!access.ownerless()) ensureIndex(access.space());
            }
            MemoryDocument document = documents.findBySpaceIdAndPath(spaceId, path)
                    .filter(d -> !d.isDeleted()).orElseThrow(() -> bad(LangText.of("记忆文件不存在", "Memory file not found")));
            String source = document.getSourceMemoryUid();
            if (source != null && conversationOnly(access.space()).contains(source)) throw bad(LangText.of("记忆文件不存在", "Memory file not found"));
            return shown(access, document);
        }));
    }

    public MemoryFileView write(Long userId, String spaceId, String path,
                                String content, long expectedRevision) {
        validatePath(path);
        validateContent(content);
        if (organizations.handles(spaceId)) {
            return organizations.write(requireUser(userId), spaceId, path, content, expectedRevision);
        }
        List<MemoryEntry> before = new ArrayList<>(1);
        MemoryFileView saved = required(FirstCreate.run(transactions, () -> {
            before.clear();
            LocalAccess access = requireLocalAccess(userId, spaceId, true);
            rejectConversationOnly(access.space(), path);
            legacyEntries.findCardSource(spaceId, path).forEach(row -> before.add(MemoryEntry.builder()
                    .projectId((Long) row[0]).memoryKey((String) row[1]).memoryValue((String) row[2]).build()));
            return writeLocal(access.space(), userId, path, content, expectedRevision, null);
        }));
        before.forEach(this::takeOutOfCoreCard); // 同样的内容还在时，那边不动
        return saved;
    }

    public void delete(Long userId, String spaceId, String path, long expectedRevision) {
        validatePath(path);
        if (INDEX_PATH.equals(path)) throw bad(LangText.of("remember.md 是空间索引，不能删除；可以编辑或清空正文", "remember.md is the space index and cannot be deleted; you can edit or clear its content"));
        if (organizations.handles(spaceId)) {
            organizations.delete(requireUser(userId), spaceId, path, expectedRevision);
            return;
        }
        List<MemoryEntry> gone = new ArrayList<>(1);
        transactions.executeWithoutResult(status -> {
            LocalAccess access = requireLocalAccess(userId, spaceId, true);
            rejectConversationOnly(access.space(), path);
            beginReduction(access.space());
            MemoryDocument document = documents.findLockedBySpaceIdAndPath(spaceId, path)
                    .filter(d -> !d.isDeleted()).orElseThrow(() -> bad(LangText.of("记忆文件不存在", "Memory file not found")));
            checkRevision(document, expectedRevision);
            cardSource(document).ifPresent(gone::add);
            document.setDeleted(true);
            document.setRevision(document.getRevision() + 1);
            document.setModifiedBy(userId);
            document.setUpdatedAt(LocalDateTime.now());
            documents.save(document);
            if (document.getSourceMemoryUid() != null) {
                legacyEntries.findFirstByUid(document.getSourceMemoryUid()).ifPresent(legacyEntries::delete);
            }
            // 删的是某条记忆的页面（不论哪一级）：同名、页面已被盖住的项目记忆是用户看不到的，跟着一起删（第二轮审查 A）
            if (!gone.isEmpty() || isMemoryEntryPage(document)) {
                gone.addAll(deleteEarlierVersions(access.space(), document.getTitle()));
            }
            refreshIndex(access.space(), userId, true);
        });
        gone.forEach(this::takeOutOfCoreCard);
    }

    /**
     * 同一名称存过几次时，页面上只有最后一份，早先几条记忆还在库里、还会进上下文。这个名称的页面都删了，它们也一起删；
     * 还有一份页面在就不动。返回删掉的那几条。
     *
     * <p>同名的对话、文件记忆保存时也会把项目记忆的页面标成删除（{@link #migrateLegacyEntry}），那不是用户删的：
     * 空间里还有任何一份同名的记忆页面没删，不论它背后是哪一级的记忆，都不动。律师自己写的同名主题页不算（第二轮审查 B）。
     */
    public List<MemoryEntry> deleteEarlierVersions(MemoryDocumentSpace space, String title) {
        Long projectId = "project".equals(space.getScope()) ? parseLong(space.getOwnerKey()) : null;
        if (projectId == null || title == null || title.isBlank()) return List.of();
        String name = title.trim();
        if (documents.findBySpaceIdAndDeletedFalseOrderByPathAsc(space.getId()).stream()
                .anyMatch(d -> isMemoryEntryPage(d) && d.getTitle() != null && name.equals(d.getTitle().trim()))) return List.of();
        List<MemoryEntry> found = new ArrayList<>();
        for (MemoryEntry e : legacyEntries.findProjectLevelByKeys(projectId, Set.of(name))) {
            Optional<MemoryDocument> page = e.getUid() == null ? Optional.empty() : documents.findBySourceMemoryUid(e.getUid());
            if (page.isEmpty()) continue; // 没有页面的老记忆，不是用户删的
            if (!isMemoryEntryPage(page.get())) continue; // 律师自己写的主题页的镜像，不是早先版本
            if (!page.get().isDeleted()) return List.of();
            found.add(e);
        }
        found.forEach(legacyEntries::delete);
        return found.stream().map(e -> MemoryEntry.builder().projectId(projectId).memoryKey(e.getMemoryKey()).memoryValue(e.getMemoryValue()).build()).toList();
    }

    /** 存一条记忆时生成的页面（legacy/）；律师自己写的主题页虽然背后也挂着一条镜像，但不是「那条记忆」。 */
    private static boolean isMemoryEntryPage(MemoryDocument d) {
        return d.getSourceMemoryUid() != null && d.getPath() != null && d.getPath().startsWith("legacy/");
    }

    /** 这份文件背后那条项目级记忆（改动前的样子）；它在核心信息卡上抄过一份。 */
    private Optional<MemoryEntry> cardSource(MemoryDocument document) {
        if (document.isDeleted() || document.getSourceMemoryUid() == null) return Optional.empty();
        return legacyEntries.findFirstByUid(document.getSourceMemoryUid())
                .filter(e -> e.getProjectId() != null && (e.getScope() == null || MemoryEntry.MemoryScope.PROJECT.equals(e.getScope())))
                .map(e -> MemoryEntry.builder().projectId(e.getProjectId()).memoryKey(e.getMemoryKey()).memoryValue(e.getMemoryValue()).build());
    }

    private void takeOutOfCoreCard(MemoryEntry before) {
        com.checkba.service.ai.memory.MemoryManager manager = memoryManager == null ? null : memoryManager.getIfAvailable();
        if (manager != null) manager.takeOutOfCoreCard(before.getProjectId(), before.getMemoryKey(), before.getMemoryValue());
    }

    private org.springframework.beans.factory.ObjectProvider<com.checkba.service.ai.memory.MemoryManager> memoryManager;

    /** MemoryManager 也依赖本服务：用到时才取，断开环。 */
    @org.springframework.beans.factory.annotation.Autowired
    void setMemoryManager(org.springframework.beans.factory.ObjectProvider<com.checkba.service.ai.memory.MemoryManager> memoryManager) {
        this.memoryManager = memoryManager;
    }

    /**
     * The project's fact card: parties, dates and amounts the AI keeps in a record of its own and is given on every
     * turn. It is no file, so the memory page shows it and clears it here (dev-board#2801). Empty for other spaces.
     */
    public String projectFacts(Long userId, String spaceId) {
        if (organizations.handles(spaceId)) return "";
        return required(transactions.execute(status -> {
            MemoryDocumentSpace space = requireLocalAccess(userId, spaceId, false).space();
            if (projectMemories == null || !"project".equals(space.getScope())) return "";
            return projectMemories.findByProjectId(parseLong(space.getOwnerKey()))
                    .map(com.checkba.model.entity.ProjectMemory::toCoreContext).orElse("");
        }));
    }

    public void clearProjectFacts(Long userId, String spaceId) {
        if (organizations.handles(spaceId)) return;
        transactions.executeWithoutResult(status -> {
            MemoryDocumentSpace space = requireLocalAccess(userId, spaceId, true).space();
            if (projectMemories == null || !"project".equals(space.getScope())) return;
            projectMemories.deleteByProjectId(parseLong(space.getOwnerKey()));
        });
    }

    public String download(Long userId, String spaceId, String path) {
        if (organizations.handles(spaceId)) return organizations.download(requireUser(userId), spaceId, path);
        return read(userId, spaceId, path).content();
    }

    public List<MemoryFileView> search(Long userId, String spaceId, String query, int limit) {
        if (query == null || query.isBlank()) throw bad(LangText.of("搜索词不能为空", "Search query cannot be empty"));
        int capped = Math.max(1, Math.min(limit, 20));
        if (organizations.handles(spaceId)) {
            return organizations.search(requireUser(userId), spaceId, query, capped);
        }
        return required(FirstCreate.run(transactions, () -> {
            LocalAccess access = requireLocalAccess(userId, spaceId, false);
            String needle = query.toLowerCase(Locale.ROOT);
            return visibleDocuments(access.space()).stream().map(d -> shown(access, d))
                    .filter(d -> d.path().toLowerCase(Locale.ROOT).contains(needle)
                            || d.title().toLowerCase(Locale.ROOT).contains(needle)
                            || d.content().toLowerCase(Locale.ROOT).contains(needle))
                    .limit(capped).toList();
        }));
    }

    @Transactional
    public MemoryFileView migrateLegacyEntry(MemoryEntry entry) {
        if (entry == null) return null;
        String scope = entry.getScope();
        if (!MemoryEntry.MemoryScope.USER.equals(scope)
                && !MemoryEntry.MemoryScope.GLOBAL.equals(scope)
                && !MemoryEntry.MemoryScope.PROJECT.equals(scope)
                && !MemoryEntry.MemoryScope.FILE.equals(scope)) return null; // conversation: never on a page others read
        boolean userScope = MemoryEntry.MemoryScope.USER.equals(scope)
                || MemoryEntry.MemoryScope.GLOBAL.equals(scope);
        Long owner = userScope ? entry.getUserId() : entry.getProjectId();
        if (owner == null) return null;
        if (!userScope && ownership != null) ownership.requireWritable(owner);
        beginMutation(userScope ? "user" : "project", String.valueOf(owner));
        if (entry.getUid() == null || entry.getUid().isBlank()) {
            entry.setUid(UUID.randomUUID().toString());
            legacyEntries.save(entry);
        }
        Optional<MemoryDocument> existing = documents.findBySourceMemoryUid(entry.getUid());
        if (existing.isPresent() && existing.get().isDeleted()) return null;
        MemoryDocumentSpace space = ensureSpace(userScope ? "user" : "project", String.valueOf(owner),
                userScope ? personalMemoryLabel() : projects.findById(owner).map(Project::getName).filter(n -> !n.isBlank()).orElseGet(MemoryDocumentService::projectMemoryLabel));
        String path = documentPath(entry);
        String content = documentContent(entry);
        validatePath(path);
        validateContent(content);
        if (existing.isPresent() && !existing.get().isDeleted()) {
            MemoryDocument current = existing.get();
            if (!current.getPath().equals(path) || !current.getContent().equals(content)) {
                current.setPath(path);
                current.setTitle(title(path, content));
                current.setContent(content);
                current.setRevision(Math.max(current.getRevision() + 1, documentRevision(entry)));
                current.setUpdatedAt(LocalDateTime.now());
                documents.save(current);
                if (!INDEX_PATH.equals(path)) {
                    refreshIndex(space, entry.getUserId());
                }
            }
            finishMutation(space);
            return toView(current, true, true);
        }
        if (path.startsWith("legacy/") && entry.getMemoryKey() != null && !entry.getMemoryKey().isBlank()) {
            String normalizedTitle = entry.getMemoryKey().trim();
            for (MemoryDocument doc : documents.findBySpaceIdAndDeletedFalseOrderByPathAsc(space.getId())) {
                if (doc.getPath().startsWith("legacy/")
                        && !Objects.equals(doc.getSourceMemoryUid(), entry.getUid())
                        && normalizedTitle.equals(doc.getTitle())) {
                    doc.setDeleted(true);
                    doc.setRevision(doc.getRevision() + 1);
                    doc.setUpdatedAt(LocalDateTime.now());
                    documents.save(doc);
                }
            }
        }
        return writeLocal(space, entry.getUserId(), path, content, 0, entry.getUid());
    }

    /**
     * Expired notes of one conversation go together with their pages. Once the row is gone nothing marks the page as
     * hidden, so the page goes in the same transaction and the index loses its link (dev-board#2668). A note that is
     * no longer expired, unprotected and of one conversation when this runs is left alone, page and all.
     */
    @Transactional
    public void retireConversationNotes(Collection<String> uids) {
        LocalDateTime now = LocalDateTime.now();
        Map<String, MemoryDocumentSpace> touched = new LinkedHashMap<>();
        for (String uid : uids) {
            if (uid == null) continue;
            legacyEntries.findFirstByUid(uid).ifPresent(entry -> {
                if (entry.getProjectId() != null) beginReduction("project", String.valueOf(entry.getProjectId()));
            });
            // Checked again here: the note may have been protected, renewed or moved since it was selected.
            if (legacyEntries.deleteIfStillExpiredConversation(uid, now) == 0) continue;
            documents.findBySourceMemoryUid(uid).filter(d -> !d.isDeleted()).ifPresent(page -> {
                MemoryDocumentSpace space = spaces.findById(page.getSpaceId()).orElseThrow();
                beginReduction(space);
                page.setDeleted(true);
                page.setRevision(page.getRevision() + 1);
                page.setUpdatedAt(LocalDateTime.now());
                documents.save(page);
                touched.put(space.getId(), space);
            });
        }
        touched.values().forEach(space -> refreshIndex(space, null, true));
    }

    /** Git 墓碑回灌的统一落点：旧行、文档墓碑和索引更新在同一事务中完成。 */
    @Transactional
    public void tombstoneSourceAndDeleteLegacy(String sourceMemoryUid) {
        if (sourceMemoryUid == null) return;
        legacyEntries.findFirstByUid(sourceMemoryUid).ifPresent(entry -> {
            boolean personal=MemoryEntry.MemoryScope.USER.equals(entry.getScope()) || MemoryEntry.MemoryScope.GLOBAL.equals(entry.getScope());
            Long key=personal?entry.getUserId():entry.getProjectId();
            if(key!=null)beginReduction(personal?"user":"project",String.valueOf(key));
        });
        List<MemoryEntry> gone = new ArrayList<>(1);
        documents.findBySourceMemoryUid(sourceMemoryUid).flatMap(this::cardSource).ifPresent(gone::add);
        Optional<MemoryDocument> page = documents.findBySourceMemoryUid(sourceMemoryUid).filter(d -> !d.isDeleted());
        MemoryDocumentSpace pageSpace = page.map(d -> spaces.findById(d.getSpaceId()).orElseThrow()).orElse(null);
        page.ifPresent(d -> {
            beginReduction(pageSpace);
            d.setDeleted(true);
            d.setRevision(d.getRevision() + 1);
            d.setUpdatedAt(LocalDateTime.now());
            documents.save(d);
        });
        legacyEntries.findFirstByUid(sourceMemoryUid).ifPresent(legacyEntries::delete);
        // 另一台电脑删的也一样：同名、页面已被盖住的早先版本跟着删（第二轮审查 C）
        if (page.isPresent() && (!gone.isEmpty() || isMemoryEntryPage(page.get()))) {
            gone.addAll(deleteEarlierVersions(pageSpace, page.get().getTitle()));
        }
        if (pageSpace != null) refreshIndex(pageSpace, null, true);
        gone.forEach(before -> afterCommit(() -> takeOutOfCoreCard(before)));
    }

    /** 核心信息卡在自己的事务里改：要等这里的删除提交了，才看得出来源没有了。 */
    private static void afterCommit(Runnable work) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            work.run();
            return;
        }
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() { work.run(); }
                });
    }

    /** 律师点头记下的那些（dev-board#2816 第二步）：每条一份，一句话就是标题。 */
    public static final String KEPT = "kept/";
    private static final Pattern KEPT_LINK = Pattern.compile("(?m)^- \\[[^\\n]*]\\(" + KEPT + "[^\\n]*\\n?");
    private static final int MAX_KEPT = 80;

    /** here：只用在本案的。 */
    public record Kept(String text, boolean here) {}

    /** 本人在这个案件里要照做的：本案的在前，新的在前。律师在记忆页改过的，以改过的为准。 */
    public List<Kept> kept(Long userId, Long projectId) {
        return keptPages(userId, projectId).stream().map(p -> new Kept(p.text(), "project".equals(p.scope())))
                .collect(java.util.stream.Collectors.toMap(Kept::text, k -> k, (a, b) -> a, LinkedHashMap::new)).values().stream().limit(MAX_KEPT).toList();
    }

    /** 「AI 记住的」页上的一条，连同它在哪、哪一版。 */
    public record KeptPage(String spaceId, String scope, String path, long revision, String text, LocalDateTime date, boolean writable) {}

    /** 全部，不去重：页面上要看得到、删得掉每一份。本案的在前，新的在前。 */
    public List<KeptPage> keptPages(Long userId, Long projectId) {
        if (userId == null) return List.of();
        return required(FirstCreate.run(transactions, () -> {
            List<KeptPage> out = new ArrayList<>();
            List<MemorySpaceView> spacesHere = new ArrayList<>(listLocalSpaces(userId, projectId));
            Collections.reverse(spacesHere);
            for (MemorySpaceView space : spacesHere) {
                if (space.id() == null || !space.readable()) continue;
                LocalAccess access = requireLocalAccess(userId, space.id(), false);
                visibleDocuments(access.space()).stream()
                        .filter(d -> d.getPath().startsWith(KEPT))
                        .sorted(Comparator.comparing(MemoryDocument::getUpdatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                        .map(d -> keptPage(d, space))
                        .filter(k -> !k.text().isEmpty()).forEach(out::add);
            }
            return out;
        }));
    }

    private static KeptPage keptPage(MemoryDocument d, MemorySpaceView space) {
        return new KeptPage(space.id(), space.scope(), d.getPath(), d.getRevision(),
                com.checkba.service.ai.memory.MemoryManager.cleanMemoryValue(d.getContent()).replaceFirst("^#\\s+", "").strip(), d.getUpdatedAt(), space.writable());
    }

    /** 本人的空间与本案的空间；不问团队 / 律所，不出网。 */
    public List<MemorySpaceView> localSpaces(Long userId, Long projectId) {
        requireUser(userId);
        return required(FirstCreate.run(transactions, () -> listLocalSpaces(userId, projectId)));
    }

    /** 挪到另一个空间：那边写好、这边删掉，要么都成要么都不成。date 为空就算今天说的。 */
    public MemoryFileView moveKept(Long userId, KeptPage from, String toSpaceId, String content, LocalDateTime date) {
        return required(FirstCreate.run(transactions, () -> {
            delete(userId, from.spaceId(), from.path(), from.revision());
            return dated(write(userId, toSpaceId, from.path(), content, 0), toSpaceId, date);
        }));
    }

    /** 撤销删除：原来的字、原来的日期。之后又变过的不动。 */
    public MemoryFileView restoreKept(Long userId, String spaceId, String path, long revision, LocalDateTime date) {
        return required(FirstCreate.run(transactions, () -> {
            requireLocalAccess(userId, spaceId, true);
            MemoryDocument gone = documents.findLockedBySpaceIdAndPath(spaceId, path)
                    .filter(d -> d.isDeleted() && d.getRevision() == revision && path.startsWith(KEPT))
                    .orElseThrow(() -> conflict(LangText.of("记忆文件已发生变化，请刷新后重试", "Memory file has changed; please refresh and try again")));
            return dated(write(userId, spaceId, path, gone.getContent(), 0), spaceId, date);
        }));
    }

    private MemoryFileView dated(MemoryFileView written, String spaceId, LocalDateTime date) {
        if (date == null) return written;
        MemoryDocument document = documents.findBySpaceIdAndPath(spaceId, written.path()).orElseThrow();
        document.setUpdatedAt(date);
        return toView(documents.saveAndFlush(document), true, true);
    }

    /** 每轮注入的索引快照；组织列表只请求一次，详细主题文件仍由工具按需读取。 */
    public String contextIndexes(Long userId, Long projectId, int maxChars) {
        return contextIndexes(userId, projectId, maxChars, false);
    }

    /**
     * matterOnly：只给本人与本项目的索引，不给团队 / 律所（dev-board#2509 交办运行：无人值守的一轮只该看这件事的材料）。
     */
    public String contextIndexes(Long userId, Long projectId, int maxChars, boolean matterOnly) {
        int budget = Math.max(0, maxChars);
        if (userId == null || budget == 0) return "";
        StringBuilder out = new StringBuilder();
        List<MemorySpaceView> localSpaces = required(
                FirstCreate.run(transactions, () -> listLocalSpaces(userId, projectId)));
        for (MemorySpaceView space : localSpaces) {
            if (!space.available() || !space.readable() || space.id() == null) continue;
            if (matterOnly && !"user".equals(space.scope()) && !"project".equals(space.scope())) continue;
            try {
                MemoryFileView index = read(userId, space.id(), INDEX_PATH);
                appendBounded(out, "\n## " + space.label() + " [" + space.scope() + "]\n"
                        + KEPT_LINK.matcher(index.content()).replaceAll("") + "\n", budget); // 那些另有一段给全文
            } catch (MemoryDocumentException ignored) {
                // 一个共享空间暂时不可达时，用户/项目索引仍应继续注入。
            }
            if (out.length() >= budget) break;
        }
        if (!matterOnly && out.length() < budget) {
            for (OrganizationIndex index : organizationIndexes(userId)) {
                appendBounded(out, "\n## " + index.space().label() + " [" + index.space().scope() + "]\n"
                        + index.file().content() + "\n", budget);
                if (out.length() >= budget) break;
            }
        }
        return out.toString();
    }

    private MemoryFileView writeLocal(MemoryDocumentSpace space, Long userId, String path,
                                      String content, long expectedRevision, String sourceMemoryUid) {
        beginMutation(space.getScope(), space.getOwnerKey());
        MemoryDocument document = documents.findLockedBySpaceIdAndPath(space.getId(), path).orElse(null);
        if (document == null) {
            if (expectedRevision != 0) throw conflict(LangText.of("记忆文件已发生变化，请刷新后重试", "Memory file has changed; please refresh and try again"));
            document = new MemoryDocument();
            document.setSpaceId(space.getId());
            document.setPath(path);
            document.setRevision(1);
        } else if (document.isDeleted()) {
            if (expectedRevision != 0) throw conflict(LangText.of("记忆文件已删除，请刷新后重试", "Memory file was deleted; please refresh and try again"));
            document.setRevision(document.getRevision() + 1);
        } else {
            checkRevision(document, expectedRevision);
            document.setRevision(document.getRevision() + 1);
        }
        String storedContent = INDEX_PATH.equals(path) ? canonicalIndexContent(space, content) : content;
        document.setDeleted(false);
        document.setTitle(title(path, storedContent));
        document.setContent(storedContent);
        document.setModifiedBy(userId);
        document.setUpdatedAt(LocalDateTime.now());
        if (sourceMemoryUid != null) document.setSourceMemoryUid(sourceMemoryUid);
        try {
            document = documents.saveAndFlush(document);
        } catch (DataIntegrityViolationException e) {
            throw conflict(LangText.of("记忆文件已被另一处创建，请刷新后重试", "Memory file was created concurrently; please refresh and try again"));
        }
        if (document.getSourceMemoryUid() == null) document.setSourceMemoryUid(UUID.randomUUID().toString());
        documents.saveAndFlush(document);
        syncLegacyIndex(document, space, sourceMemoryUid != null);
        if (!INDEX_PATH.equals(path)) refreshIndex(space, userId);
        finishMutation(space);
        return toView(document, true, true);
    }

    private void syncLegacyIndex(MemoryDocument document, MemoryDocumentSpace space) {
        syncLegacyIndex(document, space, false);
    }

    private void syncLegacyIndex(MemoryDocument document, MemoryDocumentSpace space, boolean fromLegacyEntry) {
        if (document.getPath().startsWith(KEPT)) return; // 每轮全文给出，不再从检索里重复一遍
        MemoryEntry entry = legacyEntries.findFirstByUid(document.getSourceMemoryUid()).orElseGet(MemoryEntry::new);
        boolean derived = entry.getId() == null;
        entry.setUid(document.getSourceMemoryUid());
        if (derived) entry.setScope(space.getScope());
        entry.setUserId("user".equals(space.getScope()) ? parseLong(space.getOwnerKey()) : document.getModifiedBy());
        entry.setProjectId("project".equals(space.getScope()) ? parseLong(space.getOwnerKey()) : null);
        if (derived) {
            entry.setMemoryType("user".equals(space.getScope())
                    ? MemoryEntry.MemoryType.PREFERENCE : MemoryEntry.MemoryType.FACT);
            entry.setImportanceScore(0.7);
            entry.setIsProtected(false);
        }
        if (!fromLegacyEntry || derived) {
            entry.setMemoryKey(document.getTitle());
            entry.setMemoryValue(document.getContent());
        }
        Map<String, Object> metadata = entry.getMetadata() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(entry.getMetadata());
        metadata.put("documentPath", document.getPath());
        metadata.put("documentRevision", document.getRevision());
        entry.setMetadata(metadata);
        legacyEntries.save(entry);
    }

    private MemoryDocument ensureIndex(MemoryDocumentSpace space) {
        MemoryDocument current = documents.findBySpaceIdAndPath(space.getId(), INDEX_PATH).orElse(null);
        if (current != null && !current.isDeleted()) return current;
        beginMutation(space.getScope(), space.getOwnerKey());
        current = documents.findLockedBySpaceIdAndPath(space.getId(), INDEX_PATH).orElse(null);
        if (current != null && !current.isDeleted()) return current;
        MemoryDocument saved = documents.saveAndFlush(emptyIndex(space, current == null ? new MemoryDocument() : current));
        if (saved.getSourceMemoryUid() == null) {
            saved.setSourceMemoryUid(UUID.randomUUID().toString());
            saved = documents.saveAndFlush(saved);
        }
        syncLegacyIndex(saved, space);
        finishMutation(space);
        return saved;
    }

    private static MemoryDocument emptyIndex(MemoryDocumentSpace space, MemoryDocument index) {
        index.setSpaceId(space.getId());
        index.setPath(INDEX_PATH);
        // The heading follows the UI language at creation (the stored space label may be from
        // another language). Existing files are never rewritten (dev-board#2139).
        String heading = indexHeading(space);
        index.setTitle(heading);
        index.setContent("# " + heading + "\n\n" + LINKS_START + "\n" + LINKS_END + "\n");
        index.setDeleted(false);
        index.setRevision(index.getRevision() + 1); // 1 for a new one
        index.setUpdatedAt(LocalDateTime.now());
        return index;
    }

    /**
     * 负责人已注销、还没有人接手的项目（dev-board#2715）：成员照常读，不问余额、不锁谁的账户，也不补建任何东西；
     * 写入由 hasWritePermission 与 {@link com.checkba.service.ProjectWriteGate} 拒绝。
     */
    private boolean withoutOwner(String scope, String key) {
        return "project".equals(scope) && ownership != null && !ownership.hasActiveOwner(parseLong(key));
    }

    /** The page of a note of one conversation does not exist for anyone else: not to read, not to write, not to delete. */
    private void rejectConversationOnly(MemoryDocumentSpace space, String path) {
        String source = documents.findSourceMemoryUid(space.getId(), path).orElse(null);
        if (source != null && conversationOnly(space).contains(source))
            throw bad(LangText.of("记忆文件不存在", "Memory file not found"));
    }

    /**
     * Notes that belong to one conversation only. Earlier versions copied them into the memory of the project, which every
     * member and their AI reads; those copies stay in the database but are not shown.
     */
    private Set<String> conversationOnly(MemoryDocumentSpace space) {
        return "project".equals(space.getScope()) ? legacyEntries.findConversationOnlyUids(parseLong(space.getOwnerKey())) : Set.of();
    }

    private List<MemoryDocument> visibleDocuments(MemoryDocumentSpace space) {
        Set<String> hidden = conversationOnly(space);
        return documents.findBySpaceIdAndDeletedFalseOrderByPathAsc(space.getId()).stream()
                .filter(d -> d.getSourceMemoryUid() == null || !hidden.contains(d.getSourceMemoryUid())).toList();
    }

    /** With its text. An index saved by an earlier version still names the hidden notes, so its links are made anew. */
    private MemoryFileView shown(LocalAccess access, MemoryDocument document) {
        MemoryFileView view = toView(document, access.writable(), true);
        if (!INDEX_PATH.equals(document.getPath()) || conversationOnly(access.space()).isEmpty()) return view;
        return new MemoryFileView(view.path(), view.title(), currentIndex(access.space(), document), view.revision(), view.updatedAt(), view.writable());
    }

    private String currentIndex(MemoryDocumentSpace space, MemoryDocument index) {
        return replaceManagedLinks(index.getContent(), managedLinks(visibleTopics(space)));
    }

    private List<MemoryDocument> visibleTopics(MemoryDocumentSpace space) {
        return visibleDocuments(space).stream().filter(d -> !INDEX_PATH.equals(d.getPath())).toList();
    }

    /**
     * An index without the managed links to notes that nobody else has, or to files of one conversation. Text outside
     * the managed blocks belongs to a person and stays. Used on what goes to and comes from other computers, where an
     * earlier version may have written the index.
     */
    public static String withLinksOnlyTo(String content, java.util.function.Predicate<String> sharedUid) {
        return withoutLinks(content, link -> "conversation".equals(link.group(1)) || !sharedUid.test(link.group(2)));
    }

    /**
     * Without the lines that hold an {@code unwanted} link inside a topic list. Every block between the markers counts,
     * one that is not closed up to the end of the text; the rest is returned as it is.
     */
    private static String withoutLinks(String content, java.util.function.Predicate<Matcher> unwanted) {
        int start = content == null ? -1 : content.indexOf(LINKS_START);
        if (start < 0) return content;
        StringBuilder out = new StringBuilder(content.length());
        int done = 0;
        while (start >= 0) {
            int from = start + LINKS_START.length(), end = content.indexOf(LINKS_END, from);
            if (end < 0) end = content.length();
            out.append(content, done, from);
            for (int line = from; line < end; ) {
                int next = content.indexOf('\n', line) + 1;
                if (next == 0 || next > end) next = end;
                Matcher link = NOTE_LINK.matcher(content).region(line, next);
                boolean keep = true;
                while (keep && link.find()) keep = !unwanted.test(link);
                if (keep) out.append(content, line, next);
                line = next;
            }
            done = end;
            start = content.indexOf(LINKS_START, end);
        }
        return out.append(content, done, content.length()).toString();
    }

    private void refreshIndex(MemoryDocumentSpace space, Long userId) { refreshIndex(space,userId,false); }
    private void refreshIndex(MemoryDocumentSpace space, Long userId, boolean reducing) {
        MemoryDocument index = reducing ? documents.findLockedBySpaceIdAndPath(space.getId(),INDEX_PATH).filter(d->!d.isDeleted()).orElse(null) : ensureIndex(space);
        if(index==null)return; // Deletion never recreates content that cleanup already removed.
        String content = currentIndex(space, index);
        if (reducing && content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > index.getContent().getBytes(java.nio.charset.StandardCharsets.UTF_8).length) return;
        Set<String> hidden = conversationOnly(space);
        // Only a link to a hidden note would go: readers do not see it, and saving would give old text a new time for the sync
        if (content.equals(withoutLinks(index.getContent(), link -> "legacy".equals(link.group(1)) && hidden.contains(link.group(2))))) return;
        if (!content.equals(index.getContent())) {
            if(!reducing)beginMutation(space.getScope(),space.getOwnerKey());
            index.setContent(content);
            index.setRevision(index.getRevision() + 1);
            index.setModifiedBy(userId);
            index.setUpdatedAt(LocalDateTime.now());
            documents.save(index);
            syncLegacyIndex(index, space);
            if(!reducing)finishMutation(space);
        }
    }

    private LocalAccess requireLocalAccess(Long userId, String spaceId, boolean write) {
        return requireLocalAccess(userId, spaceId, write, false);
    }
    private LocalAccess requireLocalAccess(Long userId, String spaceId, boolean write, boolean mayCreateIndex) {
        requireUser(userId);
        MemoryDocumentSpace space = spaces.findById(spaceId == null ? "" : spaceId)
                .orElseThrow(() -> denied(LangText.of("无权访问这个记忆空间", "No permission to access this memory space")));
        boolean readable;
        boolean writable;
        if ("user".equals(space.getScope())) {
            readable = String.valueOf(userId).equals(space.getOwnerKey());
            writable = readable;
        } else if ("project".equals(space.getScope())) {
            Long projectId = parseLong(space.getOwnerKey());
            readable = projectId != null && projectMembers.hasReadPermission(projectId, userId)
                    && !projectMembers.isClient(projectId, userId);
            writable = readable && projectMembers.hasWritePermission(projectId, userId);
        } else {
            throw denied(LangText.of("无权访问这个记忆空间", "No permission to access this memory space"));
        }
        if (!readable || (write && !writable)) throw denied(write
                ? LangText.of("无权修改这个记忆空间", "No permission to modify this memory space")
                : LangText.of("无权读取这个记忆空间", "No permission to read this memory space"));
        boolean ownerless = withoutOwner(space.getScope(), space.getOwnerKey());
        if (ownerless && !write) return new LocalAccess(space, writable, true);
        // 读时要补建索引的（复审第 7 轮）：问云端状态可能先锁所有者写绑定，补建又要锁操作人，所以先整组锁住
        if(mayCreateIndex && documents.findBySpaceIdAndPath(space.getId(),INDEX_PATH).filter(d->!d.isDeleted()).isEmpty())
            lockSpaceWriteSet(space.getScope(),space.getOwnerKey());
        // 写入不在这里问云端状态：它可能顺带锁所有者写绑定，须等 beginMutation/beginReduction 先整组锁住（dev-board#2701）
        if(!write && cloudEnabled(space.getScope(),space.getOwnerKey()) && !cloudQuota.canRead(billingOwner(space.getScope(),space.getOwnerKey())))
            throw denied(com.checkba.service.mobile.CloudBillingText.get("readUnavailable"));
        return new LocalAccess(space, writable, ownerless);
    }

    private MemoryDocumentSpace ensureSpace(String scope, String ownerKey, String label) {
        return spaces.findByScopeAndOwnerKey(scope, ownerKey).orElseGet(() -> {
            restartIfPlanChanged(scope,ownerKey);
            beginMutation(scope,ownerKey);
            MemoryDocumentSpace space = new MemoryDocumentSpace();
            space.setId(UUID.randomUUID().toString());
            space.setScope(scope);
            space.setOwnerKey(ownerKey);
            space.setLabel(label);
            // Another request can create it at the same moment: FirstCreate then runs the whole step again
            return spaces.saveAndFlush(space);
        });
    }

    /** Owners that have not accepted postpaid keep the switch-off behaviour; unknown owners stay on the strict path. */
    private boolean cloudEnabled(String scope,String key) {
        if(cloudQuota==null || !cloudQuota.isEnabled() || !cloudQuota.postpaidEnabled())return false;
        Long owner=spaceOwner(scope,key);
        return owner==null || cloudQuota.postpaidFor(owner);
    }
    private Long spaceOwner(String scope,String key) {
        Long id=parseLong(key);
        return "user".equals(scope)?id:"project".equals(scope)&&id!=null?projects.findById(id).map(Project::getUserId).orElse(null):null;
    }
    private Long billingOwner(String scope,String key) {
        Long id=parseLong(key);
        if(id==null)throw denied(com.checkba.service.mobile.CloudBillingText.get("writesPaused"));
        if("user".equals(scope))return id;
        if(!"project".equals(scope))throw denied(com.checkba.service.mobile.CloudBillingText.get("writesPaused"));
        Project project=projects.findById(id).orElseThrow();
        if(!"PERSONAL".equals(project.getCloudOwnership()) || project.getCloudBillingOwnerId()==null
                || !Objects.equals(project.getUserId(),project.getCloudBillingOwnerId())
                || (project.getLocalRoot()!=null && !project.getLocalRoot().isBlank()))
            throw denied(com.checkba.service.mobile.CloudBillingText.get("writesPaused"));
        return project.getCloudBillingOwnerId();
    }
    // dev-board#2701 复审第 6 轮 R6-2：问云端状态（可能顺带写账户绑定、锁所有者）之前，先整组按 id 升序锁住所有者与当前操作人
    private void lockSpaceWriteSet(String scope,String key) {
        if(cloudQuota==null || !cloudQuota.isEnabled() || !cloudQuota.postpaidEnabled())return;
        Long owner=spaceOwner(scope,key);
        if(owner!=null)cloudQuota.lockWriteSet(owner);
    }
    /**
     * dev-board#2701 复审第 7 轮 R7-1：一次取空间可能先建个人空间、再建案卷空间，两处各要锁各自的所有者。
     * 在建第一个之前，把这次可能建的所有空间的所有者连同当前操作人整组按 id 升序锁住；两个空间都已存在时不加锁。
     * 这组人是按锁外看到的缺失情况定的，之后若要为组外的人建空间，ensureSpace 会整笔重来（restartIfPlanChanged，复审第 8 轮）。
     */
    private void lockMissingSpaceOwners(Long userId, Long projectId) {
        if(cloudQuota==null || !cloudQuota.isEnabled() || !cloudQuota.postpaidEnabled())return;
        var owners=new java.util.TreeSet<Long>();
        if(spaces.findByScopeAndOwnerKey("user",String.valueOf(userId)).isEmpty())owners.add(userId);
        if(projectId!=null && spaces.findByScopeAndOwnerKey("project",String.valueOf(projectId)).isEmpty()
                && projectMembers.hasReadPermission(projectId,userId) && !projectMembers.isClient(projectId,userId)) {
            Long owner=withoutOwner("project",String.valueOf(projectId))?null:spaceOwner("project",String.valueOf(projectId));
            if(owner!=null)owners.add(owner);
        }
        if(!owners.isEmpty())cloudQuota.lockWriteSet(owners);
    }
    /**
     * dev-board#2701 复审第 8 轮 R8-1：lockMissingSpaceOwners 是按锁外看到的「哪些空间缺」定的整组；之后若别的事务把本以为在的
     * 空间删掉（例如清理个人记忆），这里要为一个不在已锁集合里的人建空间。持着已锁的人再去锁他可能是逆序，所以不补锁，
     * 整笔回滚重来（FirstCreate 重跑时按新的缺失情况重新定整组）。没开后付费、或本事务还没整组锁过人时不会触发。
     */
    private void restartIfPlanChanged(String scope,String key) {
        if(cloudQuota==null || !cloudQuota.isEnabled() || !cloudQuota.postpaidEnabled())return;
        Long owner=spaceOwner(scope,key);
        if(owner!=null && cloudQuota.extendsHeldWriteSet(java.util.List.of(owner)))throw new com.checkba.service.FirstCreate.Restart();
    }
    private void beginMutation(String scope,String key) {
        lockSpaceWriteSet(scope,key);
        if(!cloudEnabled(scope,key))return;
        if("project".equals(scope))cloudQuota.requireProjectCapacity(parseLong(key),0);
        else cloudQuota.requirePersistentCapacity(billingOwner(scope,key),0);
    }
    private void finishMutation(MemoryDocumentSpace space) {
        if(!cloudEnabled(space.getScope(),space.getOwnerKey()))return;
        documents.flush();legacyEntries.flush();
        if("project".equals(space.getScope()))cloudQuota.requireCurrentProjectUsage(parseLong(space.getOwnerKey()));
        else cloudQuota.requireCurrentPersistentUsage(billingOwner(space.getScope(),space.getOwnerKey()));
    }
    private void beginReduction(MemoryDocumentSpace space) {beginReduction(space.getScope(),space.getOwnerKey());}
    private void beginReduction(String scope,String key) {
        lockSpaceWriteSet(scope,key);
        if(!cloudEnabled(scope,key))return;
        Long owner=billingOwner(scope,key);
        cloudUsers.lockStorageOwner(owner).orElseThrow();
        if(!Objects.equals(owner,billingOwner(scope,key)))throw denied(com.checkba.service.mobile.CloudBillingText.get("writesPaused"));
        var access=cloudQuota.cloudAccess(owner);
        if(Boolean.TRUE.equals(access.get("frozen")))throw denied(com.checkba.service.mobile.CloudBillingText.get("writesPaused"));
        if("project".equals(scope))cloudQuota.requireProjectEpoch(parseLong(key));
        else {
            var context=org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if(context instanceof org.springframework.web.context.request.ServletRequestAttributes request
                    && !String.valueOf(access.get("epoch")).equals(request.getRequest().getHeader("X-Cloud-Epoch")))
                throw denied(com.checkba.service.mobile.CloudBillingText.get("epochChanged"));
        }
        cloudQuota.storageChanging(owner);
    }

    private static MemorySpaceView view(MemoryDocumentSpace space, boolean readable,
                                        boolean writable, boolean available, String reason) {
        return new MemorySpaceView(space.getId(), space.getScope(), space.getLabel(),
                readable, writable, available, reason);
    }

    private static MemorySpaceView findOrg(List<MemorySpaceView> spaces, String scope,
                                           String label, String reason) {
        if (spaces != null) {
            for (MemorySpaceView s : spaces) if (scope.equals(s.scope())) return s;
        }
        return MemorySpaceView.unavailable(scope, label, reason);
    }

    private static MemoryFileView toView(MemoryDocument d, boolean writable, boolean includeContent) {
        return new MemoryFileView(d.getPath(), d.getTitle(), includeContent ? d.getContent() : null,
                d.getRevision(), d.getUpdatedAt(), writable);
    }

    private static String title(String path, String content) {
        Matcher matcher = HEADING.matcher(content == null ? "" : content);
        if (matcher.find() && !matcher.group(1).isBlank()) return matcher.group(1).trim();
        String name = path.substring(path.lastIndexOf('/') + 1, path.length() - 3);
        return name.isBlank() ? "记忆" : name;
    }

    // Same wording as the workbench's common.serverLabelPersonalMemory / serverLabelProjectMemory,
    // so a new remember.md heading matches what the UI calls the space (dev-board#2139).
    private static final Map<String, String> PERSONAL_MEMORY = Map.ofEntries(
            Map.entry("zh-CN", "个人记忆"), Map.entry("zh-TW", "個人記憶"), Map.entry("en-US", "Personal memory"),
            Map.entry("ja-JP", "個人メモリ"), Map.entry("ko-KR", "개인 메모리"), Map.entry("th-TH", "หน่วยความจำส่วนตัว"),
            Map.entry("ms-MY", "Memori peribadi"), Map.entry("id-ID", "Memori pribadi"), Map.entry("vi-VN", "Bộ nhớ cá nhân"),
            Map.entry("fr-FR", "Mémoire personnelle"), Map.entry("de-DE", "Persönliches Gedächtnis"), Map.entry("es-ES", "Memoria personal"),
            Map.entry("pt-BR", "Memória pessoal"), Map.entry("it-IT", "Memoria personale"), Map.entry("ru-RU", "Личная память"),
            Map.entry("el-GR", "Προσωπική μνήμη"), Map.entry("tr-TR", "Kişisel bellek"), Map.entry("nl-NL", "Persoonlijk geheugen"),
            Map.entry("hi-IN", "व्यक्तिगत मेमोरी"), Map.entry("ar-SA", "الذاكرة الشخصية"));
    private static final Map<String, String> PROJECT_MEMORY = Map.ofEntries(
            Map.entry("zh-CN", "项目记忆"), Map.entry("zh-TW", "專案記憶"), Map.entry("en-US", "Project memory"),
            Map.entry("ja-JP", "プロジェクトメモリ"), Map.entry("ko-KR", "프로젝트 메모리"), Map.entry("th-TH", "หน่วยความจำโครงการ"),
            Map.entry("ms-MY", "Memori projek"), Map.entry("id-ID", "Memori proyek"), Map.entry("vi-VN", "Bộ nhớ dự án"),
            Map.entry("fr-FR", "Mémoire du projet"), Map.entry("de-DE", "Projektgedächtnis"), Map.entry("es-ES", "Memoria del proyecto"),
            Map.entry("pt-BR", "Memória do projeto"), Map.entry("it-IT", "Memoria del progetto"), Map.entry("ru-RU", "Память проекта"),
            Map.entry("el-GR", "Μνήμη έργου"), Map.entry("tr-TR", "Proje belleği"), Map.entry("nl-NL", "Projectgeheugen"),
            Map.entry("hi-IN", "प्रोजेक्ट मेमोरी"), Map.entry("ar-SA", "ذاكرة المشروع"));

    static String personalMemoryLabel() { return LangText.of(PERSONAL_MEMORY); }
    static String projectMemoryLabel() { return LangText.of(PROJECT_MEMORY); }

    /** Personal: fixed vocabulary in the current UI language. Project: the matter name (stored label). */
    static String indexHeading(MemoryDocumentSpace space) {
        if ("user".equals(space.getScope())) return personalMemoryLabel();
        String label = space.getLabel();
        return label == null || label.isBlank() ? projectMemoryLabel() : label;
    }

    private static String replaceManagedLinks(String content, String block) {
        String safe = content == null ? "" : content;
        int start = safe.indexOf(LINKS_START);
        int end = safe.indexOf(LINKS_END);
        if (start >= 0 && end >= start) {
            return safe.substring(0, start) + block + safe.substring(end + LINKS_END.length());
        }
        if (!safe.endsWith("\n")) safe += "\n";
        return safe + "\n" + block + "\n";
    }

    private String canonicalIndexContent(MemoryDocumentSpace space, String content) {
        validateIndexLinks(space, content);
        return replaceManagedLinks(content, managedLinks(visibleTopics(space)));
    }

    private void validateIndexLinks(MemoryDocumentSpace space, String content) {
        Matcher matcher = MARKDOWN_LINK.matcher(content == null ? "" : content);
        while (matcher.find()) {
            String target = matcher.group(1).trim();
            int anchor = target.indexOf('#');
            if (anchor >= 0) target = target.substring(0, anchor);
            if (target.isBlank() || target.contains(":") || target.startsWith("/")) continue;
            if (!target.toLowerCase(Locale.ROOT).endsWith(".md")) continue;
            validatePath(target);
            if (documents.findBySpaceIdAndPath(space.getId(), target).filter(d -> !d.isDeleted()).isEmpty()) {
                throw bad(LangText.of("记忆索引链接的文件不存在: ", "File linked in memory index does not exist: ") + target);
            }
        }
    }

    private static String managedLinks(List<MemoryDocument> topics) {
        StringBuilder links = new StringBuilder(LINKS_START).append('\n');
        for (MemoryDocument topic : topics) {
            appendTopicLine(links, topic.getTitle(), topic.getPath(), topic.getContent());
        }
        return links.append(LINKS_END).toString();
    }

    private static void appendTopicLine(StringBuilder links, String title, String path, String content) {
        links.append("- [").append(linkLabel(title)).append("](").append(path).append(")");
        String hook = extractSummaryHook(title, content);
        if (!hook.isBlank()) {
            links.append(" — ").append(hook);
        }
        links.append('\n');
    }

    /**
     * 由主题文件现算的 remember.md 总表（团队记忆存放在团队知识库的 {@code AI Memory/} 文件夹时用，dev-board#1996）：
     * 主题文件可能由任一成员的 AI、同步或 Obsidian 写入，没有谁替它们维护落盘的总表，所以每次读都现算。
     * existing 是文件夹里已有的 remember.md（可为 null）：保留其正文，只替换受管的链接段。
     */
    public static String indexFor(String label, String existing, List<MemoryFileView> topics) {
        StringBuilder links = new StringBuilder(LINKS_START).append('\n');
        for (MemoryFileView topic : topics) {
            if (INDEX_PATH.equals(topic.path())) continue;
            appendTopicLine(links, topic.title(), topic.path(), topic.content());
        }
        String base = existing == null || existing.isBlank() ? "# " + label + "\n\n" : existing;
        return replaceManagedLinks(base, links.append(LINKS_END).toString());
    }

    /**
     * 提取细项文档的一句话高密度摘要（Index Hook），用于拼入 {@code remember.md} 总表：
     * <ol>
     *   <li>优先读取 YAML frontmatter 中的 {@code description:} 字段（对齐 Claude Code 记忆索引规范）；</li>
     *   <li>若无 frontmatter 描述，则跳过标题行与注释后提取正文首段第一行作为摘要钩子；</li>
     *   <li>单行化、剥离内联 Markdown 链接语法并截断至 {@link #MAX_INDEX_HOOK_CHARS} 字符。</li>
     * </ol>
     */
    public static String extractSummaryHook(String title, String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        String normalized = content.replace("\r\n", "\n").trim();
        String rawHook = null;
        String body = normalized;
        if (normalized.startsWith("---\n")) {
            int closingFence = normalized.indexOf("\n---\n", 4);
            if (closingFence >= 0) {
                String frontmatter = normalized.substring(4, closingFence);
                Matcher descMatcher = FRONTMATTER_DESCRIPTION.matcher(frontmatter);
                if (descMatcher.find()) {
                    rawHook = stripQuotes(descMatcher.group(1).trim());
                }
                body = normalized.substring(closingFence + 5).trim();
            }
        }
        if (rawHook == null || rawHook.isBlank()) {
            for (String line : body.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()
                        || trimmed.startsWith("#")
                        || trimmed.startsWith("<!--")
                        || trimmed.startsWith("```")
                        || "---".equals(trimmed)) {
                    continue;
                }
                if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                    trimmed = trimmed.substring(2).trim();
                }
                if (!trimmed.isEmpty()) {
                    rawHook = trimmed;
                    break;
                }
            }
        }
        if (rawHook == null || rawHook.isBlank()) {
            return "";
        }
        String cleaned = cleanHookText(rawHook);
        if (cleaned.isEmpty() || (title != null && cleaned.equalsIgnoreCase(title.trim()))) {
            return "";
        }
        return truncateHook(cleaned, MAX_INDEX_HOOK_CHARS);
    }

    private static String cleanHookText(String text) {
        String withoutLinks = INLINE_MARKDOWN_LINK.matcher(text).replaceAll("$1");
        return withoutLinks.replaceAll("\\s+", " ").trim();
    }

    private static String stripQuotes(String value) {
        if (value == null || value.length() < 2) {
            return value == null ? "" : value;
        }
        if ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    private static String truncateHook(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, Math.max(1, maxChars - 1)).trim() + "…";
    }

    private List<OrganizationIndex> organizationIndexes(Long userId) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(organizationTimeoutMillis);
        Future<List<MemorySpaceView>> spacesFuture = organizationExecutor.submit(() -> organizations.listSpaces(userId));
        List<Future<OrganizationIndex>> reads = new ArrayList<>();
        List<OrganizationIndex> result = new ArrayList<>();
        try {
            List<MemorySpaceView> orgSpaces = spacesFuture.get(remaining(deadline), TimeUnit.NANOSECONDS);
            CompletionService<OrganizationIndex> completion = new ExecutorCompletionService<>(organizationExecutor);
            for (MemorySpaceView space : orgSpaces) {
                if (space.available() && space.readable() && space.id() != null) {
                    reads.add(completion.submit(() ->
                            new OrganizationIndex(space, organizations.read(userId, space.id(), INDEX_PATH))));
                }
            }
            for (int completed = 0; completed < reads.size(); completed++) {
                Future<OrganizationIndex> next = completion.poll(remaining(deadline), TimeUnit.NANOSECONDS);
                if (next == null) break;
                try {
                    result.add(next.get());
                } catch (ExecutionException ignored) {
                    // 一个共享空间暂时不可达时，仍保留其他索引。
                }
            }
            result.sort(Comparator.comparingInt(index -> "team".equals(index.space().scope()) ? 0 : 1));
            return result;
        } catch (TimeoutException | ExecutionException ignored) {
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } finally {
            spacesFuture.cancel(true);
            reads.forEach(read -> read.cancel(true));
        }
    }

    private static long remaining(long deadline) throws TimeoutException {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new TimeoutException();
        return left;
    }

    @PreDestroy
    void closeOrganizationExecutor() {
        organizationExecutor.shutdownNow();
    }

    private static String linkLabel(String title) {
        return title == null ? "记忆" : title.replace("[", "（").replace("]", "）");
    }

    private static void validatePath(String path) {
        if (path == null || path.isBlank() || path.length() > 512 || !path.endsWith(".md")
                || path.startsWith("/") || path.startsWith("\\") || path.contains("\\")
                || path.contains(":") || path.contains("//")) throw bad(LangText.of("记忆文件路径不正确", "Invalid memory file path"));
        for (String segment : path.split("/")) {
            if (segment.isBlank() || ".".equals(segment) || "..".equals(segment)) throw bad(LangText.of("记忆文件路径不正确", "Invalid memory file path"));
        }
    }

    private static void validateContent(String content) {
        if (content == null) throw bad(LangText.of("记忆内容不能为空", "Memory content cannot be null"));
        if (content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_CONTENT_CHARS) {
            throw bad(LangText.of("记忆文件不能超过 128 KiB", "Memory file cannot exceed 128 KiB"));
        }
    }

    private static void checkRevision(MemoryDocument document, long expectedRevision) {
        if (expectedRevision != document.getRevision()) throw conflict(LangText.of("记忆文件已发生变化，请刷新后重试", "Memory file has changed; please refresh and try again"));
    }

    private static String legacyMarkdown(MemoryEntry e) {
        String key = e.getMemoryKey() == null || e.getMemoryKey().isBlank() ? "历史记忆" : e.getMemoryKey().trim();
        String rawValue = nullToEmpty(e.getMemoryValue()).trim();
        String firstLine = rawValue.lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .findFirst()
                .orElse("");
        String hook = truncateHook(cleanHookText(firstLine), MAX_INDEX_HOOK_CHARS);
        StringBuilder sb = new StringBuilder("---\nsource: legacy-memory-entry\nuid: ")
                .append(e.getUid())
                .append("\nname: ").append(sanitizeYamlScalar(key));
        if (!hook.isBlank()) {
            sb.append("\ndescription: ").append(sanitizeYamlScalar(hook));
        }
        sb.append("\ntype: ").append(nullToEmpty(e.getMemoryType()))
                .append("\nprotected: ").append(Boolean.TRUE.equals(e.getIsProtected()))
                .append("\n---\n\n# ").append(key)
                .append("\n\n").append(rawValue);
        return sb.toString();
    }

    private static String sanitizeYamlScalar(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\r", " ").replace("\n", " ").trim();
    }

    private static String documentPath(MemoryEntry entry) {
        Object path = entry.getMetadata() == null ? null : entry.getMetadata().get("documentPath");
        return path == null || String.valueOf(path).isBlank()
                ? "legacy/" + entry.getUid() + ".md" : String.valueOf(path);
    }

    private static String documentContent(MemoryEntry entry) {
        Object path = entry.getMetadata() == null ? null : entry.getMetadata().get("documentPath");
        String value = nullToEmpty(entry.getMemoryValue());
        if (path == null || (String.valueOf(path).startsWith("legacy/")
                && !value.startsWith("---\nsource: legacy-memory-entry\n"))) {
            return legacyMarkdown(entry);
        }
        return value;
    }

    private static long documentRevision(MemoryEntry entry) {
        Object value = entry.getMetadata() == null ? null : entry.getMetadata().get("documentRevision");
        return value instanceof Number n ? Math.max(1, n.longValue()) : 1;
    }

    private static void appendBounded(StringBuilder out, String text, int budget) {
        if (out.length() >= budget) return;
        int left = budget - out.length();
        out.append(text, 0, Math.min(left, text.length()));
    }

    private static Long requireUser(Long userId) {
        if (userId == null) throw new MemoryDocumentException(401, LangText.of("请先登录", "Please sign in first"));
        return userId;
    }

    private static Long parseLong(String value) {
        try { return Long.valueOf(value); } catch (Exception e) { return null; }
    }

    private static String nullToEmpty(String value) { return value == null ? "" : value; }
    private static <T> T required(T value) { return Objects.requireNonNull(value); }
    private static MemoryDocumentException bad(String message) { return new MemoryDocumentException(400, message); }
    private static MemoryDocumentException denied(String message) { return new MemoryDocumentException(403, message); }
    private static MemoryDocumentException conflict(String message) { return new MemoryDocumentException(409, message); }
    private record LocalAccess(MemoryDocumentSpace space, boolean writable, boolean ownerless) {}
    private record OrganizationIndex(MemorySpaceView space, MemoryFileView file) {}
}
