// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.AiAssistantFiles;
import com.checkba.service.ai.LateChargeAmounts;
import com.checkba.service.ai.LegalSourceCheck;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.checkba.util.LogSafe;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * 案件里能读到的文件写着的数（dev-board#2810）：提醒「文件里没有找到」之前，程序自己来找一遍，不看这次运行读过哪些。
 * 同一遍里也记下每份文件写着的法条与利率（dev-board#2969）。走读文件的同一条路，只用本机能抽的文字和以前识别过的缓存，不发起云端识别；读不了的跳过——提醒那句话说的就是「能读到的文件」。
 */
@Service
@Slf4j
public class MatterAmounts {
    /** clear 为假：没有找完（到时限、出错，或某份文件里的数太多），不能说没找到。法条与利率另有自己的 legalClear：一样没找完不耽误另一样。 */
    public record Found(NavigableSet<BigDecimal> numbers, boolean clear, Map<Long, LegalSourceCheck.Doc> legal, boolean legalClear) {
        public Found(NavigableSet<BigDecimal> numbers, boolean clear) {
            this(numbers, clear, Map.of(), clear);
        }
    }

    /** 等着找法条的正文最多留这么多字；再多占内存，多半也过了时限，就算没找完。 */
    static final int MAX_HELD = 8_000_000;

    private final ProjectFileRepository files;
    private final ProjectFileTextExtractor extractor;

    public MatterAmounts(ProjectFileRepository files, ProjectFileTextExtractor extractor) {
        this.files = files;
        this.extractor = extractor;
    }

    /** amounts / laws：要找哪样。每份文件只读一次，先把数找完，再找法条；到时限就停，没找完的那样 clear 为假。 */
    public Found of(Collection<Long> projectIds, Duration limit, boolean amounts, boolean laws) {
        NavigableSet<BigDecimal> numbers = new ConcurrentSkipListSet<>();
        Map<Long, LegalSourceCheck.Doc> legal = new java.util.concurrent.ConcurrentHashMap<>();
        var clear = new java.util.concurrent.atomic.AtomicBoolean();
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            Map<Long, String> held = new java.util.LinkedHashMap<>();
            boolean all = true, room = true;
            int length = 0;
            for (Long project : projectIds) for (ProjectFile f : readable(project)) {
                if (Thread.currentThread().isInterrupted()) return false;
                try {
                    String text = extractor.extract(f);
                    if (laws && text != null && f.getId() != null) {
                        room &= (length += text.length()) >= 0 && length <= MAX_HELD;
                        if (room) held.put(f.getId(), text);
                        else held.clear();
                    }
                    if (amounts) all &= LateChargeAmounts.collect(text, numbers);
                } catch (Exception | LinkageError | StackOverflowError e) {
                    log.debug("[LateCharge] file {} could not be read: {}", f.getId(), LogSafe.why(e));
                }
            }
            clear.set(all && !Thread.currentThread().isInterrupted());
            for (var e : held.entrySet()) {
                LegalSourceCheck.Doc doc = LegalSourceCheck.collect(e.getValue(), false, Thread.currentThread()::isInterrupted);
                if (doc == null) return false;
                if (!doc.empty()) legal.put(e.getKey(), doc);
            }
            return room;
        });
        Thread t = new Thread(task, "matter-amounts");
        t.setDaemon(true);
        t.start();
        try {
            boolean legalClear = task.get(limit.toMillis(), TimeUnit.MILLISECONDS);
            return new Found(numbers, clear.get(), legal, legalClear);
        } catch (Exception e) {
            boolean amountsDone = clear.get();   // 先看再叫停：读文件的一方会吞掉中断，叫停后才「读完」的不算
            task.cancel(true);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.info("[LateCharge] stopped before every file was looked at: {}", LogSafe.why(e));
            return new Found(numbers, amountsDone, legal, false);
        }
    }

    /** 助理自己起草的：「AI 助手文件」里的，或文件行上登记着是交办产出的（挪到别处也认得）。不看文件名。 */
    public boolean draft(ProjectFile f) {
        return AssignmentOutputs.hasRunId(f.getMetaJson()) || AiAssistantFiles.contains(f, files);
    }

    private java.util.List<ProjectFile> readable(Long projectId) {
        Set<Long> assistant = AiAssistantFiles.subtreeIds(projectId, files);
        return files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).stream()
                .filter(f -> !AssignmentRunFiles.excluded(f, assistant) && !AssignmentOutputs.hasRunId(f.getMetaJson())).toList();
    }
}
