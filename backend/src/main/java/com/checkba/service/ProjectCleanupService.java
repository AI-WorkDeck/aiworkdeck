// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.brand.BrandConfig;
import com.checkba.model.entity.ProjectCleanup;
import com.checkba.repository.ProjectCleanupRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ai.DocumentCheckpointService;
import com.checkba.service.ai.EditLedgerFiles;
import com.checkba.service.ai.ProjectRagService;
import com.checkba.service.mobile.DocumentMirrorWriter;
import com.checkba.service.mobile.MobileDirectoryPurgeMarkers;
import com.checkba.service.ocr.OcrExportService;
import com.checkba.service.plugin.PluginCaseFiles;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.memory.MemoryRealm;
import com.checkba.version.memory.MemoryRepoService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.logical.Not;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * 案卷删掉之后，库外的内容和晚到的行（dev-board#3020）。
 *
 * <p>不能退回的动作全部在删除事务提交之后做，中途出错时案卷和历史版本都还在。要清什么和删除一起提交进
 * {@code project_cleanup}：提交后立刻清一遍，之后每分钟再清一遍，满 {@link #WATCH} 且一样不剩才划掉。
 * 所以没删成的、进程中断的、删除时还在写的，都会被接着清。
 *
 * <p>用户自己的文件夹（localRoot）从不进这里。
 */
@Service
@RequiredArgsConstructor
public class ProjectCleanupService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProjectCleanupService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 删除前已经开始的写入（长一点的回答、解析）最晚在这段时间里落完。 */
    static final Duration WATCH = Duration.ofMinutes(10);
    private static final int BATCH = 500;

    /**
     * 只记父行编号、没有项目编号的表。父行随案卷删掉以后就认不出它们了，所以编号在删之前记下。
     * 父行保留的（ExtractionRun）不用列：{@code ProjectService.deleteRows} 按父行就找得到。
     */
    private enum Parent {
        MESSAGE("select m.id from ProjectAiMessage m where m.projectId = :pid", false, "ProjectAiMessageAttachment.messageId"),
        FILE("select f.id from ProjectFile f where f.projectId = :pid", false, "ProjectFileTextCache.fileId", "FileVariable.fileId", "FileTag.fileId"),
        TAG("select t.id from Tag t where t.projectId = :pid", false, "FileTag.tagId"),
        REVIEW("select r.id from ProjectFileReview r where r.projectId = :pid", false, "ProjectFileReviewComment.reviewId"),
        PLUGIN_DOC("select d.id from PluginDoc d where d.projectId = :pid", true, "PluginDocEntry.docId"),
        ASSIGNMENT("select a.id from AssistantAssignment a where a.projectId = :pid", false, "AssistantAssignmentSeenFile.assignmentId"),
        EVIDENCE("select l.id from EvidenceLink l where l.projectId = :pid", false, "EvidenceLinkTarget.linkId"),
        TASK("select t.id from ProjectTask t where t.projectId = :pid", false, "ProjectTaskFile.taskId"),
        DD_ITEM("select i.id from DdItem i where i.ddRequestId in (select r.id from DdRequest r where r.projectId = :pid)", false, "DdComment.ddItemId"),
        DD_REQUEST("select r.id from DdRequest r where r.projectId = :pid", false, "DdItem.ddRequestId"),
        MEMORY_SPACE("select s.id from MemoryDocumentSpace s where s.scope = 'project' and s.ownerKey = cast(:pid as string)", true, "MemoryDocument.spaceId"),
        CLIENT_AGENT("select a.id from ClientAgent a where a.projectId = :pid", false, "ClientAgentDoc.agentId"),
        // 别的案卷里也有消息的会话还有人用
        CONVERSATION("select distinct x.conversationId from ProjectAiMessage x where x.projectId = :pid and x.conversationId is not null "
                + "and not exists (select o.id from ProjectAiMessage o where o.conversationId = x.conversationId and o.projectId <> :pid)", true,
                "AgentTodoList.conversationId", "ChatSuggestion.conversationId", "ConversationSummary.conversationId",
                "ConversationFileChange.conversationId", "AgentRunRecord.conversationId"),
        RUN_CONVERSATION("select distinct x.conversationId from AgentRunRecord x where x.projectId = :pid and x.conversationId is not null "
                + "and not exists (select o.id from ProjectAiMessage o where o.conversationId = x.conversationId and o.projectId <> :pid)", true,
                "AgentTodoList.conversationId", "ChatSuggestion.conversationId", "ConversationSummary.conversationId",
                "ConversationFileChange.conversationId", "AgentRunRecord.conversationId");

        final String ids;
        final boolean text;
        final List<String> children;

        Parent(String ids, boolean text, String... children) {
            this.ids = ids;
            this.text = text;
            this.children = List.of(children);
        }
    }

    /**
     * @param ownFiles      删 {@code projects/<编号>}；用户自己的文件夹与它重叠时为 false
     * @param ownsHistory   版本库目录确实是这个案卷的（dev-board#2204）
     * @param directoryMark 通知云端把这个案卷从账号目录里去掉
     * @param quiet         注销授权的清理：不算普通删除，不通知本地监听
     * @param keys          案卷目录之外的存储对象
     */
    record Leftovers(boolean ownFiles, boolean ownsHistory, boolean directoryMark, boolean quiet, List<String> keys,
                     Map<Parent, List<String>> ids) {
        Set<String> conversations() {
            Set<String> all = new HashSet<>(ids.getOrDefault(Parent.CONVERSATION, List.of()));
            all.addAll(ids.getOrDefault(Parent.RUN_CONVERSATION, List.of()));
            return all;
        }
    }

    private final ProjectStorageResolver storage;
    private final ProjectRepoService repos;
    private final MemoryRepoService memory;
    private final ProjectCleanupRepository records;
    private final ProjectRepository projects;
    private final ProjectWriteGate gate;
    private final ApplicationEventPublisher events;
    private final PlatformTransactionManager transactions;
    // 这些都间接依赖 ProjectService，用到时再取。
    private final ObjectProvider<ProjectService> projectService;
    private final ObjectProvider<StorageServiceFactory> storages;
    private final ObjectProvider<EditLedgerFiles> editLedger;
    private final ObjectProvider<DocumentCheckpointService> checkpoints;
    private final ObjectProvider<ProjectRagService> rag;
    private final ObjectProvider<MobileDirectoryPurgeMarkers> directoryMarkers;
    private final ObjectProvider<OcrExportService> recognized;
    @Autowired
    @Qualifier("memoryEmbeddingStore")
    private ObjectProvider<EmbeddingStore<TextSegment>> vectors;
    @PersistenceContext
    private EntityManager entityManager;

    private final Map<Long, Leftovers> inDeletion = new ConcurrentHashMap<>();
    /** 已经通知过云端的，不再重写标记：对方清完会把标记删掉。 */
    private final Set<String> notified = ConcurrentHashMap.newKeySet();
    private final Map<Long, Integer> failures = new ConcurrentHashMap<>();

    /** 拿到案卷行锁之后、删任何东西之前：挡住别的写入，直到这个事务结束。 */
    public void begin(long id) {
        gate.begin(id);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                Leftovers left = inDeletion.remove(id);
                if (status != STATUS_COMMITTED) {
                    gate.end(id, false);
                    return;
                }
                gone(id);
                if (left == null) return;
                if (!left.quiet()) {
                    try {
                        events.publishEvent(new ProjectService.ProjectDeletedEvent(id));
                    } catch (RuntimeException e) {
                        log.warn("项目已删除，通知本地监听失败: project={} ({})", id, e.toString());
                    }
                }
                wipe(id, left);
                deleteKeys(id, left.keys());
            }
        });
    }

    /** 在删除事务里、删行之前登记，和删除一起提交或一起作罢。 */
    public void register(long id, boolean ownFiles, boolean ownsHistory, boolean directoryMark, boolean quiet, List<String> keys) {
        Map<Parent, List<String>> ids = new LinkedHashMap<>();
        for (Parent parent : Parent.values()) {
            List<String> found = entityManager.createQuery(parent.ids, Object.class).setParameter("pid", id).getResultList()
                    .stream().map(String::valueOf).toList();
            if (!found.isEmpty()) ids.put(parent, found);
        }
        Leftovers left = new Leftovers(ownFiles, ownsHistory, directoryMark, quiet, keys, ids);
        ProjectCleanup row = new ProjectCleanup();
        row.setProjectId(id);
        try {
            row.setPayload(JSON.writeValueAsString(left));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        row.setCreatedAt(LocalDateTime.now());
        entityManager.merge(row);
        inDeletion.put(id, left);
    }

    /** 主目录、版本库和记忆库之外还存着案卷内容的目录；要在 {@link #register} 之后取。 */
    List<Path> otherDirectories(long id) {
        Leftovers left = inDeletion.get(id);
        List<Path> all = new ArrayList<>();
        all.add(storage.globalRoot().resolve("retained-originals").resolve(Long.toString(id)));
        all.add(storage.globalRoot().resolve(DocumentMirrorWriter.KEPT_ROOT).resolve(Long.toString(id)));
        if (left != null) for (String conversation : left.conversations()) addCheckpoints(all, conversation);
        try {
            all.addAll(PluginCaseFiles.of(BrandConfig.get().dataDir(), id));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return all;
    }

    /** 每分钟把登记过的再清一遍；启动后也从这里接着清。 */
    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    public synchronized void sweep() {
        for (ProjectCleanup row : records.findAll()) {
            long id = row.getProjectId();
            try {
                if (projects.existsById(id)) {
                    log.warn("登记为已删除的案卷还在，什么都不清: project={}", id);
                    records.deleteById(id);
                    continue;
                }
                gone(id);
                Leftovers left = JSON.readValue(row.getPayload(), Leftovers.class);
                boolean done = wipe(id, withoutMovedConversations(id, left)) & deleteKeys(id, left.keys());
                new TransactionTemplate(transactions).executeWithoutResult(status -> deleteLateRows(id, left));
                if (!done) {
                    failed(id, null);
                } else {
                    failures.remove(id);
                    if (row.getCreatedAt().isBefore(LocalDateTime.now().minus(WATCH))) records.deleteById(id);
                }
            } catch (IOException | RuntimeException e) {
                failed(id, e);
            }
        }
    }

    /** 识别过的扫描件文字：每天再核一遍，案卷已经不在的删掉（登记划掉以后才写完的也在这里），认不出案卷的旧结果 30 天没用过也删。 */
    @Scheduled(initialDelay = 300_000, fixedDelay = 86_400_000)
    public void sweepRecognizedText() {
        try {
            OcrExportService service = recognized.getIfAvailable();
            if (service != null) service.dropUnusedResults(projects::existsById);
        } catch (IOException | RuntimeException e) {
            log.warn("识别结果没清完，明天再试: {}", e.toString());
        }
    }

    /** 每分钟都会再试，日志按 1、2、4、8…次记。 */
    private void failed(long id, Exception why) {
        int times = failures.merge(id, 1, Integer::sum);
        if (Integer.bitCount(times) == 1) log.warn("已删除的案卷还有内容没清掉，会再试: project={}, attempts={}", id, times, why);
    }

    private void gone(long id) {
        gate.end(id, true);
        storage.markDeleted(id);
    }

    private void deleteLateRows(long id, Leftovers left) {
        projectService.getObject().deleteRows(id);
        left.ids().forEach((parent, ids) -> {
            List<Object> values = new ArrayList<>(ids);
            if (parent == Parent.CONVERSATION || parent == Parent.RUN_CONVERSATION) {
                values.removeIf(conversation -> usedElsewhere(id, conversation));
            } else if (!parent.text) {
                values.replaceAll(value -> Long.valueOf((String) value));
            }
            for (int from = 0; from < values.size(); from += BATCH) {
                List<Object> some = values.subList(from, Math.min(values.size(), from + BATCH));
                for (String child : parent.children) {
                    String[] entityAndField = child.split("\\.");
                    entityManager.createQuery("delete from " + entityAndField[0] + " e where e." + entityAndField[1] + " in (:ids)")
                            .setParameter("ids", some).executeUpdate();
                }
            }
        });
    }

    /** 登记之后又在别处有了消息的会话。晚到的消息还记在被删案卷名下，不算。 */
    private boolean usedElsewhere(long id, Object conversation) {
        return entityManager.createQuery("select count(m) from ProjectAiMessage m where m.conversationId = :c "
                        + "and (m.projectId is null or m.projectId <> :pid)", Long.class)
                .setParameter("c", conversation).setParameter("pid", id).getSingleResult() > 0;
    }

    /** 检查点和编辑记录按会话存，会话去了别处就留给它。 */
    private Leftovers withoutMovedConversations(long id, Leftovers left) {
        Map<Parent, List<String>> ids = new LinkedHashMap<>(left.ids());
        for (Parent parent : List.of(Parent.CONVERSATION, Parent.RUN_CONVERSATION))
            ids.computeIfPresent(parent, (key, all) -> all.stream().filter(one -> !usedElsewhere(id, one)).toList());
        return new Leftovers(left.ownFiles(), left.ownsHistory(), left.directoryMark(), left.quiet(), left.keys(), ids);
    }

    // ---- 库外的内容。提交后的回调里也跑，所以这里一律不碰数据库；那一次的会话名单刚在同一个事务里核过。 ----

    private interface Step { void run() throws IOException; }

    private boolean wipe(long id, Leftovers left) {
        Path root = storage.globalRoot();
        String number = Long.toString(id);
        boolean done = true;
        if (left.ownFiles()) done &= step(id, "files", () -> deleteTree(root.resolve("projects").resolve(number)));
        for (Path dir : List.of(root.resolve(DocumentMirrorWriter.KEPT_ROOT).resolve(number), root.resolve("retained-originals").resolve(number)))
            done &= step(id, "originals", () -> deleteTree(dir));
        done &= step(id, "plugin files", () -> { for (Path dir : PluginCaseFiles.of(BrandConfig.get().dataDir(), id)) deleteTree(dir); });
        if (left.ownsHistory()) {
            done &= step(id, "history", () -> deleteTree(repos.gitDir(id)));
            done &= step(id, "versions", () -> {
                boolean first = !notified.contains("versions-" + id);
                if (!first && !Files.exists(repos.objects().projectRoot(id), LinkOption.NOFOLLOW_LINKS)) return;
                repos.objects().deleteProject(id);
                notified.add("versions-" + id);
            });
        }
        String memoryKey = MemoryRealm.project(id).repoKey();
        done &= step(id, "memory", () -> { deleteTree(memory.gitDir(memoryKey)); deleteTree(memory.workTree(memoryKey)); });
        for (String conversation : left.conversations()) {
            List<Path> dirs = new ArrayList<>();
            addCheckpoints(dirs, conversation);
            done &= step(id, "checkpoints", () -> { for (Path dir : dirs) deleteTree(dir); });
            done &= step(id, "checkpoints", () -> checkpoints.ifAvailable(service -> service.forget(conversation)));
            done &= step(id, "edit records", () -> {
                EditLedgerFiles files = editLedger.getIfAvailable();
                if (files != null) files.deleteConversationOrFail(conversation);
            });
        }
        done &= step(id, "recognized text", () -> {
            OcrExportService service = recognized.getIfAvailable();
            if (service != null) service.forgetProject(id);
        });
        done &= step(id, "vectors", () -> vectors.ifAvailable(store -> store.removeAll(vectorsOf(id))));
        done &= step(id, "search cache", () -> rag.ifAvailable(service -> service.refreshProjectKnowledge(number)));
        if (left.directoryMark() && !notified.contains("directory-" + id)) {
            done &= step(id, "account directory", () -> {
                MobileDirectoryPurgeMarkers markers = directoryMarkers.getIfAvailable();
                if (markers != null) markers.mark(id);
                notified.add("directory-" + id);
            });
        }
        return done;
    }

    /** 对本人所有案件生效的记忆（scope=user）留着。不要写成 isNotEqualTo：pgvector 0.36 生成的 or 没有括号，会删掉所有案卷的。 */
    static Filter vectorsOf(long id) {
        return metadataKey("projectId").isEqualTo(Long.toString(id)).and(new Not(metadataKey("scope").isEqualTo("user")));
    }

    private boolean deleteKeys(long id, List<String> keys) {
        boolean done = true;
        for (String key : keys) done &= step(id, "stored object", () -> storages.getObject().getStorageService().delete(key));
        return done;
    }

    private boolean step(long id, String what, Step step) {
        try {
            step.run();
            return true;
        } catch (IOException | RuntimeException e) {
            log.debug("清理已删除的案卷未完成: project={}, {}: {}", id, what, e.toString());
            return false;
        }
    }

    /** 会话编号来自客户端：只认正好在 checkpoints 下一层的目录。 */
    private void addCheckpoints(List<Path> all, String conversation) {
        Path parent = storage.globalRoot().resolve("checkpoints").normalize();
        try {
            Path dir = parent.resolve(conversation).normalize();
            if (parent.equals(dir.getParent())) all.add(dir);
        } catch (java.nio.file.InvalidPathException e) {
            log.debug("会话编号不能作目录名，没有检查点: {}", e.toString());
        }
    }

    /** 不跟随软链接。删的同时还有人往里写时再来几遍；还不行就留给下一次清扫。 */
    static void deleteTree(Path root) throws IOException {
        for (int attempt = 1; Files.exists(root, LinkOption.NOFOLLOW_LINKS); attempt++) {
            try (var walk = Files.walk(root)) {
                for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            } catch (IOException | UncheckedIOException e) {
                if (attempt >= 5) throw e;
            }
        }
    }
}
