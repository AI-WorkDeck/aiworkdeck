// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.repository.UserCrossBorderConsentRepository;
import com.checkba.service.FirstCreate;
import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountService;
import com.checkba.service.site.SiteProfileService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 平台 AI 通道的跨境单独同意（个保法第三十九条），按「账户 + 站点」记录与判定（dev-board#1713，问题 130）。
 *
 * <h3>为什么不再是机器级</h3>
 * 同意原先只是两条机器级 system_setting（时间 + 告知版本），切站、换账户都不清空——
 * 新账户、新站点（另一个商业实体）沿用了别人在别处给的同意。现在记录带上账户与站点，
 * 判定时版本、账户、站点三者都对上才算数。
 *
 * <h3>同意先于连接：pending 绑定</h3>
 * 所有连接账户的入口（登录弹层、设置页粘 Key、解锁页）都在<b>连接之前</b>记同意
 * （前端 {@code utils/accountConsent.js}），那一刻还不知道要连的是谁。所以记同意时同时记一个
 * pending 时间戳；随后 {@code AccountSwitchCleanup.afterConnect} 调 {@link #bindPendingToCurrentAccount()}，
 * 把这份同意绑到刚连上的账户。超过 {@link #PENDING_WINDOW} 的 pending 作废，不会绑给以后某个不相干的账户。
 *
 * <h3>旧数据迁移</h3>
 * 没有站点字段的旧记录 = 升级前的机器级同意：视为当前登录账户、当前站点的同意，
 * 第一次在已连接状态下判定时补写账户与站点，老用户不会被突然拦住。
 *
 * <h3>运行时闸</h3>
 * {@link #requireForPlatformCall()} 由 {@link ChatModelFactory} 取平台通道密钥前调用：
 * 撤回同意后平台 AI 当场停用，与告知文案「撤回后平台 AI 通道停用」一致；
 * DataInitializer 首启把通道默认成平台通道也不再绕得过去。
 */
@Service
@Slf4j
public class CrossBorderConsentService {

    public static final String KEY_AT = "ai.crossBorder.consentAt";
    public static final String KEY_VERSION = "ai.crossBorder.consentVersion";
    /** 同意所属账户：官网 accountId；老盘没有 accountId 时用 Key 指纹（每次登录都会重新征求，见类注释）。 */
    public static final String KEY_ACCOUNT = "ai.crossBorder.consentAccount";
    public static final String KEY_SITE = "ai.crossBorder.consentSite";
    public static final String KEY_PENDING_AT = "ai.crossBorder.consentPendingAt";

    /** 当前告知文本的版本号；改了跨境告知的实质内容就要 +1，让旧同意失效并重新征求 */
    public static final String NOTICE_VERSION = "2026-12-29";

    /**
     * 要送去官网留痕的回答（dev-board#2650），一次一条，后面接随机编号；与本机那份同意在同一次 setMany 里写下，
     * 由 {@link CrossBorderConsentRecordSender} 送出。只有 {@link Answer} 里这几项，不许加电脑名、IP、邮箱。
     */
    static final String KEY_OUTBOX = "ai.crossBorder.outbox.";
    /** 有值 = 升级前留在本机的那份同意已经处理过（补记了，或本来就没有）；以后的每次回答都当场留痕。 */
    static final String KEY_EARLIER_DONE = "ai.crossBorder.earlierDone";

    /** 记同意到连上账户之间允许的最长间隔（扫码登录可能要几分钟）。 */
    static final Duration PENDING_WINDOW = Duration.ofMinutes(30);

    /** 运行时拒绝的机器码，前端可据此定向处理。 */
    public static final String REASON = "cross_border_consent_required";

    /**
     * @param account 空 = 连接账户之前给的，还不知道是谁
     * @param held    登录弹层里勾的：可能属于马上要连上的另一个账户，等绑定或过了 {@link #PENDING_WINDOW} 才送
     * @param turn    第几个排进来的：同一毫秒里的两次回答靠它分先后
     */
    record Answer(String id, String answer, String answeredAt, String noticeVersion, String kind,
                  String account, String site, boolean held, int turn) {
        Answer of(String owner) { return new Answer(id, answer, answeredAt, noticeVersion, kind, owner, site, false, turn); }
        Answer retry() { return new Answer(id, answer, answeredAt, noticeVersion, "live".equals(kind) ? "retry" : kind, account, site, held, turn); }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private boolean localMode;

    /** 只有单机桌面版往官网留痕：云端与案件库各有自己的记录。 */
    @Value("${security.local-mode:false}")
    void setLocalMode(boolean localMode) {
        this.localMode = localMode;
    }

    private final SystemSettingService settings;
    private final AccountService accountService;
    private final SiteProfileService siteProfileService;

    public CrossBorderConsentService(SystemSettingService settings, AccountService accountService,
                                     SiteProfileService siteProfileService) {
        this.settings = settings;
        this.accountService = accountService;
        this.siteProfileService = siteProfileService;
    }

    /** 当前站点是否征求这项同意（站点表 {@code cross-border-consent}）；不征求的站点视同已同意。 */
    public boolean appliesToCurrentSite() {
        return !siteProfileService.crossBorderConsentWaived(siteProfileService.currentSite());
    }

    /** 当前账户、当前站点下是否有有效（同版本）的同意。 */
    public boolean hasConsent() {
        if (!appliesToCurrentSite()) return true;
        String at = settings.get(KEY_AT, "");
        String version = settings.get(KEY_VERSION, "");
        if (at == null || at.isBlank() || !NOTICE_VERSION.equals(version)) return false;
        String site = settings.get(KEY_SITE, null);
        String account = settings.get(KEY_ACCOUNT, null);
        String currentSite = siteProfileService.currentSite();
        String currentAccount = currentAccountIdentity();
        if (site == null || site.isBlank()) {
            // 旧的机器级同意：视为当前账户、当前站点的同意；连着账户时顺手补写，之后按三者判定
            if (currentAccount != null) {
                Map<String, String> migrated = new LinkedHashMap<>();
                migrated.put(KEY_ACCOUNT, currentAccount);
                migrated.put(KEY_SITE, currentSite);
                settings.setMany(migrated);
                log.info("跨境同意旧记录已迁移到当前账户与站点 {}", currentSite);
            }
            return true;
        }
        if (!site.equals(currentSite)) return false;
        if (account == null || account.isBlank()) {
            // 未连接账户时记下的同意，还没绑给任何账户：只在仍未连接时算数
            return currentAccount == null;
        }
        return account.equals(currentAccount);
    }

    /** 给设置页展示的同意时间：当前账户、当前站点没有有效同意时为空串。 */
    public String consentAtForDisplay() {
        return hasConsent() ? settings.get(KEY_AT, "") : "";
    }

    /**
     * 给一批即将写库的设置补上同意的账户与站点。{@code AdminConfigController.toSettingsUpdates}
     * 只写时间与版本（静态、拿不到账户），两个保存入口在它之后调这里。
     * 本批没动同意就什么都不做；撤回时连同账户、站点、pending 一起清空。
     */
    public void stampIdentity(Map<String, String> updates) {
        if (!updates.containsKey(KEY_AT)) return;
        String at = updates.get(KEY_AT);
        queueEarlier();
        queueAnswer(updates, at);
        if (at == null || at.isBlank()) {
            updates.put(KEY_ACCOUNT, "");
            updates.put(KEY_SITE, "");
            updates.put(KEY_PENDING_AT, "");
            return;
        }
        String account = currentAccountIdentity();
        updates.put(KEY_ACCOUNT, account == null ? "" : account);
        updates.put(KEY_SITE, siteProfileService.currentSite());
        updates.put(KEY_PENDING_AT, Instant.now().toString());
    }

    /** 刚连上账户：把连接前记下的同意绑到这个账户。超时或站点对不上的 pending 不绑。 */
    public void bindPendingToCurrentAccount() {
        String pending = settings.get(KEY_PENDING_AT, "");
        if (pending == null || pending.isBlank()) return;
        Map<String, String> updates = new LinkedHashMap<>();
        updates.put(KEY_PENDING_AT, "");
        String account = currentAccountIdentity();
        if (isFresh(pending) && account != null
                && siteProfileService.currentSite().equals(settings.get(KEY_SITE, ""))) {
            updates.put(KEY_ACCOUNT, account);
            String at = settings.get(KEY_AT, "");
            outbox().forEach((key, a) -> {
                if (a.held() && "yes".equals(a.answer()) && a.answeredAt().equals(at)) updates.put(key, write(a.of(account)));
            });
        }
        settings.setMany(updates);
    }

    // ==================== 送去官网的留痕（dev-board#2650） ====================

    private boolean keepsRecords() {
        return localMode && "cn".equals(siteProfileService.currentSite()) && appliesToCurrentSite();
    }

    private void queueAnswer(Map<String, String> updates, String at) {
        if (!keepsRecords()) return;
        String account = currentAccountIdentity();
        String owner = account == null ? "" : account;
        if (at != null && !at.isBlank()) {
            // 官网只收毫秒；本机那份也照这个写，两边对得上
            String time = toMillis(at);
            updates.put(KEY_AT, time);
            updates.put(KEY_EARLIER_DONE, "1");
            queue(updates, "yes", time, updates.get(KEY_VERSION), "live", owner, true);
            return;
        }
        // 没有给过同意，就没有东西可撤回
        String given = settings.get(KEY_AT, "");
        if (given == null || given.isBlank() || !ownsStored(account)) return;
        // 还在等绑定的那次「同意」跟着放行，免得「撤回」先到
        outbox().forEach((key, a) -> { if (a.held() && !owner.isEmpty() && isConnected(a.account())) updates.put(key, write(a.of(a.account()))); });
        queue(updates, "no", toMillis(Instant.now().toString()), settings.get(KEY_VERSION, NOTICE_VERSION), "live", owner, false);
    }

    /**
     * 升级前就在本机的同意：注明是补记，时间用当时的，只补一次。回答之前与送出之前都会调，所以要串起来，
     * 而且自己先落库：等调用方那次保存的话，两边会各补一条。归当时那个账户；那时没记账户的，归现在连着的这个。
     */
    synchronized void queueEarlier() {
        if (!keepsRecords()) return;
        Map<String, String> now = settings.getMany(Map.of(KEY_AT, "", KEY_VERSION, "", KEY_SITE, "", KEY_ACCOUNT, "", KEY_EARLIER_DONE, ""));
        if (!now.get(KEY_EARLIER_DONE).isBlank()) return;
        Map<String, String> updates = new LinkedHashMap<>();
        String at = now.get(KEY_AT), site = now.get(KEY_SITE);
        if (!at.isBlank()) {
            String owner = site.isBlank() ? currentAccountIdentity() : now.get(KEY_ACCOUNT);
            if (owner == null || owner.isBlank() || !site.isBlank() && !site.equals(siteProfileService.currentSite())) return;
            try {
                queue(updates, "yes", toMillis(at), now.get(KEY_VERSION), "backfill", owner, false);
            } catch (java.time.DateTimeException unreadable) {
                log.warn("本机的同意时间看不懂，无法补记");
            }
        }
        updates.put(KEY_EARLIER_DONE, "1");
        settings.setMany(updates);
    }

    /** 本机那份同意是不是这个账户在本站点给的；没有站点字段 = 更早的机器级同意，算当前账户的（同 {@link #hasConsent()}）。 */
    private boolean ownsStored(String account) {
        String site = settings.get(KEY_SITE, null);
        if (site == null || site.isBlank()) return true;
        String owner = settings.get(KEY_ACCOUNT, "");
        return site.equals(siteProfileService.currentSite()) && (owner == null || owner.isBlank() ? account == null : isConnected(owner));
    }

    /** 是不是现在连着的账户。老盘先用 Key 指纹记，补到 accountId 之后还是同一个人。 */
    boolean isConnected(String owner) {
        return owner.equals(currentAccountIdentity()) || owner.equals("fp:" + accountService.accountFingerprintOrNull());
    }

    private void queue(Map<String, String> updates, String answer, String at, String version, String kind, String account, boolean held) {
        String id = java.util.UUID.randomUUID().toString();
        int turn = 1 + outbox().values().stream().mapToInt(Answer::turn).max().orElse(0);
        updates.put(KEY_OUTBOX + id, write(new Answer(id, answer, at, version, kind, account, siteProfileService.currentSite(), held, turn)));
    }

    /** 还没送到的回答，早的在前。 */
    Map<String, Answer> outbox() {
        java.util.List<Map.Entry<String, Answer>> found = new java.util.ArrayList<>();
        settings.getByPrefix(KEY_OUTBOX).forEach((key, value) -> {
            try {
                found.add(Map.entry(key, JSON.readValue(value, Answer.class)));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                log.warn("一条待送的同意留痕读不出来，跳过");
            }
        });
        found.sort(java.util.Comparator.<Map.Entry<String, Answer>, String>comparing(e -> e.getValue().answeredAt()).thenComparing(e -> e.getValue().turn()));
        Map<String, Answer> sorted = new LinkedHashMap<>();
        found.forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return sorted;
    }

    static String write(Answer answer) {
        try {
            return JSON.writeValueAsString(answer);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final java.time.format.DateTimeFormatter MILLIS =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC);

    private static String toMillis(String instant) {
        return MILLIS.format(Instant.parse(instant));
    }

    /**
     * 平台通道调用前的运行时闸。未连接账户时放行——下游会报 4011，由登录弹层承接，
     * 而登录弹层本身就征求同意；连着账户却没有有效同意时拒绝。
     */
    public void requireForPlatformCall() {
        if (!isRequired()) return;
        // 文案红线：不得含「登录」「未授权」「请先」——前端 api.js 用这三个子串判掉线并清会话
        throw new AccountException(AccountException.Kind.CONFLICT, LangText.of(
                "平台 AI 通道已停用：当前账户在本站点还没有有效的跨境传输单独同意（或已撤回）。"
                        + "到「设置 → 隐私与数据」勾选同意后即可继续；不想让内容出境，可以改用本机模型。",
                "The platform AI channel is paused: this account has no valid cross-border transfer consent on this site (or it was withdrawn). "
                        + "Check the consent box under Settings → Privacy & Data to continue, or use a local model to keep content on this device."),
                REASON);
    }

    /**
     * 就地记下同意（对话里的同意卡、启动时的征求框）：与设置页勾选写同样的键——时间、当前告知版本，
     * 再由 {@link #stampIdentity} 盖上当前账户与站点。
     */
    public void record() {
        Map<String, String> updates = new LinkedHashMap<>();
        updates.put(KEY_AT, Instant.now().toString());
        updates.put(KEY_VERSION, NOTICE_VERSION);
        stampIdentity(updates);
        if (currentAccountIdentity() != null) {
            // 连着账户时当场点的就是这个账户的：不等绑定，换了人也不带过去
            updates.put(KEY_PENDING_AT, "");
            updates.replaceAll((key, value) -> key.startsWith(KEY_OUTBOX) ? release(value) : value);
        }
        settings.setMany(updates);
    }

    private static String release(String entry) {
        try {
            Answer a = JSON.readValue(entry, Answer.class);
            return write(a.of(a.account()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 撤回同意（个保法第十五条），与给予一样一步完成：清空记录，平台 AI 随即停用——
     * 闸在每次发送前都查一遍（{@link ChatModelFactory}），已经在跑的任务也走不到下一次调用。
     */
    public void withdraw() {
        Map<String, String> updates = new LinkedHashMap<>();
        updates.put(KEY_AT, "");
        updates.put(KEY_VERSION, "");
        stampIdentity(updates);
        settings.setMany(updates);
    }

    /** 连着账户、但本账户在本站点没有有效同意：平台通道此刻会被 {@link #requireForPlatformCall()} 拦下。 */
    public boolean isRequired() {
        return currentAccountIdentity() != null && !hasConsent();
    }

    // ==================== 云端：每个用户自己的同意（dev-board#2650） ====================
    // 官方云后端替多个用户转发平台 AI（Office / WPS 插件等），「本机连着的账户」那份记录对他们没有意义。
    // 桌面上给过的同意不带过来：这里只认用户在云端客户端里点过的那一次。

    /**
     * 云端同意闸管到哪里（{@code ai.user-consent.check}）：
     * {@code asking} 除了 {@link ConsentExemption} 里明写的功能都管；
     * {@code all} 连那些也管，要等桌面端与手机端都有征求入口后才打开；
     * {@code off} 不管（案件库：那台机器有自己的库，还没有任何征求入口）。
     */
    public enum UserCheck { OFF, ASKING, ALL }

    private UserCheck userCheck = UserCheck.ASKING;

    @Value("${ai.user-consent.check:asking}")
    void setUserCheck(String value) {
        // 写错配置要在启动时就炸，不能静默变成「不管」
        this.userCheck = UserCheck.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
    }

    private UserCrossBorderConsentRepository userConsents;

    @Autowired(required = false)
    void setUserConsents(UserCrossBorderConsentRepository userConsents) {
        this.userConsents = userConsents;
    }

    private TransactionTemplate transactions;

    @Autowired(required = false)
    void setTransactionManager(PlatformTransactionManager manager) {
        this.transactions = new TransactionTemplate(manager);
    }

    /** 该用户在本站点有没有有效（同版本、未撤回）的同意。读不到记录一律当没有。 */
    public boolean hasUserConsent(Long userId) {
        return !appliesToCurrentSite() || validSince(userId) != null;
    }

    public String userConsentAtForDisplay(Long userId) {
        Instant at = validSince(userId);
        return at == null ? "" : at.toString();
    }

    private Instant validSince(Long userId) {
        if (userId == null || userConsents == null) return null;
        return userConsents.validSince(userId, siteProfileService.currentSite(), NOTICE_VERSION).orElse(null);
    }

    /** @param exempt 这次调用出自还没有征求入口的功能（{@link ConsentExemption}） */
    public boolean blocksUser(Long userId, boolean exempt) {
        if (hasUserConsent(userId)) return false;
        // 说过「不」（撤回、或被问到时没有同意）当场对所有功能生效，与开关无关；开关只管还没被问过的人
        return userCheck == UserCheck.ALL || userCheck == UserCheck.ASKING && !exempt || saidNo(userId);
    }

    /** "yes" / "no" / ""（还没有回答；同意过的是旧告知也算还没有，说过的「不」一直算）。桌面端与手机端据此决定要不要问。 */
    public String userAnswer(Long userId) {
        return validSince(userId) != null ? "yes" : saidNo(userId) ? "no" : "";
    }

    /** 现在这个回答是什么时候给的；没有回答为空。桌面端据此判断两台服务器上哪个回答更新。 */
    public String userAnsweredAt(Long userId) {
        Instant at = validSince(userId);
        if (at == null && userId != null && userConsents != null)
            at = userConsents.noSince(userId, siteProfileService.currentSite()).orElse(null);
        return at == null ? "" : at.toString();
    }

    private boolean saidNo(Long userId) {
        return userId != null && userConsents != null && userConsents.saidNo(userId, siteProfileService.currentSite());
    }

    public void requireForUserCall(Long userId, boolean exempt) {
        if (!blocksUser(userId, exempt)) return;
        throw new AccountException(AccountException.Kind.CONFLICT, exempt ? cloudConsentNotice() : userConsentNotice(), REASON);
    }

    /** 旧版插件与没有同意卡的地方只会原样显示这句话，所以下一步要写在里面；文案红线同 {@link #requireForPlatformCall()}。 */
    public static String userConsentNotice() {
        return LangText.branded(
                "送入 AI 的内容可能涉及境外处理，需要你单独同意后才能使用平台 AI。关闭并重新打开 Word、Excel 或 PowerPoint 里的 [[brand]] 插件，再发送一次，即可看到同意选项。",
                "Content sent to AI may be processed outside mainland China, so platform AI needs your separate consent. "
                        + "Close and reopen the [[brand]] add-in in Word, Excel or PowerPoint, then send again to see the option.");
    }

    private CrossBorderConsentRecordService consentRecords;

    @Autowired(required = false)
    void setConsentRecords(CrossBorderConsentRecordService consentRecords) {
        this.consentRecords = consentRecords;
    }

    /** 云端功能被本人的「不」拦下时说的一句话；桌面端与手机端在旁边给「同意」。 */
    public static String cloudConsentNotice() {
        return LangText.branded(
                "此功能在云端使用 AI，需要你同意后才能继续。可在 [[brand]] 桌面端「设置 → 隐私与数据」中同意。",
                "This feature uses AI in the cloud and needs your consent. You can agree in the [[brand]] desktop app under Settings → Privacy & Data.");
    }

    /** 已有有效同意时不改时间；两个窗格同时点也只记第一次。只记当前站点、当前告知版本。每次真的改变都另留一行。 */
    public void recordForUser(Long userId) {
        if (!appliesToCurrentSite()) return;
        FirstCreate.run(transactions, () -> {
            if (!consentRecords.prepare(userId)) return null;
            String site = siteProfileService.currentSite();
            Instant now = Instant.now();
            // 一条语句里判断并改：已经有效的那行碰都不碰，先点的时间不会被后点的盖掉
            if (userConsents.renew(userId, site, NOTICE_VERSION, now) == 0) {
                if (validSince(userId) != null) return null;
                userConsents.insert(userId, site, NOTICE_VERSION, now);
            }
            consentRecords.add(userId, true, NOTICE_VERSION, now);
            return null;
        });
    }

    /** 撤回；从来没有同意过的人也可以直接说「不」，同样记下来、当场生效。 */
    public void withdrawForUser(Long userId) {
        if (!appliesToCurrentSite()) return;
        FirstCreate.run(transactions, () -> {
            if (!consentRecords.prepare(userId)) return null;
            String site = siteProfileService.currentSite();
            Instant now = Instant.now();
            // 有同意可撤回才留痕，记那次同意的告知版本；从来没有同意过就说「不」的只改现状：没有可证明的同意，注销告知里也没写
            java.util.Optional<String> given = userConsents.versionInForce(userId, site);
            // 只有「不」真的在库里才算完。别的窗格刚插进来一条同意时，插入会撞唯一键，由 FirstCreate 重来并撤回它
            if (userConsents.withdraw(userId, site, now) == 0 && userConsents.replaceWithNo(userId, site, NOTICE_VERSION, now) == 0) {
                if (saidNo(userId)) return null;
                userConsents.insertNo(userId, site, NOTICE_VERSION, now);
            }
            given.ifPresent(version -> consentRecords.add(userId, false, version, now));
            return null;
        });
    }

    /** 当前站点 id（cn / intl），前端按它选「可能涉及境外处理」或「跨境传输」的措辞。 */
    public String currentSite() {
        return siteProfileService.currentSite();
    }

    /** 当前连接账户的身份；未连接返回 null。 */
    String currentAccountIdentity() {
        String id = accountService.currentAccountIdOrNull();
        if (id != null && !id.isBlank()) return id;
        String fingerprint = accountService.accountFingerprintOrNull();
        return fingerprint == null || fingerprint.isBlank() ? null : "fp:" + fingerprint;
    }

    static boolean isFresh(String instant) {
        try {
            return Instant.parse(instant).isAfter(Instant.now().minus(PENDING_WINDOW));
        } catch (RuntimeException e) {
            return false;
        }
    }
}
