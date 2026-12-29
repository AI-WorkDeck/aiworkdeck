// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.team;

import com.checkba.service.LocalIdentityService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 团队使用统计的上报（dev-board#496，设计 §5/§7）。节奏照 {@code TelemetryUploadService}：
 * 启动一次守护线程 + 每 24 小时一次，失败静默、下轮补传（窗口 30 天）。
 *
 * <p><b>四道闸，缺一不发</b>（顺序即判定顺序，最省事的先判）：
 * <ol>
 *   <li>本机开关 {@code team.usage.enabled} —— 默认关，机器主人不点就一个字节都不出去；</li>
 *   <li>local-mode —— server 模式（团队案件库 / 插件云实例）下账户是<b>机器级</b>状态，
 *       而使用数据是<b>每个租户各自的</b>，照发会把全服所有人的活动记在管理员账户名下；</li>
 *   <li>账户已连接 —— 没有 awdk_ 就没有身份，官网也认不出这是谁的数据；</li>
 *   <li>确实在某个团队里 —— 不在团队里上报没有任何接收方，白发一次请求还平添一条服务端记录。</li>
 * </ol>
 *
 * <p>功能开关 {@code team.usage.firm-opt-in.enabled}（默认开，dev-board#1890）启用额外的
 * <b>律所级同意</b>：官网下发的 {@code team.workloadBoardEnabled} 不是 true 就不发（reason
 * {@code firm_not_opted_in}）。旧官网缺少这个字段时同样不发，不以缓存中的旧同意放行。
 *
 * <p>复核边界（dev-board#1890 第 1–4、7 条）：
 * <ul>
 *   <li>只传管理者和本人都同意之后产生的记录；关闭或撤回期间不补传；同意当天只算同意时刻以后的工作；</li>
 *   <li>团队、律所或账户变更（含官网返回 {@code memberConsentRequired}）时立即关共享、清台账、重置项目名确认并要求重新同意；</li>
 *   <li>上传循环中每传一天前重查本机开关、账户、归属范围与项目名决定，中途关闭立即停；</li>
 *   <li>某天仍有未结束的 ACTIVE WORK 工作段时跳过当天且不记为已传。</li>
 * </ul>
 *
 * <p>今天永远不传：当天还没过完，聚合出来的是半天数据，传上去下次还得覆盖。
 *
 * <p>四道闸之后还有一关，形态不同所以不并进上面那张表：<b>项目名的一次性确认</b>
 * （{@link TeamProjectNameNotice}，C4）。它只拦「带项目名的那一份 payload」，
 * 拒绝之后统计照常上报、只是名字被抹掉——见 {@link #settleProjectNames(Map)}。
 */
@Slf4j
@Service
public class TeamUsageUploadService {

    private static final long DAY_MS = 24 * 60 * 60 * 1000L;
    /** 补传窗口：与 {@link TeamUsageSettings#RETENTION_DAYS} 同为 30 天。 */
    static final int BACKFILL_DAYS = TeamUsageSettings.RETENTION_DAYS;

    private final TeamUsageSettings settings;
    private final TeamUsageRollupService rollupService;
    private final AccountService accountService;
    private final LocalIdentityService localIdentityService;
    private final TeamSettingsCache teamSettingsCache;
    private final TeamProjectNameNotice projectNameNotice;
    /** 律所级同意这道闸是否生效。不进构造器：加参数会牵动所有构造本服务的测试。 */
    @Value("${team.usage.firm-opt-in.enabled:true}")
    private boolean firmOptInRequired;

    public TeamUsageUploadService(TeamUsageSettings settings,
                                  TeamUsageRollupService rollupService,
                                  AccountService accountService,
                                  LocalIdentityService localIdentityService,
                                  TeamSettingsCache teamSettingsCache,
                                  TeamProjectNameNotice projectNameNotice) {
        this.settings = settings;
        this.rollupService = rollupService;
        this.accountService = accountService;
        this.localIdentityService = localIdentityService;
        this.teamSettingsCache = teamSettingsCache;
        this.projectNameNotice = projectNameNotice;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        Thread t = new Thread(this::sync, "team-usage-upload-init");
        t.setDaemon(true);
        t.start();
    }

    @Scheduled(fixedDelay = DAY_MS, initialDelay = DAY_MS)
    public void scheduledSync() {
        sync();
    }

    /** 后台轮次：全程静默失败（上报不是用户发起的动作，不该弹任何东西）。 */
    public void sync() {
        try {
            run();
        } catch (Exception e) {
            log.debug("团队使用统计上报轮次失败（静默）: {}", e.toString());
        }
    }

    /**
     * 设置页「立即上报」：与 {@link #sync()} 同一条路，但把结果<b>如实</b>回给调用方——
     * 用户主动点的按钮必须能看见失败原因，静默是给后台轮次准备的，不是给它准备的。
     *
     * @return {@code {uploaded, skipped, reason?, lastUploadAt}}
     */
    public Map<String, Object> uploadNow() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            int uploaded = run();
            result.put("uploaded", uploaded);
            result.put("skipped", false);
        } catch (SkippedException e) {
            result.put("uploaded", 0);
            result.put("skipped", true);
            result.put("reason", e.reason);
        }
        result.put("lastUploadAt", settings.lastUploadAt());
        return result;
    }

    /**
     * 这台机器上「共享使用统计」这个开关有没有意义。server 模式（团队案件库 / 插件云实例）下
     * 恒 false——那里账户是机器级的、使用数据是每个租户各自的，开关打开也不会上报。
     * <b>由后端如实下发，不让前端靠 host 存在与否猜</b>：猜错的后果是给一个永远不生效的开关。
     */
    public boolean sharingAvailable() {
        return localIdentityService.isLocalMode();
    }

    /**
     * 这台机器此刻是否卡在「项目名还没确认」上。给设置页用：它决定要不要显示确认入口。
     *
     * <p>刻意<b>不跑一遍聚合</b>（那是 30 天的库查询，而这个方法挂在每次读开关状态的路径上）：
     * 判据只有四个便宜的布尔值。代价是「团队允许项目名、但这台机器这段时间没有任何项目活动」
     * 的人也会看到确认入口——他看到的告知内容与名字清单都是真的（清单为空），不是假警报。
     */
    public boolean projectNamesPending() {
        return settings.enabled()
                && sharingAvailable()
                && teamSettingsCache.shareProjectNames()
                && !projectNameNotice.decided();
    }

    /**
     * 项目名确认的状态（不含名字清单，那要跑一遍聚合）。设置页读开关状态时顺带拿到它。
     *
     * <p>为什么这几个方法挂在上报服务上、而不让 {@code AccountController} 直接注入
     * {@link TeamProjectNameNotice}：上报服务才是「什么会从这台机器出去」的唯一决策方，
     * 状态与决定都该从同一个出口走——顺带也省掉给控制器加第 11 个构造器参数
     * （那会牵动七个与本次改动无关的测试）。
     */
    public Map<String, Object> projectNameStatus() {
        Map<String, Object> out = new LinkedHashMap<>(projectNameNotice.status());
        out.put("pending", projectNamesPending());
        return out;
    }

    /** 确认框要的三样：状态、告知正文、将要上传的名字清单。 */
    public Map<String, Object> projectNameNotice() {
        Map<String, Object> out = new LinkedHashMap<>(projectNameNotice.status());
        out.put("body", projectNameNotice.body());
        out.put("names", pendingProjectNames());
        return out;
    }

    /** 记下机器主人的决定（同意 / 只传匿名编号）。 */
    public void decideProjectNames(boolean granted) {
        projectNameNotice.decide(granted);
    }

    /**
     * 律所级同意的状态（设置页用）：{@code required} = 这一关是否生效，
     * {@code enabled} = 本所是否已开启工作量看板（最近一次拉团队信息时的快照）。
     */
    public Map<String, Object> firmOptInStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("required", firmOptInRequired);
        out.put("enabled", teamSettingsCache.workloadBoardEnabled());
        return out;
    }

    void setFirmOptInRequired(boolean required) {
        this.firmOptInRequired = required;
    }

    /** 退出团队 / 换账户后回到「没决定过」——听众换了，必须重新问一次。 */
    public void resetProjectNameNotice() {
        projectNameNotice.reset();
    }

    /**
     * 用户在设置页打开本地共享开关后绑定当前团队/律所归属范围，并尽力通知官网确认当前纪元。
     * 断网或旧官网 404 时静默忽略：下次上报仍会随 payload 带上 {@code consentEpoch}。
     */
    public void onSharingEnabled() {
        String accountId = safeCurrentAccountId();
        String teamId = teamSettingsCache.teamId();
        String firmId = teamSettingsCache.firmId();
        String epoch = teamSettingsCache.consentEpoch();
        if (!teamId.isEmpty() || !epoch.isEmpty() || (accountId != null && !accountId.isEmpty())) {
            settings.recordConsentScope(accountId, teamId, firmId, epoch);
        }
        if (!epoch.isEmpty() && accountService.isConnected()) {
            try {
                accountService.confirmTeamConsent(epoch);
                teamSettingsCache.clearMemberConsentRequired();
            } catch (Exception e) {
                log.debug("向官网登记当前归属纪元同意失败（不影响本地开启，将在下次上报时携带）: {}", e.toString());
            }
        }
    }

    /**
     * 团队或律所归属发生主动变更（并入/退出律所、换团队等）时立刻撤销本机共享与项目名决定。
     */
    public void revokeForOrgChange() {
        settings.setEnabled(false);
        settings.clearConsentScope();
        settings.resetLedger();
        settings.clearLegacyLedger();
        projectNameNotice.reset();
        teamSettingsCache.clear();
    }

    /**
     * 用官网返回的 {@code GET /api/account/team} 视图对账本机同意范围。
     * 团队消失、换团队、换律所或官网要求重新同意（{@code memberConsentRequired}）时，
     * 立即关掉本机共享开关、清台账并重置项目名决定。
     *
     * @return {@code true} 表示当前仍在团队且未触发重新同意撤销
     */
    public boolean reconcileTeamView(Map<?, ?> body) {
        settings.snapshotLegacyLedgerIfNeeded();
        if (body == null || !(body.get("team") instanceof Map<?, ?> team)) {
            teamSettingsCache.clear();
            if (settings.enabled() || settings.hasConsentScope()) {
                settings.setEnabled(false);
                settings.clearConsentScope();
                settings.resetLedger();
                settings.clearLegacyLedger();
                projectNameNotice.reset();
            }
            return false;
        }
        teamSettingsCache.rememberView(body);
        String accountId = body.get("myAccountId") instanceof String s && !s.isBlank()
                ? s.trim()
                : safeCurrentAccountId();
        String teamId = str(team.get("id"));
        String firmId = str(team.get("firmId"));
        String epoch = str(team.get("consentEpoch"));
        boolean reconsentRequired = Boolean.TRUE.equals(body.get("memberConsentRequired"));

        boolean scopeChanged = settings.consentScopeDiffers(accountId, teamId, firmId, epoch);
        if (scopeChanged || reconsentRequired) {
            settings.setEnabled(false);
            settings.clearConsentScope();
            settings.resetLedger();
            settings.clearLegacyLedger();
            projectNameNotice.reset();
            return false;
        }
        if (settings.enabled() && !settings.hasConsentScope()
                && (!teamId.isEmpty() || !epoch.isEmpty())) {
            settings.recordConsentScope(accountId, teamId, firmId, epoch);
        }
        return true;
    }

    /**
     * 待上传的项目名清单（去重，按最早的缺口在前）。<b>只读库、不发任何网络请求</b>——
     * 这是给确认框用的预览，不能顺手把还没确认的名字先发出去。
     */
    public java.util.List<String> pendingProjectNames() {
        if (!localIdentityService.isLocalMode()) return java.util.List.of();
        Long userId = localIdentityService.localUserId();
        LocalDate today = LocalDate.now();
        ConsentWindow window = computeConsentWindow();
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (int i = BACKFILL_DAYS; i >= 1; i--) {
            LocalDate date = today.minusDays(i);
            if (window.startDay != null && date.isBefore(window.startDay)) continue;
            if (settings.alreadyUploaded(date)) continue;
            if (rollupService.hasActiveWorkSession(date, userId)) continue;
            Map<String, Object> payload = (window.startDay != null && date.equals(window.startDay) && window.effectiveSince != null)
                    ? rollupService.rollupFor(date, userId, window.effectiveSince)
                    : rollupService.rollupFor(date, userId);
            collectProjectNames(payload, names);
        }
        return java.util.List.copyOf(names);
    }

    /** 跳过原因（机器可读），供前端给出对应的下一步。不是错误，所以不进 GlobalExceptionHandler。 */
    static final class SkippedException extends RuntimeException {
        final String reason;
        SkippedException(String reason) {
            super(reason);
            this.reason = reason;
        }
    }

    /** @return 本轮成功上报的天数 */
    private int run() {
        settings.snapshotLegacyLedgerIfNeeded();
        if (!settings.enabled()) throw new SkippedException("disabled");
        if (!localIdentityService.isLocalMode()) throw new SkippedException("not_local_mode");
        if (!accountService.isConnected()) throw new SkippedException("not_connected");
        if (!hasTeam()) throw new SkippedException("no_team");
        // 律所级同意（dev-board#1890）：hasTeam() 刚用权威值刷新过缓存，这里读到的是本轮的真值
        if (firmOptInRequired && !teamSettingsCache.workloadBoardEnabled()) {
            throw new SkippedException("firm_not_opted_in");
        }
        // hasTeam() 里的对账若发现换团队/换律所/需重新同意，已经关掉开关
        if (!settings.enabled()) throw new SkippedException("reconsent_required");

        String startAccountId = safeCurrentAccountId();
        String startTeamId = teamSettingsCache.teamId();
        String startFirmId = teamSettingsCache.firmId();
        String startEpoch = teamSettingsCache.consentEpoch();
        ConsentWindow window = computeConsentWindow();

        Long userId = localIdentityService.localUserId();
        LocalDate today = LocalDate.now();
        int uploaded = 0;
        // 从最早的缺口往今天推：只传管理者与本人都同意之后产生的记录（第 1 条），
        // 且每传一天前都重查本机开关、账户、归属范围与项目名决定（第 4 条）。
        for (int i = BACKFILL_DAYS; i >= 1; i--) {
            ensureStillAuthorized(startAccountId, startTeamId, startFirmId, startEpoch);
            LocalDate date = today.minusDays(i);
            if (window.startDay != null && date.isBefore(window.startDay)) continue;
            if (settings.alreadyUploaded(date)) continue;
            if (rollupService.hasActiveWorkSession(date, userId)) continue;

            Map<String, Object> payload = (window.startDay != null && date.equals(window.startDay) && window.effectiveSince != null)
                    ? rollupService.rollupFor(date, userId, window.effectiveSince)
                    : rollupService.rollupFor(date, userId);
            if (isEmptyDay(payload)) {
                // 那天根本没开过应用。标记成已传，免得每轮都重算一遍空数据
                settings.markUploaded(date);
                continue;
            }
            ensureStillAuthorized(startAccountId, startTeamId, startFirmId, startEpoch);
            if (!settleProjectNames(payload)) throw new SkippedException("project_names_pending");
            if (!startEpoch.isEmpty()) {
                payload.put("consentEpoch", startEpoch);
            }
            boolean replacingLegacy = settings.isLegacyUploadedDate(date);
            if (replacingLegacy) {
                payload.put("replaceLegacy", true);
            }
            try {
                accountService.uploadTeamUsage(rollupService.toJson(payload));
            } catch (AccountException e) {
                if (isErrorReason(e, "firm_reconsent_required")) {
                    settings.setEnabled(false);
                    settings.clearConsentScope();
                    settings.resetLedger();
                    settings.clearLegacyLedger();
                    projectNameNotice.reset();
                    throw new SkippedException("reconsent_required");
                }
                if (isErrorReason(e, "workload_board_off")) {
                    teamSettingsCache.clearWorkloadBoard();
                    throw new SkippedException("firm_not_opted_in");
                }
                if (isErrorReason(e, "date_before_usage_start") || isErrorReason(e, "date_before_firm_join")) {
                    log.debug("日期 {} 早于官网起算日，跳过并继续后续合法日期: {}", date, e.getReason());
                    continue;
                }
                throw e;
            }
            if (replacingLegacy) {
                settings.clearLegacyUploadedDate(date);
            }
            settings.markUploaded(date);
            uploaded++;
        }
        return uploaded;
    }

    /** 上传循环每传一天前重查本机开关、账户连接与归属范围（dev-board#1890 第 4 条）。 */
    private void ensureStillAuthorized(String startAccountId, String startTeamId,
                                       String startFirmId, String startEpoch) {
        if (!settings.enabled()) throw new SkippedException("disabled");
        if (!accountService.isConnected()) throw new SkippedException("not_connected");
        String curAccountId = safeCurrentAccountId();
        if (startAccountId != null && !startAccountId.isEmpty()
                && (curAccountId == null || !startAccountId.equals(curAccountId))) {
            throw new SkippedException("scope_changed");
        }
        if (settings.consentScopeDiffers(curAccountId, startTeamId, startFirmId, startEpoch)) {
            throw new SkippedException("scope_changed");
        }
    }

    private record ConsentWindow(LocalDate startDay, Instant effectiveSince) {}

    /**
     * 双方共同同意生效的起算窗口（dev-board#1890 复核必改 3、4）：
     * <ul>
     *   <li>新官网下发 {@code usageStartDate} 时，直接使用官网算好的起算日（两边不各算各的），
     *       再与本机 {@code settings.enabledAt()} 取更晚者，确保本机仍只传同意之后的记录；</li>
     *   <li>旧官网未下发 {@code usageStartDate} 时，回退取四个时间戳之最大值。</li>
     * </ul>
     */
    private ConsentWindow computeConsentWindow() {
        LocalDate serverStartDay = teamSettingsCache.usageStartDate();
        Instant localEnabledAt = settings.enabledAt();
        if (serverStartDay != null) {
            if (localEnabledAt == null) {
                return new ConsentWindow(serverStartDay, null);
            }
            LocalDate localDay = LocalDate.ofInstant(localEnabledAt, ZoneId.systemDefault());
            if (serverStartDay.isAfter(localDay)) {
                return new ConsentWindow(serverStartDay, null);
            }
            return new ConsentWindow(localDay, localEnabledAt);
        }
        Instant max = maxInstant(
                localEnabledAt,
                teamSettingsCache.workloadBoardEnabledAt(),
                teamSettingsCache.myJoinedAt(),
                teamSettingsCache.firmJoinedAt()
        );
        LocalDate startDay = max == null ? null : LocalDate.ofInstant(max, ZoneId.systemDefault());
        String firmJoinedRaw = teamSettingsCache.firmJoinedAtRaw();
        if (firmJoinedRaw != null && firmJoinedRaw.length() >= 10) {
            try {
                LocalDate utcFirmDay = LocalDate.parse(firmJoinedRaw.substring(0, 10));
                if (startDay == null || utcFirmDay.isAfter(startDay)) {
                    startDay = utcFirmDay;
                    max = startDay.atStartOfDay(ZoneId.systemDefault()).toInstant();
                }
            } catch (Exception ignored) {
                // ignore malformed date
            }
        }
        return new ConsentWindow(startDay, max);
    }

    private static Instant maxInstant(Instant... instants) {
        Instant max = null;
        for (Instant ins : instants) {
            if (ins != null && (max == null || ins.isAfter(max))) {
                max = ins;
            }
        }
        return max;
    }

    /**
     * 团队判定：官网 {@code GET /api/account/team} 的 {@code team} 字段。
     * 顺手刷新缓存并对账归属范围：若团队/律所已变更或官网要求重新同意，立即关闭共享并抛出跳过。
     */
    private boolean hasTeam() {
        Map<String, Object> body;
        try {
            body = accountService.fetchTeam();
        } catch (AccountException e) {
            if (e.getKind() != AccountException.Kind.NETWORK && e.getKind() != AccountException.Kind.MALFORMED) throw e;
            teamSettingsCache.remember(null);
            throw new SkippedException("team_unavailable");
        }
        if (!(body.get("team") instanceof Map<?, ?>)) {
            reconcileTeamView(body);
            return false;
        }
        if (!reconcileTeamView(body)) {
            throw new SkippedException("reconsent_required");
        }
        return true;
    }

    private String safeCurrentAccountId() {
        try {
            return accountService.currentAccountIdOrNull();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isErrorReason(AccountException e, String reason) {
        if (reason.equals(e.getReason())) return true;
        String msg = e.getMessage();
        return msg != null && msg.contains(reason);
    }

    private static String str(Object v) {
        return v instanceof String s ? s.trim() : "";
    }

    /**
     * 项目名这一关（C4，v0.44.1 真机实测：团队看板里直接出现了用户其他客户的真实项目名）。
     *
     * <p>{@code shareProjectNames} 默认 true 的裁决不变，变的是<b>第一次真的要把名字发出去
     * 之前先问一句</b>。三种形态：
     * <ul>
     *   <li>这天本来就没有项目名（团队关了共享 / 那天没项目活动）：没什么要确认的，直接放行；</li>
     *   <li>机器主人已同意：原样上传；</li>
     *   <li>机器主人已拒绝：把名字抹成 null 再上传——拦的是名字，不是整条统计通道。</li>
     * </ul>
     *
     * <p>还没决定过时返回 false，由调用方拦下整轮（那一天也<b>不</b>记成已传，
     * 否则确认之后这段历史就永远缺一块）。
     *
     * <p>拒绝只落在本机，<b>不去改官网的团队设置</b>：那是整个团队的开关，普通成员改不动
     * （官网 403），而一台机器的决定也不该替其他成员做主。本机这一关管的是
     * 「从这台机器出去的字节」，正是该管的粒度。
     *
     * @return false = 该拦下来
     */
    private boolean settleProjectNames(Map<String, Object> payload) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        collectProjectNames(payload, names);
        if (names.isEmpty()) return true;
        if (projectNameNotice.granted()) return true;
        if (projectNameNotice.declined()) {
            stripProjectNames(payload);
            return true;
        }
        return false;
    }

    private static void collectProjectNames(Map<String, Object> payload, java.util.Set<String> into) {
        if (!(payload.get("projects") instanceof java.util.List<?> rows)) return;
        for (Object row : rows) {
            if (row instanceof Map<?, ?> map && map.get("label") instanceof String label
                    && !label.isBlank()) {
                into.add(label);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void stripProjectNames(Map<String, Object> payload) {
        if (!(payload.get("projects") instanceof java.util.List<?> rows)) return;
        for (Object row : rows) {
            if (row instanceof Map<?, ?> map) {
                ((Map<String, Object>) map).put("label", null);
            }
        }
    }

    /**
     * 全零的一天不发。判据是「六个计数全为 0 且没有任何项目行」——
     * 只判 activeMinutes 会漏掉「开了应用聊了几句但没触发工作段」的日子。
     */
    private static boolean isEmptyDay(Map<String, Object> payload) {
        for (String key : new String[]{"appStarts", "activeMinutes", "aiTurns", "aiToolCalls",
                "agentEditActions", "manualEditActions", "projectsCreated"}) {
            if (payload.get(key) instanceof Number n && n.longValue() > 0) return false;
        }
        return !(payload.get("projects") instanceof java.util.List<?> list) || list.isEmpty();
    }
}
