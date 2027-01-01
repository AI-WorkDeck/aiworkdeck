// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 记忆管理器
 * 统一管理三层记忆的读写操作
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class MemoryManager {

    /** 检索排序的时间衰减半衰期（天）：未被检索命中的记忆每过 30 天权重减半（受保护记忆不衰减） */
    private static final double DECAY_HALF_LIFE_DAYS = 30.0;

    /** 语义去重的余弦相似度阈值：cos >= 0.95 视为重复 */
    private static final double DEDUP_COSINE_THRESHOLD = 0.95;

    // ---- 拟人化检索排序参数 ----
    // 人的记忆不是纯时间序：重要的事、反复想起的事记得更牢，偶尔还会随机想起冷门片段。

    /** 隐含重要性：受保护记忆（法律关键信息）的显著性加成，类似"闪光灯记忆"不易遗忘 */
    private static final double PROTECTED_SIGNIFICANCE_BOOST = 0.15;

    /** 隐含重要性：按记忆类型的显著性加成（决策/结论比普通事实更"刻骨铭心"） */
    private static final Map<String, Double> TYPE_SIGNIFICANCE_BOOST = Map.of(
            MemoryEntry.MemoryType.DECISION, 0.10,
            MemoryEntry.MemoryType.CONCLUSION, 0.08,
            MemoryEntry.MemoryType.REFERENCE, 0.05,
            MemoryEntry.MemoryType.PREFERENCE, 0.03);

    /** 随机抖动幅度：检索分数乘以 [1-ratio, 1+ratio] 的随机因子，模拟回忆的不确定性 */
    private static final double JITTER_RATIO = 0.05;

    /** "偶然想起"概率：以小概率用候选池中的冷门记忆替换末位结果（不知道哪条旧记忆什么时候有用） */
    private static final double SERENDIPITY_PROBABILITY = 0.1;

    /** 随机源（测试可注入固定行为） */
    private Random random = new Random();

    void setRandom(Random random) {
        this.random = random;
    }

    private final MemoryEntryRepository memoryEntryRepository;
    private final ConversationSummaryRepository conversationSummaryRepository;
    private final ProjectMemoryRepository projectMemoryRepository;
    private final UserMemoryRepository userMemoryRepository;
    
    @Qualifier("memoryEmbeddingStore")
    private final EmbeddingStore<TextSegment> memoryEmbeddingStore;

    /** 手工 new 的既有单测不接文档层；生产由 Spring 接入统一 Markdown 真源。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.memory.document.MemoryDocumentService memoryDocumentService;
    
    private final EmbeddingModel embeddingModel;

    /** 用户的「今天」（dev-board#2588）：账本开头那句「今天是…」进提示，不能取服务器时区。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.service.UserClock userClock = new com.checkba.service.UserClock(false, "cn");

    /**
     * After an embedding call fails (default install: no local Ollama on :11434), skip embeddings
     * until this time and use keyword search, instead of paying three refused connections and a
     * warning on every memory save and search (patrol 20261203-0650).
     */
    private volatile long embeddingsOffUntil;
    static final long EMBEDDING_BACKOFF_MS = 10 * 60 * 1000L;

    /** The embedding for {@code text}, or null while embeddings are off after a recent failure. */
    private Embedding embedOrNull(String text) {
        if (System.currentTimeMillis() < embeddingsOffUntil) return null;
        try {
            return embeddingModel.embed(text).content();
        } catch (RuntimeException e) {
            embeddingsOffUntil = System.currentTimeMillis() + EMBEDDING_BACKOFF_MS;
            log.warn("Embedding model unavailable ({}); memory uses keyword search for the next {} min",
                    LogSafe.why(e), EMBEDDING_BACKOFF_MS / 60_000);
            return null;
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileAccessService fileAccess;

    public void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    /** Memories taken from a file the AI may not read stay stored but are not handed out (dev-board#2801). */
    private List<MemoryEntry> withoutBlockedSources(Long projectId, List<MemoryEntry> entries) {
        if (entries == null || entries.stream().noneMatch(e -> e.getSourceFileId() != null)) return entries;
        if (fileAccess == null) {
            return entries.stream().filter(e -> e.getSourceFileId() == null).toList();
        }
        Set<Long> blocked = fileAccess.aiBlockedFiles(projectId).stream()
                .map(com.checkba.model.entity.ProjectFile::getId).collect(Collectors.toSet());
        return entries.stream().filter(e -> !blocked.contains(e.getSourceFileId())).toList();
    }

    /** 手工 new 的既有单测没有事务管理器；生产由 Spring 注入。 */
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    /**
     * 在独立事务里执行并在返回前提交。调用方必须已持有对应的进程内锁：
     * 锁若在 @Transactional 代理提交之前释放，后到的线程读不到未提交的行，仍会重复 INSERT。
     */
    private <T> T inNewTx(java.util.function.Supplier<T> body) {
        if (transactionManager == null) return body.get();
        org.springframework.transaction.support.TransactionTemplate tx =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx.execute(status -> body.get());
    }

    // ==================== 记忆条目操作 ====================

    /**
     * 保存记忆条目（统一接入三级记忆归口、幂等防噪与 L2/L3 核心画像自动聚合）。
     */
    @Transactional
    public MemoryEntry saveMemory(MemoryEntry entry) {
        log.info("Saving memory: projectId={}, type={}, key={}, protected={}, scope={}",
                entry.getProjectId(), entry.getMemoryType(), LogSafe.chars(entry.getMemoryKey()),
                entry.getIsProtected(), entry.getScope());

        MemoryEntry target = resolveIdempotentOrUpsertTarget(entry);
        MemoryEntry saved = memoryEntryRepository.save(target);
        MemoryEntry effective = saved != null ? saved : target;

        // 同时创建向量嵌入用于语义检索
        try {
            String textToEmbed = buildEmbeddingText(effective);
            Embedding embedding = embedOrNull(textToEmbed);
            if (embedding != null) {
                TextSegment segment = TextSegment.from(textToEmbed);
                if (effective.getId() != null) {
                    segment.metadata().put("memoryId", effective.getId().toString());
                }
                segment.metadata().put("projectId", String.valueOf(effective.getProjectId()));
                segment.metadata().put("memoryType", effective.getMemoryType());
                if (effective.getScope() != null) {
                    segment.metadata().put("scope", effective.getScope());
                }

                memoryEmbeddingStore.add(embedding, segment);
                log.debug("Memory embedding created for id={}", effective.getId());
            }
        } catch (Exception e) {
            log.warn("Failed to create embedding for memory id={}: {}",
                    effective.getId(), LogSafe.why(e));
        }

        // L3 用户偏好与 L2 项目核心信息卡自动联动聚合
        syncTieredCoreMemory(effective);

        if (memoryDocumentService != null && saved != null) {
            memoryDocumentService.migrateLegacyEntry(saved);
        }

        return saved;
    }

    /**
     * 这个用户已有的、同一标题的个人记忆（scope=user）；与 {@link #saveMemory} 原位覆写认的是同一条。
     * save_memory 再存一次已有的个人记忆时据此判断（dev-board#2669）。
     */
    public Optional<MemoryEntry> findPersonalEntry(Long userId, String key) {
        String wanted = normalizeTitle(key);
        if (userId == null || wanted.isEmpty()) return Optional.empty();
        List<MemoryEntry> existingUserEntries = memoryEntryRepository.findAllPersonalByUserId(userId);
        if (existingUserEntries == null) return Optional.empty();
        for (MemoryEntry existing : existingUserEntries) {
            if (existing == null || isIndexDocumentEntry(existing) || existing.getMemoryKey() == null) continue;
            if (wanted.equals(normalizeTitle(existing.getMemoryKey()))) return Optional.of(existing);
        }
        return Optional.empty();
    }

    /**
     * 记忆标题比对用：去掉首尾空白（含全角空格、不换行空格），NFKC 归一全半角，再统一小写。
     * 两边都走这一个方法，同一标题多一个全角空格、括号全半角不同或大小写不同都算同一条。
     */
    public static String normalizeTitle(String title) {
        if (title == null) return "";
        String folded = java.text.Normalizer.normalize(stripSpaces(title), java.text.Normalizer.Form.NFKC);
        return stripSpaces(folded).toLowerCase(java.util.Locale.ROOT);
    }

    private static String stripSpaces(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isSpace(s.charAt(start))) start++;
        while (end > start && isSpace(s.charAt(end - 1))) end--;
        return s.substring(start, end);
    }

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    /**
     * 幂等防噪与 L3 同键覆写：
     * <ul>
     *   <li>L3 用户级记忆（{@code scope=user}）：同一 {@code userId + memoryKey} 更新时原位覆写，
     *       避免同一偏好在跨项目画像与 {@code remember.md} 索引中累积陈旧重复项；</li>
     *   <li>L2/L1 项目与会话记忆（{@code scope=project/file/conversation}）：
     *       若 {@code memoryKey + memoryValue} 完全相同则复用既有记录并刷新访问计数（防重复噪音）；
     *       若 {@code memoryKey} 相同但 {@code memoryValue} 发生变化，仍新增记录以保留证据账本的时序演进与
     *       {@link #findSupersededInfo} 更新信号。</li>
     * </ul>
     */
    private MemoryEntry resolveIdempotentOrUpsertTarget(MemoryEntry entry) {
        if (entry == null || entry.getId() != null
                || (entry.getUid() != null && !entry.getUid().isBlank())
                || entry.getMemoryKey() == null || entry.getMemoryKey().isBlank()) {
            return entry;
        }
        String key = entry.getMemoryKey().trim();
        String incomingValue = cleanMemoryValue(entry.getMemoryValue());
        try {
            if (MemoryEntry.MemoryScope.USER.equals(entry.getScope()) && entry.getUserId() != null) {
                Optional<MemoryEntry> same = findPersonalEntry(entry.getUserId(), key);
                if (same.isPresent()) {
                    MemoryEntry existing = same.get();
                    existing.setMemoryValue(entry.getMemoryValue());
                    if (entry.getMemoryType() != null) {
                        existing.setMemoryType(entry.getMemoryType());
                    }
                    if (Boolean.TRUE.equals(entry.getIsProtected())) {
                        existing.setIsProtected(true);
                    }
                    if (entry.getImportanceScore() != null) {
                        existing.setImportanceScore(Math.max(
                                existing.getImportanceScore() != null ? existing.getImportanceScore() : 0.7,
                                entry.getImportanceScore()));
                    }
                    existing.setLastAccessedAt(LocalDateTime.now());
                    existing.setAccessCount((existing.getAccessCount() == null ? 0 : existing.getAccessCount()) + 1);
                    return existing;
                }
            } else if (entry.getProjectId() != null
                    && (isProjectScope(entry.getScope()) || MemoryEntry.MemoryScope.CONVERSATION.equals(entry.getScope()))) {
                List<MemoryEntry> sameKeyEntries = isProjectScope(entry.getScope())
                        ? memoryEntryRepository.findByProjectIdAndMemoryKeyIn(entry.getProjectId(), List.of(key))
                        : retrieveConversationMemories(entry.getProjectId(), entry.getConversationId()).stream()
                                .filter(e -> e.getMemoryKey() != null && key.equals(e.getMemoryKey().trim())).toList();
                if (sameKeyEntries != null) {
                    String targetScope = normalizeScope(entry.getScope());
                    for (MemoryEntry existing : sameKeyEntries) {
                        if (existing == null || isIndexDocumentEntry(existing)) {
                            continue;
                        }
                        if (Objects.equals(targetScope, normalizeScope(existing.getScope()))
                                && Objects.equals(entry.getSourceFileId(), existing.getSourceFileId())
                                && Objects.equals(incomingValue, cleanMemoryValue(existing.getMemoryValue()))) {
                            if (Boolean.TRUE.equals(entry.getIsProtected())) {
                                existing.setIsProtected(true);
                            }
                            if (entry.getImportanceScore() != null) {
                                existing.setImportanceScore(Math.max(
                                        existing.getImportanceScore() != null ? existing.getImportanceScore() : 0.7,
                                        entry.getImportanceScore()));
                            }
                            existing.setLastAccessedAt(LocalDateTime.now());
                            existing.setAccessCount((existing.getAccessCount() == null ? 0 : existing.getAccessCount()) + 1);
                            return existing;
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Idempotent memory lookup skipped: {}", LogSafe.why(e));
        }
        return entry;
    }

    /**
     * 将单条结构化记忆联动沉淀至 L3（{@link UserMemory}）或 L2（{@link ProjectMemory}）核心画像。
     */
    private void syncTieredCoreMemory(MemoryEntry entry) {
        if (entry == null || entry.getMemoryKey() == null || entry.getMemoryKey().isBlank()
                || isIndexDocumentEntry(entry)) {
            return;
        }
        String key = entry.getMemoryKey().trim();
        String value = cleanMemoryValue(entry.getMemoryValue());
        if (value.isBlank()) {
            return;
        }
        try {
            if (MemoryEntry.MemoryScope.USER.equals(entry.getScope()) && entry.getUserId() != null) {
                if (userMemoryRepository != null) {
                    updateUserPreference(entry.getUserId(), key, value);
                }
            } else if (MemoryEntry.MemoryScope.PROJECT.equals(normalizeScope(entry.getScope()))
                    && entry.getProjectId() != null && projectMemoryRepository != null) {
                consolidateIntoProjectMemory(entry.getProjectId(), entry.getMemoryType(), key, value);
            }
        } catch (Exception e) {
            log.warn("Failed to sync tiered core memory for key={}: {}", LogSafe.chars(key), LogSafe.why(e));
        }
    }

    private void consolidateIntoProjectMemory(Long projectId, String memoryType, String key, String value) {
        synchronized (projectMemorySaveLock) {
            inNewTx(() -> {
                consolidateIntoProjectMemoryTx(projectId, memoryType, key, value);
                return null;
            });
        }
    }

    private void consolidateIntoProjectMemoryTx(Long projectId, String memoryType, String key, String value) {
        {
            ProjectMemory pm = projectMemoryRepository.findByProjectId(projectId)
                    .orElseGet(() -> ProjectMemory.builder().projectId(projectId).build());
            String normalizedKey = key.toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-：:]", "");
            boolean matchedScalar = true;
            switch (normalizedKey) {
                case "projectname", "项目名称", "项目名", "案件名称" -> pm.setProjectName(value);
                case "projecttype", "项目类型", "交易类型", "案件类型" -> pm.setProjectType(value);
                case "listedcompany", "上市公司", "上市公司名称" -> pm.setListedCompany(value);
                case "targetcompany", "标的公司", "目标公司", "标的企业" -> pm.setTargetCompany(value);
                case "transactionstructure", "交易结构", "交易方案" -> pm.setTransactionStructure(value);
                case "transactionamount", "交易金额", "交易对价", "标的金额" -> {
                    try {
                        String digits = value.replaceAll("[^\\d.]", "");
                        if (!digits.isBlank()) {
                            pm.setTransactionAmount(new java.math.BigDecimal(digits));
                        }
                    } catch (Exception ignored) {
                    }
                    putKeyVariable(pm, key, value);
                }
                default -> matchedScalar = false;
            }

            String type = memoryType == null ? MemoryEntry.MemoryType.FACT : memoryType.toLowerCase(Locale.ROOT);
            if (MemoryEntry.MemoryType.REFERENCE.equals(type)) {
                List<String> refs = pm.getLegalRefs() != null
                        ? new ArrayList<>(pm.getLegalRefs()) : new ArrayList<>();
                String refItem = CoreCard.ref(key, value);
                refs.remove(refItem);
                refs.add(0, refItem);
                if (refs.size() > 20) {
                    refs = new ArrayList<>(refs.subList(0, 20));
                }
                pm.setLegalRefs(refs);
            } else if (MemoryEntry.MemoryType.DECISION.equals(type) || MemoryEntry.MemoryType.CONCLUSION.equals(type)) {
                List<Map<String, String>> conclusions = pm.getCheckConclusions() != null
                        ? new ArrayList<>(pm.getCheckConclusions()) : new ArrayList<>();
                conclusions.removeIf(item -> item != null && key.equals(item.get("topic")));
                Map<String, String> item = new LinkedHashMap<>();
                item.put("topic", key);
                item.put("conclusion", value);
                item.put("type", type);
                conclusions.add(0, item);
                if (conclusions.size() > 20) {
                    conclusions = new ArrayList<>(conclusions.subList(0, 20));
                }
                pm.setCheckConclusions(conclusions);
            } else if (!matchedScalar) {
                if (key.contains("日期") || key.contains("基准日") || key.contains("交割日")
                        || key.contains("签约日") || key.contains("截止日")) {
                    Map<String, String> dates = pm.getKeyDates() != null
                            ? new LinkedHashMap<>(pm.getKeyDates()) : new LinkedHashMap<>();
                    dates.put(key, value);
                    pm.setKeyDates(dates);
                } else {
                    putKeyVariable(pm, key, value);
                }
            }
            projectMemoryRepository.save(pm);
        }
    }

    private static void putKeyVariable(ProjectMemory pm, String key, String value) {
        Map<String, String> vars = pm.getKeyVariables() != null
                ? new LinkedHashMap<>(pm.getKeyVariables()) : new LinkedHashMap<>();
        vars.remove(key);
        vars.put(key, value);
        while (vars.size() > 30) {
            String oldestKey = vars.keySet().iterator().next();
            vars.remove(oldestKey);
        }
        pm.setKeyVariables(vars);
    }

    /**
     * 判断该条目是否为 {@code remember.md} 空间索引的派生行（索引已由 {@code # Markdown 记忆索引} 单独注入，
     * 不应重复混入证据账本或用户偏好列表）。
     */
    public static boolean isIndexDocumentEntry(MemoryEntry entry) {
        if (entry == null) {
            return false;
        }
        if (entry.getMetadata() != null) {
            Object docPath = entry.getMetadata().get("documentPath");
            if ("remember.md".equals(docPath)) {
                return true;
            }
        }
        String val = entry.getMemoryValue();
        return val != null && val.contains("<!-- memory-topics:start -->");
    }

    /**
     * 剥离存量 {@code legacy-memory-entry} 或 Markdown 主题文件 YAML frontmatter 包装，还原纯净记忆正文。
     */
    public static String cleanMemoryValue(String rawValue) {
        if (rawValue == null) {
            return "";
        }
        String trimmed = rawValue.replace("\r\n", "\n").trim();
        if (!trimmed.startsWith("---\n")) {
            return trimmed;
        }
        int closingFence = trimmed.indexOf("\n---\n", 4);
        if (closingFence < 0) {
            return trimmed;
        }
        String frontmatter = trimmed.substring(4, closingFence);
        if (!frontmatter.contains("source: legacy-memory-entry")
                && !frontmatter.contains("description:")
                && !frontmatter.contains("name:")
                && !frontmatter.contains("type:")) {
            return trimmed;
        }
        String rest = trimmed.substring(closingFence + 5).trim();
        if (rest.startsWith("# ")) {
            int firstNewline = rest.indexOf('\n');
            if (firstNewline >= 0) {
                rest = rest.substring(firstNewline + 1).trim();
            }
        }
        return rest;
    }

    /**
     * 带语义去重的保存（MemCell 写入路径）。
     *
     * 写入前用向量相似度检索近重复记忆（cos >= {@value #DEDUP_COSINE_THRESHOLD} 视为重复，
     * LangChain4j 的 relevanceScore = (1 + cos) / 2，故转换后过滤）：
     * - 已有条目 importance 更高（或相等）→ 跳过写入，返回已有条目
     * - 新条目 importance 更高 → 用新内容覆盖已有条目（保留 importance 更高者）
     * - 无重复或去重检查失败 → 正常走 saveMemory
     */
    @Transactional
    public MemoryEntry saveMemoryDeduplicated(MemoryEntry entry) {
        try {
            String textToEmbed = buildEmbeddingText(entry);
            Embedding embedding = embedOrNull(textToEmbed);
            if (embedding == null) return saveMemory(entry);

            double minRelevance = (1.0 + DEDUP_COSINE_THRESHOLD) / 2.0;
            EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                    .queryEmbedding(embedding)
                    .maxResults(5)
                    .minScore(minRelevance)
                    .build();
            List<EmbeddingMatch<TextSegment>> matches = memoryEmbeddingStore.search(request).matches();

            for (EmbeddingMatch<TextSegment> match : matches) {
                String pid = match.embedded().metadata().getString("projectId");
                String indexedScope = match.embedded().metadata().getString("scope");
                if (pid == null || !pid.equals(String.valueOf(entry.getProjectId()))
                        || !Objects.equals(normalizeScope(indexedScope), normalizeScope(entry.getScope()))) {
                    continue;
                }
                String memoryIdStr = match.embedded().metadata().getString("memoryId");
                if (memoryIdStr == null) {
                    continue;
                }
                Optional<MemoryEntry> existingOpt = memoryEntryRepository.findById(Long.parseLong(memoryIdStr));
                if (existingOpt.isEmpty()) {
                    continue;
                }
                MemoryEntry existing = existingOpt.get();
                double newImportance = entry.getImportanceScore() != null ? entry.getImportanceScore() : 0.5;
                double oldImportance = existing.getImportanceScore() != null ? existing.getImportanceScore() : 0.5;

                if (newImportance > oldImportance) {
                    // 新条目更重要：以新内容覆盖旧条目
                    existing.setMemoryType(entry.getMemoryType());
                    existing.setMemoryKey(entry.getMemoryKey());
                    existing.setMemoryValue(entry.getMemoryValue());
                    existing.setImportanceScore(entry.getImportanceScore());
                    if (Boolean.TRUE.equals(entry.getIsProtected())) {
                        existing.setIsProtected(true);
                    }
                    log.info("Memory dedup: updated existing id={} with higher-importance content (score={})",
                            existing.getId(), match.score());
                    return memoryEntryRepository.save(existing);
                }

                log.info("Memory dedup: skipped near-duplicate of id={} (score={})", existing.getId(), match.score());
                return existing;
            }
        } catch (Exception e) {
            log.warn("Memory dedup check failed, falling back to plain save: {}", LogSafe.why(e));
        }
        return saveMemory(entry);
    }

    /**
     * 构建用于嵌入的文本
     */
    private String buildEmbeddingText(MemoryEntry entry) {
        StringBuilder sb = new StringBuilder();
        if (entry.getMemoryKey() != null) {
            sb.append(entry.getMemoryKey()).append(": ");
        }
        sb.append(entry.getMemoryValue());
        if (entry.getMemoryType() != null) {
            sb.append(" [").append(entry.getMemoryType()).append("]");
        }
        return sb.toString();
    }

    /**
     * 根据关键词检索记忆（排序引入时间衰减因子，命中后更新 lastAccessedAt）
     */
    public List<MemoryEntry> retrieveMemories(Long projectId, String query, String memoryType, int limit) {
        return retrieveMemories(projectId, query, memoryType, limit, null);
    }

    /**
     * conversationId：正在进行的对话，它自己的「只属于这次对话」的记忆一起参与检索与排序；
     * null 表示只找项目共用的。别的对话的一条都不会出现（dev-board#2668）。
     */
    public List<MemoryEntry> retrieveMemories(Long projectId, String query, String memoryType, int limit, String conversationId) {
        log.info("Retrieving memories: projectId={}, query={}, type={}, limit={}",
                projectId, LogSafe.chars(query), memoryType, limit);

        List<MemoryEntry> ranked = rankWithTimeDecay(
                fetchKeywordCandidates(projectId, query, memoryType, limit * 3, conversationId), limit);
        touchMemories(ranked);
        return ranked;
    }

    /**
     * 检测"已被更新"的条目（证据账本的更新信号）：
     * 同一项目内存在相同 memoryKey 且 createdAt 更晚的记录时，视为该条目已有更新版本。
     * 返回 entryId → 最新版本的创建时间；无更新版本的条目不出现在结果中。
     * 检测失败时返回已算出的部分结果，不影响主流程。
     */
    public Map<Long, LocalDateTime> findSupersededInfo(List<MemoryEntry> entries) {
        Map<Long, LocalDateTime> result = new HashMap<>();
        Map<Long, List<MemoryEntry>> byProject = entries.stream()
                .filter(e -> e.getProjectId() != null && e.getMemoryKey() != null && e.getId() != null)
                .collect(Collectors.groupingBy(MemoryEntry::getProjectId));
        for (Map.Entry<Long, List<MemoryEntry>> group : byProject.entrySet()) {
            List<String> keys = group.getValue().stream()
                    .map(MemoryEntry::getMemoryKey).distinct().collect(Collectors.toList());
            List<MemoryEntry> sameKeyEntries;
            try {
                sameKeyEntries = memoryEntryRepository.findByProjectIdAndMemoryKeyIn(group.getKey(), keys);
            } catch (Exception e) {
                log.warn("Superseded check failed for project {}: {}", group.getKey(), LogSafe.why(e));
                continue;
            }
            Map<String, LocalDateTime> latestByKey = new HashMap<>();
            for (MemoryEntry e : sameKeyEntries) {
                if (e.getCreatedAt() == null || e.getMemoryKey() == null) continue;
                latestByKey.merge(e.getMemoryKey(), e.getCreatedAt(), (a, b) -> a.isAfter(b) ? a : b);
            }
            for (MemoryEntry e : group.getValue()) {
                LocalDateTime latest = latestByKey.get(e.getMemoryKey());
                if (latest != null && e.getCreatedAt() != null && latest.isAfter(e.getCreatedAt())) {
                    result.put(e.getId(), latest);
                }
            }
        }
        return result;
    }

    /**
     * 将检索结果格式化为证据账本（含记录时间/来源/更新信号），供上下文注入与记忆工具复用。
     */
    public String formatAsEvidenceLedger(List<MemoryEntry> entries) {
        return MemoryEvidenceFormatter.format(entries, findSupersededInfo(entries), userClock.now().toLocalDate());
    }

    /**
     * 关键词候选检索（内部使用：不做衰减排序，不更新 lastAccessedAt）
     */
    private List<MemoryEntry> fetchKeywordCandidates(Long projectId, String query, String memoryType, int fetchLimit, String conversationId) {
        List<MemoryEntry> raw;
        if (query == null || query.isBlank()) {
            // 没有查询时返回最重要的记忆
            raw = memoryEntryRepository.findTopImportantMemories(projectId, PageRequest.of(0, fetchLimit));
        } else {
            // 关键词搜索
            raw = memoryEntryRepository.searchByKeywordAndType(
                    projectId, query, memoryType, PageRequest.of(0, fetchLimit));
        }
        List<MemoryEntry> own = retrieveConversationMemories(projectId, conversationId).stream()
                .filter(e -> memoryType == null || memoryType.equals(e.getMemoryType()))
                .filter(e -> query == null || query.isBlank()
                        || containsIgnoreCase(e.getMemoryKey(), query) || containsIgnoreCase(e.getMemoryValue(), query))
                .limit(fetchLimit).toList();
        return withoutBlockedSources(projectId, java.util.stream.Stream.concat(own.stream(),
                        raw == null ? java.util.stream.Stream.<MemoryEntry>empty() : raw.stream())
                .filter(e -> !isIndexDocumentEntry(e))
                .collect(Collectors.toList()));
    }

    private static boolean containsIgnoreCase(String text, String part) {
        return text != null && text.toLowerCase(java.util.Locale.ROOT).contains(part.toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * 语义检索记忆（排序引入时间衰减因子，命中后更新 lastAccessedAt）
     */
    public List<MemoryEntry> semanticSearch(Long projectId, String query, int limit) {
        List<MemoryEntry> ranked = rankWithTimeDecay(
                semanticSearchInternal(projectId, query, limit, null), limit);
        touchMemories(ranked);
        return ranked;
    }

    /**
     * 语义检索（内部使用：不做衰减排序，不更新 lastAccessedAt）
     */
    private List<MemoryEntry> semanticSearchInternal(Long projectId, String query, int limit, String conversationId) {
        log.info("Semantic search: projectId={}, query={}, limit={}", projectId, LogSafe.chars(query), limit);

        try {
            Embedding queryEmbedding = embedOrNull(query);
            if (queryEmbedding == null) return fetchKeywordCandidates(projectId, query, null, limit, conversationId);
            
            EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                    .queryEmbedding(queryEmbedding)
                    .maxResults(limit * 2)  // 多取一些以便过滤
                    .minScore(0.5)  // 最低相似度阈值
                    .build();
            
            List<EmbeddingMatch<TextSegment>> matches = memoryEmbeddingStore.search(request).matches();
            
            // 过滤出属于当前项目的记忆
            List<Long> memoryIds = matches.stream()
                    .filter(match -> {
                        String pid = match.embedded().metadata().getString("projectId");
                        String scope = match.embedded().metadata().getString("scope");
                        return pid != null && pid.equals(String.valueOf(projectId))
                                && (isProjectScope(scope) || conversationId != null && MemoryEntry.MemoryScope.CONVERSATION.equals(scope));
                    })
                    .map(match -> Long.parseLong(match.embedded().metadata().getString("memoryId")))
                    .collect(Collectors.toList());
            
            if (memoryIds.isEmpty()) {
                return Collections.emptyList();
            }
            
            return withoutBlockedSources(projectId, memoryEntryRepository.findAllById(memoryIds).stream()
                    .filter(entry -> isProjectScope(entry.getScope()) && !isIndexDocumentEntry(entry)
                            || conversationId != null && MemoryEntry.MemoryScope.CONVERSATION.equals(entry.getScope())
                                    && conversationId.equals(entry.getConversationId()))
                    .limit(limit).toList());
        } catch (Exception e) {
            log.error("Semantic search failed: {}", LogSafe.why(e), LogSafe.trace(e));
            // 降级到关键词搜索
            return fetchKeywordCandidates(projectId, query, null, limit, conversationId);
        }
    }

    private static boolean isProjectScope(String scope) {
        return scope == null || MemoryEntry.MemoryScope.PROJECT.equals(scope)
                || MemoryEntry.MemoryScope.FILE.equals(scope);
    }

    private static String normalizeScope(String scope) {
        return scope == null ? MemoryEntry.MemoryScope.PROJECT : scope;
    }

    /**
     * 获取项目的受保护记忆（法律关键信息）
     */
    public List<MemoryEntry> getProtectedMemories(Long projectId) {
        return memoryEntryRepository.findByProjectIdAndIsProtectedTrue(projectId);
    }

    // ==================== 作用域记忆操作 ====================

    /**
     * 获取用户级记忆（L3 跨项目生效：偏好、常用表达、行文习惯）。
     * 自动过滤 {@code remember.md} 索引行并按 {@code memoryKey} 去重保留最新值。
     */
    public List<MemoryEntry> retrieveUserMemories(Long userId, int limit) {
        if (userId == null || limit <= 0) {
            return Collections.emptyList();
        }
        List<MemoryEntry> raw = memoryEntryRepository.findByUserIdAndScope(
                userId, MemoryEntry.MemoryScope.USER, PageRequest.of(0, Math.max(limit * 3, limit)));
        if (raw == null || raw.isEmpty()) {
            raw = memoryEntryRepository.findByUserIdAndScope(
                    userId, MemoryEntry.MemoryScope.USER, PageRequest.of(0, limit));
        }
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> seenKeys = new HashSet<>();
        List<MemoryEntry> deduped = new ArrayList<>();
        for (MemoryEntry entry : raw) {
            if (entry == null || isIndexDocumentEntry(entry)) {
                continue;
            }
            String key = entry.getMemoryKey() == null ? "" : entry.getMemoryKey().trim();
            if (!key.isEmpty() && !seenKeys.add(key)) {
                continue;
            }
            deduped.add(entry);
            if (deduped.size() >= limit) {
                break;
            }
        }
        return deduped;
    }

    /**
     * 检索通用知识记忆（跨用户跨项目的领域知识）
     */
    public List<MemoryEntry> retrieveGlobalKnowledge(String keyword, int limit) {
        if (keyword == null || keyword.isBlank()) {
            return Collections.emptyList();
        }
        return memoryEntryRepository.searchByScopeAndKeyword(
                MemoryEntry.MemoryScope.GLOBAL, keyword, PageRequest.of(0, limit));
    }

    /**
     * 获取绑定到某个文件的记忆（如"该合同的审查结论"）
     */
    public List<MemoryEntry> retrieveFileMemories(Long projectId, Long sourceFileId) {
        if (projectId == null || sourceFileId == null) {
            return Collections.emptyList();
        }
        return withoutBlockedSources(projectId,
                memoryEntryRepository.findByProjectIdAndSourceFileIdOrderByImportanceScoreDesc(projectId, sourceFileId));
    }

    /**
     * 获取绑定到某个对话的记忆（scope=conversation）。
     *
     * 与 {@link #retrieveFileMemories} 同理：query_memory/search_knowledge_base/deep_search
     * 此前完全不认 scope，file/conversation 作用域保存的记忆只能靠关键词/语义检索"运气好"才捞得到——
     * 这里提供一条确定性的按 scope 取值通路，供工具层在调用方明确指定 scope 时兜底合并进结果。
     */
    public List<MemoryEntry> retrieveConversationMemories(Long projectId, String conversationId) {
        if (projectId == null || conversationId == null || conversationId.isBlank()) {
            return Collections.emptyList();
        }
        return withoutBlockedSources(projectId,
                memoryEntryRepository.findByProjectIdAndConversationIdOrderByCreatedAtDesc(projectId, conversationId));
    }

    // ==================== RRF 混合检索 ====================

    /**
     * RRF 混合检索
     * 并行执行关键词检索和语义检索，使用 Reciprocal Rank Fusion 算法融合结果
     * 
     * @param projectId 项目ID
     * @param query 查询文本
     * @param limit 返回结果数量
     * @return 融合后的记忆列表，按 RRF 分数降序排列
     */
    public List<MemoryEntry> hybridSearch(Long projectId, String query, int limit) {
        return hybridSearch(projectId, query, limit, null);
    }

    /** conversationId 的含义同 {@link #retrieveMemories(Long, String, String, int, String)}。 */
    public List<MemoryEntry> hybridSearch(Long projectId, String query, int limit, String conversationId) {
        log.info("Hybrid search (RRF): projectId={}, query={}, limit={}", projectId, LogSafe.chars(query), limit);
        
        if (query == null || query.isBlank()) {
            return fetchKeywordCandidates(projectId, null, null, limit, conversationId).stream().limit(limit).toList();
        }
        
        // 1. 并行执行关键词检索和语义检索
        int fetchLimit = limit * 3;  // 多取一些用于融合
        List<MemoryEntry> keywordResults = fetchKeywordCandidates(projectId, query, null, fetchLimit, conversationId);
        List<MemoryEntry> semanticResults = semanticSearchInternal(projectId, query, fetchLimit, conversationId);

        log.debug("Keyword results: {}, Semantic results: {}", keywordResults.size(), semanticResults.size());

        // 2. RRF 融合（分数带时间衰减因子）
        List<MemoryEntry> fusedResults = rrfFusion(keywordResults, semanticResults, limit);

        log.info("Hybrid search completed: {} results after RRF fusion", fusedResults.size());
        touchMemories(fusedResults);
        return fusedResults;
    }

    /**
     * RRF 混合检索（带类型过滤）
     */
    public List<MemoryEntry> hybridSearch(Long projectId, String query, String memoryType, int limit) {
        log.info("Hybrid search with type filter: projectId={}, query={}, type={}, limit={}", 
                projectId, LogSafe.chars(query), memoryType, limit);
        
        if (query == null || query.isBlank()) {
            if (memoryType != null && !memoryType.isEmpty()) {
                return withoutBlockedSources(projectId,
                        memoryEntryRepository.findByProjectIdAndMemoryTypeOrderByImportanceScoreDesc(projectId, memoryType))
                        .stream().filter(e -> !isIndexDocumentEntry(e)).limit(limit).collect(Collectors.toList());
            }
            return fetchKeywordCandidates(projectId, null, null, limit, null);
        }
        
        // 执行混合检索
        List<MemoryEntry> allResults = hybridSearch(projectId, query, limit * 2);
        
        // 按类型过滤
        if (memoryType != null && !memoryType.isEmpty() && !memoryType.equalsIgnoreCase("all")) {
            return allResults.stream()
                    .filter(m -> memoryType.equalsIgnoreCase(m.getMemoryType()))
                    .limit(limit)
                    .collect(Collectors.toList());
        }
        
        return allResults.stream().limit(limit).collect(Collectors.toList());
    }

    /**
     * Reciprocal Rank Fusion (RRF) 算法
     * RRF score = Σ 1 / (k + rank_i)
     * k 是常数，通常设为 60
     * 
     * @param list1 第一个检索结果列表（关键词检索）
     * @param list2 第二个检索结果列表（语义检索）
     * @param limit 返回结果数量
     * @return 融合后的结果列表
     */
    private List<MemoryEntry> rrfFusion(List<MemoryEntry> list1, List<MemoryEntry> list2, int limit) {
        return rrfFusionMultiple(List.of(list1, list2), limit);
    }

    /**
     * 多列表 RRF 融合（支持多个检索源）
     * 用于 Agentic 多轮召回时融合多个查询结果
     * 最终分数 = RRF 分数 × 隐含重要性 × 时间衰减 × 随机抖动（受保护记忆不衰减）
     */
    public List<MemoryEntry> rrfFusionMultiple(List<List<MemoryEntry>> resultLists, int limit) {
        final int k = 60;
        Map<Long, Double> scores = new HashMap<>();
        Map<Long, MemoryEntry> memoryMap = new HashMap<>();

        for (List<MemoryEntry> results : resultLists) {
            for (int i = 0; i < results.size(); i++) {
                MemoryEntry entry = results.get(i);
                Long id = entry.getId();
                double score = 1.0 / (k + i + 1);  // rank 从 1 开始
                scores.merge(id, score, Double::sum);
                memoryMap.putIfAbsent(id, entry);
            }
        }

        // 应用拟人化因子：隐含重要性 × 时间衰减 × 随机抖动
        for (Map.Entry<Long, Double> e : scores.entrySet()) {
            MemoryEntry m = memoryMap.get(e.getKey());
            e.setValue(e.getValue() * impliedSignificance(m) * timeDecayFactor(m) * jitterFactor());
        }

        return scores.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .limit(limit)
                .map(e -> memoryMap.get(e.getKey()))
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    // ==================== 拟人化检索排序与命中更新 ====================

    /**
     * 计算记忆的时间衰减因子：0.5 ^ (距上次命中天数 / (半衰期 × 记忆强度))。
     * - 受保护记忆（法律关键信息）不衰减，恒为 1.0（"闪光灯记忆"）
     * - 复述效应：命中次数越多记忆强度越高，衰减越慢——就像多年后仍记得反复想起过的时刻
     */
    double timeDecayFactor(MemoryEntry entry) {
        if (entry == null) return 1.0;
        if (Boolean.TRUE.equals(entry.getIsProtected())) return 1.0;
        LocalDateTime ref = entry.getLastAccessedAt() != null ? entry.getLastAccessedAt()
                : (entry.getUpdatedAt() != null ? entry.getUpdatedAt() : entry.getCreatedAt());
        if (ref == null) return 1.0;
        double days = java.time.Duration.between(ref, LocalDateTime.now()).toHours() / 24.0;
        if (days <= 0) return 1.0;
        int accessCount = entry.getAccessCount() != null ? entry.getAccessCount() : 0;
        double stability = 1.0 + Math.log1p(accessCount);
        return Math.pow(0.5, days / (DECAY_HALF_LIFE_DAYS * stability));
    }

    /**
     * 隐含重要性（implied significance）：显式 importance 之外，
     * 从记忆自身特征推断的显著性加成（受保护、类型）。
     */
    double impliedSignificance(MemoryEntry entry) {
        double score = entry.getImportanceScore() != null ? entry.getImportanceScore() : 0.5;
        if (Boolean.TRUE.equals(entry.getIsProtected())) {
            score += PROTECTED_SIGNIFICANCE_BOOST;
        }
        if (entry.getMemoryType() != null) {
            score += TYPE_SIGNIFICANCE_BOOST.getOrDefault(entry.getMemoryType().toLowerCase(), 0.0);
        }
        return score;
    }

    /**
     * 检索综合分 = 隐含重要性 × 时间衰减 × 随机抖动。
     */
    private double retrievalScore(MemoryEntry entry) {
        return impliedSignificance(entry) * timeDecayFactor(entry) * jitterFactor();
    }

    /** 随机抖动因子：[1 - JITTER_RATIO, 1 + JITTER_RATIO] */
    private double jitterFactor() {
        return 1.0 + (random.nextDouble() * 2 - 1) * JITTER_RATIO;
    }

    /**
     * 拟人化排序并截取前 limit 条：
     * 按综合分排序后，以小概率把候选池中一条"冷门"记忆替换进末位（偶然想起）。
     */
    private List<MemoryEntry> rankWithTimeDecay(List<MemoryEntry> candidates, int limit) {
        if (candidates == null || candidates.isEmpty()) return Collections.emptyList();
        // 预计算每条综合分（含随机抖动/时间衰减，逐条只算一次）。retrievalScore 每次调用返回不同值，
        // 直接用作比较器 key 会在排序中被多次调用得到不同结果，违反 Comparator 契约 →
        // TimSort 抛 IllegalArgumentException（候选多时）或排序错乱（候选少时）。
        java.util.Map<MemoryEntry, Double> scoreCache = new java.util.IdentityHashMap<>();
        for (MemoryEntry e : candidates) scoreCache.put(e, retrievalScore(e));
        List<MemoryEntry> ranked = candidates.stream()
                .sorted(Comparator.comparingDouble((MemoryEntry e) -> scoreCache.get(e)).reversed())
                .collect(Collectors.toList());

        List<MemoryEntry> top = new ArrayList<>(ranked.subList(0, Math.min(limit, ranked.size())));

        // 偶然想起：候选池有落选者时，小概率用其中随机一条替换末位
        if (ranked.size() > top.size() && !top.isEmpty()
                && random.nextDouble() < SERENDIPITY_PROBABILITY) {
            List<MemoryEntry> rest = ranked.subList(top.size(), ranked.size());
            MemoryEntry lucky = rest.get(random.nextInt(rest.size()));
            top.set(top.size() - 1, lucky);
            log.debug("Serendipity recall: surfaced memory id={} into results", lucky.getId());
        }
        return top;
    }

    /**
     * 检索命中后更新 lastAccessedAt。
     *
     * <p><b>这是一次「读路径上的写」，所以它不许挡在首 token 前面</b>（dev-board#812 K32 ②，
     * 审查 perf.missed ③）。{@code retrieveMemories} 由
     * {@code ContextAssemblerService.assemble} 每轮同步调用，而 {@code lastAccessedAt}
     * 纯粹是使用统计——本轮没有任何东西会读它。留在同步路上有两笔代价：多一次 DB 往返，
     * 以及对命中的那几行取写锁，与 {@code MemoryPipelineService} 的异步写侧管线抢同一批行。
     *
     * <p>投递到 {@code memoryExecutor}（2/4 的小池，刻意与交互路径的 taskExecutor 隔离）。
     * 池未注入时就地执行——各单元测试与手工 new 出来的实例走这条，行为与改之前一字不变。
     * 失败一律只 log：统计写丢一次没有任何用户可见后果。
     */
    private void touchMemories(List<MemoryEntry> hits) {
        if (hits == null || hits.isEmpty()) return;
        List<Long> ids = hits.stream()
                .map(MemoryEntry::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (ids.isEmpty()) return;
        LocalDateTime now = LocalDateTime.now();
        Runnable write = () -> {
            try {
                memoryEntryRepository.touchLastAccessedAt(ids, now);
            } catch (Exception e) {
                log.warn("Failed to touch lastAccessedAt for memories: {}", LogSafe.why(e));
            }
        };
        java.util.concurrent.Executor pool = this.touchExecutor;
        if (pool == null) {
            write.run();
            return;
        }
        try {
            pool.execute(write);
        } catch (Exception e) {
            // 池满/已关闭：就地补一次，绝不把统计写丢在异常里
            log.warn("Could not queue lastAccessedAt touch, running inline: {}", LogSafe.why(e));
            write.run();
        }
    }

    /**
     * {@link #touchMemories} 的投递池。字段注入 + required=false（本类是
     * {@code @RequiredArgsConstructor}，加 final 字段要牵动手工 new 的那几个测试）；
     * 为 null 时就地同步执行。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @Qualifier("memoryExecutor")
    private java.util.concurrent.Executor touchExecutor;

    /** 供测试直接装配。 */
    public void setTouchExecutorForTest(java.util.concurrent.Executor executor) {
        this.touchExecutor = executor;
    }

    /**
     * 删除过期记忆
     */
    @Transactional
    public void cleanupExpiredMemories() {
        log.info("Cleaning up expired memories...");
        LocalDateTime now = LocalDateTime.now();
        if (memoryDocumentService != null) {
            java.util.Set<String> notes = memoryEntryRepository.findExpiredConversationUids(now);
            if (!notes.isEmpty()) memoryDocumentService.retireConversationNotes(notes);
        }
        memoryEntryRepository.deleteExpiredMemories(now);
    }

    // ==================== 对话摘要操作 ====================

    /**
     * 获取对话摘要
     */
    public Optional<ConversationSummary> getConversationSummary(String conversationId) {
        return conversationSummaryRepository.findByConversationId(conversationId);
    }

    /**
     * 更新对话摘要
     */
    @Transactional
    public ConversationSummary updateConversationSummary(String conversationId, 
                                                          String summaryText,
                                                          List<String> keyPoints,
                                                          List<String> legalReferences,
                                                          List<String> mentionedEntities,
                                                          List<String> pendingTasks,
                                                          int tokenCount,
                                                          int messageCount,
                                                          Long lastMessageId) {
        log.info("Updating conversation summary: conversationId={}, tokenCount={}, messageCount={}",
                conversationId, tokenCount, messageCount);
        
        ConversationSummary summary = conversationSummaryRepository
                .findByConversationId(conversationId)
                .orElse(ConversationSummary.builder()
                        .conversationId(conversationId)
                        .build());
        
        summary.setSummaryText(summaryText);
        summary.setKeyPoints(keyPoints);
        summary.setLegalReferences(legalReferences);
        summary.setMentionedEntities(mentionedEntities);
        summary.setPendingTasks(pendingTasks);
        summary.setTokenCount(tokenCount);
        summary.setMessageCount(messageCount);
        summary.setLastMessageId(lastMessageId);
        
        return conversationSummaryRepository.save(summary);
    }

    /**
     * 简化版更新摘要
     */
    @Transactional
    public void updateConversationSummary(String conversationId, String summaryText) {
        ConversationSummary summary = conversationSummaryRepository
                .findByConversationId(conversationId)
                .orElse(ConversationSummary.builder()
                        .conversationId(conversationId)
                        .build());
        
        summary.setSummaryText(summaryText);
        conversationSummaryRepository.save(summary);
    }

    // ==================== 项目记忆操作 ====================

    /**
     * 获取项目记忆。来源记忆已经删掉或改掉的行不给（dev-board#2816）；只滤返回的这份，不在读的时候改库——
     * 正在保存的另一条记忆可能已经上了卡、自己还没提交。
     */
    public Optional<ProjectMemory> getProjectMemory(Long projectId) {
        return projectMemoryRepository.findByProjectId(projectId).map(pm -> CoreCard.current(pm, sourcesOf(pm)));
    }

    /** 库里整张卡，不滤。只给要改卡再存回去的地方用：滤过的卡存回去会抹掉只是暂时看不到的行。 */
    Optional<ProjectMemory> getStoredProjectMemory(Long projectId) {
        return projectMemoryRepository.findByProjectId(projectId);
    }

    private List<MemoryEntry> sourcesOf(ProjectMemory pm) {
        List<MemoryEntry> found = new ArrayList<>();
        Set<String> keys = CoreCard.sourceKeys(pm);
        if (!keys.isEmpty()) found.addAll(memoryEntryRepository.findProjectLevelByKeys(pm.getProjectId(), keys));
        if (CoreCard.hasRefs(pm)) found.addAll(memoryEntryRepository.findProjectLevelReferences(pm.getProjectId()));
        return found;
    }

    /** 一条项目记忆删了或改了内容：核心信息卡上抄的那份一起拿掉。key、value 是改动前的。 */
    public void takeOutOfCoreCard(Long projectId, String key, String value) {
        if (projectId == null || key == null || key.isBlank() || value == null) return;
        String name = key.trim();
        String text = cleanMemoryValue(value);
        updateCard(projectId, pm -> CoreCard.takeOut(pm, name, text,
                memoryEntryRepository.findProjectLevelByKeys(projectId, Set.of(name))));
    }

    private void updateCard(Long projectId, java.util.function.Predicate<ProjectMemory> change) {
        synchronized (projectMemorySaveLock) {
            inNewTx(() -> {
                projectMemoryRepository.findByProjectId(projectId).filter(change).ifPresent(projectMemoryRepository::save);
                return null;
            });
        }
    }

    /** find-then-insert 竞态的进程内互斥锁，见 {@link #saveProjectMemory}。 */
    private final Object projectMemorySaveLock = new Object();

    /**
     * 保存或更新项目记忆。
     *
     * <p><b>并发红线</b>：{@code project_id} 上有 {@code unique} 约束，而这里是先查后写的
     * find-then-insert：两个并发线程（同一项目的两轮对话几乎同时跑完记忆管线）都可能在对方提交前
     * 读到"还没有这一行"，于是都走 INSERT，后提交的那个直接撞唯一约束抛异常，
     * 它这一轮抽取出的字段（legalRefs/parties/transactionAmount 等）被整体丢弃——不是"没有变化"，
     * 是"这次更新完全没发生"。不能加 {@code @Version} 列做乐观锁（不引入新的数据库列），
     * 这里改用进程内锁把"查 + 决定 insert/update + 写"整段收窄成互斥：同一时刻只有一个线程能
     * 穿过去，后来者一定能看到前者已经写完的行，从而落到 UPDATE 分支而不是再抢一次 INSERT。
     * 代价是同一 JVM 内对本方法的调用退化为串行（调用频率低——每轮对话一次，可接受）；
     * 多实例横向扩容时锁不跨进程，但这已经把审计条目里描述的竞态窗口从"一次完整的 DB 往返"
     * 收窄到可忽略的量级。
     */
    public ProjectMemory saveProjectMemory(ProjectMemory projectMemory) {
        synchronized (projectMemorySaveLock) {
            return inNewTx(() -> saveProjectMemoryTx(projectMemory));
        }
    }

    private ProjectMemory saveProjectMemoryTx(ProjectMemory projectMemory) {
        {
            log.info("Saving project memory for projectId={}", projectMemory.getProjectId());

            ProjectMemory existing = projectMemoryRepository
                    .findByProjectId(projectMemory.getProjectId())
                    .orElse(null);

            if (existing != null) {
                // 更新现有记录
                projectMemory.setId(existing.getId());
                projectMemory.setCreatedAt(existing.getCreatedAt());
            }

            return projectMemoryRepository.save(projectMemory);
        }
    }

    /**
     * 更新项目记忆的特定字段
     */
    public void updateProjectField(Long projectId, String field, String value) {
        synchronized (projectMemorySaveLock) {
            inNewTx(() -> {
                updateProjectFieldTx(projectId, field, value);
                return null;
            });
        }
    }

    private void updateProjectFieldTx(Long projectId, String field, String value) {
        log.info("Updating project field: projectId={}, field={}", projectId, field);
        
        ProjectMemory pm = projectMemoryRepository.findByProjectId(projectId)
                .orElse(ProjectMemory.builder().projectId(projectId).build());
        
        switch (field.toLowerCase()) {
            case "projectname" -> pm.setProjectName(value);
            case "projecttype" -> pm.setProjectType(value);
            case "listedcompany" -> pm.setListedCompany(value);
            case "targetcompany" -> pm.setTargetCompany(value);
            case "transactionstructure" -> pm.setTransactionStructure(value);
            case "transactionamount" -> {
                try {
                    pm.setTransactionAmount(new java.math.BigDecimal(value.replaceAll("[^\\d.]", "")));
                } catch (Exception e) {
                    log.warn("Failed to parse transaction amount: {}", LogSafe.chars(value));
                }
            }
            default -> log.warn("Unknown project field: {}", field);
        }
        
        projectMemoryRepository.save(pm);
    }

    // ==================== 用户记忆操作 ====================

    /** find-then-insert 竞态的进程内互斥锁，同 {@link #projectMemorySaveLock}，理由见 {@link #saveProjectMemory}。 */
    private final Object userMemorySaveLock = new Object();

    /**
     * 保存用户记忆。同 {@link #saveProjectMemory}，{@code user_id} 上也是 unique 约束 +
     * find-then-insert，一样会被并发撞出丢更新，一样用进程内锁收窄竞态窗口。
     */
    public UserMemory saveUserMemory(UserMemory userMemory) {
        synchronized (userMemorySaveLock) {
            return inNewTx(() -> saveUserMemoryTx(userMemory));
        }
    }

    private UserMemory saveUserMemoryTx(UserMemory userMemory) {
        {
            UserMemory existing = userMemoryRepository.findByUserId(userMemory.getUserId()).orElse(null);
            if (existing != null) {
                userMemory.setId(existing.getId());
                userMemory.setCreatedAt(existing.getCreatedAt());
            }
            return userMemoryRepository.save(userMemory);
        }
    }

    /**
     * 更新用户偏好
     */
    @Transactional
    public void updateUserPreference(Long userId, String key, String value) {
        UserMemory um = userMemoryRepository.findByUserId(userId)
                .orElse(UserMemory.builder().userId(userId).preferences(new HashMap<>()).build());
        
        if (um.getPreferences() == null) {
            um.setPreferences(new HashMap<>());
        }
        um.getPreferences().put(key, value);
        
        userMemoryRepository.save(um);
    }
}
