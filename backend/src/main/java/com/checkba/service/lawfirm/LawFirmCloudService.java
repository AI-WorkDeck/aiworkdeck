// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.lawfirm;

import com.checkba.model.entity.lawfirm.LawFirmCloudSettings;
import com.checkba.repository.lawfirm.LawFirmCloudSettingsRepository;
import com.checkba.service.LangText;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * 律所云端统一入口（服务端；与利冲协作同在官方协作服务 / 自建团队服务器上，路径 {@code /api/lawfirm/cloud}）。
 *
 * <ul>
 *   <li>身份：每次调用先经 {@link LawFirmAuthority#current} 从账户名录解析律所与是否律所管理员，不信任客户端传来的身份；</li>
 *   <li>开关：每个律所一行 {@link LawFirmCloudSettings}，每个已登记功能一个开关，默认关闭，只有律所管理员能改；
 *       开关关闭时该功能的全部动作一律拒绝（读开关本身除外）；</li>
 *   <li>分发：动作名 {@code <功能键>.<动作>} 交给登记了该功能键的 {@link LawFirmCloudFeature}；任何包里的 Spring Bean
 *       实现该接口即自动登记（客户与主体、计时工时、投标材料……），桌面端网关白名单也来自同一登记表；</li>
 *   <li>并发：开关与各功能的记录都带乐观版本，界面带 expectedVersion，见 {@link LawFirmCloudVersions}。</li>
 * </ul>
 */
@Service
public class LawFirmCloudService implements LawFirmCloudSwitches {

    public static final String SETTINGS_GET = "cloud.settings.get";
    public static final String SETTINGS_SET = "cloud.settings.set";
    /** 律所管理员审计日志（S20）：只给本所律所管理员，读本所的行；不受功能开关约束（审计一直开着）。 */
    public static final String AUDIT_LIST = "cloud.audit.list";
    public static final String AUDIT_VERIFY = "cloud.audit.verify";
    /** 负责人注销后等律所指定负责人的案卷（dev-board#2715）：同样不受功能开关约束，也不开放给任何插件。 */
    public static final String OWNERLESS = "cloud.ownerless.";
    /** 开关读写只给律所管理插件（唯一的开关界面）。 */
    public static final String SETTINGS_PLUGIN = "lawfirm-management";
    private static final Set<String> OWNERLESS_ACTIONS = Set.of(OWNERLESS + "list", OWNERLESS + "addMember", OWNERLESS + "assign");
    /** 功能键：小写字母开头，2–24 位小写字母、数字或连字符；"cloud" 保留给开关读写本身。 */
    static final java.util.regex.Pattern FEATURE_KEY = java.util.regex.Pattern.compile("[a-z][a-z0-9-]{1,23}");

    private final LawFirmAuthority authority;
    private final LawFirmCloudSettingsRepository settings;
    private final ObjectProvider<LawFirmCloudFeature> features;

    public LawFirmCloudService(LawFirmAuthority authority, LawFirmCloudSettingsRepository settings, ObjectProvider<LawFirmCloudFeature> features) {
        this.authority = authority;
        this.settings = settings;
        this.features = features;
    }

    private com.checkba.service.audit.FirmAuditLog audit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAudit(com.checkba.service.audit.FirmAuditLog audit) { this.audit = audit; }

    private ObjectProvider<com.checkba.service.account.ProjectHandoverService> handover;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setHandover(ObjectProvider<com.checkba.service.account.ProjectHandoverService> handover) { this.handover = handover; }

    /** 已登记的功能（按功能键）。 */
    public Map<String, LawFirmCloudFeature> registry() {
        Map<String, LawFirmCloudFeature> out = new LinkedHashMap<>();
        features.orderedStream().forEach(f -> {
            if (f.key() == null || !FEATURE_KEY.matcher(f.key()).matches() || "cloud".equals(f.key())) {
                throw new IllegalStateException("Invalid law firm cloud feature key: " + f.key());
            }
            if (out.put(f.key(), f) != null) throw new IllegalStateException("Duplicate law firm cloud feature: " + f.key());
        });
        return out;
    }

    /** 动作名属于哪个功能；开关读写返回 "cloud"；不认识返回 null。供服务端分发与桌面端网关白名单共用。 */
    public String featureOf(String action) {
        if (action == null) return null;
        if (SETTINGS_GET.equals(action) || SETTINGS_SET.equals(action) || AUDIT_LIST.equals(action) || AUDIT_VERIFY.equals(action)
                || OWNERLESS_ACTIONS.contains(action)) return "cloud";
        int dot = action.indexOf('.');
        if (dot <= 0 || dot == action.length() - 1) return null;
        String key = action.substring(0, dot);
        return registry().containsKey(key) ? key : null;
    }

    /** 某插件能否经插件桥调用该动作：开关读写只给律所管理插件；功能动作只给该功能声明的插件。 */
    public boolean pluginMayCall(String pluginId, String action) {
        String feature = featureOf(action);
        if (feature == null || pluginId == null || action.startsWith(OWNERLESS)) return false;
        if ("cloud".equals(feature)) return SETTINGS_PLUGIN.equals(pluginId);
        return registry().get(feature).pluginIds().contains(pluginId);
    }

    @Transactional
    public Map<String, Object> execute(Long userId, String action, Map<String, Object> raw) {
        try {
            return executeChecked(userId, action, raw);
        } catch (LawFirmAuthority.AccessDenied denied) {
            // 跨所 / 非本所成员 / 非管理员改开关：记「权限拒绝」（同人同资源 10 分钟一条）
            if (audit != null) audit.recordDenied(userId, "firm-cloud:" + action, "not_permitted");
            throw denied;
        }
    }

    private Map<String, Object> executeChecked(Long userId, String action, Map<String, Object> raw) {
        String feature = featureOf(action);
        if (feature == null) throw new IllegalArgumentException(LangText.of("不支持的律所云端操作", "Unsupported law firm cloud action"));
        LawFirmAuthority.Member me = authority.current(userId);
        Map<String, Object> p = raw == null ? Map.of() : raw;
        if ("cloud".equals(feature)) {
            if (AUDIT_LIST.equals(action) || AUDIT_VERIFY.equals(action)) return auditRead(me, action, p);
            if (action.startsWith(OWNERLESS)) return handover.getObject().firmAction(userId, action.substring(OWNERLESS.length()), p);
            return SETTINGS_GET.equals(action) ? view(me) : set(me, p);
        }
        if (!enabled(row(me.firmId()), feature)) {
            throw new IllegalStateException(LangText.of("本所尚未开启该云端功能，请律所管理员在律所管理「律所云端」中开启",
                    "This cloud feature is not enabled for your firm; a firm administrator can enable it under Firm cloud in Law Firm Management"));
        }
        return registry().get(feature).execute(me, action, p);
    }

    /** 本律所是否开启了某功能（供各功能在自己的服务里复核）。 */
    public boolean isEnabled(String firmId, String feature) {
        return firmId != null && feature != null && enabled(row(firmId), feature);
    }

    @Override
    public boolean enabled(String firmId, String feature) {
        return isEnabled(firmId, feature);
    }

    private LawFirmCloudSettings row(String firmId) {
        return settings.findById(firmId).orElseGet(() -> {
            LawFirmCloudSettings s = new LawFirmCloudSettings();
            s.setFirmId(firmId);
            return s;
        });
    }

    private static Set<String> enabledSet(LawFirmCloudSettings s) {
        Set<String> out = new TreeSet<>();
        if (s.getEnabledFeatures() != null) {
            for (String k : s.getEnabledFeatures().split(",")) if (!k.isBlank()) out.add(k.trim());
        }
        return out;
    }

    private static boolean enabled(LawFirmCloudSettings s, String feature) {
        return enabledSet(s).contains(feature);
    }

    /**
     * 给界面看的版本：还没有这一行时为 0，存过之后为 JPA 版本 + 1。
     * JPA 新插入的行版本也是 0，若直接暴露，两位管理员从「无记录」同时开关时会都通过校验。
     */
    private static long shownVersion(LawFirmCloudSettings s) {
        return s.getUpdatedAt() == null ? 0 : s.getVersion() + 1;
    }

    private Map<String, Object> view(LawFirmAuthority.Member me) {
        LawFirmCloudSettings s = row(me.firmId());
        Map<String, Object> switches = new LinkedHashMap<>();
        Map<String, Object> labels = new LinkedHashMap<>();
        for (Map.Entry<String, LawFirmCloudFeature> f : registry().entrySet()) {
            switches.put(f.getKey(), enabled(s, f.getKey()));
            labels.put(f.getKey(), Map.of("names", f.getValue().names(), "descriptions", f.getValue().descriptions()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("firmAdmin", me.firmAdmin());
        out.put("name", me.name());
        out.put("version", shownVersion(s));
        out.put("switches", switches);
        out.put("features", new ArrayList<>(registry().keySet()));
        out.put("labels", labels);
        out.put("updatedAt", s.getUpdatedAt() == null ? null : s.getUpdatedAt().toString());
        return out;
    }

    private Map<String, Object> set(LawFirmAuthority.Member me, Map<String, Object> p) {
        if (!me.firmAdmin()) throw LawFirmAuthority.denied();
        String feature = p.get("feature") == null ? "" : String.valueOf(p.get("feature"));
        if (!registry().containsKey(feature)) throw new IllegalArgumentException(LangText.of("不支持的律所云端功能", "Unsupported law firm cloud feature"));
        Object en = p.get("enabled");
        if (!(en instanceof Boolean)) throw new IllegalArgumentException(LangText.of("缺少开关状态", "Missing switch state"));
        boolean on = (Boolean) en;
        LawFirmCloudSettings s = row(me.firmId());
        // 与界面所见版本不一致即拒绝（两位管理员同时改开关）
        LawFirmCloudVersions.check(p, shownVersion(s));
        Set<String> set = enabledSet(s);
        if (on) set.add(feature); else set.remove(feature);
        s.setEnabledFeatures(String.join(",", set));
        s.setUpdatedBy(me.userId());
        s.setUpdatedAt(Instant.now());
        settings.saveAndFlush(s);
        long purged = 0;
        if (!on && Boolean.TRUE.equals(p.get("purge"))) {
            purged = registry().get(feature).purge(me.firmId());
        }
        if (audit != null) {
            audit.record(com.checkba.service.audit.FirmAuditLog.event("SETTINGS", "FIRM_CLOUD_SWITCH_CHANGED").actor(me.userId())
                    .target("FIRM_CLOUD_FEATURE", feature, feature).detail("enabled", on).detail("purgedRows", purged));
        }
        Map<String, Object> out = new LinkedHashMap<>(view(me));
        out.put("purged", purged);
        return out;
    }

    private Map<String, Object> auditRead(LawFirmAuthority.Member me, String action, Map<String, Object> p) {
        if (!me.firmAdmin()) {
            if (audit != null) audit.recordDenied(me.userId(), "firm-cloud:" + action, "not_firm_admin");
            throw new IllegalArgumentException(LangText.of("无权查看：审计日志仅限律所管理员", "Not permitted: the audit log is limited to firm administrators"));
        }
        if (audit == null || !audit.enabled()) throw new IllegalStateException(LangText.of("本服务器未开启审计日志", "The audit log is not enabled on this server"));
        return AUDIT_LIST.equals(action) ? audit.list(me.firmId(), p) : audit.verify(me.firmId());
    }
}
