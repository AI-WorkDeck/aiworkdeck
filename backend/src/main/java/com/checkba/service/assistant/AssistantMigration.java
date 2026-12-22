// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 旧版本留下的交办归到各自用户的默认助理（dev-board#2588）。由 StartupDataInitializer 在接收请求前调用；幂等，
 * 失败只记日志、不拦启动——首次打开「助理」时 {@link AssistantService#ensureDefault} 会再做一次。
 */
@Component
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class AssistantMigration {
    private final AssistantAssignmentRepository assignments;
    private final AssistantService assistants;

    public void onStartup() {
        try {
            for (Long userId : assignments.findUserIdsWithoutAssistant()) {
                try {
                    AppLanguageScope.run(languageFor(userId), () -> assistants.ensureDefault(userId));
                } catch (RuntimeException e) {
                    log.warn("[Assistant] could not set up the default assistant for user {}: {}", userId, e.toString());
                }
            }
        } catch (RuntimeException e) {
            log.warn("[Assistant] startup migration skipped: {}", e.toString());
        }
    }

    /** 存过的应用语言；没存过就按最近一件交办设立时的界面语言。 */
    private String languageFor(Long userId) {
        String configured = LangText.configuredLanguage();
        return configured != null ? configured
                : assignments.findFirstByUserIdOrderByIdDesc(userId).map(AssistantAssignment::getAppLanguage).orElse(null);
    }
}
