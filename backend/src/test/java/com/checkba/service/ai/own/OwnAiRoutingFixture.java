// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.SystemSettingService;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The real own-account routing in local mode, with every provider's address pointed at one fake server (dev-board#2863). */
public final class OwnAiRoutingFixture {

    public final OwnAiAccounts accounts = new OwnAiAccounts();
    public final OwnAiSelection selection;
    public final OwnAiRouting routing;

    public OwnAiRoutingFixture(String fakeServer) {
        Map<String, String> db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; })
                .when(settings).set(anyString(), anyString());
        selection = new OwnAiSelection(accounts, settings, true);
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("fake-deepseek", null),
                "custom", new OwnAiAccounts.Account("", fakeServer)));
        routing = new OwnAiRouting(accounts, selection, Map.of(OwnAiProvider.DEEPSEEK, fakeServer, OwnAiProvider.OPENAI, fakeServer));
    }

    /** Moves the user to an OpenAI account on the same fake server. */
    public void useOpenAi() {
        accounts.replaceAll(Map.of("openai", new OwnAiAccounts.Account("fake-openai", null)));
        selection.setActive("openai");
    }
}
