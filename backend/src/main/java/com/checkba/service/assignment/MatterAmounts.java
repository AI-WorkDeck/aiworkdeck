// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.AiAssistantFiles;
import com.checkba.service.ai.LateChargeAmounts;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.checkba.util.LogSafe;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collection;
import java.util.NavigableSet;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * 案件里能读到的文件写着的数（dev-board#2810）：提醒「文件里没有找到」之前，程序自己来找一遍，不看这次运行读过哪些。
 * 走读文件的同一条路，只用本机能抽的文字和以前识别过的缓存，不发起云端识别；读不了的跳过——提醒那句话说的就是「能读到的文件」。
 */
@Service
@Slf4j
public class MatterAmounts {
    /** clear 为假：没有找完（到时限、出错，或某份文件里的数太多），不能说没找到。 */
    public record Found(NavigableSet<BigDecimal> numbers, boolean clear) {}

    private final ProjectFileRepository files;
    private final ProjectFileTextExtractor extractor;

    public MatterAmounts(ProjectFileRepository files, ProjectFileTextExtractor extractor) {
        this.files = files;
        this.extractor = extractor;
    }

    /** 到时限就停：没看完就说不准，clear 为假。 */
    public Found of(Collection<Long> projectIds, Duration limit) {
        NavigableSet<BigDecimal> numbers = new ConcurrentSkipListSet<>();
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            boolean clear = true;
            for (Long id : projectIds) clear &= scan(id, numbers);
            return clear;
        });
        Thread t = new Thread(task, "matter-amounts");
        t.setDaemon(true);
        t.start();
        try {
            return new Found(numbers, task.get(limit.toMillis(), TimeUnit.MILLISECONDS));
        } catch (Exception e) {
            task.cancel(true);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.info("[LateCharge] stopped before every file was looked at: {}", LogSafe.why(e));
            return new Found(numbers, false);
        }
    }

    /** 助理自己起草的：「AI 助手文件」里的，或文件行上登记着是交办产出的（挪到别处也认得）。不看文件名。 */
    public boolean draft(ProjectFile f) {
        return AssignmentOutputs.hasRunId(f.getMetaJson()) || AiAssistantFiles.contains(f, files);
    }

    private boolean scan(Long projectId, NavigableSet<BigDecimal> numbers) {
        Set<Long> assistant = AiAssistantFiles.subtreeIds(projectId, files);
        boolean clear = true;
        for (ProjectFile f : files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId)) {
            if (Thread.currentThread().isInterrupted()) return false;
            if (AssignmentRunFiles.excluded(f, assistant) || AssignmentOutputs.hasRunId(f.getMetaJson())) continue;
            try {
                clear &= LateChargeAmounts.collect(extractor.extract(f), numbers);
            } catch (Exception | LinkageError | StackOverflowError e) {
                log.debug("[LateCharge] file {} could not be read: {}", f.getId(), LogSafe.why(e));
            }
        }
        return clear;
    }
}
