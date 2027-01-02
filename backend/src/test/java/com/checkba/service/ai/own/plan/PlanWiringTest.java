// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiRouting;
import com.checkba.service.ai.own.OwnAiSelection;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Plans run the user's own programs, so they exist only on the desktop; a server must still start. */
class PlanWiringTest {

    private final ApplicationContextRunner app = new ApplicationContextRunner()
            .withInitializer(context -> context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
            .withBean(ObjectMapper.class)
            .withBean(OwnAiAccounts.class, () -> mock(OwnAiAccounts.class))
            .withBean(OwnAiSelection.class, () -> mock(OwnAiSelection.class))
            .withBean(PlanPrograms.class, () -> mock(PlanPrograms.class))
            .withBean(CodexAppServer.class, () -> mock(CodexAppServer.class))
            .withBean(ClaudeProcess.class, () -> mock(ClaudeProcess.class))
            .withUserConfiguration(PlanMcpRegistry.class, PlanMcpEndpoint.class, PlanConversationManager.class, OwnAiRouting.class);

    @Test
    void aServerStartsWithoutPlans() {
        app.run(context -> assertThat(context).hasNotFailed()
                .hasSingleBean(OwnAiRouting.class)
                .doesNotHaveBean(PlanConversationManager.class).doesNotHaveBean(PlanMcpEndpoint.class));
    }

    @Test
    void theDesktopHasThem() {
        app.withPropertyValues("security.local-mode=true").run(context -> assertThat(context).hasNotFailed()
                .hasSingleBean(PlanConversationManager.class).hasSingleBean(PlanMcpEndpoint.class));
    }

    /** A JVM shutdown hook left behind would keep the whole closed application context in memory. */
    @Test
    void aClosedContextLeavesNoShutdownHook() {
        List<Thread> hooks = new ArrayList<>();
        new ApplicationContextRunner()
                .withBean(PlanPrograms.class, () -> mock(PlanPrograms.class))
                .withUserConfiguration(CodexAppServer.class, ClaudeProcess.class)
                .run(context -> {
                    hooks.add((Thread) ReflectionTestUtils.getField(context.getBean(CodexAppServer.class), "shutdownHook"));
                    hooks.add((Thread) ReflectionTestUtils.getField(context.getBean(ClaudeProcess.class), "shutdownHook"));
                });
        assertThat(hooks).hasSize(2).doesNotContainNull()
                .allSatisfy(hook -> assertThat(Runtime.getRuntime().removeShutdownHook(hook)).isFalse());
    }
}
