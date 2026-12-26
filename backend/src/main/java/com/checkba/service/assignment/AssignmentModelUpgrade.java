// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PlatformModelCatalog;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 升级到 0.99.0 的一次性改动（dev-board#2817）：国内站上，存着本站不提供的模型编号的旧交办清空模型
 * （= 用默认模型，与升级前实际运行的一样），不因升级被暂停。
 * 只跑一次（{@value #DONE_KEY} 落库，同 DuplicateAutoTagCleanup）。模型目录读不到（没登录、离线）时什么都不改、也不记，
 * 每分钟再试；记下之前 {@code ChatModelFactory.requireAssignmentModel} 不拦。国际站没有要改的，直接记下。
 */
@Component
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class AssignmentModelUpgrade {
    public static final String DONE_KEY = "maintenance.assignmentModelToDefault.done";

    private final AssistantAssignmentRepository assignments;
    private final SystemSettingService settings;
    private final PlatformAiChannel channel;
    private final PlatformModelCatalog catalog;
    private volatile boolean done;

    @Scheduled(initialDelay = 5_000, fixedDelay = 60_000)
    public void run() {
        if (done) return;
        try {
            if (settings.get(DONE_KEY, null) == null) {
                if (channel.isBailian() && assignments.countWithNamedModel() > 0) {
                    int changed = assignments.clearUnofferedModels(
                            catalog.current().models().stream().map(PlatformModelCatalog.Model::id).toList());
                    log.info("[Assignment] {} standing instructions named a model this site does not offer; they now use the default model", changed);
                }
                settings.set(DONE_KEY, LocalDateTime.now().toString());
            }
            done = true;
        } catch (RuntimeException notYet) {
            log.debug("[Assignment] model upgrade waits for the catalogue: {}", notYet.toString());
        }
    }
}
