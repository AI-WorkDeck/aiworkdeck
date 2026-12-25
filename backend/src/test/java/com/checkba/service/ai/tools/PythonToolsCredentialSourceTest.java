// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.SystemSettingService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 注入 Python 子进程的外部服务凭证必须<b>库优先、yml 兜底</b>，与同一批凭证的 Java 侧调用方
 * （{@code TushareService} / {@code QichachaService}）同源。
 *
 * <p>护栏的由来：这里早先只读 {@code @Value}，而用户在「系统管理 → 外部服务」填的企查查 /
 * Tushare 凭证写进的是 {@code system_setting}。两边不同源的后果很隐蔽——脚本拿到空值不会报
 * 「未配置」，只是查不到数据，AI 据此回答「没有查到该公司的信息」，看起来像数据源没有。
 *
 * <p>只钉 BYOK 档。platform 档下这三个变量刻意不注入（改走 Java 侧一等工具经平台网关，
 * 见设计文档 §5.5，随 P4 落地），那条口径由 P4 自己的测试守，这里不重复、也不预先冻结。
 */
class PythonToolsCredentialSourceTest {

    /** 工具方法本身不碰 legalTools / webTools，与 {@code RealToolBeans} 一样传 null 即可。 */
    private static PythonTools toolsWith(Map<String, String> rows,
                                         String ymlTushareToken,
                                         String ymlQichachaKey,
                                         String ymlQichachaSecret) {
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return rows.containsKey(key) ? rows.get(key) : inv.getArgument(1);
        });
        // 档位解析恒回 byok：本类验的是**取值来源**（库优先），与档位过滤是两件事。
        com.checkba.service.platform.ExternalProviderResolver resolver =
                new com.checkba.service.platform.ExternalProviderResolver(settings, true);
        PythonTools tools = new PythonTools(null, null, settings, resolver);
        ReflectionTestUtils.setField(tools, "tushareToken", ymlTushareToken);
        ReflectionTestUtils.setField(tools, "qichachaKey", ymlQichachaKey);
        ReflectionTestUtils.setField(tools, "qichachaSecret", ymlQichachaSecret);
        return tools;
    }

    @Test
    @DisplayName("BYOK 档：设置页填过的凭证必须盖过 yml 默认值")
    void databaseValuesWinOverYamlDefaults() {
        Map<String, String> rows = new HashMap<>();
        rows.put("external.qichacha.provider", "byok");
        rows.put("external.tushare.provider", "byok");
        rows.put("external.tushare.token", "db-tushare-token");
        rows.put("external.qichacha.key", "db-qichacha-key");
        rows.put("external.qichacha.secret", "db-qichacha-secret");

        Map<String, String> env = toolsWith(rows, "yml-tushare-token", "yml-qichacha-key", "yml-qichacha-secret")
                .resolveExternalCredentials();

        assertEquals("db-tushare-token", env.get("TUSHARE_TOKEN"));
        assertEquals("db-qichacha-key", env.get("QICHACHA_KEY"));
        assertEquals("db-qichacha-secret", env.get("QICHACHA_SECRET"));
    }

    @Test
    @DisplayName("库里没写过时回落 yml——靠配置文件供凭证的存量部署不能被打断")
    void yamlDefaultsRemainTheFallback() {
        Map<String, String> env =
                toolsWith(new HashMap<>(), "yml-tushare-token", "yml-qichacha-key", "yml-qichacha-secret")
                        .resolveExternalCredentials();

        assertEquals("yml-tushare-token", env.get("TUSHARE_TOKEN"));
        assertEquals("yml-qichacha-key", env.get("QICHACHA_KEY"));
        assertEquals("yml-qichacha-secret", env.get("QICHACHA_SECRET"));
    }

    @Test
    @DisplayName("哪儿都没配时是空串，不能把 \"null\" 当 token 传进容器")
    void unconfiguredCredentialsBecomeEmptyStrings() {
        Map<String, String> env = toolsWith(new HashMap<>(), null, null, null).resolveExternalCredentials();

        assertEquals("", env.get("TUSHARE_TOKEN"));
        assertEquals("", env.get("QICHACHA_KEY"));
        assertEquals("", env.get("QICHACHA_SECRET"));
    }

    @Test
    @DisplayName("凭证值不得出现在 docker argv（会进日志与 ps），只经子进程环境变量透传")
    void secretsTravelThroughEnvironmentNotArgv() throws Exception {
        java.util.concurrent.atomic.AtomicReference<ProcessBuilder> captured =
                new java.util.concurrent.atomic.AtomicReference<>();
        PythonTools tools = new PythonTools(null, null, null, null) {
            @Override boolean dockerReady() { return true; }
            @Override public Map<String, String> injectableCredentials() {
                return Map.of("TUSHARE_TOKEN", "secret-123");
            }
            @Override Process startSandbox(ProcessBuilder builder) {
                captured.set(builder);
                Process process = mock(Process.class);
                when(process.isAlive()).thenReturn(false);
                when(process.exitValue()).thenReturn(0);
                when(process.getInputStream()).thenReturn(java.io.InputStream.nullInputStream());
                when(process.getErrorStream()).thenReturn(java.io.InputStream.nullInputStream());
                return process;
            }
        };

        tools.run_python("print(1)");

        ProcessBuilder pb = captured.get();
        assertNotNull(pb, "应已启动沙箱");
        for (String arg : pb.command()) {
            assertFalse(arg.contains("secret-123"), "argv 泄露凭证: " + arg);
        }
        assertTrue(pb.command().contains("TUSHARE_TOKEN"));
        assertEquals("secret-123", pb.environment().get("TUSHARE_TOKEN"));
    }

    /** 三个外部服务凭证都配好、Docker 也可用的实例；启动容器只记下来，不真跑。 */
    private static PythonTools instance(boolean localMode, java.util.concurrent.atomic.AtomicReference<ProcessBuilder> started) {
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return key.endsWith(".provider") ? "byok" : "instance-value-of-" + key;
        });
        return new PythonTools(null, null, settings,
                new com.checkba.service.platform.ExternalProviderResolver(settings, localMode)) {
            @Override boolean dockerReady() { return true; }
            @Override Process startSandbox(ProcessBuilder builder) {
                started.set(builder);
                Process process = mock(Process.class);
                when(process.isAlive()).thenReturn(false);
                when(process.exitValue()).thenReturn(0);
                when(process.getInputStream()).thenReturn(java.io.InputStream.nullInputStream());
                when(process.getErrorStream()).thenReturn(java.io.InputStream.nullInputStream());
                return process;
            }
        };
    }

    /** 登记的是真实的工具类（匿名子类没有 @Tool 方法）；Docker 状态直接置为可用。 */
    private static com.checkba.service.ai.ToolRegistry registry(boolean localMode) {
        SystemSettingService settings = mock(SystemSettingService.class);
        PythonTools tools = new PythonTools(null, null, settings,
                new com.checkba.service.platform.ExternalProviderResolver(settings, localMode));
        ReflectionTestUtils.setField(tools, "dockerAvailable", true);
        var registry = new com.checkba.service.ai.ToolRegistry(java.util.List.of(tools),
                new com.checkba.service.ai.PluginService(), new com.checkba.service.ai.ClientCapabilityService());
        registry.init();
        return registry;
    }

    private static boolean offered(com.checkba.service.ai.ToolRegistry registry) {
        return registry.getAllSpecifications().stream().anyMatch(s -> "run_python".equals(s.name()));
    }

    @Test
    @DisplayName("服务器模式：不提供、不执行，并如实说明")
    void aServerRunsNoScripts() {
        var registry = registry(false);
        assertFalse(offered(registry));
        String named = registry.execute("run_python", "{\"code\":\"print(1)\"}",
                new ToolContext(1L, "c", 1L, "m")).output();
        var started = new java.util.concurrent.atomic.AtomicReference<ProcessBuilder>();
        for (String out : java.util.List.of(named, instance(false, started).run_python("print(1)"))) {
            assertTrue(out.startsWith("Error") && out.contains("服务器上不能运行代码"), out);
        }
        assertEquals(null, started.get());
    }

    @Test
    @DisplayName("是否桌面版以 desktop profile 为准")
    void theDesktopProfileDecides() {
        var started = new java.util.concurrent.atomic.AtomicReference<ProcessBuilder>();
        PythonTools tools = instance(true, started);
        var environment = new org.springframework.mock.env.MockEnvironment().withProperty("security.local-mode", "true");
        tools.setEnvironment(environment);
        assertFalse(tools.isAvailable());
        assertTrue(tools.run_python("print(1)").contains("服务器上不能运行代码"));
        assertEquals(null, started.get());
        environment.setActiveProfiles("desktop");
        assertTrue(tools.isAvailable());
    }

    @Test
    @DisplayName("服务器模式：实例的外部服务凭证不交给脚本环境")
    void aServerPassesNoCredentialsToTheScript() {
        assertEquals(Map.of(), instance(false, new java.util.concurrent.atomic.AtomicReference<>()).injectableCredentials());
    }

    @Test
    @DisplayName("单人桌面版照常：下发，调用时启动容器")
    void theDesktopStillRunsScripts() {
        assertTrue(offered(registry(true)));
        var started = new java.util.concurrent.atomic.AtomicReference<ProcessBuilder>();
        String out = instance(true, started).run_python("print(1)");
        assertFalse(out.startsWith("Error"), out);
        assertNotNull(started.get());
        assertTrue(started.get().command().contains("script.py"));
        assertFalse(String.join(" ", started.get().command()).contains("instance-value"));
    }
}
