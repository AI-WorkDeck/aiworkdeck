// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.team;

import com.checkba.service.SystemSettingService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 团队使用统计的本机开关与上报台账（dev-board#496）。
 *
 * <p><b>与匿名 telemetry 的开关物理分离，不复用 {@code TelemetrySettings}。</b>
 * 那一条通道的公开承诺是「安装标识与账户无关」（legal/PRIVACY.md、README、官网建表注释三处），
 * 团队统计恰恰相反——它带 {@code Bearer awdk_}、按账户落库。两个开关合并等于让用户
 * 在一个勾选框里同时同意两件性质完全不同的事。
 *
 * <p>默认 <b>关</b>：律所的使用数据要不要给管理者看，只能由机器主人显式打开。
 */
@Service
public class TeamUsageSettings {

    /** 总开关。默认 false——不打开就一个字节都不出本机。 */
    public static final String KEY_ENABLED = "team.usage.enabled";
    /** 最近一次开启本机共享开关的时刻（ISO-8601），关闭时清空（dev-board#1890 第 1 条：不补传同意之前或关闭期间）。 */
    public static final String KEY_ENABLED_AT = "team.usage.enabledAt";
    /** 本机当前同意所绑定的账户 / 团队 / 律所 / 归属纪元（dev-board#1890 第 2、3 条）。 */
    public static final String KEY_CONSENT_ACCOUNT_ID = "team.usage.consentAccountId";
    public static final String KEY_CONSENT_TEAM_ID = "team.usage.consentTeamId";
    public static final String KEY_CONSENT_FIRM_ID = "team.usage.consentFirmId";
    public static final String KEY_CONSENT_EPOCH = "team.usage.consentEpoch";
    /** 最近一次成功上报的时刻（ISO-8601），供设置页展示。 */
    public static final String KEY_LAST_UPLOAD_AT = "team.usage.lastUploadAt";
    /** 已确认上报的日期清单（逗号分隔的 ISO 日期），用于补传时跳过已传的日子。 */
    public static final String KEY_UPLOADED_DATES = "team.usage.uploadedDates";
    /** 升级前由老桌面（无 deviceId）上报过的日期快照：仅本机确需重传这些日子时带 replaceLegacy=true 原子替换 legacy 行。 */
    public static final String KEY_LEGACY_UPLOADED_DATES = "team.usage.legacyUploadedDates";
    public static final String KEY_LEGACY_LEDGER_RECORDED = "team.usage.legacyLedgerRecorded";

    /** 台账保留窗口：与补传窗口同为 30 天，超窗的日期会被裁掉，避免这一行无限增长。 */
    static final int RETENTION_DAYS = 30;

    private final SystemSettingService settings;

    public TeamUsageSettings(SystemSettingService settings) {
        this.settings = settings;
    }

    public boolean enabled() {
        return Boolean.parseBoolean(settings.get(KEY_ENABLED, "false"));
    }

    public void setEnabled(boolean value) {
        boolean wasEnabled = enabled();
        settings.set(KEY_ENABLED, Boolean.toString(value));
        if (value) {
            if (!wasEnabled || enabledAt() == null) {
                settings.set(KEY_ENABLED_AT, Instant.now().toString());
            }
        } else {
            // 关闭时清掉同意时刻：再次打开时按新时刻起算，关闭期间绝不补传。
            settings.set(KEY_ENABLED_AT, "");
        }
    }

    /** 最近一次打开共享开关的时刻；关着或未记录时为 null。 */
    public Instant enabledAt() {
        String raw = settings.get(KEY_ENABLED_AT, "");
        if (raw == null || raw.isBlank()) return null;
        try {
            return Instant.parse(raw.trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 记录本机同意所针对的账户 / 团队 / 律所 / 归属纪元。 */
    public void recordConsentScope(String accountId, String teamId, String firmId, String consentEpoch) {
        settings.set(KEY_CONSENT_ACCOUNT_ID, accountId == null ? "" : accountId.trim());
        settings.set(KEY_CONSENT_TEAM_ID, teamId == null ? "" : teamId.trim());
        settings.set(KEY_CONSENT_FIRM_ID, firmId == null ? "" : firmId.trim());
        settings.set(KEY_CONSENT_EPOCH, consentEpoch == null ? "" : consentEpoch.trim());
    }

    /** 清空同意归属范围（换账户 / 退团队 / 换团队 / 换律所时调用）。 */
    public void clearConsentScope() {
        settings.set(KEY_CONSENT_ACCOUNT_ID, "");
        settings.set(KEY_CONSENT_TEAM_ID, "");
        settings.set(KEY_CONSENT_FIRM_ID, "");
        settings.set(KEY_CONSENT_EPOCH, "");
    }

    public boolean hasConsentScope() {
        return !nonNull(settings.get(KEY_CONSENT_TEAM_ID, "")).isEmpty()
                || !nonNull(settings.get(KEY_CONSENT_ACCOUNT_ID, "")).isEmpty()
                || !nonNull(settings.get(KEY_CONSENT_EPOCH, "")).isEmpty();
    }

    /**
     * 判断当前账户 / 团队 / 律所 / 归属纪元是否与本机此前同意的范围发生了实质变化。
     * 尚未绑定任何范围时返回 false（由首次同步或开启开关时绑定）。
     */
    public boolean consentScopeDiffers(String accountId, String teamId, String firmId, String consentEpoch) {
        if (!hasConsentScope()) return false;
        String savedAccount = nonNull(settings.get(KEY_CONSENT_ACCOUNT_ID, ""));
        String savedTeam = nonNull(settings.get(KEY_CONSENT_TEAM_ID, ""));
        String savedFirm = nonNull(settings.get(KEY_CONSENT_FIRM_ID, ""));
        String savedEpoch = nonNull(settings.get(KEY_CONSENT_EPOCH, ""));

        String curAccount = nonNull(accountId);
        String curTeam = nonNull(teamId);
        String curFirm = nonNull(firmId);
        String curEpoch = nonNull(consentEpoch);

        if (!savedAccount.isEmpty() && !curAccount.isEmpty() && !savedAccount.equals(curAccount)) return true;
        if (!savedTeam.isEmpty() && !savedTeam.equals(curTeam)) return true;
        if (!savedFirm.equals(curFirm)) return true;
        if (!savedEpoch.isEmpty() && !curEpoch.isEmpty() && !savedEpoch.equals(curEpoch)) return true;
        return false;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s.trim();
    }

    /** 空串表示从未成功上报过（前端显示「尚未上报」，不要顶成某个时间）。 */
    public String lastUploadAt() {
        return settings.get(KEY_LAST_UPLOAD_AT, "");
    }

    public void markUploaded(LocalDate date) {
        Set<String> kept = uploadedDates().stream()
                .filter(d -> !d.isBefore(LocalDate.now().minusDays(RETENTION_DAYS)))
                .map(LocalDate::toString)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        kept.add(date.toString());
        settings.set(KEY_UPLOADED_DATES, String.join(",", kept));
        settings.set(KEY_LAST_UPLOAD_AT, Instant.now().toString());
    }

    public boolean alreadyUploaded(LocalDate date) {
        return uploadedDates().contains(date);
    }

    /** 断开/换账户时调用：台账是「已经传给<b>那个</b>账户」的记录，换了人必须从头传。 */
    public void resetLedger() {
        settings.set(KEY_UPLOADED_DATES, "");
        settings.set(KEY_LAST_UPLOAD_AT, "");
    }

    /**
     * 首次以新版桌面运行时检测是否从老桌面（0.99.0）原地升级：
     * 老桌面有 uploadedDates / lastUploadAt 但没有 enabledAt，把这些日期快照到 legacyUploadedDates。
     * 正常情况下新版沿用 uploadedDates 跳过它们不重传；若后续确实需要重传其中某日，则带 replaceLegacy=true 替换 legacy 行。
     */
    public void snapshotLegacyLedgerIfNeeded() {
        if (Boolean.parseBoolean(settings.get(KEY_LEGACY_LEDGER_RECORDED, "false"))) return;
        Set<LocalDate> existing = uploadedDates();
        if (enabledAt() == null && !lastUploadAt().isEmpty() && !existing.isEmpty()) {
            String joined = existing.stream().map(LocalDate::toString).collect(Collectors.joining(","));
            settings.set(KEY_LEGACY_UPLOADED_DATES, joined);
        }
        settings.set(KEY_LEGACY_LEDGER_RECORDED, "true");
    }

    public boolean isLegacyUploadedDate(LocalDate date) {
        return legacyUploadedDates().contains(date);
    }

    public void clearLegacyUploadedDate(LocalDate date) {
        Set<LocalDate> cur = legacyUploadedDates();
        if (!cur.remove(date)) return;
        String joined = cur.stream().map(LocalDate::toString).collect(Collectors.joining(","));
        settings.set(KEY_LEGACY_UPLOADED_DATES, joined);
    }

    /** 换账户、换团队或换律所时清空老版本日期快照，避免把旧归属的替换标记带到新归属。 */
    public void clearLegacyLedger() {
        settings.set(KEY_LEGACY_UPLOADED_DATES, "");
    }

    Set<LocalDate> legacyUploadedDates() {
        return parseDateList(settings.get(KEY_LEGACY_UPLOADED_DATES, ""));
    }

    Set<LocalDate> uploadedDates() {
        return parseDateList(settings.get(KEY_UPLOADED_DATES, ""));
    }

    private static Set<LocalDate> parseDateList(String raw) {
        Set<LocalDate> out = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) return out;
        for (String part : raw.split(",")) {
            String token = part.trim();
            if (token.isEmpty()) continue;
            try {
                out.add(LocalDate.parse(token));
            } catch (Exception ignored) {
                // 手工改坏的行不该让整条上报链挂掉，跳过即可（最坏结果是那天重传一次，幂等）
            }
        }
        return out;
    }
}
