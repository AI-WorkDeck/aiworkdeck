// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

import com.checkba.plugin.api.HostQuotaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PluginHostQuotaTest {

    @Test
    @DisplayName("ai.request 窗口独立计数：10 次/分钟，超限抛 HostQuotaException，不影响工具窗口")
    void aiWindowIsIndependent() {
        PluginHostQuota quota = new PluginHostQuota();
        for (int i = 0; i < PluginHostQuota.DEFAULT_AI_LIMIT_PER_MINUTE; i++) {
            quota.acquireAi("p1");
        }
        assertThrows(HostQuotaException.class, () -> quota.acquireAi("p1"));
        // 工具窗口不受 ai 窗口影响；别的插件的 ai 窗口也不受影响
        assertDoesNotThrow(() -> quota.acquire("p1"));
        assertDoesNotThrow(() -> quota.acquireAi("p2"));
    }

    @Test
    @DisplayName("docs.* 窗口按 (插件, 用户) 计：300 次/分钟，超限抛 HostQuotaException")
    void docWindowPerUser() {
        PluginHostQuota quota = new PluginHostQuota();
        for (int i = 0; i < PluginHostQuota.DEFAULT_DOC_LIMIT_PER_MINUTE; i++) {
            quota.acquireDocs("p1", 1L);
        }
        assertThrows(HostQuotaException.class, () -> quota.acquireDocs("p1", 1L));
        assertDoesNotThrow(() -> quota.acquireDocs("p1", 2L));
        assertDoesNotThrow(() -> quota.acquireAi("p1"));
    }

    @Test
    @DisplayName("抽取调用窗口按 (插件, 发起人) 计：120 次/分钟，满了返回要等的毫秒数而不是抛错")
    void extractionWindowWaits() {
        PluginHostQuota quota = new PluginHostQuota();
        for (int i = 0; i < PluginHostQuota.DEFAULT_EXTRACTION_CALLS_PER_MINUTE; i++) {
            org.junit.jupiter.api.Assertions.assertEquals(0, quota.tryAcquireExtractionCall("p1", 1L));
        }
        long wait = quota.tryAcquireExtractionCall("p1", 1L);
        org.junit.jupiter.api.Assertions.assertTrue(wait > 0 && wait <= 60_000);
        org.junit.jupiter.api.Assertions.assertEquals(0, quota.tryAcquireExtractionCall("p1", 2L));
        // 共用的 ai.request 10 次/分钟窗口不受影响
        assertDoesNotThrow(() -> quota.acquireAi("p1"));
    }
}
