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
 * 只做一次（{@value #DONE_KEY} 落库，同 DuplicateAutoTagCleanup）。说不准提供什么时（没登录、百炼网关的目录读不到、
 * 是旧的或读不全、正在用本地模型），什么都不改、也不记，每分钟再试，没有交办指定模型时也一样；记下之前
 * {@link ChatModelFactory#requireAssignmentModel} 不拦确定没有的型号，那次用默认模型。清空过就先停 {@link #WAIT_ROUNDS} 轮，
 * 再查一遍没有要清的才记：清空前已带着旧编号交出去、还在排队的那次也不会被暂停；
 * 其间退出，下次启动再查一遍，不会多改（排队的运行不跨重启，不用记着在等）。
 */
@Component
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class AssignmentModelUpgrade {
    public static final String DONE_KEY = "maintenance.assignmentModelToDefault.done";
    /** 比一次运行能存在的时间长（至少一分钟一轮），清空之后等这么多轮才记。 */
    static final long WAIT_ROUNDS = AssignmentEngine.RUN_TIMEOUT.toMinutes() + 1;

    private final AssistantAssignmentRepository assignments;
    private final SystemSettingService settings;
    private final ChatModelFactory models;
    private volatile boolean done;
    private long wait;

    @Scheduled(initialDelay = 5_000, fixedDelay = 60_000)
    public void run() {
        if (done || wait > 0 && wait-- > 0) return;
        try {
            if (settings.get(DONE_KEY, null) == null) {
                if (!models.usesProviderCatalog()) return;
                models.requireCertainModelOffer();
                List<String> gone = assignments.namedModels().stream().filter(models::assignmentModelNotOffered).toList();
                if (!gone.isEmpty()) {
                    log.info("[Assignment] {} standing instructions named a model this site does not offer; they now use the default model",
                            assignments.clearModels(gone));
                    wait = WAIT_ROUNDS;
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
