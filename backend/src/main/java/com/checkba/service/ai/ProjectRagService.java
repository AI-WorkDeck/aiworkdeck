// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import com.checkba.storage.ProjectStorageResolver;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import dev.langchain4j.data.document.loader.FileSystemDocumentLoader;
import dev.langchain4j.data.document.parser.apache.tika.ApacheTikaDocumentParser;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * RAG Service responsible for building knowledge base from project files.
 * Supports universal file formats via Apache Tika.
 */
@Service
@RequiredArgsConstructor
public class ProjectRagService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProjectRagService.class);

    private final ProjectStorageResolver storageResolver;
    private final EmbeddingModel embeddingModel;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileAccessService fileAccess;

    void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    /** Files the lawyer keeps from the AI (dev-board#2801). */
    private java.util.function.Predicate<Path> aiBlocked(String projectId) {
        return fileAccess == null ? p -> false : fileAccess.aiBlockedOnDisk(Long.parseLong(projectId), storageResolver);
    }

    /** Checked again on every question: the mark may have been set after the index was built. */
    private ContentRetriever withoutBlocked(String projectId, ContentRetriever index) {
        return query -> {
            var blocked = aiBlocked(projectId);
            return index.retrieve(query).stream().filter(hit -> {
                String dir = hit.textSegment().metadata().getString(Document.ABSOLUTE_DIRECTORY_PATH);
                String name = hit.textSegment().metadata().getString(Document.FILE_NAME);
                return dir == null || name == null || !blocked.test(Path.of(dir, name));
            }).collect(Collectors.toList());
        };
    }

    // 有界 LRU（access-order）：每个 retriever 持有整个项目的向量库，无界缓存会随项目数持续增长占堆。
    // 超过上限时淘汰最久未访问的项目（下次访问按需重建）。
    private static final int MAX_CACHED_PROJECTS = 32;
    private final Map<String, ContentRetriever> retrieverCache = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<String, ContentRetriever>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ContentRetriever> eldest) {
                    return size() > MAX_CACHED_PROJECTS;
                }
            });

    // 按项目条带化的构建锁：buildRetriever 含磁盘扫描 + Tika + HTTP embedding 的重 I/O，
    // 不能在 retrieverCache 的全局同步锁内执行（会把所有项目的 RAG 查询和 remove 一起卡住）
    private final Object[] projectLocks = createProjectLocks();

    private static Object[] createProjectLocks() {
        Object[] locks = new Object[64];
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();
        return locks;
    }

    private Object projectLock(String projectId) {
        return projectLocks[Math.floorMod(Objects.hashCode(projectId), projectLocks.length)];
    }

    public ContentRetriever getRetrieverForProject(String projectId) {
        ContentRetriever cached = retrieverCache.get(projectId);
        if (cached != null) return cached;
        synchronized (projectLock(projectId)) {
            cached = retrieverCache.get(projectId);
            if (cached != null) return cached;
            ContentRetriever built = buildRetriever(projectId);
            retrieverCache.put(projectId, built);
            // 建索引要读完整个案卷；其间案卷可能已经删掉（dev-board#3020）
            if (projectId.matches("\\d{1,18}") && storageResolver.isDeleted(Long.parseLong(projectId))) retrieverCache.remove(projectId);
            return built;
        }
    }

    /**
     * 刷新项目知识库（全量刷新）
     */
    public void refreshProjectKnowledge(String projectId) {
        retrieverCache.remove(projectId);
        log.info("项目知识库缓存已清除，下次访问时将重新构建: projectId={}", projectId);
    }

    /**
     * 增量刷新项目知识库（仅刷新指定文件）
     * 注意：由于使用InMemoryEmbeddingStore，增量刷新需要重新构建整个知识库
     * 但可以通过只扫描变化的文件来优化性能
     */
    public void refreshProjectKnowledgeIncremental(String projectId, String filePath) {
        // 简化实现：清除缓存，让下次访问时重新构建
        // 由于InMemoryEmbeddingStore的限制，真正的增量更新需要更复杂的实现
        // 这里先使用全量刷新，但记录日志以便后续优化
        log.info("增量刷新项目知识库: projectId={}, filePath={}", projectId, LogSafe.chars(filePath));
        retrieverCache.remove(projectId);
    }

    private ContentRetriever buildRetriever(String projectId) {
        log.info("Building knowledge base for project: {}", projectId);
        EmbeddingStore<TextSegment> embeddingStore = new InMemoryEmbeddingStore<>();

        DocumentParser parser = new ApacheTikaDocumentParser();
        List<Document> allDocuments = new ArrayList<>();

        // Strategy 1: Scan project directory (localRoot-aware via ProjectStorageResolver)
        Path projectDir;
        try {
            projectDir = storageResolver.projectRoot(Long.parseLong(projectId));
        } catch (NumberFormatException e) {
            log.warn("Invalid projectId for RAG: {}", projectId);
            return createEmptyRetriever(embeddingStore);
        }
        if (Files.exists(projectDir)) {
            log.info("Scanning project directory: projectId={}", projectId);
            allDocuments.addAll(scanDirectory(projectDir, parser, null, aiBlocked(projectId)));
        }

        // Strategy 2: Scan legacy directory (root) for files starting with project_{id}_
        // Disabled for performance and safety (prevent scanning entire root)
        // log.info("Scanning root directory for legacy files: {}", storageRoot);
        // allDocuments.addAll(scanDirectory(storageRoot, parser, "project_" + projectId + "_"));

        if (!allDocuments.isEmpty()) {
            // 使用更“温和”的方式逐段向量化，避免一次性向 Ollama 发送过大的 embedding 请求
            var splitter = DocumentSplitters.recursive(800, 200);
            int docCount = 0;
            int segmentCount = 0;

            for (Document document : allDocuments) {
                docCount++;
                List<TextSegment> segments = splitter.split(document);
                for (TextSegment segment : segments) {
                    try {
                        Embedding embedding = embeddingModel.embed(segment).content();
                        embeddingStore.add(embedding, segment);
                        segmentCount++;
                    } catch (Exception e) {
                        log.warn("Failed to embed segment for project {}: {}", projectId, LogSafe.why(e));
                    }
                }
            }

            log.info("Ingested {} documents ({} segments) for project {}", docCount, segmentCount, projectId);
        } else {
            log.info("No documents found for project {}", projectId);
        }

        return withoutBlocked(projectId, EmbeddingStoreContentRetriever.builder()
                .embeddingStore(embeddingStore)
                .embeddingModel(embeddingModel)
                .maxResults(5)
                .minScore(0.5)
                .build());
    }

    private List<Document> scanDirectory(Path dir, DocumentParser parser, String filenamePrefix,
                                         java.util.function.Predicate<Path> aiBlocked) {
        try (Stream<Path> paths = Files.walk(dir)) {
            return paths
                .filter(Files::isRegularFile)
                .filter(path -> {
                    // Avoid scanning hidden files or temporary files. .awd/tree.json itself
                    // doesn't start with a dot, but its parent directory .awd/ does — a
                    // filename-only check misses it, so walk every path segment relative to
                    // the scan root (律师不可见的内部清单不能被 RAG 索引到).
                    Path rel = dir.relativize(path);
                    for (Path segment : rel) {
                        if (segment.toString().startsWith(".")) return false;
                    }
                    // Office 锁文件与保存中的临时文件
                    if (path.getFileName().toString().startsWith("~$")) return false;
                    // dev-board#2084: 项目根下的 AI 助手文件夹（计划/任务清单）不进检索上下文。
                    if (rel.getNameCount() > 1
                            && com.checkba.service.AiAssistantFiles.FOLDER_NAME.equals(rel.getName(0).toString())) {
                        return false;
                    }

                    if (aiBlocked.test(path)) return false;

                    // If prefix is specified, filter by it
                    if (filenamePrefix != null) {
                        return path.getFileName().toString().startsWith(filenamePrefix);
                    }
                    return true;
                })
                .map(path -> {
                    try {
                        log.debug("Loading document: {}", LogSafe.chars(path));
                        return FileSystemDocumentLoader.loadDocument(path, parser);
                    } catch (Exception e) {
                        log.warn("Failed to load document: {}", LogSafe.chars(path), LogSafe.trace(e));
                        return null;
                    }
                })
                .filter(doc -> doc != null)
                .collect(Collectors.toList());
        } catch (IOException e) {
            log.error("Error scanning directory: {}", LogSafe.chars(dir), LogSafe.trace(e));
            return new ArrayList<>();
        }
    }

    private ContentRetriever createEmptyRetriever(EmbeddingStore<TextSegment> store) {
        return EmbeddingStoreContentRetriever.builder()
                .embeddingStore(store)
                .embeddingModel(embeddingModel)
                .build();
    }

}
