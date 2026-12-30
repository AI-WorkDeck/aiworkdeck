// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.AppLanguageService;
import com.checkba.service.LangText;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.legal.PkulawChannel;
import com.checkba.service.platform.GatewayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 余额用完、没登录、登录失效时没查到法条：回答里的条文要标「未核实」，界面仍提示充值或登录。 */
class PkulawAccountBlockedTest {
    @AfterEach
    void reset() {
        LangText.reset();
    }

    @ParameterizedTest
    @CsvSource({"NO_CREDITS,false", "NO_CREDITS,true", "NOT_CONNECTED,false", "NOT_CONNECTED,true", "UNAUTHORIZED,false", "UNAUTHORIZED,true"})
    void aBlockedAccountIsNotASource(GatewayException.Kind kind, boolean english) {
        AppLanguageService app = mock(AppLanguageService.class);
        when(app.isEnglish()).thenReturn(english);
        when(app.language()).thenReturn(english ? "en-US" : "zh-CN");
        LangText.register(app);
        PkulawChannel channel = mock(PkulawChannel.class);
        when(channel.callTool(anyString(), anyString(), anyMap())).thenThrow(new GatewayException(kind, "synthetic"));
        SseEmitterService sse = mock(SseEmitterService.class);
        ToolRegistry registry = new ToolRegistry(List.of(new LegalTools(null, channel, null)), new PluginService(), new ClientCapabilityService());
        ReflectionTestUtils.setField(registry, "sseEmitterService", sse);
        registry.init();

        for (var call : Map.of("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                "law_search", "{\"query\":\"民法典第585条\"}").entrySet()) {
            String conversation = "blocked-" + UUID.randomUUID();
            FileReadLedger.noteGiven(conversation, "违约金能不能调低");
            FileReadLedger.noteLegal(conversation, null, LegalSourceCheck.fromUser("违约金能不能调低"));
            var result = registry.execute(call.getKey(), call.getValue(), new ToolContext(1L, conversation, 7L, null));
            assertTrue(result.success(), "账户动作不计入连续失败纠正");
            assertTrue(LegalTools.isVendorUnavailable(result.output()), result.output());
            assertTrue(result.output().contains(english ? "unverified" : "未核实"), result.output());
            FileReadLedger.noteLookup(conversation, call.getKey(), call.getValue(), result.output());
            var cited = LegalSourceCheck.find("按《民法典》第585条，可以请求法院酌减。");
            assertFalse(cited.isEmpty());
            assertTrue(cited.stream().noneMatch(i -> LegalSourceCheck.known(i, FileReadLedger.legal(conversation), Map.of())),
                    call.getKey() + " 没查到的条文不能算有出处");
            verify(sse).send(eq(conversation), eq("account_action_required"), any());
        }
    }
}
