// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.telemetry;

import com.checkba.service.SystemSettingService;
import com.checkba.service.pack.BuildProfile;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 埋点上报开关（设计 §5.7）。语义：只控制「出本机」，本地账本永远记录。
 * - telemetry.rollup.enabled 缺省 true：分享匿名日聚合计数；洁净版（dev-board#1941）缺省 false，律所采购要的是主动开启
 * - telemetry.events.enabled 缺省 false：分享脱敏事件流（Tier 2）
 */
@Service
public class TelemetrySettings {

    public static final String KEY_ROLLUP = "telemetry.rollup.enabled";
    public static final String KEY_EVENTS = "telemetry.events.enabled";
    /** Tier 2 事件上报游标，每站点一个（键后加 .站点）：该站点已成功上报到的最后一条事件时间（ISO-8601）。 */
    public static final String KEY_EVENTS_CURSOR = "telemetry.events.cursor";

    /** When daily totals were last sent without a definite answer, one per site; empty once answered (dev-board#3198). */
    static final String KEY_ROLLUP_SENT_AT = "telemetry.rollup.sentAt";

    private final SystemSettingService settings;

    public TelemetrySettings(SystemSettingService settings) {
        this.settings = settings;
    }

    public boolean rollupEnabled() {
        return Boolean.parseBoolean(settings.get(KEY_ROLLUP, BuildProfile.isClean() ? "false" : "true"));
    }

    public boolean eventsEnabled() {
        return Boolean.parseBoolean(settings.get(KEY_EVENTS, "false"));
    }

    /** 缺省或无法解析时回到 EPOCH（调用方再与「最近一天」取较大者）。 */
    public Instant eventsCursor(String site) {
        try {
            return Instant.parse(settings.get(KEY_EVENTS_CURSOR + "." + site, ""));
        } catch (Exception e) {
            return Instant.EPOCH;
        }
    }

    public void setEventsCursor(String site, Instant ts) {
        settings.set(KEY_EVENTS_CURSOR + "." + site, ts.toString());
    }

    /** The site keeps the last copy to arrive: while an older one may still arrive, a newer one must wait. */
    public boolean rollupMayStillArrive(String site) {
        return com.checkba.service.BackgroundRetry.mayStillArrive(settings.get(KEY_ROLLUP_SENT_AT + "." + site, ""));
    }

    public void setRollupSentAt(String site, Instant ts) {
        settings.set(KEY_ROLLUP_SENT_AT + "." + site, ts == null ? "" : ts.toString());
    }

    public void setRollupEnabled(boolean v) {
        settings.set(KEY_ROLLUP, Boolean.toString(v));
    }

    public void setEventsEnabled(boolean v) {
        settings.set(KEY_EVENTS, Boolean.toString(v));
    }
}
