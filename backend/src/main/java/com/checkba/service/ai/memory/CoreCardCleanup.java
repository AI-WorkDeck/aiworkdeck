// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory;

import com.checkba.model.entity.MemoryDocument;
import com.checkba.model.entity.MemoryEntry;
import com.checkba.model.entity.ProjectMemory;
import com.checkba.repository.MemoryDocumentRepository;
import com.checkba.repository.MemoryDocumentSpaceRepository;
import com.checkba.repository.ProjectMemoryRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.util.LogSafe;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 升级后做一次：以前在记忆页删掉的记忆，核心信息卡上还留着抄的那份（dev-board#2816）。用删除时留下的记录逐条对上再拿掉。
 * 别的没有来源的行不在这里改库：读的时候已经滤掉，而此时网页服务已经开着，正在保存的一条可能还没提交。
 * 没做成就不记完成，下次启动再做。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CoreCardCleanup implements ApplicationRunner {

    static final String DONE = "memory.core-card.deleted-lines-removed";

    private final SystemSettingService settings;
    private final ProjectMemoryRepository cards;
    private final MemoryDocumentSpaceRepository spaces;
    private final MemoryDocumentRepository documents;
    private final MemoryManager memoryManager;
    private final MemoryDocumentService pages;
    private final TransactionTemplate transactions;

    @Override
    public void run(ApplicationArguments args) {
        try {
            if ("true".equals(settings.get(DONE, null))) return;
            for (ProjectMemory card : cards.findAll()) {
                Long projectId = card.getProjectId();
                spaces.findByScopeAndOwnerKey("project", String.valueOf(projectId)).ifPresent(space -> {
                    for (MemoryDocument d : documents.findBySpaceIdOrderByPathAsc(space.getId())) {
                        if (!d.isDeleted()) continue;
                        // 页面删了、同名的早先版本还在库里的，一起删
                        for (MemoryEntry e : transactions.execute(status -> pages.deleteEarlierVersions(space, d.getTitle()))) {
                            memoryManager.takeOutOfCoreCard(projectId, e.getMemoryKey(), e.getMemoryValue());
                        }
                        memoryManager.takeOutOfCoreCard(projectId, d.getTitle(), d.getContent());
                    }
                });
            }
            settings.set(DONE, "true");
        } catch (Exception e) {
            log.warn("Core card cleanup will run again at the next start: {}", LogSafe.why(e));
        }
    }
}
