// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.meeting;

import com.checkba.service.SystemSettingService;
import com.checkba.service.pack.NativePackService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 本机转写探测的四态与文案。
 *
 * <p>用覆写 {@code getHealth} 的子类打桩：真发请求会让测试结果取决于本机装没装 asr-service，
 * 那样测试就不可信了（口径抄 {@code OllamaProbeServiceTest}）。
 */
class LocalAsrClientTest {

    /** 三个子串会被 api.js 判成掉线并清会话，所有面向用户的文案都不许命中。 */
    private static final List<String> LOGOUT_MARKERS = List.of("登录", "未授权", "请先");

    private static LocalAsrClient client(String healthBody) {
        return client(healthBody, true);
    }

    private static LocalAsrClient client(String healthBody, boolean packReady) {
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(eq(LocalAsrClient.SETTING_BASE_URL), anyString())).thenReturn("http://127.0.0.1:8890");
        NativePackService packs = mock(NativePackService.class);
        when(packs.isReady("asr-runtime")).thenReturn(packReady);
        return new LocalAsrClient(settings, packs, "http://127.0.0.1:8890") {
            @Override
            String getHealth(String base) {
                return healthBody;
            }
        };
    }

    private static void assertNotMistakenForLogout(LocalAsrClient.ProbeResult r) {
        for (String forbidden : LOGOUT_MARKERS) {
            assertFalse(r.message().contains(forbidden), "message 命中「" + forbidden + "」：" + r.message());
            assertFalse(r.nextStep().contains(forbidden), "nextStep 命中「" + forbidden + "」：" + r.nextStep());
        }
    }

    @Test
    @DisplayName("服务在跑且模型已下 → READY")
    void ready() {
        LocalAsrClient.ProbeResult r = client(
                "{\"status\":\"ok\",\"model\":\"Systran/faster-whisper-medium\",\"modelReady\":true,\"diarization\":false}")
                .probe();

        assertEquals(LocalAsrClient.Status.READY, r.status());
        assertTrue(r.ready());
        assertEquals("Systran/faster-whisper-medium", r.model());
        assertFalse(r.diarization(), "本地档没有说话人分离，界面据此写明取舍");
        assertNotMistakenForLogout(r);
    }

    @Test
    @DisplayName("服务在跑但模型没下 → MODEL_MISSING（与 SERVICE_DOWN 分开，两者下一步完全不同）")
    void modelMissing() {
        LocalAsrClient.ProbeResult r = client(
                "{\"status\":\"ok\",\"model\":\"Systran/faster-whisper-medium\",\"modelReady\":false}").probe();

        assertEquals(LocalAsrClient.Status.MODEL_MISSING, r.status());
        assertFalse(r.ready());
        assertTrue(r.nextStep().contains("下载"), "下一步要指向下载模型：" + r.nextStep());
        assertNotMistakenForLogout(r);
    }

    @Test
    @DisplayName("连不上且 asr-runtime 没装 → RUNTIME_MISSING，下一步是下载组件而不是重启应用")
    void runtimeMissing() {
        LocalAsrClient.ProbeResult r = client(null, false).probe();

        assertEquals(LocalAsrClient.Status.RUNTIME_MISSING, r.status());
        assertFalse(r.ready());
        assertTrue(r.nextStep().contains("下载"), "下一步要指向下载运行时组件：" + r.nextStep());
        assertFalse(r.nextStep().contains("重启"), "组件没装时让用户重启应用是错的指路：" + r.nextStep());
        // 问题 35：体积以组件面板按 manifest 显示为准，这里不写死数字
        assertFalse(r.nextStep().matches("(?s).*\\d\\s*(MB|GB).*"), "不写死组件体积：" + r.nextStep());
        assertNotMistakenForLogout(r);
    }

    @Test
    @DisplayName("服务能应答就不是 RUNTIME_MISSING（dev 态从仓库跑，本机没有 pack 也算就绪）")
    void respondingServiceIsNeverRuntimeMissing() {
        LocalAsrClient.ProbeResult r = client(
                "{\"status\":\"ok\",\"model\":\"m\",\"modelReady\":true}", false).probe();

        assertEquals(LocalAsrClient.Status.READY, r.status());
    }

    @Test
    @DisplayName("组件装了但连不上 → SERVICE_DOWN；下一步指向重启/组件管理，不是「下载模型」")
    void serviceDown() {
        LocalAsrClient.ProbeResult r = client(null, true).probe();

        assertEquals(LocalAsrClient.Status.SERVICE_DOWN, r.status());
        assertTrue(r.message().contains("没有运行"), r.message());
        assertFalse(r.nextStep().contains("下载模型"), "服务没起时让用户去下模型是错的指路：" + r.nextStep());
        assertNotMistakenForLogout(r);
    }

    @Test
    @DisplayName("响应不是 JSON 也当服务没起，不抛异常——探测挂在会议面板的装载路径上")
    void garbageResponseIsServiceDown() {
        LocalAsrClient.ProbeResult r = client("<html>502 Bad Gateway</html>").probe();

        assertEquals(LocalAsrClient.Status.SERVICE_DOWN, r.status());
        assertNotMistakenForLogout(r);
    }

    @Test
    @DisplayName("地址未注入时回落约定端口，不会拼出 http:///health 这种打不通的地址")
    void baseUrlFallsBackToConventionPort() {
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));

        NativePackService packs = mock(NativePackService.class);
        assertEquals("http://127.0.0.1:8890", new LocalAsrClient(settings, packs, "").baseUrl());
        assertEquals("http://127.0.0.1:9001", new LocalAsrClient(settings, packs, "http://127.0.0.1:9001/").baseUrl(),
                "尾斜杠要去掉，否则拼出 //health");
    }

    /** dev-board#2226: with on-demand start "not running" is normal; the panel must still offer the local tier. */
    @Test
    @DisplayName("按需启动：服务没在跑时按「组件装了没、模型下了没」回答，且探测不启动服务")
    void probeAnswersFromDiskWhenTheDesktopStartsTheService() throws Exception {
        try (var desktop = new com.checkba.testsupport.FakeDesktopServices()) {
            var models = mock(com.checkba.service.pack.ModelPresence.class);
            LocalAsrClient installed = client(null);
            org.springframework.test.util.ReflectionTestUtils.setField(installed, "starter", desktop.starter());
            org.springframework.test.util.ReflectionTestUtils.setField(installed, "models", models);
            assertEquals(LocalAsrClient.Status.MODEL_MISSING, installed.probe().status());
            when(models.installed("asr-models")).thenReturn(true);
            assertEquals(LocalAsrClient.Status.READY, installed.probe().status());

            LocalAsrClient absent = client(null, false);
            org.springframework.test.util.ReflectionTestUtils.setField(absent, "starter", desktop.starter());
            org.springframework.test.util.ReflectionTestUtils.setField(absent, "models", models);
            assertEquals(LocalAsrClient.Status.RUNTIME_MISSING, absent.probe().status());
            assertTrue(desktop.asked.isEmpty());
        }
    }

    @Test
    @DisplayName("转写先登记在用再启动服务；启动失败把那句话交给调用方")
    void transcribeStartsTheServiceAndReportsWhyItCouldNot() throws Exception {
        try (var desktop = new com.checkba.testsupport.FakeDesktopServices()) {
            var starter = desktop.starter();
            var busyWhileStarting = new java.util.concurrent.atomic.AtomicBoolean();
            desktop.beforeAnswer = () -> busyWhileStarting.set(starter.inUse("asr-service"));
            desktop.failsToStart("asr-service", "Transcription could not start.");
            LocalAsrClient asr = client(null);
            org.springframework.test.util.ReflectionTestUtils.setField(asr, "starter", starter);
            assertEquals("Transcription could not start.", assertThrows(IllegalStateException.class,
                    () -> asr.transcribe(new java.io.File("synthetic.wav"))).getMessage());
            assertTrue(busyWhileStarting.get());
            assertFalse(starter.inUse("asr-service"));
        }
    }
}
