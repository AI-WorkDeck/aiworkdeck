// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.brand.BrandConfig;
import com.checkba.service.LangText;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 桌面与官网账户的连接（商业化改造 PR-B）。
 *
 * 桌面端永远不需要登录（Spec §1）：与账户的唯一连接方式是在设置页粘贴一枚
 * 官网账户页生成的 {@code awdk_} Key。连接后可以用平台 AI 通道、同步已购权益、看余额与流水。
 *
 * 落盘：{@code ${awd.data-dir}/account.json}（权限 0600，与 PR-A 的 license.json 同目录同规格）。
 * 出站请求一律 {@code Authorization: Bearer <key>}，5 秒超时，失败按
 * {@link AccountException.Kind} 分类——网络不可达绝不清除本地连接。
 *
 * 契约以官网仓 {@code doc/desktop-contract.md} 为准（注意两处与总 Spec 字面的偏差：
 * verify-key 的 plan 是 paid|free；ledger 返回 {@code {entries:[...]}} 而非裸数组）。
 */
@Service
@Slf4j
public class AccountService {
    /** 未连接账户的提示。zh-TW 显式给出（ZhHantConverter 缺「点/钮」时会半繁半简）。 */
    public static final java.util.Map<String, String> NOT_CONNECTED_MESSAGE = com.checkba.service.LangText.table(java.util.Map.of(
            "zh-CN", "尚未连接 [[brand]] 账户，可点右上角的账户按钮连接",
            "zh-TW", "尚未連接 [[brand]] 帳戶，可點右上角的帳戶按鈕連接",
            "en-US", "No [[brand]] account connected yet. Use Sign in at the top right."));


    private static final String KEY_PREFIX = "awdk_";

    private final com.checkba.service.site.SiteProfileService siteProfileService;
    private final Path accountFile;
    private final AccountTransport transport;
    /**
     * 解锁票据的写入口。**用 @Lazy 注入**：LicenseService 那边为了复用 State 的 JSON 形状
     * 引用了本类的静态 stateMapper()，直接注入会在启动期形成构造循环。
     * 允许为 null——单测里构造本类时不关心解锁票据。
     */
    private final com.checkba.service.LicenseService licenseService;
    private final ObjectMapper objectMapper = stateMapper();
    private long connectionVersion;

    public AccountService(
            com.checkba.service.site.SiteProfileService siteProfileService,
            @Value("${security.license.dir:${awd.data-dir}}") String accountDir,
            AccountTransport transport,
            @org.springframework.context.annotation.Lazy
            com.checkba.service.LicenseService licenseService) {
        // 基址由站点决定；协议校验（https，回环 http 例外，见 AccountEndpoint）
        // 在 SiteProfileService 的构造器里对全部站点做过一遍，与 PR-A 的 LicenseService 同源
        this.siteProfileService = siteProfileService;
        this.accountFile = Path.of(accountDir, "account.json");
        this.transport = transport;
        this.licenseService = licenseService;
    }

    /** 当前站点的账户服务基址。切站后当场改指向。 */
    public String platformAiBaseUrl() { return baseUrl() + "/api/account/ai/v1"; }

    public boolean domesticAiPlatform() { return "cn".equals(siteProfileService.currentSite()); }

    private String baseUrl() {
        return siteProfileService.baseUrl();
    }

    /** 持久化结构：${awd.data-dir}/account.json */
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class State {
        public String key;
        public String username;
        /** 官网的稳定账户 id。头像地址 {@code /api/avatar/{accountId}} 要用，省得每次再拉一趟 /me。 */
        public String accountId;
        public String displayName;
        public String connectedAt;
        public String lastSyncAt;
        public boolean authExpired;
        /** 0.91.0：这把 Key 是在哪个站点连上的（cn / intl）。老文件没有这一项，首次同步成功时补上。 */
        public String site;
    }

    // ==================== 连接生命周期 ====================

    /**
     * 连接账户：调 GET /api/account/me 校验 Key，通过才落盘。
     *
     * @throws AccountException 网络不可达 / Key 无效 / 官网返回异常内容
     */
    public synchronized Map<String, Object> connect(String awdkKey) {
        String key = awdkKey == null ? "" : awdkKey.trim();
        if (key.isEmpty()) {
            throw new AccountException(AccountException.Kind.UNAUTHORIZED,
                    LangText.of("账户 Key 不能为空", "Account key cannot be empty"));
        }
        if (!key.startsWith(KEY_PREFIX)) {
            throw new AccountException(AccountException.Kind.UNAUTHORIZED,
                    LangText.of("账户 Key 格式不正确，应以 awdk_ 开头（在官网账户页「桌面连接」生成）",
                            "Invalid account key format; it must start with awdk_ (generate one on the website account page under \"Desktop Connection\")"));
        }
        Map<String, Object> me = getJson("/api/account/me", key);
        // 换号 / 重新登录拿到新 Key：旧 Key 不再有人用，让官网吊销它（dev-board#2159）
        ConnectionSnapshot replaced = connectionSnapshot();

        State state = new State();
        state.key = key;
        state.username = str(me.get("username"));
        state.accountId = str(me.get("accountId"));
        state.displayName = str(me.get("displayName"));
        state.connectedAt = Instant.now().toString();
        state.lastSyncAt = state.connectedAt;
        state.site = siteProfileService.currentSite();
        saveState(state);
        if (replaced.key() != null && !replaced.key().equals(key)) revokeOnSite(replaced);
        // 在这个站点上登录成功 = 选了这个站点（dev-board#1899）；所有登录方式都经过这里
        siteProfileService.recordCurrentIfUnchosen("user");
        connectionVersion++;
        clearBalanceCache();
        // 账户连上了就要一并落解锁票据：解锁状态的唯一数据源是 LicenseService 的票据，
        // 而这里只写账户状态。不落的话「登录成功」但 status().unlocked 仍为 false，
        // launch 页会把人原地弹回解锁页——表现为「弹了个已解锁的提示，然后什么都没发生」。
        // 放在 connect() 而不是各个调用方：账户登录与设置页粘 Key 都经过这里，
        // 挂在调用方上迟早漏掉一条（2026-08-18 真机踩到的正是登录那条）。
        if (licenseService != null) {
            licenseService.markAccountUnlocked(key);
        }
        log.info("已连接账户: {}", state.accountId);
        return status();
    }

    /**
     * 用户主动断开 / 退出登录（dev-board#2159）：先让官网吊销本机这把 awdk_，再删本地凭据。
     * 用户断开一台丢失的电脑时，期望这把 Key 立刻失效，而不只是本机忘掉它。
     * 官网连不上或尚无该接口时照样断开本地；结果里 {@code keyRevoked=false}，前端据此提示去官网移除设备。
     * 网络请求不持有本对象的锁。
     */
    public Map<String, Object> signOut() {
        ConnectionSnapshot connection = connectionSnapshot();
        boolean revoked = revokeOnSite(connection);
        Map<String, Object> result = new HashMap<>(disconnect());
        result.put("keyRevoked", revoked);
        return result;
    }

    /**
     * 让官网吊销快照里那把 Key（快照带着它所属站点的地址，换站点后也打回原站点）。
     * 200 = 已吊销；401 = 这把 Key 在官网已经无效。两者都算「已失效」。
     */
    public boolean revokeOnSite(ConnectionSnapshot connection) {
        if (connection == null || connection.key() == null) return true;
        try {
            AccountTransport.Reply reply = transport.send("POST",
                    connection.baseUrl() + "/api/account/keys/self/revoke", connection.key(), "{}");
            if (reply.status() == 200 || reply.status() == 401) return true;
            log.warn("断开连接：官网未吊销本机 Key（HTTP {}），仅删除本地凭据", reply.status());
        } catch (RuntimeException e) {
            log.warn("断开连接：吊销本机 Key 失败（{}），仅删除本地凭据", e.toString());
        }
        return false;
    }

    /** 断开账户连接：删除本地凭据。调用方负责一并清掉权益缓存与平台 AI Key 缓存。 */
    public synchronized Map<String, Object> disconnect() {
        try {
            Files.deleteIfExists(accountFile);
            connectionVersion++;
        } catch (Exception e) {
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("断开连接失败：本地凭据文件无法删除", "Failed to disconnect: could not delete the local credential file"));
        }
        return status();
    }

    /** GET /api/account/status 的数据源。**绝不返回 Key 明文**。 */
    public synchronized Map<String, Object> status() {
        State state = loadState();
        Map<String, Object> result = new HashMap<>();
        boolean connected = !state.authExpired && state.key != null && !state.key.isBlank();
        result.put("connected", connected);
        if (state.authExpired) result.put("authExpired", true);
        if (connected) {
            result.put("username", state.username);
            result.put("accountId", state.accountId);
            result.put("displayName", state.displayName);
            result.put("connectedAt", state.connectedAt);
            result.put("lastSyncAt", state.lastSyncAt);
            result.put("keyMasked", mask(state.key));
        }
        return result;
    }

    public synchronized boolean isConnected() {
        State state = loadState();
        return !state.authExpired && state.key != null && !state.key.isBlank();
    }

    /**
     * 已连接则返回账户 Key 明文，否则 null。
     *
     * 仅供**需要自行向官网/官方服务发带鉴权请求**的服务使用。当前有三处：PR-D 的广场付费项
     * 下载（registry bundle/file 端点要求 {@code Authorization: Bearer awdk_}）、
     * {@code MobileRelayClientService} 的手机中转桥接、{@code OfficialCloudService} 的
     * 官方团队案件库桥接（后两者都是 POST {base}/api/auth/awdk-login 换 awdt_ 设备令牌）。
     * 其余场景一律走本类的 fetchXxx 方法，不要把 Key 拿出去到处传；
     * 尤其**不得**回给前端——{@link #status()} 只暴露掩码。
     */
    public synchronized String currentKeyOrNull() {
        State state = loadState();
        return state.authExpired || state.key == null || state.key.isBlank() ? null : state.key;
    }

    /**
     * 已连接账户在官网侧的稳定账户 id（{@code account.json} 里的那一项）；未连接、
     * 或者是老版本落的盘还没有这一项时返回 null。
     *
     * <p><b>纯本地读，绝不出网</b>——调用方是参与人列表这类每次打开界面都要走的路
     * （spec 2026-09-14 §2.6 的去重键）。需要「没有就补拉一次 /me」的场景走
     * {@link #profileIdentity()}。
     */
    public synchronized String currentAccountIdOrNull() {
        State state = loadState();
        if (state.authExpired || state.key == null || state.key.isBlank()) return null;
        return state.accountId == null || state.accountId.isBlank() ? null : state.accountId;
    }

    /** Who pays for platform calls right now: site and stable account id; null when either is unknown. */
    public synchronized String billingAccountOrNull() {
        String accountId = currentAccountIdOrNull();
        return accountId == null ? null : (domesticAiPlatform() ? "cn:" : "intl:") + accountId;
    }

    /**
     * 现在付款的是谁、哪一次连接（dev-board#2827）：{@code <站点>:<账户 id>#<Key 指纹>}。
     * 没有连接是空串；账户 id 还不知道时 id 写成 {@code ?}。不含 Key。
     */
    public synchronized String payer() {
        String key = currentKeyOrNull();
        if (key == null) return "";
        String accountId = currentAccountIdOrNull();
        return siteProfileService.currentSite() + ":" + (accountId == null ? "?" : accountId) + "#" + fingerprintOf(key);
    }

    /**
     * 已连接账户在官网侧的展示名；未连接、或官网还没给过名字时返回 null。
     *
     * <p><b>纯本地读，绝不出网</b>，口径同 {@link #currentAccountIdOrNull()}。调用方是
     * {@code VersionAuthorResolver.isSelf}——存量历史里的提交署名可能正是这个名字
     * （本机展示名与官网展示名不一定一样），认不出来就会把自己当成同事。
     */
    public synchronized String currentDisplayNameOrNull() {
        State state = loadState();
        if (state.authExpired || state.key == null || state.key.isBlank()) return null;
        return state.displayName == null || state.displayName.isBlank() ? null : state.displayName;
    }

    /**
     * 当前连接账户的指纹（Key 的 SHA-256 前 12 位十六进制）；未连接返回 null。
     *
     * <p>给需要回答「现在连的还是不是刚才那个账户」的地方用——机器级的缓存（平台 AI 密钥、
     * 余额判定结果）都是账户级的内容，换了账号必须作废，否则新账号会接着用上一个账号的额度。
     * <b>指纹是单向的</b>：可以比对、可以进日志，反推不出 Key，因此不受
     * {@link #currentKeyOrNull()} 那条「别把 Key 拿出去传」的限制。
     * 定义只此一处，比对两侧才不会漂。
     */
    public synchronized String accountFingerprintOrNull() {
        return fingerprintOf(currentKeyOrNull());
    }

    private static String fingerprintOf(String key) {
        if (key == null) return null;
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 6);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 0.91.0：被拒（401/403）的那次请求是不是发到了这把 Key 自己的站点。不是（比如启动时站点
     * 解析错了，把国际站的 Key 发到了国内站），那次拒绝说明不了 Key 失效，绝不能据此清掉任何东西。
     * 老账户文件没记站点时视为属于当前站点（与以前的行为一致），首次同步成功后会补记。
     */
    public synchronized boolean keyBelongsToCurrentSite() {
        State state = loadState();
        return state.site == null || state.site.isBlank() || state.site.equals(siteProfileService.currentSite());
    }

    /** 同步成功一次就把当前站点记为这把 Key 的站点（老账户文件补记）。 */
    public synchronized void rememberKeySite() {
        State state = loadState();
        if (state.key == null || state.key.isBlank() || (state.site != null && !state.site.isBlank())) return;
        state.site = siteProfileService.currentSite();
        saveState(state);
    }

    /** Credentials and destination are captured under the same lock used by site switching. */
    public record ConnectionSnapshot(String baseUrl, String key, String fingerprint, long generation) {
        @Override public String toString() { return "ConnectionSnapshot[baseUrl=" + baseUrl + ", generation=" + generation + "]"; }
    }

    public synchronized ConnectionSnapshot connectionSnapshot() {
        long generation = connectionVersion;
        String endpoint = baseUrl();
        String key = currentKeyOrNull();
        return new ConnectionSnapshot(endpoint, key, fingerprintOf(key), generation);
    }

    public synchronized boolean isCurrentConnection(ConnectionSnapshot snapshot) {
        return snapshot != null && snapshot.generation() == connectionVersion
                && java.util.Objects.equals(snapshot.baseUrl(), baseUrl())
                && java.util.Objects.equals(snapshot.key(), currentKeyOrNull());
    }

    private synchronized ConnectionSnapshot requireConnectionSnapshot() {
        ConnectionSnapshot connection = connectionSnapshot();
        if (connection.key() == null) throw new AccountException(AccountException.Kind.NOT_CONNECTED,
                LangText.of(NOT_CONNECTED_MESSAGE));
        return connection;
    }

    /**
     * POST /api/account/ai-consent：给一次同意或撤回留痕。只回状态码（没发出去为负），由调用方决定重不重发；
     * 后台任务，不因为它判账户掉线。
     */
    public int sendConsentRecord(ConnectionSnapshot connection, Map<String, Object> fields) {
        try {
            return transport.send("POST", connection.baseUrl() + "/api/account/ai-consent", connection.key(),
                    objectMapper.writeValueAsString(fields)).status();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** POST /api/account/ai-label: a request for no visible label, or its withdrawal (dev-board#3062). Status only, as above. */
    public int sendVisibleLabelRecord(ConnectionSnapshot connection, Map<String, Object> fields) {
        try {
            return transport.send("POST", connection.baseUrl() + "/api/account/ai-label", connection.key(),
                    objectMapper.writeValueAsString(fields)).status();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * GET /api/account/ai-label, without the key: the version of the label terms in force. Empty when the site has none
     * (also a site without this address), null when it did not say.
     */
    public String visibleLabelTerms(ConnectionSnapshot connection) {
        AccountTransport.Reply reply = transport.send("GET", connection.baseUrl() + "/api/account/ai-label", null, null);
        if (reply.status() == 404) return "";
        if (reply.status() != 200) return null;
        try {
            var version = objectMapper.readTree(reply.body()).get("termsVersion");
            if (version == null) return null;
            if (version.isNull()) return "";
            return version.isTextual() && version.asText().matches("[0-9A-Za-z._-]{1,40}") ? version.asText() : null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    // ==================== 官网数据拉取 ====================

    /** GET /api/account/me —— 余额与账户档案（余额单位是整数分）。 */
    public Map<String, Object> fetchProfile() {
        return getCurrentJson("/api/account/me");
    }

    /**
     * GET /api/account/me，用调用方给定的 awdk_（不是本机连接的那把）。
     *
     * 供 server 模式下「代表某个已桥接用户校验其 Key」使用：Key 由调用方短暂持有、用完即弃，
     * <b>不会落到 account.json，也不会落库</b>。
     */
    public Map<String, Object> fetchProfileWith(String awdkKey) {
        return getJson("/api/account/me", awdkKey);
    }

    /**
     * GET /api/account/entitlements。
     * 契约返回 {@code {"entitlements":[{feature, purchasedAt, orderId}]}}。
     */
    public List<Map<String, Object>> fetchEntitlements() {
        Map<String, Object> body = getCurrentJson("/api/account/entitlements");
        touchLastSync();
        return listOf(body.get("entitlements"));
    }

    /**
     * GET /api/account/ledger?limit=50。
     * 契约返回 {@code {"entries":[...]}}（**不是**总 Spec 字面写的裸数组，以官网契约文档为准）。
     */
    public List<Map<String, Object>> fetchLedger() {
        Map<String, Object> body = getCurrentJson("/api/account/ledger?limit=50");
        return listOf(body.get("entries"));
    }

    /**
     * GET /api/account/ai-usage —— AI 额度的实时口径
     * {@code {configured, hasKey, limitUsd, usageUsd, remainingUsd, keyMasked}}。
     *
     * <p>注意：这个端点在官网仓 master 上实现了，但**没有写进** {@code doc/desktop-contract.md}，
     * 属于契约文档的缺口（已回报）。因此这里当成「可能不存在」处理：任何非 2xx 都由
     * {@link #handle} 抛 AccountException，调用方降级成「额度未知」而不是整块报错。
     *
     * <p>不用 OpenRouter 的 {@code GET /api/v1/key} 代替：那条路要求本地已经 provision 过
     * runtime key（未分配额度的账户根本没有），而这里恰恰要能回答「还没分配」。
     */
    public Map<String, Object> fetchAiUsage() {
        return getCurrentJson("/api/account/ai-usage");
    }

    /** 同 {@link #fetchAiUsage()}，但用调用方给定的 awdk_（server 模式 per-user 通道取汇率口径用）。 */
    public Map<String, Object> fetchAiUsageWith(String awdkKey, String personCountries) {
        AccountTransport.Reply reply = sendFor(personCountries, "GET", baseUrl() + "/api/account/ai-usage", awdkKey, null);
        if (reply.networkFailure()) throw reply.networkError();
        return handle(reply);
    }

    /** Request header: the countries of the person this server asks for (website doc/desktop-contract.md). */
    public static final String PERSON_COUNTRY_HEADER = "X-AWD-Person-Country";

    private AccountTransport.Reply sendFor(String personCountries, String method, String url, String key, String body) {
        return personCountries == null ? transport.send(method, url, key, body)
                : transport.send(method, url, key, body, Map.of(PERSON_COUNTRY_HEADER, personCountries));
    }

    /**
     * POST /api/account/ai-key/region: brings the settings of a platform AI key this server already holds in line with the
     * person's countries, and returns the website's {@code aiRegion}. The key itself is the credential.
     */
    public Map<String, Object> updateAiKeyRegion(String runtimeKey, String accountId, String personCountries) {
        String body = objectMapper.createObjectNode().put("accountId", accountId).toString();
        String url = baseUrl() + "/api/account/ai-key/region";
        AccountTransport.Reply reply = sendFor(personCountries, "POST", url, runtimeKey, body);
        if (reply.networkFailure()) reply = sendFor(personCountries, "POST", url, runtimeKey, body);
        if (reply.networkFailure()) throw reply.networkError();
        return handle(reply);
    }

    /**
     * POST /api/account/ai-key —— 取该账户的 provisioned OpenRouter runtime key。
     * 幂等：已有未禁用的 key 直接返回同一把。
     *
     * @throws AccountException CONFLICT（409 no_credits：账户 Credits 为空）
     *
     * 官网 Credits 重构后已无「先分配额度」这一步：有 Credits 就自动签发 key，
     * 所以旧的 no_allocation 分支不会再出现。留着只为兼容尚未升级的官网。
     */
    public Map<String, Object> fetchAiKey() {
        ConnectionSnapshot connection = requireConnectionSnapshot();
        return fetchAiKeyWith(connection.key(), true, connection.generation(), connection.baseUrl(), null);
    }

    /**
     * 同 {@link #fetchAiKey()}，但用调用方给定的 awdk_。
     *
     * server 模式的 per-user 平台通道走这条：桥接登录/显式刷新时短暂持有该用户的 Key，
     * 换回属于他自己的 runtime key，Key 本身用完即弃（见 {@code PlatformAiKeyService}）。
     */
    public Map<String, Object> fetchAiKeyWith(String awdkKey, String personCountries) {
        return fetchAiKeyWith(awdkKey, false, 0, baseUrl(), personCountries);
    }

    private Map<String, Object> fetchAiKeyWith(String key, boolean currentAccount, long requestVersion, String requestBaseUrl, String personCountries) {
        AccountTransport.Reply reply = sendFor(personCountries, "POST", requestBaseUrl + "/api/account/ai-key", key, "{}");
        if (reply.networkFailure()) {
            // 幂等端点；官网冷启动/瞬断时重试一次，别让新用户的唯一一次登录落成「额度尚未就绪」
            reply = sendFor(personCountries, "POST", requestBaseUrl + "/api/account/ai-key", key, "{}");
        }
        if (reply.networkFailure()) {
            throw reply.networkError();
        }
        String bqtCode = reply.status() >= 400 ? businessErrorCode(reply.body()) : null;
        if (bqtCode != null && BqtBilling.ERROR_CODES.contains(bqtCode)) throw BqtBilling.rejected(bqtCode);
        if (reply.status() == 409) {
            String code = str(parse(reply.body()).get("error"));
            // 文案红线：不得含「登录」「未授权」「请先」——api.js 用这三个子串判掉线并清会话
            if ("client_upgrade_required".equals(code)) {
                throw new AccountException(AccountException.Kind.CONFLICT,
                        LangText.of("请更新客户端后重试", "Please update your client and try again"),
                        "client_upgrade_required");
            }
            if ("no_credits".equals(code)) {
                throw new AccountException(AccountException.Kind.CONFLICT,
                        TopUp.text("creditsUsedUp", "账户余额为空，到官网充值后即可使用平台 AI",
                                "Your account balance is insufficient. Top up to use the platform AI channel"), "no_credits");
            }
            if ("no_allocation".equals(code)) {
                // 旧版官网才会返回；新版已无此分支
                throw new AccountException(AccountException.Kind.CONFLICT,
                        LangText.of("官网尚未为该账户签发 AI 通道密钥，到官网账户页看一下",
                                "The website has not issued an AI channel key for this account yet; check the website account page"));
            }
            throw new AccountException(AccountException.Kind.CONFLICT,
                    LangText.of("官网返回的 AI 账户状态异常（", "The website reported an unexpected AI account status (")
                            + (code == null ? LangText.of("未知", "unknown") : code)
                            + LangText.of("），请到官网账户页查看", "), please check the website account page"));
        }
        if (reply.status() == 503) {
            throw new AccountException(AccountException.Kind.NETWORK,
                    LangText.of("官网 AI 账户服务暂不可用，请稍后重试", "The website's AI account service is temporarily unavailable, please retry shortly"));
        }
        Map<String, Object> body = currentAccount ? handleCurrent(reply, "", key, requestVersion) : handle(reply);
        if (str(body.get("openrouterKey")) == null && str(body.get("apiKey")) == null) {
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("官网返回的 AI 通道密钥为空，请稍后重试", "The website returned an empty AI channel key, please retry shortly"));
        }
        return body;
    }

    // ==================== 个人档案与头像（spec 2026-09-10 §5） ====================
    //
    // 官网的展示名与头像是**唯一权威源**，桌面端只是它的一个编辑入口：本机不存第二份真相，
    // 每一次写都直接打官网，写完把结果同步回本机 User 行（那一步在 AccountIdentitySync）。
    // 本机 `POST /api/users/avatar` 留给自建服务器，local-mode 下前端不再调它。

    /**
     * GET /api/account/me 的**身份视图**：{@code {accountId, displayName, avatarUrl, displayNameIsDefault}}。
     *
     * <p><b>不含 username</b>：用户名退成内部标识，任何界面都不再当名字显示（spec §2 裁决 5）。
     * 走 60 秒 profile 缓存（与顶栏余额端点同一份）——应用启动的 status 与个人设置页
     * 打开的一瞬间会连着问好几次，没必要每次都出网。
     */
    public synchronized Map<String, Object> profileIdentity() {
        String owner = accountFingerprintOrNull();
        if (owner == null) {
            // 未连接时 requireKey() 抛 NOT_CONNECTED；连着而指纹算不出来（SHA-256 不可用）时兜个哨兵
            requireKey();
            owner = "unknown";
        }
        Map<String, Object> me = cachedProfile(owner);
        rememberIdentity(str(me.get("accountId")), str(me.get("displayName")));
        return identityView(str(me.get("accountId")), str(me.get("displayName")),
                str(me.get("avatarUpdatedAt")), Boolean.TRUE.equals(me.get("displayNameIsDefault")));
    }

    /**
     * PATCH /api/account/profile —— 改昵称。
     *
     * <p>本机那一跳是 PUT（uni.request 的 method 枚举里没有 PATCH），出站到官网仍是 PATCH，
     * 与团队那组同一处刻意偏差（护栏 {@code AccountServiceTest.teamHierarchyOutboundShape}）。
     * 长度/字符的判据在官网（400 {@code invalid_display_name}），这里不抄一份。
     */
    public synchronized Map<String, Object> updateDisplayName(String displayName) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("displayName", displayName == null ? "" : displayName.trim());
        Map<String, Object> res = sendJson("PATCH", "/api/account/profile", body);
        String next = str(res.get("displayName"));
        rememberIdentity(null, next);
        // 缓存里那份 displayName 已经旧了；下一次 profileIdentity() 必须看到新名字
        clearBalanceCache();
        return res;
    }

    /**
     * POST /api/account/avatar —— multipart 转发头像。
     * 回 {@code {avatarUpdatedAt, avatarUrl}}：官网只回版本号，地址在这里按 accountId 拼好，
     * 省得前端为了一个地址再拉一趟 /me。2MB 上限与格式判据都在官网（{@code too_large} 等）。
     */
    public synchronized Map<String, Object> uploadAvatar(byte[] content, String filename, String contentType) {
        ConnectionSnapshot connection = requireConnectionSnapshot();
        long requestVersion = connection.generation();
        String key = connection.key();
        AccountTransport.Reply reply = transport.sendMultipart(
                "POST", connection.baseUrl() + "/api/account/avatar", key,
                new AccountTransport.Multipart("file", filename, contentType, content));
        if (reply.networkFailure()) {
            throw reply.networkError();
        }
        Map<String, Object> body = handleCurrent(reply, "", key, requestVersion);
        String updatedAt = str(body.get("avatarUpdatedAt"));
        String url = avatarUrl(accountIdOrFetch(), updatedAt);
        if (url == null) {
            // 地址拼不出来（官网回包缺 avatarUpdatedAt，或这台机器连 accountId 都解析不出来）。
            // 「成功但 avatarUrl 为 null」是一条会咬人的路：AccountController 拿它去
            // applyAvatarUrl(null) 把本机行清空，前端只看 code 照弹「上传成功」——
            // 用户看到的就是「提示成功但头像没了」。宁可报错让人重试，也不要一次静默的清空。
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("官网没有返回头像版本号，头像可能没保存成功，请稍后重试",
                            "The website returned no avatar version, the avatar may not have been saved; please retry shortly"));
        }
        seedAvatarVersion(updatedAt);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("avatarUpdatedAt", updatedAt);
        result.put("avatarUrl", url);
        return result;
    }

    /** DELETE /api/account/avatar —— 删头像，回 {@code {avatarUpdatedAt:null, avatarUrl:null}}。 */
    public synchronized Map<String, Object> deleteAvatar() {
        sendJson("DELETE", "/api/account/avatar", null);
        seedAvatarVersion(null);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("avatarUpdatedAt", null);
        result.put("avatarUrl", null);
        return result;
    }

    /**
     * 头像刚写完官网：把新的版本号就地塞进那份 60 秒 profile 缓存（删除时塞 null）。
     *
     * <p>不这么做的后果是确定的：{@link #profileIdentity()} 的 {@code avatarUpdatedAt} 来自这份缓存，
     * 而 {@code GET /api/account/status} / {@code /api/account/profile} 都会走
     * {@code AccountIdentitySync.refresh()} 拿它回写本机 {@code User} 行——缓存里还是上传前那份，
     * 刚写好的头像当场被回滚（首次上传就是回滚成 null）。
     *
     * <p>为什么是 seed 而不是 {@link #clearBalanceCache()}（{@code updateDisplayName} 走的那条）：
     * 作废之后下一次 {@code profileIdentity()} 要重新问官网 {@code /api/account/me}，
     * 而刚 POST 完那一瞬间官网的读侧未必已经跟上，拿回来的还可能是旧版本号，照样回滚；
     * 新版本号这一刻就在手里，直接写进去不依赖官网的读后写一致性，也不白白作废余额那半。
     * 缓存不存在或归属账户对不上时退回作废——那时本来就没有陈旧值可用。
     */
    private synchronized void seedAvatarVersion(String avatarUpdatedAt) {
        Cached<Map<String, Object>> cache = profileCache;
        String owner = accountFingerprintOrNull();
        if (cache == null || owner == null || !owner.equals(cache.owner())) {
            clearBalanceCache();
            return;
        }
        Map<String, Object> next = new LinkedHashMap<>(cache.value());
        next.put("avatarUpdatedAt", avatarUpdatedAt);
        // fetchedAt 保持原值：这次只让头像那一项跟上，余额该什么时候过期还什么时候过期
        profileCache = new Cached<>(next, cache.fetchedAt(), owner);
    }

    /** 身份视图的唯一拼法，profileIdentity 与写入回包共用。 */
    private Map<String, Object> identityView(String accountId, String displayName,
                                             String avatarUpdatedAt, boolean displayNameIsDefault) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("accountId", accountId);
        view.put("displayName", displayName);
        view.put("avatarUrl", avatarUrl(accountId, avatarUpdatedAt));
        view.put("displayNameIsDefault", displayNameIsDefault);
        return view;
    }

    /**
     * 官网公开头像地址。{@code avatarUpdatedAt} 为空表示这个账户根本没传过头像——
     * 回 null 而不是一个必然 404 的地址（前端本来就有首字母降级）。
     * {@code ?v=} 是缓存版本号，改了头像地址就变，浏览器不会拿旧的那张。
     */
    private String avatarUrl(String accountId, String avatarUpdatedAt) {
        if (accountId == null || accountId.isBlank()) return null;
        if (avatarUpdatedAt == null || avatarUpdatedAt.isBlank() || "null".equals(avatarUpdatedAt)) return null;
        return baseUrl() + "/api/avatar/" + java.net.URLEncoder.encode(accountId, StandardCharsets.UTF_8)
                + "?v=" + java.net.URLEncoder.encode(avatarUpdatedAt, StandardCharsets.UTF_8);
    }

    /** account.json 里的 accountId；老版本落的盘没有这一项时补拉一次 /me。 */
    private String accountIdOrFetch() {
        State state = loadState();
        if (state.accountId != null && !state.accountId.isBlank()) return state.accountId;
        Map<String, Object> me = fetchProfile();
        String accountId = str(me.get("accountId"));
        rememberIdentity(accountId, str(me.get("displayName")));
        return accountId;
    }

    /**
     * 把官网那份身份落回 account.json。null 表示这一项不动
     * （改昵称只知道新名字，不该顺手把 accountId 清掉）。
     */
    private synchronized void rememberIdentity(String accountId, String displayName) {
        State state = loadState();
        if (state.key == null || state.key.isBlank()) return;
        boolean changed = false;
        if (accountId != null && !accountId.isBlank() && !accountId.equals(state.accountId)) {
            state.accountId = accountId;
            changed = true;
        }
        if (displayName != null && !displayName.isBlank() && !displayName.equals(state.displayName)) {
            state.displayName = displayName;
            changed = true;
        }
        if (changed) saveState(state);
    }

    /** 当前站点（cn / intl）。品牌在每个站点卖什么各写各的（pricing.json）。 */
    public String currentSite() {
        return siteProfileService.currentSite();
    }

    /** 品牌在当前站点不卖的东西不建单，也不联系官网。 */
    private void requireSold(String block) {
        if (!BrandConfig.get().sells(currentSite(), block)) throw notSold();
    }

    private static AccountException notSold() {
        return new AccountException(AccountException.Kind.REJECTED,
                LangText.of("此项目目前不出售", "This is not for sale at the moment"), "not_sold");
    }

    // ==================== 会员与充值（dev-board#183/#184） ====================

    /**
     * GET /api/account/membership —— 会员等级、积分与充值/消费累计的全量转发。
     * 契约 {@code {growthPoints, topupCents, spendCents, tier:{...}, nextTier:{...}|null, tiers:[...]}}。
     * 全量端点不缓存（供设置页/会员卡片这类低频、要看最新数据的场景）；
     * 高频轮询走 {@link #balanceSnapshot()}，那边有 TTL 缓存。
     */
    public Map<String, Object> fetchMembership() {
        return getCurrentJson("/api/account/membership");
    }

    /**
     * POST /api/payment/create —— 发起一笔充值支付单。amountCents 单位「分」，参数校验
     * （正整数、上限）在调用方（{@code AccountController.recharge}）做，这里只管转发。
     *
     * <p>微信站响应 {@code present:'qrcode'}（+codeUrl/qrCode），Stripe 站
     * {@code present:'redirect'}（+redirectUrl）；两种形状原样透传，不在桌面端分叉。
     */
    public Map<String, Object> createRecharge(long amountCents, String idempotencyKey) {
        requireSold("topUp");
        ConnectionSnapshot connection = requireConnectionSnapshot();
        long requestVersion = connection.generation();
        String key = connection.key();
        AccountTransport.Reply reply = sendPaymentCreate(connection, key, amountCents, "recharge", null, idempotencyKey);
        return handleCurrent(reply, "", key, requestVersion);
    }

    /**
     * POST /api/payment/create —— 发起个人 Pro 月付订阅订单。
     * 买哪一档、多少钱只听官网的（{@code subscription.introOffer} 的推荐项），代码里不留价格（dev-board#2827）；
     * 官网没给就不下单。409 intro_quota_exhausted 表示首次价刚好用完：重新问一次，按新的推荐项再下一单。
     * 返回实际生效的 skuId、amount 和那份 introOffer，窗口据此写价格。
     */
    public Map<String, Object> createSubscriptionOrder(String idempotencyKey) {
        requireSold("pro");
        ConnectionSnapshot connection = requireConnectionSnapshot();
        long requestVersion = connection.generation();
        String key = connection.key();
        String safeKey = idempotencyKey == null || idempotencyKey.isBlank() ? UUID.randomUUID().toString() : idempotencyKey;

        ProOffer offer = fetchProOffer();
        AccountTransport.Reply reply = sendPaymentCreate(connection, key, offer.amountCents(), "subscription", offer.skuId(), safeKey);
        if (reply.status() == 409 && isPaymentErrorCode(reply.body(), "intro_quota_exhausted")) {
            ProOffer next = fetchProOffer();
            if (!next.skuId().equals(offer.skuId())) {
                offer = next;
                reply = sendPaymentCreate(connection, key, offer.amountCents(), "subscription", offer.skuId(), safeKey + ":std");
            }
        }
        Map<String, Object> result = new LinkedHashMap<>(handlePaymentCreateReply(reply, key, requestVersion));
        result.putIfAbsent("skuId", offer.skuId());
        result.putIfAbsent("amount", offer.amountCents());
        result.put("introOffer", offer.raw());
        return result;
    }

    private record ProOffer(String skuId, long amountCents, Map<?, ?> raw) {}

    private ProOffer fetchProOffer() {
        if (fetchProfile().get("subscription") instanceof Map<?, ?> subscription
                && subscription.get("introOffer") instanceof Map<?, ?> offer
                && offer.get("recommendedSkuId") instanceof String sku && !sku.isBlank()
                && offer.get("recommendedAmountCents") instanceof Number cents && cents.longValue() > 0) {
            return new ProOffer(sku, cents.longValue(), offer);
        }
        throw new AccountException(AccountException.Kind.REJECTED, LangText.of(
                "没有拿到 Pro 的价格，请稍后再试", "The Pro price is not available right now. Please try again later."));
    }

    private AccountTransport.Reply sendPaymentCreate(
            ConnectionSnapshot connection,
            String key,
            long amountCents,
            String kind,
            String skuId,
            String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountCents);
        body.put("kind", kind);
        if (skuId != null) {
            body.put("skuId", skuId);
        }
        body.put("idempotencyKey", idempotencyKey);
        String json;
        try {
            json = objectMapper.writeValueAsString(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        AccountTransport.Reply reply = transport.send("POST", connection.baseUrl() + "/api/payment/create", key, json);
        if (reply.networkFailure()) {
            throw reply.networkError();
        }
        return reply;
    }

    private static boolean isPaymentErrorCode(String body, String expected) {
        if (body == null || body.isBlank()) return false;
        try {
            Map<String, Object> m = CODE_MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
            return expected.equals(m.get("code")) || expected.equals(m.get("error"));
        } catch (Exception ignore) {
            return false;
        }
    }

    private Map<String, Object> handlePaymentCreateReply(AccountTransport.Reply reply, String key, long requestVersion) {
        int status = reply.status();
        if (status == 400 || status == 403 || status == 409) {
            try {
                Map<String, Object> err = CODE_MAPPER.readValue(reply.body(), new TypeReference<Map<String, Object>>() {});
                Object codeObj = err.get("code");
                if (codeObj instanceof String code && !code.isBlank() && !AUTH_ERROR_CODES.contains(code)) {
                    synchronized (this) {
                        if (requestVersion != connectionVersion || !java.util.Objects.equals(key, currentKeyOrNull())) {
                            throw new AccountException(AccountException.Kind.REJECTED,
                                    LangText.of("账户已变化，请重试", "Account changed; please try again"));
                        }
                    }
                    String msg = str(err.get("error"));
                    if (msg == null || msg.isBlank()) {
                        msg = rejectedMessage(code);
                    }
                    throw new AccountException(AccountException.Kind.REJECTED, msg, code);
                }
            } catch (AccountException ae) {
                throw ae;
            } catch (Exception ignore) {
                // fall through to standard handleCurrent
            }
        }
        return handleCurrent(reply, "", key, requestVersion);
    }

    /** GET /api/payment/query?outTradeNo=xxx —— 订单支付状态透传，字段以官网为准。 */
    public Map<String, Object> queryRecharge(String outTradeNo) {
        String encoded = java.net.URLEncoder.encode(outTradeNo, StandardCharsets.UTF_8);
        Map<String, Object> body = getCurrentJson("/api/payment/query?outTradeNo=" + encoded);
        // 查到「已支付」就作废余额缓存：充值弹窗确认到账后立刻 emit wallet-refresh，
        // 顶栏 chip / 会员卡随手重拉，不能让它们再吃 60 秒 TTL 里的旧余额。
        if (body.get("order") instanceof Map<?, ?> order && "paid".equals(order.get("status"))) {
            clearBalanceCache();
        }
        return body;
    }

    // ==================== 插件周期订阅与 scoped plugin-assertion ====================

    private record CachedAssertion(String token, long expSec, String owner) {
        boolean fresh(String currentOwner) {
            long nowSec = System.currentTimeMillis() / 1000L;
            return token != null && !token.isBlank()
                    && java.util.Objects.equals(owner, currentOwner)
                    && nowSec < expSec - 60L;
        }
    }

    private final java.util.concurrent.ConcurrentHashMap<String, CachedAssertion> pluginAssertionCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    public void clearPluginAssertionCache(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) return;
        String suffix = ":" + pluginId;
        pluginAssertionCache.keySet().removeIf(k -> k.endsWith(suffix));
    }

    public void clearAllPluginAssertionCaches() {
        pluginAssertionCache.clear();
    }

    /** GET /api/account/plugin-subscriptions?pluginId=... —— 读取预付通行证套餐与当前订阅态（未登录也可读套餐）。 */
    public Map<String, Object> fetchPluginSubscriptionPlans(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) {
            throw new IllegalArgumentException("pluginId is required");
        }
        ConnectionSnapshot connection = connectionSnapshot();
        String path = "/api/account/plugin-subscriptions?pluginId="
                + java.net.URLEncoder.encode(pluginId.trim(), StandardCharsets.UTF_8);
        AccountTransport.Reply reply = transport.send("GET", connection.baseUrl() + path, connection.key(), null);
        if (reply.networkFailure()) {
            throw reply.networkError();
        }
        Map<String, Object> plans = handle(reply, path);
        if (!BrandConfig.get().sells(currentSite(), "marketplace")) {
            plans = new LinkedHashMap<>(plans);
            plans.put("plans", List.of());
        }
        return plans;
    }

    /** POST /api/payment/create —— 创建插件周期通行证订单（CNY 微信扫码 / USD Stripe 跳转）。 */
    public Map<String, Object> createPluginSubscriptionOrder(
            String pluginId,
            String skuId,
            long amountCents,
            String idempotencyKey) {
        requireSold("marketplace");
        ConnectionSnapshot connection = requireConnectionSnapshot();
        long requestVersion = connection.generation();
        String key = connection.key();
        if (pluginId == null || pluginId.isBlank() || skuId == null || skuId.isBlank() || amountCents <= 0) {
            throw new IllegalArgumentException("Invalid plugin subscription parameters");
        }
        String safeKey = (idempotencyKey == null || idempotencyKey.isBlank())
                ? UUID.randomUUID().toString()
                : idempotencyKey.trim();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountCents);
        body.put("kind", "subscription");
        body.put("skuId", skuId.trim());
        body.put("idempotencyKey", safeKey);
        body.put("lang", LangText.isEnglish() ? "en" : "zh");
        String json;
        try {
            json = objectMapper.writeValueAsString(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        AccountTransport.Reply reply = transport.send("POST", connection.baseUrl() + "/api/payment/create", key, json);
        if (reply.networkFailure()) {
            throw reply.networkError();
        }
        return new LinkedHashMap<>(handlePaymentCreateReply(reply, key, requestVersion));
    }

    /** 查询插件订阅订单状态，复用统一订单回查。 */
    public Map<String, Object> queryPluginOrderStatus(String outTradeNo) {
        return queryRecharge(outTradeNo);
    }

    /**
     * POST /api/account/plugin-assertion —— 为可信官方插件换取短期 HMAC 签名身份与订阅断言（awdpa1.*）。
     * awdk_ 密钥只留在官网通道内，绝不发往第三方/插件业务服务。
     */
    public String fetchPluginAssertion(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) {
            throw new IllegalArgumentException("pluginId is required");
        }
        ConnectionSnapshot connection = requireConnectionSnapshot();
        long requestVersion = connection.generation();
        String key = connection.key();
        String owner = connection.fingerprint() == null ? "unknown" : connection.fingerprint();
        String cacheKey = owner + ":" + pluginId.trim();
        CachedAssertion hit = pluginAssertionCache.get(cacheKey);
        if (hit != null && hit.fresh(owner)) {
            return hit.token();
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(Map.of("pluginId", pluginId.trim()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        AccountTransport.Reply reply = transport.send(
                "POST", connection.baseUrl() + "/api/account/plugin-assertion", key, json);
        if (reply.networkFailure()) {
            throw reply.networkError();
        }
        Map<String, Object> parsed = handleCurrent(reply, "/api/account/plugin-assertion", key, requestVersion);
        Object rawToken = parsed.get("token");
        if (!(rawToken instanceof String token) || token.isBlank()) {
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("官网未返回有效插件凭据，请稍后重试", "Website did not return a valid plugin credential"));
        }
        long expSec = parsed.get("exp") instanceof Number n
                ? n.longValue()
                : (System.currentTimeMillis() / 1000L) + 300L;
        if (isCurrentConnection(connection)) {
            pluginAssertionCache.put(cacheKey, new CachedAssertion(token, expSec, owner));
        }
        return token;
    }

    /** profile 缓存保鲜期：顶栏高频轮询用，够短到充值后很快看见新余额。 */
    private static final long BALANCE_TTL_MS = 60_000L;
    /** membership 摘要保鲜期：等级不常变，没必要跟余额同频。 */
    private static final long MEMBERSHIP_SUMMARY_TTL_MS = 10 * 60_000L;

    /** 内存缓存项：值 + 取到的时间 + 归属账户指纹。指纹对不上一律视为未命中，不需要显式失效也安全。 */
    private record Cached<T>(T value, long fetchedAt, String owner) {
        boolean fresh(String currentOwner, long ttlMs) {
            return owner.equals(currentOwner) && System.currentTimeMillis() - fetchedAt < ttlMs;
        }
    }

    private volatile Cached<Map<String, Object>> profileCache;
    private volatile Cached<Map<String, Object>> membershipSummaryCache;

    /**
     * GET /api/account/balance 的数据源——顶栏高频轮询用的轻端点。
     *
     * <p>未连接账户返回 {@code {connected:false}}（业务正常态，不是错误）。
     * 官网不可达时降级 {@code {connected:true, available:false}}（同 {@code /api/account/usage}
     * 的降级口径，见地雷 6：权益/余额查不到不等于把人锁在外面）。
     * {@code membership} 段拿不到时单独降级为 null，不拖垮余额这半（分开取、分开失败）。
     */
    public synchronized Map<String, Object> balanceSnapshot() {
        if (!isConnected()) {
            return status();
        }
        // accountFingerprintOrNull() 只在 SHA-256 不可用（不会真的发生）时才返回 null；
        // 兜个哨兵值而不是让 Cached.fresh() 里的 owner.equals(null) 抛 NPE
        String owner = accountFingerprintOrNull();
        if (owner == null) owner = "unknown";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("connected", true);
        Map<String, Object> profile;
        try {
            profile = cachedProfile(owner);
        } catch (AccountException e) {
            if (!isConnected()) return status();
            result.put("available", false);
            return result;
        }
        result.put("balanceCents", profile.get("balanceCents"));
        result.put("subscription", profile.get("subscription"));
        result.put("plan", profile.get("plan"));
        if (profile.get("circleFirm") != null) {
            result.put("circleFirm", profile.get("circleFirm"));
        }
        if (profile.get("bqtQingtian") != null) {
            result.put("bqtQingtian", profile.get("bqtQingtian"));
        }
        BqtBilling.copyBillingFields(profile, result);
        Map<String, Object> membership = null;
        try {
            membership = cachedMembershipSummary(owner);
        } catch (AccountException e) {
            log.debug("balance 端点：membership 摘要拿不到，本次降级为 null: {}", e.getMessage());
        }
        if (!isConnected()) return status();
        if (membership != null && membership.get("tier") instanceof Map<?, ?> tier) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("level", tier.get("level"));
            summary.put("key", tier.get("key"));
            summary.put("nameZh", tier.get("nameZh"));
            summary.put("nameEn", tier.get("nameEn"));
            result.put("membership", summary);
        } else {
            result.put("membership", null);
        }
        return result;
    }

    private Map<String, Object> cachedProfile(String owner) {
        Cached<Map<String, Object>> cache = profileCache;
        if (cache != null && cache.fresh(owner, BALANCE_TTL_MS)) {
            return cache.value();
        }
        Map<String, Object> fresh = fetchProfile();
        profileCache = new Cached<>(fresh, System.currentTimeMillis(), owner);
        return fresh;
    }

    private Map<String, Object> cachedMembershipSummary(String owner) {
        Cached<Map<String, Object>> cache = membershipSummaryCache;
        if (cache != null && cache.fresh(owner, MEMBERSHIP_SUMMARY_TTL_MS)) {
            return cache.value();
        }
        Map<String, Object> fresh = fetchMembership();
        membershipSummaryCache = new Cached<>(fresh, System.currentTimeMillis(), owner);
        return fresh;
    }

    // ==================== 试用计量 v0.1.1（权威在官网，本机只缓存 + 展示） ====================

    /** 试用余额保鲜期：同 profile（{@link #BALANCE_TTL_MS}），扣次上报后立即作废。 */
    private static final long TRIAL_TTL_MS = BALANCE_TTL_MS;

    private volatile Cached<Map<String, Object>> trialCache;

    /**
     * GET /api/account/trial —— 官网侧试用余额（权威）。代理方式与 {@link #balanceSnapshot()}
     * 完全一致：Bearer awdk_、同一个 {@link #getJson}、同一套状态码分类。
     * 字段契约见官网 doc/desktop-contract.md「试用计量」节（本仓 docs/trial-metering-account-contract.md）。
     */
    public Map<String, Object> fetchTrialBalance() {
        return getCurrentJson("/api/account/trial");
    }

    /**
     * POST /api/account/trial/turns —— 上报一次已完成、有可展示结果的 AI 回合。
     * 是否计次、是否超额全部由官网判定（按 turnId 幂等）；本机只转发、不做任何扣减。
     */
    public synchronized Map<String, Object> reportTrialTurn(String owner, Map<String, Object> turn) {
        // 与 connect/disconnect 共用锁，检查归属和取凭据/发送不可被换账户插入。
        if (owner == null || !owner.equals(accountFingerprintOrNull())) return Map.of();
        return sendJson("POST", "/api/account/trial/turns", turn);
    }

    /**
     * GET /api/trial/balance 的权威数据源，形状对齐 {@link #balanceSnapshot()}：
     * 未连接 {@code {connected:false}}；官网不可达 {@code {connected:true, available:false}}；
     * 否则 {@code {connected:true, available:true, trial:{...官网原样...}}}。TTL 缓存按账户指纹隔离。
     */
    public synchronized Map<String, Object> trialSnapshot() {
        if (!isConnected()) {
            return status();
        }
        String owner = accountFingerprintOrNull();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("connected", true);
        result.put("accountFingerprint", owner);
        Map<String, Object> trial;
        Cached<Map<String, Object>> cache = trialCache;
        if (cache != null && cache.fresh(owner, TRIAL_TTL_MS)) {
            trial = cache.value();
        } else {
            try {
                trial = fetchTrialBalance();
            } catch (AccountException e) {
                if (!isConnected()) return status();
                result.put("available", false);
                return result;
            }
            trialCache = new Cached<>(trial, System.currentTimeMillis(), owner);
        }
        result.put("available", true);
        result.put("trial", trial);
        return result;
    }

    /** 回合上报成功后作废，下一次读余额拿官网新值。 */
    public void clearTrialCache() {
        trialCache = null;
    }

    /**
     * 作废余额/等级缓存——机器级缓存装的是账户级内容。两类调用方：
     * 换账户（{@link AccountSwitchCleanup} 的 afterConnect/afterDisconnect）、
     * 充值确认到账（{@link #queryRecharge}）——
     * 后者刚花完钱，下一次读余额必须是新值。
     */
    public void clearBalanceCache() {
        profileCache = null;
        membershipSummaryCache = null;
        trialCache = null;
    }

    // ==================== 团队（dev-board#496） ====================
    //
    // 全部走 Bearer awdk_，官网按 Key 解析 accountId。桌面前端从不直连官网，
    // 这一层与 membership 一样是**原样转发**：字段以官网 doc/desktop-contract.md 为准，
    // 不在这里裁剪，也不在这里编造默认值——官网加一个字段，桌面端立刻就能用。

    /** GET /api/account/team —— 我的团队；无团队时官网回 {@code {team:null, invites:[...]}}。 */
    public Map<String, Object> fetchTeam() {
        return getCurrentJson("/api/account/team");
    }

    /** POST /api/account/team —— 创建团队（已有团队时官网回 409）。 */
    public Map<String, Object> createTeam(String name) {
        return sendJson("POST", "/api/account/team", Map.of("name", name == null ? "" : name.trim()));
    }

    /** PATCH /api/account/team —— 改团队名 / 「共享项目名」开关。只传要改的字段。 */
    public Map<String, Object> updateTeam(Map<String, Object> patch) {
        return sendJson("PATCH", "/api/account/team", patch == null ? Map.of() : patch);
    }

    /** POST /api/account/team/invites —— 按手机号邀请（被邀请人可以还没注册）。 */
    public Map<String, Object> createTeamInvite(String phone, String role) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("phone", phone == null ? "" : phone.trim());
        body.put("role", role == null || role.isBlank() ? "MEMBER" : role.trim());
        return sendJson("POST", "/api/account/team/invites", body);
    }

    /** DELETE /api/account/team/invites/{id} —— 撤销尚未接受的邀请。 */
    public Map<String, Object> revokeTeamInvite(String inviteId) {
        return sendJson("DELETE", "/api/account/team/invites/" + segment(inviteId), null);
    }

    /** POST /api/account/team/invites/{id}/accept —— 被邀请手机号本人接受邀请。 */
    public Map<String, Object> acceptTeamInvite(String inviteId) {
        return sendJson("POST", "/api/account/team/invites/" + segment(inviteId) + "/accept", Map.of());
    }

    /** PATCH /api/account/team/members/{accountId} —— 改成员角色。 */
    public Map<String, Object> updateTeamMember(String accountId, String role) {
        return sendJson("PATCH", "/api/account/team/members/" + segment(accountId),
                Map.of("role", role == null ? "" : role.trim()));
    }

    /**
     * PATCH /api/account/team/members/{accountId} —— 只改给了的字段：{@code role} 和/或 {@code title}
     * （职务，展示标签；空串 = 清除）。
     */
    public Map<String, Object> updateTeamMember(String accountId, Map<String, Object> patch) {
        return sendJson("PATCH", "/api/account/team/members/" + segment(accountId),
                patch == null ? Map.of() : patch);
    }

    // ---- Skill 发布（桌面端「发布到 Marketplace」） ----

    /** POST /api/skills —— 以当前账户为作者投稿一个 Skill。同 id 已存在时官网回 400 {@code id_taken}。 */
    public Map<String, Object> submitSkill(Map<String, Object> body) {
        return sendJson("POST", "/api/skills", body);
    }

    /** PUT /api/skills/{id} —— 更新自己发布过的 Skill；不是作者时官网回 403 {@code forbidden}。 */
    public Map<String, Object> updatePublishedSkill(String id, Map<String, Object> body) {
        return sendJson("PUT", "/api/skills/" + segment(id), body);
    }

    /** DELETE /api/account/team/members/{accountId} —— 移除成员，或本人退出（OWNER 不可退出）。 */
    public Map<String, Object> removeTeamMember(String accountId) {
        return sendJson("DELETE", "/api/account/team/members/" + segment(accountId), null);
    }

    /** GET /api/account/team/summary?range=7|30|90 —— 团队看板取数（本团队视角）。 */
    public Map<String, Object> fetchTeamSummary(int range) {
        return fetchTeamSummary(range, "team");
    }

    /**
     * GET /api/account/team/summary?range=&scope=team|firm —— 看板取数。
     * scope=firm 只对已并入律所的团队有意义；**能不能看全所由官网按角色裁决**，
     * 这一层不判——把角色判定抄到桌面端等于给了「改本机一个值就看全所」的机会。
     */
    public Map<String, Object> fetchTeamSummary(int range, String scope) {
        String s = (scope == null || scope.isBlank()) ? "team" : scope.trim();
        return getCurrentJson("/api/account/team/summary?range=" + range + "&scope=" + s);
    }

    // ---- 层级与加入流程（设计 §10.3） ----

    /** POST /api/account/team/join —— 用 8 位团队邀请码加入（已有团队时官网回 409）。 */
    public Map<String, Object> joinTeam(String code) {
        return sendJson("POST", "/api/account/team/join",
                Map.of("code", code == null ? "" : code.trim()));
    }

    /** POST /api/account/team/join-code/regenerate —— 重置团队邀请码，旧码立刻失效。 */
    public Map<String, Object> regenerateTeamJoinCode() {
        return sendJson("POST", "/api/account/team/join-code/regenerate", Map.of());
    }

    /** POST /api/account/team/firm —— 创建律所，本团队成为总部团队。 */
    public Map<String, Object> createFirm(String name) {
        return sendJson("POST", "/api/account/team/firm",
                Map.of("name", name == null ? "" : name.trim()));
    }

    /** POST /api/account/team/firm/join —— 本团队按律所邀请码并入律所。 */
    public Map<String, Object> joinFirm(String code) {
        return sendJson("POST", "/api/account/team/firm/join",
                Map.of("code", code == null ? "" : code.trim()));
    }

    /** PATCH /api/account/team/firm —— 改律所名（总部 OWNER/ADMIN）。 */
    public Map<String, Object> updateFirm(String name) {
        return sendJson("PATCH", "/api/account/team/firm",
                Map.of("name", name == null ? "" : name.trim()));
    }

    /** PATCH /api/account/team/firm —— 本所工作量看板开关（总部 OWNER/ADMIN，dev-board#1890）。 */
    public Map<String, Object> updateFirmWorkloadBoard(boolean enabled) {
        return sendJson("PATCH", "/api/account/team/firm", Map.of("workloadBoardEnabled", enabled));
    }

    /** POST /api/account/team/firm/join-code/regenerate —— 重置律所邀请码。 */
    public Map<String, Object> regenerateFirmJoinCode() {
        return sendJson("POST", "/api/account/team/firm/join-code/regenerate", Map.of());
    }

    /** DELETE /api/account/team/firm/teams/{teamId} —— 移出团队，或该团队自己退出律所。 */
    public Map<String, Object> removeFirmTeam(String teamId) {
        return sendJson("DELETE", "/api/account/team/firm/teams/" + segment(teamId), null);
    }

    /** PUT /api/account/team/projects/{projectKey}/alias —— 管理者给项目短码起别名。 */
    public Map<String, Object> setTeamProjectAlias(String projectKey, String label) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("label", label == null ? "" : label);
        return sendJson("PUT", "/api/account/team/projects/" + segment(projectKey) + "/alias", body);
    }

    /** POST /api/account/team/consent —— 成员确认同意当前团队/律所归属纪元（dev-board#1890 第 3 条）。 */
    public Map<String, Object> confirmTeamConsent(String consentEpoch) {
        return sendJson("POST", "/api/account/team/consent",
                Map.of("consentEpoch", consentEpoch == null ? "" : consentEpoch.trim()));
    }

    /**
     * POST /api/account/team/usage —— 上报一天的使用日聚合。
     *
     * <p>入参是**已经序列化好的 JSON 串**，不是 Map：payload 由
     * {@code TeamUsageRollupService} 组装，那里才是「什么字段可以出本机」的唯一裁决点。
     * 让它把成品交过来，这一层就没有再往里塞字段的机会。
     */
    public Map<String, Object> uploadTeamUsage(String payloadJson) {
        ConnectionSnapshot connection = requireConnectionSnapshot();
        long requestVersion = connection.generation();
        String key = connection.key();
        AccountTransport.Reply reply = transport.send(
                "POST", connection.baseUrl() + "/api/account/team/usage", key, payloadJson);
        if (reply.networkFailure()) {
            throw reply.networkError();
        }
        return handleCurrent(reply, "/api/account/team/usage", key, requestVersion);
    }

    /**
     * 带 Key 的 POST/PATCH/PUT/DELETE 统一出口（GET 走 {@link #getJson}）。
     * body 为 null 表示无请求体——DELETE 带体在部分反代上会被丢掉，不值得冒这个险。
     */
    private Map<String, Object> sendJson(String method, String path, Map<String, Object> body) {
        ConnectionSnapshot connection = requireConnectionSnapshot();
        long requestVersion = connection.generation();
        String key = connection.key();
        String json = null;
        if (body != null) {
            try {
                json = objectMapper.writeValueAsString(body);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e); // 入参都是 String/Boolean，序列化不会失败
            }
        }
        AccountTransport.Reply reply = transport.send(method, connection.baseUrl() + path, key, json);
        if (reply.networkFailure()) {
            throw reply.networkError();
        }
        return handleCurrent(reply, path, key, requestVersion);
    }

    /**
     * 路径段编码。accountId / inviteId / projectKey 都来自前端传参，直接拼进 URL
     * 会让一个带 {@code ../} 或 {@code ?} 的值改写请求的目标端点。
     */
    private static String segment(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("缺少必要的标识参数", "A required identifier is missing"));
        }
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    // ==================== 内部 ====================

    /**
     * 已连接才有 Key，否则请求根本不该发出去。
     *
     * 文案里刻意不写「请先」：前端 api.js 用「登录」「未授权」「请先」三个子串判定未登录，
     * 命中会清会话（浏览器端还会跳登录页）。账户未连接与未登录是两回事。
     */
    private String requireKey() {
        State state = loadState();
        if (state.authExpired || state.key == null || state.key.isBlank()) {
            throw new AccountException(AccountException.Kind.NOT_CONNECTED,
                    LangText.of(NOT_CONNECTED_MESSAGE));
        }
        return state.key;
    }

    // ==================== 账户登录（手机号/邮箱直登，无需人肉搬运 Key） ====================

    /**
     * 官网登录：给手机号发验证码。
     *
     * 这条与下面两个 login 方法一起，替掉了「去官网账户页生成 Key、复制、粘进设置页」
     * 那三步人肉操作。{@code awdk_} Key 本身**保留不动**——权益同步、平台 AI 取 key、
     * {@link #accountFingerprintOrNull()}、流水全挂在它上面，只是用户不再需要亲眼见到它。
     */
    public void sendLoginCode(String phone, String captchaToken) {
        Map<String, Object> body = new HashMap<>();
        body.put("phone", phone == null ? "" : phone.trim());
        // 人机验证 token 必须原样透传：官网启用后不带就是 403，而这个请求体是这里拼的，
        // 桌面端填了也传不过去——2026-08-18 接验证码时正是在这一行断的链。
        body.put("captchaToken", captchaToken == null ? "" : captchaToken.trim());
        postLogin("/api/auth/sms-login/send-code", body);
    }

    /**
     * 官网人机验证的公开配置，原样转给桌面端。
     *
     * **为什么要经我们转一手**：里面只有公开参数（site key / 场景 ID / 身份标），
     * 桌面端直连官网也拿得到。但桌面端本来就只认本机后端一个出口
     * （站点选择、代理、离线判定都在这条链上），让它为了一个配置另开一条直连，
     * 等于多一处要各自维护的网络路径。
     *
     * 官网不可达时返回「未启用」而不是抛错：拿不到配置就渲染不出控件，
     * 而发码本身还有 Layer 1 的限流兜着——为了一个配置读不到就让人登不进来，不划算。
     */
    public Map<String, Object> captchaChallenge(Map<String, String> body) {
        Map<String, Object> request = new HashMap<>();
        if (body != null) for (String field : java.util.List.of("phone", "email", "purpose")) {
            if (body.containsKey(field)) request.put(field, body.get(field));
        }
        return postLogin("/api/auth/captcha-challenge", request);
    }

    public Map<String, Object> captchaConfig() {
        AccountTransport.Reply reply = transport.send("GET", baseUrl() + "/api/auth/captcha-config", null, null);
        if (reply.networkFailure() || reply.status() < 200 || reply.status() >= 300) {
            Map<String, Object> off = new HashMap<>();
            off.put("provider", null);
            return off;
        }
        return parse(reply.body());
    }

    /** 官网登录：手机号 + 验证码换 Key 并连接（大陆站主路径）。 */
    public synchronized Map<String, Object> loginWithPhone(String phone, String code) {
        Map<String, Object> credentials = new HashMap<>();
        credentials.put("phone", phone == null ? "" : phone.trim());
        credentials.put("code", code == null ? "" : code.trim());
        return exchangeAndConnect(credentials);
    }

    /**
     * 官网登录：给邮箱发验证码（国际站主路径）。
     *
     * <p>与 {@link #sendLoginCode} 是同一条分叉的两半：cn 用手机号、intl 用邮箱。
     */
    public void sendLoginCodeByEmail(String email, String captchaToken) {
        Map<String, Object> body = new HashMap<>();
        body.put("email", email == null ? "" : email.trim());
        body.put("captchaToken", captchaToken == null ? "" : captchaToken.trim());
        postLogin("/api/auth/mail-login/send-code", body);
    }

    /**
     * POST /api/account/redeem —— 兑换储值码或绑定 Circle 联盟所邀请码（dev-board#1665）。
     * 若绑定 Circle 邀请码后返回了新的带律所后缀的 displayName，同步写入 account.json 并清空余额缓存。
     */
    public synchronized Map<String, Object> redeemCode(String code) {
        Map<String, Object> body = Map.of("code", code == null ? "" : code.trim());
        Map<String, Object> res = sendJson("POST", "/api/account/redeem", body);
        if (res.get("displayName") instanceof String nextName && !nextName.isBlank()) {
            rememberIdentity(null, nextName);
        }
        clearBalanceCache();
        return res;
    }

    /** 官网登录：邮箱 + 验证码换 Key 并连接（国际站主路径）。 */
    public synchronized Map<String, Object> loginWithEmailCode(String email, String code) {
        return loginWithEmailCode(email, code, null);
    }

    public synchronized Map<String, Object> loginWithEmailCode(String email, String code, String inviteCode) {
        Map<String, Object> credentials = new HashMap<>();
        credentials.put("email", email == null ? "" : email.trim());
        credentials.put("code", code == null ? "" : code.trim());
        if (inviteCode != null && !inviteCode.isBlank()) {
            credentials.put("inviteCode", inviteCode.trim());
        }
        return exchangeAndConnect(credentials);
    }

    /** 官网登录：账号 + 口令换 Key 并连接（两站的存量口令账号）。 */
    public synchronized Map<String, Object> loginWithPassword(String account, String password) {
        return loginWithPassword(account, password, null);
    }

    public synchronized Map<String, Object> loginWithPassword(String account, String password, String inviteCode) {
        Map<String, Object> credentials = new HashMap<>();
        credentials.put("account", account == null ? "" : account.trim());
        credentials.put("password", password == null ? "" : password);
        if (inviteCode != null && !inviteCode.isBlank()) {
            credentials.put("inviteCode", inviteCode.trim());
        }
        return exchangeAndConnect(credentials);
    }

    /** 包晴天律师扫码：创建扫码会话（POST /api/auth/bqt-scan/create）。 */
    public Map<String, Object> createBqtScanSession() {
        return postLogin("/api/auth/bqt-scan/create", Map.of());
    }

    /** 包晴天律师扫码：轮询扫码状态，确认后换取 awdk_ Key 并落盘连接。 */
    public synchronized Map<String, Object> pollBqtScanStatus(String qrid, String pollToken) {
        if (pollToken == null || pollToken.isBlank()) throw new IllegalArgumentException(LangText.of("扫码会话已失效，请重新获取二维码", "Scan session is invalid; request a new QR code"));
        String encodedQrid = java.net.URLEncoder.encode(qrid == null ? "" : qrid.trim(), StandardCharsets.UTF_8);
        String encodedDevice = java.net.URLEncoder.encode(deviceName(), StandardCharsets.UTF_8);
        String path = "/api/auth/bqt-scan/status?qrid=" + encodedQrid + "&issueKey=1&deviceName=" + encodedDevice;
        Map<String, Object> payload = AccountLoginExchange.get(transport, objectMapper, baseUrl(), path, pollToken);
        if ("confirmed".equals(payload.get("status")) && payload.get("key") instanceof String key && !key.isBlank()) {
            Map<String, Object> connected = new LinkedHashMap<>(connect(key));
            connected.put("status", "confirmed");
            if (payload.get("qingtian") != null) {
                connected.put("qingtian", payload.get("qingtian"));
            }
            connected.put("isNewUser", Boolean.TRUE.equals(payload.get("isNewUser")));
            return connected;
        }
        return payload;
    }

    private Map<String, Object> exchangeAndConnect(Map<String, Object> credentials) {
        credentials.put("deviceName", deviceName());
        Map<String, Object> payload = postLogin("/api/auth/exchange-key", credentials);
        if (Boolean.TRUE.equals(payload.get("passwordSetupRequired"))) {
            throw new PasswordSetupRequired(payload);
        }
        String key = str(payload.get("key"));
        if (key == null || key.isBlank()) {
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("官网没有返回账户凭据，请稍后重试",
                            "The website did not return an account credential, please retry shortly"));
        }
        // 复用 connect：它会拉一次 /api/account/me 校验 Key 并落 username/displayName，
        // 在这里另写一份落盘逻辑只会多一处会漂的状态写入。
        Map<String, Object> result = new HashMap<>(connect(key));
        result.put("isNewUser", Boolean.TRUE.equals(payload.get("isNewUser")));
        result.put("mustBindPhone", Boolean.TRUE.equals(payload.get("mustBindPhone")));
        return result;
    }

    /**
     * 登录类请求的出站与状态码分类，实现在 {@link AccountLoginExchange}——
     * 插件云后端的 {@link AwdkLoginService} 走同一条契约（同样的路径、同样的 error code 表），
     * 两边各写一份必然漂。
     *
     * <p>与 {@link #handle} 分开的原因：那个是给「带 Key 的业务请求」用的，401 一律解释成
     * 「Key 无效或已被吊销」。登录阶段还没有 Key，401 的真实含义是验证码错/口令错。
     */
    /** Restricted credential lifecycle operations; the website remains the only password authority. */
    public Map<String, Object> passwordOperation(String operation, Map<String, String> body) {
        if (!java.util.Set.of("setup", "reset/send-code", "reset").contains(operation)) {
            throw new IllegalArgumentException("Unknown password operation");
        }
        Map<String, Object> credentials = new HashMap<>();
        if (body != null) credentials.putAll(body);
        return postLogin("/api/auth/password/" + operation, credentials);
    }

    private Map<String, Object> postLogin(String path, Map<String, Object> body) {
        return AccountLoginExchange.post(transport, objectMapper, baseUrl(), path, body);
    }

    /** Read before the request key: a reconnect between those reads must leave the older generation. */
    public synchronized long connectionVersion() {
        return connectionVersion;
    }

    /** Only a definitive rejection of the current connection may expire it. */
    public synchronized void markUnauthorized(String rejectedKey, long requestVersion) {
        State state = loadState();
        if (requestVersion != connectionVersion || rejectedKey == null || state.authExpired
                || !rejectedKey.equals(state.key)) return;
        state.authExpired = true;
        saveState(state);
        clearBalanceCache();
    }

    private Map<String, Object> handleCurrent(AccountTransport.Reply reply, String path, String key, long requestVersion) {
        synchronized (this) {
            if (requestVersion != connectionVersion || !java.util.Objects.equals(key, currentKeyOrNull()))
                throw new AccountException(AccountException.Kind.REJECTED,
                        LangText.of("账户已变化，请重试", "Account changed; please try again"));
        }
        try {
            return handle(reply, path);
        } catch (AccountException e) {
            if (e.getKind() == AccountException.Kind.UNAUTHORIZED) markUnauthorized(key, requestVersion);
            throw e;
        }
    }

    private Map<String, Object> getCurrentJson(String path) {
        ConnectionSnapshot connection = requireConnectionSnapshot();
        long requestVersion = connection.generation();
        String key = connection.key();
        AccountTransport.Reply reply = transport.send("GET", connection.baseUrl() + path, key, null);
        if (reply.networkFailure()) throw reply.networkError();
        return handleCurrent(reply, path, key, requestVersion);
    }

    private Map<String, Object> getJson(String path, String key) {
        AccountTransport.Reply reply = transport.send("GET", baseUrl() + path, key, null);
        if (reply.networkFailure()) {
            throw reply.networkError();
        }
        return handle(reply, path);
    }

    /**
     * 状态码分类。5xx 归入 NETWORK（服务器故障不等于凭据失效，不能据此清除本地连接），
     * 401 与非团队权限拒绝的 403 才按凭据失效处理。
     */
    /** 官网鉴权层的机器码：这些仍按凭据失效处理。 */
    private static final java.util.Set<String> AUTH_ERROR_CODES = java.util.Set.of("unauthorized", "forbidden", "invalid_key", "key_revoked");

    /** 从 4xx 响应体里取 {"error":"xxx"} 的机器码；不是这个形状就返回 null。 */
    private static final ObjectMapper CODE_MAPPER = new ObjectMapper();

    static String businessErrorCode(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            Map<String, Object> m = CODE_MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
            Object err = m.get("error");
            if (err instanceof String str && !str.isBlank() && str.length() <= 64 && str.matches("[a-z0-9_]+")) {
                return str;
            }
        } catch (Exception ignore) {
            // 非 JSON 或形状不对：交回状态码分支
        }
        return null;
    }

    /**
     * 业务机器码的人话（团队端点契约见官网 doc/desktop-contract.md「团队」节）。
     * 文案红线同 {@link #unauthorizedMessage()}：不得含「登录」「未授权」「请先」。
     */
    public static String rejectedMessage(String code) {
        return switch (code) {
            case "phone_required" -> LangText.of("当前连接的账户没有绑定手机号，不能创建或加入团队。到官网账户页绑定即可；如果这个手机号已经注册过另一个账户，请断开当前账户，改用手机号验证码重新连接", "The connected account has no phone number bound, so it cannot create or join a team. Bind one on the website account page; if that phone number already belongs to another account, disconnect and reconnect with a phone verification code instead");
            case "trial_exhausted" -> LangText.of("试用的 AI 调用次数已用完，具体以协议为准", "Your trial AI turns are used up. Subject to the agreement");
            case "trial_expired" -> LangText.of("试用期已结束，具体以协议为准", "Your trial period has ended. Subject to the agreement");
            case "forbidden" -> LangText.of("当前账户没有执行此团队操作的权限，请刷新团队信息后重试", "Your account does not have permission for this team action. Refresh the team information and try again");
            case "already_in_team" -> LangText.of("这个账户已经在一个团队里了", "This account already belongs to a team");
            case "already_in_firm" -> LangText.of("这个团队已经在一家律所里了", "This team already belongs to a firm");
            case "bad_code" -> LangText.of("邀请码不存在或已失效", "That invite code does not exist or has expired");
            case "invite_accepted" -> LangText.of("这条邀请已经被接受过了", "That invite has already been accepted");
            case "no_team" -> LangText.of("这个账户还没有团队", "This account has no team yet");
            case "no_firm" -> LangText.of("这个团队还没有加入律所", "This team has not joined a firm");
            case "owner_cannot_leave" -> LangText.of("团队负责人不能退出团队", "The team owner cannot leave the team");
            case "head_cannot_leave" -> LangText.of("总部团队不能退出律所", "The head team cannot leave the firm");
            case "workload_board_off" -> LangText.of("管理者还没开启工作量看板，统计留在本机", "Your manager has not turned on the workload board; stats stay on this machine");
            case "firm_reconsent_required" -> LangText.of("团队或律所归属已变化，需重新开启共享确认", "Team or firm membership changed; turn sharing on again to reconfirm");
            case "date_before_firm_join" -> LangText.of("团队并入当前律所之前的日期不会上报给新律所", "Days before joining this firm are not uploaded to the new firm");
            case "date_before_usage_start" -> LangText.of("早于看板起算日的记录不会上报", "Days before the board start date are not uploaded");
            case "stale_consent_epoch" -> LangText.of("团队或律所归属已更新，刷新后再试", "Team or firm membership has changed; refresh and try again");
            case "bad_phone" -> LangText.of("手机号格式不对", "That phone number is not valid");
            case "bad_role" -> LangText.of("角色不合法", "That role is not allowed");
            case "bad_title" -> LangText.of("职务最多 30 个字", "A job title can be at most 30 characters");
            // Skill 投稿（官网 lib/skills-store.ts validateSkillInput 的机器码）
            case "id_taken" -> LangText.of("Marketplace 上已有同标识的 Skill", "A skill with this id already exists in the Marketplace");
            case "invalid_id" -> LangText.of("Skill 标识不合规", "The skill id is not valid");
            case "invalid_name" -> LangText.of("Skill 名称为空或超过 60 字", "The skill name is empty or longer than 60 characters");
            case "invalid_description" -> LangText.of("Skill 简介为空或超过 200 字", "The skill description is empty or longer than 200 characters");
            case "invalid_triggers" -> LangText.of("触发词需要 1–20 个，每个不超过 40 字", "Provide 1-20 trigger phrases, each at most 40 characters");
            case "invalid_tools" -> LangText.of("Skill 声明的工具名不合规", "The skill declares an invalid tool name");
            case "invalid_prompt" -> LangText.of("Skill 正文为空或超过 20000 字", "The skill instructions are empty or longer than 20000 characters");
            case "invalid_output" -> LangText.of("Skill 输出说明超过 2000 字", "The skill output description is longer than 2000 characters");
            case "bad_name" -> LangText.of("名称不能为空", "The name cannot be empty");
            case "rate_limited" -> LangText.of("操作太频繁，稍后再试", "Too many requests, try again shortly");
            // 个人档案与头像（spec 2026-09-10 §5，官网 /api/account/profile 与 /api/account/avatar）
            case "invalid_display_name" -> LangText.of("昵称不合规，换一个（1-24 个字）", "That display name is not allowed; try another one (1-24 characters)");
            case "too_large" -> LangText.of("图片太大，换一张 2MB 以内的", "That image is too large; pick one under 2MB");
            case "invalid_image" -> LangText.of("这不是一张能识别的图片", "That file is not a readable image");
            case "unsupported_format" -> LangText.of("图片格式不支持，用 JPG / PNG / WebP", "That image format is not supported; use JPG, PNG or WebP");
            case "payload_too_large" -> LangText.of("上报数据过大", "The upload is too large");
            case "invalid_code", "invalid_invite_code" -> LangText.of("兑换码或邀请码无效，核对后再试", "That redeem code or invite code is not valid");
            case "disabled" -> LangText.of("该兑换码或邀请码已停用", "That code has been disabled");
            case "expired" -> LangText.of("该兑换码或邀请码已过期", "That code has expired");
            case "already_redeemed" -> LangText.of("你已经兑换过这个码了", "You have already redeemed this code");
            case "exhausted" -> LangText.of("该兑换码已被领完", "That code has reached its redemption limit");
            case "already_bound_same" -> LangText.of("当前账户已绑定该律所邀请码", "Your account is already bound to this firm's invite code");
            case "already_bound_other" -> LangText.of("当前账户已绑定其他 Circle 联盟所邀请码，不可重复绑定", "Your account is already bound to another Circle firm's invite code");
            default -> LangText.of("官网拒绝了这次操作（", "The website rejected this request (") + code + LangText.of("）", ")");
        };
    }

    private Map<String, Object> handle(AccountTransport.Reply reply) {
        return handle(reply, "");
    }

    private Map<String, Object> handle(AccountTransport.Reply reply, String path) {
        int status = reply.status();
        if (status >= 400) {
            // 包晴天积分通道的业务拒绝（含 403 会员失效）：凭据有效，不能落到下面 403 的掉线分支
            String bqtCode = businessErrorCode(reply.body());
            if (bqtCode != null && BqtBilling.ERROR_CODES.contains(bqtCode)) throw BqtBilling.rejected(bqtCode);
        }
        if (status == 401 && path.startsWith("/api/skills")) {
            // 投稿端点：官网尚未部署「Bearer 投稿」时一律 401。这不能说明 Key 失效——
            // 判成 UNAUTHORIZED 会把一把好 Key 标成过期、整个账户掉线。账户真失效由其它端点发现。
            throw new AccountException(AccountException.Kind.REJECTED, LangText.of(
                    "官网暂不接受从客户端发布 Skill，请稍后再试或在官网投稿页提交",
                    "The website does not accept skill publishing from the app yet; try again later or submit on the website"),
                    "publish_unauthorized");
        }
        if (status == 401) {
            throw new AccountException(AccountException.Kind.UNAUTHORIZED, unauthorizedMessage());
        }
        if (status == 403 || status == 404 || status == 409 || status == 400 || status == 413 || status == 429) {
            String code = businessErrorCode(reply.body());
            // 官网 team.ts 的 forbidden 是成员角色不足；鉴权失败另回 unauthorized。
            // 只按团队端点解释该码，保留其他账户接口原有的凭据失效判定。
            // Skill 更新端点同理：403 forbidden = 这个 id 不是我发布的，不是 Key 失效。
            boolean teamForbidden = status == 403 && "forbidden".equals(code)
                    && ("/api/account/team".equals(path) || path.startsWith("/api/account/team/")
                        || path.startsWith("/api/skills/"));
            if (code != null && (teamForbidden || !AUTH_ERROR_CODES.contains(code))) {
                // 团队等业务端点：凭据没问题，是规则不许（dev-board#496 裁决 4 的 phone_required 等）。
                // 折叠成「Key 无效」会让用户去官网重生成一把好 Key，还把真正的原因吞掉。
                throw new AccountException(AccountException.Kind.REJECTED, rejectedMessage(code), code);
            }
            if (status == 403) {
                throw new AccountException(AccountException.Kind.UNAUTHORIZED, unauthorizedMessage());
            }
        }
        if (status >= 500) {
            throw new AccountException(AccountException.Kind.NETWORK,
                    LangText.branded("[[brand]] 服务器暂时不可用，请稍后重试", "The [[brand]] server is temporarily unavailable, please retry shortly"));
        }
        if (status < 200 || status >= 300) {
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("官网返回了预期外的状态（", "The website returned an unexpected status (") + status
                            + LangText.of("），请稍后重试", "), please retry shortly"));
        }
        return parse(reply.body());
    }

    /**
     * 401/403 的文案。双站形态下必须点名站点（双主站设计 §2.6）。
     *
     * <p>另一个站的 Key 拿到本站来用必然 401，而只说「Key 无效或已被撤销」是在指控一把好 Key——
     * 用户会去官网重新生成，再撞一次同样的墙。
     *
     * <p>文案红线同 {@link #requireKey()}：不得含「登录」「未授权」「请先」三个子串，
     * 否则前端 api.js 会把它当掉线清会话。护栏
     * {@code AccountServiceTest.accountMessagesDoNotLookLikeAuthErrors}。
     */
    private String unauthorizedMessage() {
        String base = LangText.of("账户 Key 无效或已被撤销，可到官网账户页重新生成",
                "Account key is invalid or has been revoked; you can generate a new one on the website account page");
        try {
            if (!siteProfileService.multiSite()) return base;
            String others = siteProfileService.otherSites().stream()
                    .map(com.checkba.service.site.SiteProfile::displayName)
                    .reduce((a, b) -> a + LangText.of("、", ", ") + b)
                    .orElse(null);
            if (others == null) return base;
            return base + LangText.of("。当前站点是「" + siteProfileService.displayName()
                            + "」；如果你的账户注册在「" + others + "」，切换站点后重试",
                    ". The current site is \"" + siteProfileService.displayName()
                            + "\"; if your account is registered on \"" + others + "\", switch sites and try again");
        } catch (Exception e) {
            return base;
        }
    }

    private Map<String, Object> parse(String body) {
        if (body == null || body.isBlank()) return Map.of();
        try {
            Map<String, Object> parsed = objectMapper.readValue(body, new TypeReference<>() {});
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("官网返回的内容无法解析，请稍后重试", "Could not parse the website's response, please retry shortly"));
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Object raw) {
        if (raw instanceof List<?> list) {
            return (List<Map<String, Object>>) list;
        }
        return List.of();
    }

    /** 拉取成功后刷新最后同步时间，供设置页展示「最近同步于 …」。 */
    private synchronized void touchLastSync() {
        State state = loadState();
        if (state.key == null) return;
        state.lastSyncAt = Instant.now().toString();
        saveState(state);
    }

    synchronized State loadState() {
        try {
            if (!Files.exists(accountFile)) return new State();
            return objectMapper.readValue(Files.readAllBytes(accountFile), State.class);
        } catch (Exception e) {
            log.warn("account.json 读取失败，按未连接处理: {}", e.getMessage());
            return new State();
        }
    }

    private void saveState(State state) {
        try {
            Files.createDirectories(accountFile.getParent());
            Files.write(accountFile, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(state));
            restrictPermissions(accountFile);
        } catch (Exception e) {
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("账户连接状态写入失败，请检查磁盘权限", "Failed to write the account connection state, please check disk permissions"));
        }
    }

    /**
     * 凭据类 JSON 的共用 mapper。
     *
     * Jackson 默认开着 {@code INCLUDE_SOURCE_IN_LOCATION}：解析失败时异常 message 里会带上
     * 原文片段（{@code at [Source: (byte[])"{\"key\":\"awdk_...\""}）。account.json /
     * license.json / platform-ai-key.json 里存的都是明文密钥，而这些解析失败点普遍
     * {@code log.warn(..., e.getMessage())}——一次半截写入（崩溃/磁盘满）就足以把 0600 的密钥
     * 复制进 0644 的日志文件。关掉源文引用后 Jackson 打印 REDACTED，定位信息（行列、原因）不受影响。
     */
    public static ObjectMapper stateMapper() {
        return com.fasterxml.jackson.databind.json.JsonMapper.builder()
                .disable(com.fasterxml.jackson.core.StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .build();
    }

    /**
     * 存凭据的文件默认 umask 下会落成 0644（同机他人可读），收敛为 0600。
     * 平台 AI 通道的 key 缓存文件也复用这条。
     */
    public static void restrictPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // Windows：文件默认继承用户目录 ACL，无需处理
        } catch (Exception e) {
            log.warn("account.json 权限收敛失败（文件仍可用）: {}", e.getMessage());
        }
    }

    /** 展示用掩码：只留前缀与末 4 位，够用户认出是哪把 Key，又不泄露。 */
    private static String mask(String key) {
        if (key.length() <= KEY_PREFIX.length() + 4) return KEY_PREFIX + "****";
        return KEY_PREFIX + "****" + key.substring(key.length() - 4);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** 登录换 Key 时上报的设备名，官网账户页「已连接的设备」按它显示，形如「Zhiweis-MacBook-Pro (Mac)」。 */
    static String deviceName() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String osLabel = os.contains("mac") ? "Mac" : os.contains("win") ? "Windows" : os.contains("linux") ? "Linux" : "Desktop";
        String host = "";
        try {
            host = java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
        }
        if (host == null) host = "";
        host = host.replaceAll("\\.local$", "").trim();
        String name = host.isEmpty() ? osLabel : host + " (" + osLabel + ")";
        return name.length() > 64 ? name.substring(0, 64) : name;
    }
}
