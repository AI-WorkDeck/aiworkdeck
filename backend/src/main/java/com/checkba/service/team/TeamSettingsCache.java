// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.team;

import com.checkba.service.SystemSettingService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;

/**
 * 团队设置在本机的只读缓存（dev-board#496）。缓存两件事：
 * 团队是否开了「共享项目名」，以及本所是否开启了工作量看板（dev-board#1890）。
 *
 * <p>为什么要缓存：日聚合跑在后台线程里，它要据此决定项目行带不带项目名。
 * 让它临时打一次官网，等于把「能不能上报」和「官网此刻通不通」绑在一起，
 * 而且失败时没有安全的默认值可选——所以改成「每次拉团队信息时顺手记下」，
 * 聚合侧只读本机。
 *
 * <p><b>读不到一律按 true</b>：维护者裁决（dev-board#496，2026-09-08）项目名默认随统计
 * 上云，管理者可在团队设置里关闭。权威值始终在官网，本机这份只是给聚合用的快照；
 * 一旦拉到权威值就会被 {@link #remember} 覆盖，这个默认值只在从没拉到过时生效。
 */
@Service
public class TeamSettingsCache {

    /** 团队是否允许项目名随日聚合上云。默认 true（管理者可关）。 */
    public static final String KEY_SHARE_PROJECT_NAMES = "team.shareProjectNames";

    /**
     * 本所是否开启了工作量看板（dev-board#1890，律所级同意）。官网按「入所看律所、未入所看本团队」
     * 算好放在 team 对象上，本机只照抄。<b>缺字段一律按 false</b>：旧官网不下发这个字段，
     * 开启 {@code team.usage.firm-opt-in.enabled} 后宁可不上报，也不替律所做主。
     */
    public static final String KEY_WORKLOAD_BOARD = "team.workloadBoardEnabled";
    public static final String KEY_WORKLOAD_BOARD_ENABLED_AT = "team.workloadBoardEnabledAt";
    public static final String KEY_TEAM_ID = "team.cached.teamId";
    public static final String KEY_FIRM_ID = "team.cached.firmId";
    public static final String KEY_FIRM_JOINED_AT = "team.cached.firmJoinedAt";
    public static final String KEY_CONSENT_EPOCH = "team.cached.consentEpoch";
    public static final String KEY_MY_JOINED_AT = "team.cached.myJoinedAt";
    public static final String KEY_USAGE_START_DATE = "team.cached.usageStartDate";
    public static final String KEY_MEMBER_CONSENT_REQUIRED = "team.cached.memberConsentRequired";

    private final SystemSettingService settings;

    public TeamSettingsCache(SystemSettingService settings) {
        this.settings = settings;
    }

    public boolean shareProjectNames() {
        return Boolean.parseBoolean(settings.get(KEY_SHARE_PROJECT_NAMES, "true"));
    }

    public boolean workloadBoardEnabled() {
        return Boolean.parseBoolean(settings.get(KEY_WORKLOAD_BOARD, "false"));
    }

    public Instant workloadBoardEnabledAt() {
        return parseInstant(settings.get(KEY_WORKLOAD_BOARD_ENABLED_AT, ""));
    }

    public String teamId() {
        return settings.get(KEY_TEAM_ID, "");
    }

    public String firmId() {
        return settings.get(KEY_FIRM_ID, "");
    }

    public Instant firmJoinedAt() {
        return parseInstant(settings.get(KEY_FIRM_JOINED_AT, ""));
    }

    public String firmJoinedAtRaw() {
        return settings.get(KEY_FIRM_JOINED_AT, "");
    }

    public String consentEpoch() {
        return settings.get(KEY_CONSENT_EPOCH, "");
    }

    public Instant myJoinedAt() {
        return parseInstant(settings.get(KEY_MY_JOINED_AT, ""));
    }

    /** 官网统一算好的起算日（YYYY-MM-DD）；旧官网或看板关闭时为 null。 */
    public java.time.LocalDate usageStartDate() {
        String raw = settings.get(KEY_USAGE_START_DATE, "");
        if (raw == null || raw.isBlank()) return null;
        try {
            return java.time.LocalDate.parse(raw.trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    public boolean memberConsentRequired() {
        return Boolean.parseBoolean(settings.get(KEY_MEMBER_CONSENT_REQUIRED, "false"));
    }

    public void clearMemberConsentRequired() {
        settings.set(KEY_MEMBER_CONSENT_REQUIRED, "false");
    }

    /** 服务端在上传途中返回 workload_board_off 时立即清掉本机看板开启缓存。 */
    public void clearWorkloadBoard() {
        settings.set(KEY_WORKLOAD_BOARD, "false");
        settings.set(KEY_WORKLOAD_BOARD_ENABLED_AT, "");
        settings.set(KEY_USAGE_START_DATE, "");
    }

    /**
     * 从官网返回的 team 对象里记下需要缓存的字段，不保留旧值。
     * 「共享项目名」缺失时按 true；「工作量看板」缺失时按 false。
     */
    public void remember(Map<?, ?> team) {
        boolean share = team == null || !Boolean.FALSE.equals(team.get("shareProjectNames"));
        settings.set(KEY_SHARE_PROJECT_NAMES, Boolean.toString(share));
        boolean board = team != null && Boolean.TRUE.equals(team.get("workloadBoardEnabled"));
        settings.set(KEY_WORKLOAD_BOARD, Boolean.toString(board));
        settings.set(KEY_WORKLOAD_BOARD_ENABLED_AT, board ? str(team.get("workloadBoardEnabledAt")) : "");
        settings.set(KEY_TEAM_ID, team == null ? "" : str(team.get("id")));
        settings.set(KEY_FIRM_ID, team == null ? "" : str(team.get("firmId")));
        settings.set(KEY_FIRM_JOINED_AT, team == null ? "" : str(team.get("firmJoinedAt")));
        settings.set(KEY_CONSENT_EPOCH, team == null ? "" : str(team.get("consentEpoch")));
    }

    /** 从完整的 GET /api/account/team 响应里记下 team 与成员级字段。 */
    public void rememberView(Map<?, ?> body) {
        Object rawTeam = body == null ? null : body.get("team");
        if (rawTeam instanceof Map<?, ?> team) {
            remember(team);
            settings.set(KEY_MY_JOINED_AT, str(body.get("myJoinedAt")));
            settings.set(KEY_USAGE_START_DATE, str(body.get("usageStartDate")));
            settings.set(KEY_MEMBER_CONSENT_REQUIRED,
                    Boolean.toString(Boolean.TRUE.equals(body.get("memberConsentRequired"))));
        } else {
            clear();
        }
    }

    /** 断开账户 / 退出团队后清回默认值。 */
    public void clear() {
        settings.set(KEY_SHARE_PROJECT_NAMES, "true");
        settings.set(KEY_WORKLOAD_BOARD, "false");
        settings.set(KEY_WORKLOAD_BOARD_ENABLED_AT, "");
        settings.set(KEY_TEAM_ID, "");
        settings.set(KEY_FIRM_ID, "");
        settings.set(KEY_FIRM_JOINED_AT, "");
        settings.set(KEY_CONSENT_EPOCH, "");
        settings.set(KEY_MY_JOINED_AT, "");
        settings.set(KEY_USAGE_START_DATE, "");
        settings.set(KEY_MEMBER_CONSENT_REQUIRED, "false");
    }

    private static String str(Object v) {
        return v instanceof String s ? s.trim() : "";
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Instant.parse(raw.trim());
        } catch (Exception ignored) {
            return null;
        }
    }
}
