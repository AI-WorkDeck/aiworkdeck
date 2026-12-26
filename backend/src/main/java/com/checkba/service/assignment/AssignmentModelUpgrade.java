// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.ChatModelFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 升级到 0.99.0 的一次性改动（dev-board#2817）：存着不提供的模型编号的旧交办清空模型（= 用默认模型），
 * 不因升级被暂停。「不提供」只看 {@link ChatModelFactory#assignmentModelNotOffered}。
 * 只做一次（{@value #DONE_KEY} 落库，同 DuplicateAutoTagCleanup）。说不准提供什么时（没登录、百炼网关的目录读不到或
 * 读不全、正在用本地模型），什么都不改、也不记，每分钟再试；记下之前 {@link ChatModelFactory#requireAssignmentModel}
 * 不拦，那次用默认模型。清空过的那一轮不记，下一轮没有要清的才记：清空前就带着旧编号开跑的那次也不会被暂停；
 * 两步之间退出，下次启动再查一遍，不会多改。
 */
@Component
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class AssignmentModelUpgrade {
    public static final String DONE_KEY = "maintenance.assignmentModelToDefault.done";

    private final AssistantAssignmentRepository assignments;
    private final SystemSettingService settings;
    private final ChatModelFactory models;
    private volatile boolean done;

    @Scheduled(initialDelay = 5_000, fixedDelay = 60_000)
    public void run() {
        if (done) return;
        try {
            if (settings.get(DONE_KEY, null) == null) {
                if (!models.usesProviderCatalog()) return;
                List<String> gone = assignments.namedModels().stream().filter(models::assignmentModelNotOffered).toList();
                if (!gone.isEmpty()) {
                    log.info("[Assignment] {} standing instructions named a model this site does not offer; they now use the default model",
                            assignments.clearModels(gone));
                    return;
                }
                settings.set(DONE_KEY, LocalDateTime.now().toString());
            }
            done = true;
        } catch (RuntimeException notYet) {
            log.debug("[Assignment] model upgrade waits for the catalogue: {}", notYet.toString());
        }
    }
}
