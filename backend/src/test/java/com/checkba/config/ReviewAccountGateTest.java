// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 审核账号旁路。这是认证旁路，所以「关着的时候确实是关的」比「开着的时候能用」
 * 更值得测——前者错了是安全事故，后者错了只是审核员登不进去。
 */
class ReviewAccountGateTest {

    @Test
    @DisplayName("两项都空 = 关闭，任何标识与码都不放行")
    void disabledByDefault() {
        ReviewAccountGate gate = new ReviewAccountGate("", "");
        assertFalse(gate.enabled());
        assertFalse(gate.matches("appreview@example.com"));
        assertFalse(gate.accepts("appreview@example.com", "246813"));
    }

    @Test
    @DisplayName("只配了一半也算关闭，不存在半开状态")
    void halfConfiguredIsDisabled() {
        assertFalse(new ReviewAccountGate("appreview@example.com", "").enabled());
        assertFalse(new ReviewAccountGate("", "246813").enabled());
        assertFalse(new ReviewAccountGate(null, null).enabled());
    }

    @Test
    @DisplayName("码不是 6 位数字就拒绝启动")
    void refusesToStartOnMalformedCode() {
        assertThrows(IllegalStateException.class, () -> new ReviewAccountGate("a@b.com", "12345"));
        assertThrows(IllegalStateException.class, () -> new ReviewAccountGate("a@b.com", "abcdef"));
        assertThrows(IllegalStateException.class, () -> new ReviewAccountGate("a@b.com", "1234567"));
        assertDoesNotThrow(() -> new ReviewAccountGate("a@b.com", "123456"));
    }

    @Test
    @DisplayName("只对配置里列出的标识生效")
    void onlyMatchesConfiguredIdentity() {
        ReviewAccountGate gate = new ReviewAccountGate("appreview@example.com", "246813");
        assertTrue(gate.matches("appreview@example.com"));
        assertTrue(gate.matches("  AppReview@Example.com  "), "大小写与空白应被规范化");
        assertFalse(gate.matches("someoneelse@example.com"));
        assertFalse(gate.matches(""));
        assertFalse(gate.matches(null));
    }

    @Test
    @DisplayName("逗号分隔的多个标识共用同一个码：Apple 用邮箱、微信用手机号，两家并存")
    void matchesEveryConfiguredIdentity() {
        ReviewAccountGate gate = new ReviewAccountGate("appreview@example.com, 13800138000 ", "246813");
        assertTrue(gate.accepts("appreview@example.com", "246813"));
        assertTrue(gate.accepts("13800138000", "246813"), "加进来的手机号不该挤掉原有的邮箱");
        assertFalse(gate.accepts("13900000000", "246813"), "没列出的标识拿到码也不放行");
    }

    @Test
    @DisplayName("列表里的空项被丢弃，全空等于关闭")
    void ignoresBlankEntries() {
        ReviewAccountGate gate = new ReviewAccountGate("a@b.com,,  ,", "246813");
        assertTrue(gate.enabled());
        assertTrue(gate.matches("a@b.com"));
        assertFalse(gate.matches(""), "空标识永远不是审核账号");
        assertFalse(new ReviewAccountGate(" , ,", "246813").enabled());
    }

    @Test
    @DisplayName("认标识也要认码：标识对码错、码对标识错，都不放行")
    void requiresBothIdentityAndCode() {
        ReviewAccountGate gate = new ReviewAccountGate("13800000000", "246813");
        assertTrue(gate.accepts("13800000000", "246813"));
        assertTrue(gate.accepts("13800000000", " 246813 "));
        assertFalse(gate.accepts("13800000000", "000000"), "码错不该放行");
        assertFalse(gate.accepts("13900000000", "246813"), "别的号码拿到码也不该放行");
        assertFalse(gate.accepts("13800000000", null));
    }

    private static final String LIMIT_LINE = "review account: daily wrong-code limit reached";

    private static void wrong(ReviewAccountGate gate, String id, int times) {
        for (int i = 0; i < times; i++) assertFalse(gate.accepts(id, "000000"));
    }

    @Test
    @DisplayName("每日错误次数上限按自然日计")
    void dailyWrongCodeLimitResetsOnTheNextDay() {
        AtomicReference<LocalDate> day = new AtomicReference<>(LocalDate.of(2026, 12, 24));
        ReviewAccountGate gate = new ReviewAccountGate("a@b.com,13800000000", "246813", 20, day::get);
        wrong(gate, "a@b.com", 19);
        assertTrue(gate.accepts("a@b.com", "246813"));
        wrong(gate, "a@b.com", 1);
        assertFalse(gate.accepts("a@b.com", "246813"), "已到上限");
        assertTrue(gate.accepts("13800000000", "246813"), "每个标识单独计");
        day.set(day.get().plusDays(1));
        assertTrue(gate.accepts("a@b.com", "246813"), "次日清零");
    }

    @Test
    @DisplayName("上限可配置；小于 1 拒绝启动；空码不计入；未启用时不校验")
    void limitIsConfigurable() {
        ReviewAccountGate gate = new ReviewAccountGate("a@b.com", "246813", 3);
        for (int i = 0; i < 50; i++) assertFalse(gate.accepts("a@b.com", i % 2 == 0 ? " " : null));
        wrong(gate, "a@b.com", 2);
        assertTrue(gate.accepts("a@b.com", "246813"));
        wrong(gate, "a@b.com", 1);
        assertFalse(gate.accepts("a@b.com", "246813"));
        assertThrows(IllegalStateException.class, () -> new ReviewAccountGate("a@b.com", "246813", 0));
        assertDoesNotThrow(() -> new ReviewAccountGate("", "", 0));
    }

    @Test
    @DisplayName("手动清零后立即恢复")
    void resetRestoresTheCode() {
        ReviewAccountGate gate = new ReviewAccountGate("a@b.com", "246813", 3);
        wrong(gate, "a@b.com", 3);
        assertFalse(gate.accepts("a@b.com", "246813"));
        gate.resetWrongCodes();
        assertTrue(gate.accepts("a@b.com", "246813"));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("到上限只写一行固定文字与次数，不带标识")
    void limitIsLoggedOnceWithoutTheIdentity(CapturedOutput out) {
        String email = "reviewer@example.test";
        String phone = "13800000000";
        ReviewAccountGate gate = new ReviewAccountGate(email + "," + phone, "246813", 20, () -> LocalDate.of(2026, 12, 24));
        // 分别让邮箱与手机号先触达上限（中间清零），验证两类标识都不会写进日志
        for (String[] order : new String[][]{{email, phone}, {phone, email}}) {
            int from = out.getAll().length();
            wrong(gate, order[0], 200);
            wrong(gate, order[1], 200);
            String logged = out.getAll().substring(from);
            List<String> gateLines = logged.lines()
                    .filter(l -> l.contains("ReviewAccountGate") || l.contains(LIMIT_LINE))
                    .toList();
            assertEquals(1, gateLines.size(), logged);
            String line = gateLines.get(0);
            assertTrue(line.contains("WARN") && line.contains(LIMIT_LINE + " (20)"), logged);
            // 核对完整合成手机号与账号标识（不查裸 "138"，避免进程号 4138 或时间戳 .138 误报）；
            // 同时剥掉日志前缀后精确核对消息正文，避免脱敏片段（如 138****0000）泄露漏检。
            assertFalse(logged.contains(email) || logged.contains("reviewer") || logged.contains("example.test")
                    || logged.contains(phone), logged);
            String message = line.replaceFirst("^.*ReviewAccountGate\\s*(?::|--)\\s*", "");
            assertEquals(LIMIT_LINE + " (20)", message, logged);
            gate.resetWrongCodes();
        }
    }

    @Test
    @DisplayName("设置项从配置读取，默认 20")
    void limitBindsFromProperties() {
        for (int limit : new int[]{20, 7}) {
            var ctx = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
            var props = new java.util.HashMap<String, Object>(java.util.Map.of("auth.review-account.identity", "a@b.com", "auth.review-account.code", "246813"));
            if (limit != 20) props.put("auth.review-account.max-wrong-codes-per-day", limit);
            ctx.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("t", props));
            ctx.register(org.springframework.context.support.PropertySourcesPlaceholderConfigurer.class, ReviewAccountGate.class);
            ctx.refresh();
            ReviewAccountGate gate = ctx.getBean(ReviewAccountGate.class);
            wrong(gate, "a@b.com", limit - 1);
            assertTrue(gate.accepts("a@b.com", "246813"));
            wrong(gate, "a@b.com", 1);
            assertFalse(gate.accepts("a@b.com", "246813"));
            ctx.close();
        }
    }
}
