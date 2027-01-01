// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.brand.BrandConfig;
import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LangText;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 手机端统一账户余额与充值（dev-board#425，spec
 * {@code aiworkdeck_mobile/docs/specs/2026-09-04-mobile-recharge-design.md} §3.2）。
 *
 * <p><b>这条路与 {@code AccountController}/{@code AccountService} 是两回事</b>：那条是
 * 机器级单例（{@code ${awd.data-dir}/account.json}，{@code MachineAccountGuard} 在 server 模式下
 * 只放行 admin），充的是"这台服务器连的那个账户"，与调用者的 userId 无关。手机端是多租户，
 * 复用它等于给 A 的钱记到 B 头上，所以这里从头到尾按 userId 走独立路径。
 *
 * <p>多租户纪律沿用 licensing-billing.md 第 17 条并且更严——充值涉及真金白银，比 AI 额度
 * 更不能有"拿错账户扣钱"的回落分支：
 * <ul>
 *   <li>accountId 只有两个来源：{@code account_binding} 里已有的绑定，或用<b>服务端 User 实体上
 *       已验证的</b>手机号/邮箱向官网 resolve 换来的。<b>绝不接受请求体传入</b>
 *       （做法同 {@link MobileTransferService#requireAccountId}）。</li>
 *   <li>User 既无手机号也无已验证邮箱 → 报错，<b>不回落任何机器级账户</b>。</li>
 *   <li>解析出的 accountId 若已绑给别的 userId，<b>拒绝，不改绑</b>。</li>
 * </ul>
 *
 * <p><b>审核演示账号不再被拒</b>（dev-board#661，2026-09-15 App Review 2.1(b)）：这里原先有一条
 * {@code requireNotReviewAccount}——审核身份（{@code auth.review-account.identity}）请求余额或充值
 * 一律抛 {@link MobileBillingKind#REVIEW_ACCOUNT}，客户端按契约把余额行与充值入口<b>整行隐藏</b>。
 * iOS 1.1.0 因此被 App Review 以 2.1(b) 拒审：审核员用演示账号进来，看不到任何内购入口，
 * 无法验证 App 声明的内购功能。当初拒绝是因为审核身份配的是老板本人的真邮箱，放它 resolve
 * 等于用一把写在审核备注里的公开固定码打开一个真钱包。<b>现在风险改由配置承接</b>：审核身份必须是
 * 一个无真实钱包的专用邮箱（app@官网域名），于是审核账号可以按普通新用户走完整路径
 * （读余额 {@code create=false} → NOT_CONNECTED；点充值 {@code create=true} → resolve 开户），
 * 审核员看得见入口也走得通流程。{@link MobileBillingKind#REVIEW_ACCOUNT} 枚举与 openapi 里的枚举值
 * <b>保留</b>（四端已对齐，删它会连锁），只是服务端不再产生它。
 *
 * <p><b>读余额永不建号</b>（复审 C1）：{@code resolve} 的 {@code create} 位只在
 * {@link #createRecharge}（用户显式发起充值）这一条路上为 true，{@link #balance} 与
 * {@link #queryRecharge} 一律 false。第一版是无条件建号的，而 iOS 设置页的 {@code .task}
 * 无条件读一次余额——「新用户打开设置页」这个纯读动作就会在官网建出一行含明文手机号的真账户，
 * 用户全程无感知、未同意；更糟的是当时 App 的注销流程只删 Java 侧的 app_users 与 account_binding，
 * 从不通知官网，内部口也没有 delete action，于是<b>App 自己建的账号，App 内没有任何路径能删掉</b>，
 * 直接撞 App Store 5.1.1(v) 与个人信息保护法的删除权。这条注销传导已由 dev-board#434 补上
 * （{@code AccountDeletionService} 先调 {@link MobileBillingClient#deleteAccount} 再删本地），
 * 但「读余额永不建号」这条不因此放宽：纯读动作不该替用户建号。
 *
 * <p><b>充值总开关</b>（复审 N1）：{@code mobile.billing.recharge-enabled} 默认 false，
 * 关时 {@link #createRecharge} 与 {@link #queryRecharge} 在做<b>任何</b>别的事情之前短路成
 * {@link MobileBillingKind#DISABLED}，不解析身份、不发上游请求。上一条说的「本期没有充值界面
 * 所以一次号都不会建」<b>不是护栏</b>——{@code POST /api/mobile/billing/recharge} 是活的端点，
 * 任何持有有效 {@code X-Session-Id} 的人直接打它就会走到 {@code create=true}。
 * <b>这个开关的前置条件是 dev-board#434（官网账户注销传导）</b>：Java 侧的传导已经就位，
 * 但它要官网内部口真的有 {@code delete-account} action 才有效，所以开关仍默认关，
 * 等官网那侧上线、{@code mobile.billing.base-url/secret} 配好之后再打开。
 *
 * <p>失败一律带 {@link MobileBillingKind} 判别位（复审 C2），信封里是 {@code kind} 字段，
 * 四端按它分支——第一版只送 message，三端于是各自去猜（安卓硬编码中文串、小程序判
 * {@code code === -1}），全都判错。
 *
 * <p>余额读取带 30 秒 TTL 缓存，<b>缓存键是 userId</b>。现有 {@code AccountService} 用机器指纹
 * 做缓存 owner 校验，那套在多用户场景下会串账，一个字都不能照搬。
 */
@Service
@Slf4j
public class MobileBillingService {

    /** 余额缓存 TTL：短到"充完值刷一下就看得见"，长到能挡住列表页的连续刷新。 */
    static final Duration BALANCE_TTL = Duration.ofSeconds(30);

    /** 缓存条目上限：超过就顺手清一遍过期项，别让长跑进程攒出一张只增不减的表。 */
    private static final int MAX_CACHE_ENTRIES = 10_000;

    /**
     * 幂等键围栏：它会进官网 {@code orders} 表的 {@code UNIQUE(userId, idempotencyKey)}，
     * 收口成 UUID/短串形态，理由同 {@code MobileTransferService.REQUEST_ID}。
     */
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    /** 商户订单号围栏：官网侧生成的形态，只做长度与字符集把关。 */
    private static final Pattern OUT_TRADE_NO = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    /**
     * 微信虚拟支付通道（dev-board#427）。{@code channel} 为空 = 站点默认通道（第一期行为）；
     * 只认这一个显式取值，别的串一律拒——静默当成默认通道等于用户以为在走虚拟支付，
     * 实际拿回一张扫码单。
     */
    private static final String CHANNEL_WXVP = "wxvp";

    /** iOS App Store 内购通道（dev-board#426）。 */
    private static final String CHANNEL_APPSTORE = "appstore";

    /** Android Google Play 内购通道（dev-board#665）。 */
    private static final String CHANNEL_GOOGLEPLAY = "googleplay";

    /** 安卓微信支付 APP 支付通道（dev-board#428）：只要金额，不要档位 / wxCode。 */
    private static final String CHANNEL_WXPAY_APP = "wxpay-app";

    /** Pro via WeChat APP pay: the two website SKUs (intro price / standard monthly). */
    private static final java.util.Set<String> PRO_SKUS = java.util.Set.of("pro_monthly_intro", "pro_monthly",
            // Owner-approved 1-fen payment test; the website quotes it only to allowlisted accounts.
            "pro_test");

    /** 微信道具 id 围栏。只做形态把关，<b>价格权威在官网</b>（不符时官网回 product_mismatch）。 */
    private static final Pattern PRODUCT_ID = Pattern.compile("^[a-z0-9][a-z0-9_]{0,39}$");

    /** 微信虚拟支付单件上限（分），与品牌 pricing.json 的校验同一条规则。 */
    private static final long WXVP_MAX_CENTS = 10_000;

    /**
     * App Store 商品 id 围栏。与微信道具 id 只差一个点号（ASC 里的 id 是
     * {@code credits.cny.50} 这种反域名写法），但<b>刻意分成两条</b>：把点号加进 wxvp 那条
     * 等于顺手放宽了一个已经上线的通道的校验，而两个通道的 id 来自两个不同的商品库。
     */
    private static final Pattern APPSTORE_PRODUCT_ID = Pattern.compile("^[a-z0-9][a-z0-9_.]{0,39}$");

    /** 确认已付款的旧单时放宽：订单里记的是什么就认什么，价格表与 id 规则只管新单。 */
    private static final Pattern PAID_PRODUCT_ID = Pattern.compile("^[a-z0-9_.]{1,150}$");

    /**
     * signedTransaction（苹果 JWS）长度上限。真实交易 JWS 在 2-4KB 量级，16KB 已经很宽；
     * 设上限是因为这串会原样进官网请求体，没有上限等于把一个「往上游灌任意大 body」的口子
     * 挂在一个只要有 session 就能打的端点上。
     */
    private static final int MAX_SIGNED_TRANSACTION_LENGTH = 16 * 1024;

    /** Google Play purchaseToken 上限（通常百余字符，与官网侧 4096 校验一致）。 */
    private static final int MAX_PURCHASE_TOKEN_LENGTH = 4096;

    private final MobileBillingClient billing;
    private final AccountBindingRepository accountBindingRepository;
    private final UserRepository userRepository;

    /** 充值下单/查单的总开关，默认关，见 {@link #requireRechargeEnabled()}。 */
    private final boolean rechargeEnabled;

    /** 品牌在每个站点卖什么各写各的（pricing.json）；不卖的不建单。确认与查单不拦：钱已经付过了。 */
    private final com.checkba.service.site.SiteProfileService site;

    private final Map<Long, CachedBalance> balanceCache = new ConcurrentHashMap<>();

    private record CachedBalance(MobileBillingClient.BalanceResult value, long expiresAtMillis) {
        boolean fresh(long nowMillis) {
            return expiresAtMillis > nowMillis;
        }
    }

    public MobileBillingService(MobileBillingClient billing,
                                AccountBindingRepository accountBindingRepository,
                                UserRepository userRepository,
                                com.checkba.service.site.SiteProfileService site,
                                @Value("${mobile.billing.recharge-enabled:false}") boolean rechargeEnabled) {
        this.billing = billing;
        this.accountBindingRepository = accountBindingRepository;
        this.userRepository = userRepository;
        this.site = site;
        this.rechargeEnabled = rechargeEnabled;
    }

    // ==================== 对外 ====================

    /** No balance-cache reuse: write admission and deletion require current authoritative state. */
    public Map<String, Object> cloudOperation(Long userId, String action, Map<String, Object> parameters) {
        return callWithAccount(userId, false, false, account -> billing.cloudOperation(account, action, parameters));
    }

    public void rememberCloudBillingLanguage(Long userId) {
        String locale=com.checkba.service.AppLanguageScope.current();
        if(locale!=null) userRepository.updateCloudBillingLocale(userId,locale);
    }
    public Map<String, Object> shadowUnmapped(Map<String, Object> report) { return billing.shadowUnmapped(report); }

    public String contentCheck(String stage, String text) { return billing.contentCheck(stage, text); }

    public Map<String, Object> cloudState(Long userId) {
        return cloudOperation(userId, "cloud-state", Map.of());
    }

    @org.springframework.beans.factory.annotation.Autowired private org.springframework.beans.factory.ObjectProvider<CloudStorageMeterService> cloudMeters;
    public Map<String, Object> acceptPostpaid(Long userId, String version) {
        if (!"2026-11-04".equals(version)) throw new IllegalArgumentException(CloudBillingText.get("acceptPolicy"));
        rememberCloudBillingLanguage(userId);
        if(cloudMeters!=null) cloudMeters.getObject().initialize(userId);
        return cloudOperation(userId, "postpaid-accept", Map.of("policyVersion", version));
    }


    /**
     * 余额（带 30 秒 TTL 缓存，键为 userId）。
     *
     * <p><b>纯读动作，{@code create=false}：查无此账户就报 NOT_CONNECTED，绝不建号。</b>
     */
    public MobileBillingClient.BalanceResult balance(Long userId) {
        long now = System.currentTimeMillis();
        CachedBalance hit = balanceCache.get(userId);
        if (hit != null && hit.fresh(now)) {
            return hit.value();
        }
        MobileBillingClient.BalanceResult result =
                callWithAccount(userId, false, true, billing::balance);
        cacheBalance(userId, result, now);
        return result;
    }

    /**
     * 建充值单。
     *
     * <p>{@code idempotencyKey} <b>必须由客户端传入</b>（发起前落盘，扛得住 App 被杀），
     * 缺失即报错——服务端现生成等于没有幂等键，弱网重试会在官网库里留下一串各自绑着独立
     * 二维码的悬挂 pending 单，而官网<b>没有</b>针对充值 pending 单的过期回收任务。
     *
     * <p>这是<b>唯一</b>允许在官网建号的入口（{@code create=true}）：用户显式发起充值，
     * 建号是这个动作的应有之义。
     *
     * <p><b>总开关先行</b>（复审 N1）：{@code mobile.billing.recharge-enabled} 关时（默认）
     * 第一行就抛 DISABLED，参数校验、身份解析、上游请求一律不发生。「本期四端还没有充值界面」
     * 只是没人调，不是护栏——这个端点是活的。
     *
     * <p><b>通道</b>（dev-board#427，spec {@code 2026-09-09-miniprogram-virtual-payment-plan.md} §4；
     * dev-board#426，spec {@code 2026-09-13-ios-iap-and-four-end-alignment-plan.md} §1）：
     * {@code channel} 为空即第一期行为（站点默认通道）；{@code "wxvp"} 是小程序虚拟支付，
     * 此时 {@code productId} / {@code wxCode} 必填；{@code "appstore"} 是 iOS 内购，
     * 此时只要 {@code productId}（商品 id 带点号，如 {@code credits.cny.50}），
     * {@code wxCode} 不属于这条路、传了也不上行，响应是 {@code present=native} + appAccountToken。
     * <b>金额与档位是否匹配不在这里判</b>——价格权威在官网，两处各写一份价格表迟早会对不上；
     * 不符时官网回 400 {@code product_mismatch}，由 {@link HttpMobileBillingClient} 译成 REJECTED。
     */
    public MobileBillingClient.RechargeOrder createRecharge(Long userId, Long amountCents,
                                                            String idempotencyKey, String channel,
                                                            String productId, String wxCode) {
        requireRechargeEnabled();
        if (amountCents == null || amountCents <= 0) {
            throw new IllegalArgumentException(LangText.of(
                    "充值金额必须大于 0", "Top-up amount must be greater than 0"));
        }
        String key = idempotencyKey == null ? "" : idempotencyKey.trim();
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException(LangText.of(
                    "缺少或非法的 idempotencyKey，请升级客户端后重试",
                    "Missing or invalid idempotencyKey; please update the app and try again"));
        }

        String ch = trimToNull(channel);
        String product = null;
        String code = null;
        if (CHANNEL_WXVP.equals(ch)) {
            product = trimToNull(productId);
            code = trimToNull(wxCode);
            if (product == null || !PRODUCT_ID.matcher(product).matches() || amountCents > WXVP_MAX_CENTS) {
                throw new IllegalArgumentException(LangText.of(
                        "缺少或非法的充值档位，请更新小程序后重试",
                        "Missing or invalid top-up product; please update the mini program and try again"));
            }
            if (code == null) {
                // wx.login() 的 code 是一次性的，缺了它官网换不到 openid，签不出 paySig
                throw new IllegalArgumentException(LangText.of(
                        "缺少微信登录凭证，请重新进入充值页",
                        "Missing WeChat login code; please reopen the top-up page"));
            }
        } else if (CHANNEL_APPSTORE.equals(ch) || CHANNEL_GOOGLEPLAY.equals(ch)) {
            // 原生应用商店内购（iOS App Store / Android Google Play）只要档位：wxCode 不上行
            product = trimToNull(productId);
            if (product == null || !APPSTORE_PRODUCT_ID.matcher(product).matches()) {
                throw new IllegalArgumentException(LangText.of(
                        "缺少或非法的充值档位，请更新 App 后重试",
                        "Missing or invalid top-up product; please update the app and try again"));
            }
        } else if (CHANNEL_WXPAY_APP.equals(ch)) {
            // 微信支付 APP 支付：金额口径同默认通道（上面已校 >0），productId / wxCode 即便传了也不上行
        } else if (ch != null) {
            throw new IllegalArgumentException(LangText.of(
                    "不支持的支付通道，请升级客户端后重试",
                    "Unsupported payment channel; please update the app and try again"));
        }

        requireSold(ch == null || CHANNEL_WXPAY_APP.equals(ch) ? BrandConfig.get().sells(site.currentSite(), "topUp")
                : BrandConfig.get().sellsCreditIn(ch, site.currentSite()));

        final String finalProduct = product;
        final String finalCode = code;
        return callWithAccount(userId, true, true,
                accountId -> billing.createRecharge(accountId, amountCents, key, ch, finalProduct, finalCode));
    }

    /**
     * 查充值单状态。到账即作废余额缓存，让下一次 balance 打真源。
     *
     * <p>与下单同一把总开关（复审 N1）：功能关着时查单也没有意义，且下单被挡住时不应该还留着
     * 一个能拿单号打上游的口子。
     *
     * <p>{@code create=false}（查单不是建号的理由），且<b>不做绑定自愈</b>：这条路的 404
     * 既可能是"账户没了"也可能是"单号不属于你"，分不出来就不要动绑定行——真出现账户被注销，
     * 用户读一次余额就会自愈。
     */
    public MobileBillingClient.RechargeStatus queryRecharge(Long userId, String outTradeNo) {
        requireRechargeEnabled();
        String no = outTradeNo == null ? "" : outTradeNo.trim();
        if (!OUT_TRADE_NO.matcher(no).matches()) {
            throw new IllegalArgumentException(LangText.of(
                    "缺少或非法的 outTradeNo", "Missing or invalid outTradeNo"));
        }
        MobileBillingClient.RechargeStatus status = callWithAccount(userId, false, false,
                accountId -> billing.queryRecharge(accountId, no));
        if (status.paid()) {
            balanceCache.remove(userId);
        }
        return status;
    }

    /**
     * 确认一笔 App Store 内购交易（dev-board#426，spec
     * {@code 2026-09-13-ios-iap-and-four-end-alignment-plan.md} §1/§4）。
     *
     * <p>iOS 在 {@code product.purchase} 拿到 {@code .success(.verified(tx))} 之后调这里，
     * <b>拿到 paid 之前绝不 {@code tx.finish()}</b>——finish 掉的交易苹果不再重放，那笔钱就成了
     * 「用户付了、账上没到」的死账。所以本方法与下单共用同一把总开关，但语义是写动作：
     * 云后端不验签（根证书与 bundleId/appAppleId 全在官网），只把 JWS 原样转过去。
     *
     * <p>{@code outTradeNo} <b>可缺省</b>：App 被杀后重放 {@code Transaction.unfinished} 时本地
     * 可能没存下单号，官网用交易里的 appAccountToken 反查 providerRef。给了就做形态校验，
     * 免得把任意串送上去。
     *
     * <p>{@code create=false}（确认一笔已存在的单不是建号的理由），且<b>不做绑定自愈</b>：
     * 理由同 {@link #queryRecharge}——这条路的 404 既可能是「账户没了」也可能是「这笔单不属于你」，
     * 分不出来就不要动绑定行。
     */
    public MobileBillingClient.RechargeStatus confirmAppstore(Long userId, String outTradeNo,
                                                              String signedTransaction) {
        requireRechargeEnabled();
        String jws = signedTransaction == null ? "" : signedTransaction.trim();
        if (jws.isEmpty() || jws.length() > MAX_SIGNED_TRANSACTION_LENGTH) {
            throw new IllegalArgumentException(LangText.of(
                    "缺少或非法的交易凭证", "Missing or invalid transaction receipt"));
        }
        String no = trimToNull(outTradeNo);
        if (no != null && !OUT_TRADE_NO.matcher(no).matches()) {
            throw new IllegalArgumentException(LangText.of(
                    "非法的 outTradeNo", "Invalid outTradeNo"));
        }
        MobileBillingClient.RechargeStatus status = callWithAccount(userId, false, false,
                accountId -> billing.confirmAppstore(accountId, no, jws));
        if (status.paid()) {
            balanceCache.remove(userId);
        }
        return status;
    }

    /**
     * 确认一笔 Google Play 内购交易（dev-board#665）。
     *
     * <p>客户端拿到 BillingClient {@code Purchase}（非 Pending）后调用本入口，收到 {@code paid=true}
     * 后方可执行客户端 consume；官网会在服务端先按 Play Developer API 核验状态、入账后最佳努力 consume。
     */
    public MobileBillingClient.RechargeStatus confirmGooglePlay(Long userId, String outTradeNo,
                                                                String productId, String purchaseToken) {
        requireRechargeEnabled();
        String product = trimToNull(productId);
        if (product == null || !PAID_PRODUCT_ID.matcher(product).matches()) {
            throw new IllegalArgumentException(LangText.of(
                    "缺少或非法的充值档位，请更新 App 后重试",
                    "Missing or invalid top-up product; please update the app and try again"));
        }
        String token = purchaseToken == null ? "" : purchaseToken.trim();
        if (token.isEmpty() || token.length() > MAX_PURCHASE_TOKEN_LENGTH) {
            throw new IllegalArgumentException(LangText.of(
                    "缺少或非法的交易凭证", "Missing or invalid transaction receipt"));
        }
        String no = trimToNull(outTradeNo);
        if (no != null && !OUT_TRADE_NO.matcher(no).matches()) {
            throw new IllegalArgumentException(LangText.of(
                    "非法的 outTradeNo", "Invalid outTradeNo"));
        }
        MobileBillingClient.RechargeStatus status = callWithAccount(userId, false, false,
                accountId -> billing.confirmGooglePlay(accountId, no, product, token));
        if (status.paid()) {
            balanceCache.remove(userId);
        }
        return status;
    }

    public MobileBillingClient.SubscriptionCapability appstoreSubscriptionCapability(Long userId) {
        String product = BrandConfig.get().appStorePlan(site.currentSite());
        if (!rechargeEnabled || product.isEmpty()) return new MobileBillingClient.SubscriptionCapability(false, product);
        String accountId;
        try {
            accountId = requireAccountId(userId);
        } catch (MobileBillingFailureException e) {
            if (e.getKind() != MobileBillingKind.NOT_CONNECTED) throw e;
            // Capability reads never create accounts; new users retain the production offer.
            accountId = null;
        }
        return billing.appstoreSubscriptionCapability(accountId);
    }

    public MobileBillingClient.SubscriptionPreparation prepareAppstoreSubscription(Long userId) {
        requireRechargeEnabled();
        requireSold(!BrandConfig.get().appStorePlan(site.currentSite()).isEmpty());
        // Only this explicit purchase action may create an account; restore/confirm never does.
        return callWithAccount(userId, true, false, billing::prepareAppstoreSubscription);
    }

    public MobileBillingClient.SubscriptionConfirmation confirmAppstoreSubscription(Long userId, String signedTransaction) {
        requireRechargeEnabled();
        String jws = signedTransaction == null ? "" : signedTransaction.trim();
        if (jws.isEmpty() || jws.length() > MAX_SIGNED_TRANSACTION_LENGTH) {
            throw new IllegalArgumentException(LangText.of(
                    "缺少或非法的交易凭证", "Missing or invalid transaction receipt"));
        }
        var result = callWithAccount(userId, false, false,
                accountId -> billing.confirmAppstoreSubscription(accountId, jws));
        if ("CONFIRMED".equals(result.status())) balanceCache.remove(userId);
        return result;
    }

    /**
     * Pro via WeChat APP pay: quote. A read, so it never creates an account (like
     * {@link #appstoreSubscriptionCapability}): a user without a unified account gets
     * {@code available=false, reason=not_connected}.
     */
    public MobileBillingClient.ProQuote proQuote(Long userId) {
        if (!rechargeEnabled || !BrandConfig.get().sells(site.currentSite(), "pro")) return MobileBillingClient.ProQuote.unavailable("disabled");
        try {
            return callWithAccount(userId, false, true, billing::proQuote);
        } catch (MobileBillingFailureException e) {
            if (e.getKind() != MobileBillingKind.NOT_CONNECTED) throw e;
            // Reads never create accounts: quote the new-account offer; createPro creates the account on purchase.
            return billing.proQuote(null);
        }
    }

    /**
     * Pro via WeChat APP pay: create the order. An explicit purchase, so it may create the
     * account ({@code create=true}, as {@link #prepareAppstoreSubscription}). Price authority
     * stays on the website: a stale skuId/amount comes back as REJECTED (product_mismatch).
     */
    public MobileBillingClient.RechargeOrder createPro(Long userId, String skuId, Long amountCents,
                                                       String idempotencyKey) {
        requireRechargeEnabled();
        requireSold(BrandConfig.get().sells(site.currentSite(), "pro"));
        String sku = trimToNull(skuId);
        if (sku == null || !PRO_SKUS.contains(sku)) {
            throw new IllegalArgumentException(LangText.of(
                    "缺少或非法的订阅档位，请重新打开订阅页",
                    "Missing or invalid subscription option; please reopen the subscription page"));
        }
        if (amountCents == null || amountCents <= 0) {
            throw new IllegalArgumentException(LangText.of(
                    "金额必须大于 0", "Amount must be greater than 0"));
        }
        String key = idempotencyKey == null ? "" : idempotencyKey.trim();
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException(LangText.of(
                    "缺少或非法的 idempotencyKey，请升级客户端后重试",
                    "Missing or invalid idempotencyKey; please update the app and try again"));
        }
        return callWithAccount(userId, true, false,
                accountId -> billing.createPro(accountId, sku, amountCents, key));
    }

    // ==================== 身份解析 ====================

    /**
     * 取该用户的官网 accountId（只查不建）。对外保留这个签名给旁路调用；
     * 建号的那条通路只从 {@link #createRecharge} 走。
     */
    public String requireAccountId(Long userId) {
        return requireAccountId(userId, false);
    }

    /**
     * 取该用户的官网 accountId：已绑定就用绑定，未绑定就拿<b>服务端 User 实体上已验证的</b>
     * 手机号/邮箱向官网 resolve 换一个并写入 {@code account_binding}。
     *
     * @param create 是否允许官网按该身份建号，见 {@link MobileBillingClient#resolveAccountId}
     */
    String requireAccountId(Long userId, boolean create) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of(
                        "账号不存在", "Account not found")));

        Optional<AccountBinding> existing = accountBindingRepository.findByUserId(userId);
        if (existing.isPresent()) {
            return existing.get().getExternalAccountId();
        }
        return bindFromVerifiedIdentity(user, create);
    }

    /**
     * 解析 accountId 后执行一次上游调用；上游回 NOT_FOUND 且这次用的是<b>既有绑定</b>时，
     * 清掉那行绑定重解析一次（绑定自愈）。
     *
     * <p>为什么需要自愈：{@link #requireAccountId} 命中既有绑定就直接返回，官网那侧账户被
     * 注销之后这行绑定永远指向一个不存在的账户，用户此后<b>永久</b>只能看到「未找到对应的
     * 统一账户」，App 里没有任何自救路径。{@code AwdkLoginService.resolveUser} 对
     * 「绑定指向的用户已被删除」早有同款自愈分支，这里照抄它的思路，只是方向相反
     * （那边是本地用户没了，这边是官网账户没了）。
     *
     * <p>只重试<b>一次</b>：重解析回来的若还是同一个 accountId（官网账户其实还在，404 来自
     * 别的原因），第二次照样失败就如实报错，不做无限循环。
     *
     * <p>删绑定会顺带影响 {@code MobileTransferService.tryRefund}（它按 userId 找绑定退款）：
     * 但走到这里的前提是官网侧那个账户已经不存在，退款本来就退不回去，而「永久卡死」是更坏的结果。
     */
    private <T> T callWithAccount(Long userId, boolean create, boolean healStaleBinding,
                                  Function<String, T> call) {
        boolean fromExistingBinding = accountBindingRepository.findByUserId(userId).isPresent();
        String accountId = requireAccountId(userId, create);
        try {
            return call.apply(accountId);
        } catch (MobileBillingClient.MobileBillingException e) {
            boolean stale = healStaleBinding
                    && fromExistingBinding
                    && e.getKind() == MobileBillingKind.NOT_FOUND
                    && dropStaleBinding(userId, accountId);
            if (!stale) {
                throw translate(e);
            }
            log.warn("绑定指向的统一账户在官网已不存在，清掉绑定并重新解析：userId={}", userId);
            String refreshed = requireAccountId(userId, create);
            try {
                return call.apply(refreshed);
            } catch (MobileBillingClient.MobileBillingException retry) {
                throw translate(retry);
            }
        }
    }

    /**
     * 只给官网注销通知找人用的留底（dev-board#2701 复审 P1）：自愈清掉绑定之后，官网的注销通知才到，
     * 没有它就找不到本机账号、四张表永远删不掉。它不参与身份解析，见 {@code DroppedAccountBinding}。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.repository.DroppedAccountBindingRepository droppedBindings;

    /** 账户绑定的归属边界（复审第 3 轮）：写绑定、自愈删绑定都在这个人的账号行锁里决定。测试里手工构造时为 null。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountBindingOwnership ownership;

    /**
     * 删掉这行绑定；只在它仍然指向我们刚用过的那个 accountId 时删（避免误删并发新建的行）。删之前先留底。
     * 锁住账号行后再读：官网注销通知已把这个人删掉时什么都不留，免得留底指向一个已删的账号。
     */
    private boolean dropStaleBinding(Long userId, String accountId) {
        if (ownership == null) return dropStaleBindingLocked(userId, accountId);
        return ownership.underUserLock(userId, alive -> alive && dropStaleBindingLocked(userId, accountId));
    }

    private boolean dropStaleBindingLocked(Long userId, String accountId) {
        Optional<AccountBinding> row = accountBindingRepository.findByUserId(userId);
        if (row.isEmpty() || !accountId.equals(row.get().getExternalAccountId())) {
            return false;
        }
        if (droppedBindings != null && droppedBindings.findByExternalAccountId(accountId).isEmpty()) {
            var kept = new com.checkba.model.entity.DroppedAccountBinding();
            kept.setExternalAccountId(accountId);
            kept.setUserId(userId);
            kept.setDroppedAt(LocalDateTime.now());
            droppedBindings.save(kept);
        }
        accountBindingRepository.delete(row.get());
        return true;
    }

    /**
     * 充值总开关（复审 N1）。关时下单与查单一律 {@link MobileBillingKind#DISABLED}，
     * <b>在到达 {@code create=true} 之前短路</b>，不解析身份也不发任何上游请求。
     *
     * <p>为什么需要它：{@code POST /api/mobile/billing/recharge} 是全站唯一走
     * {@code create=true} 的调用方，随本期一起上线且是活的——任何持有有效
     * {@code X-Session-Id} 的人直接打它，就会在官网建出一行含明文手机号的真账户并发注册赠额。
     * 第一版写这一行时 {@code AccountDeletionService} 还只删 Java 侧本地表、不通知官网，
     * 官网内部口也没有 delete action，于是 App 自己建的账号 App 内没有任何路径能删掉——就是
     * 复审 C1 要堵的 App Store 5.1.1(v) 场景，只是触发点从「打开设置页」搬到了「直接打这个端点」。
     * 四端有没有充值界面是社会性约束而不是服务端护栏，所以这一行留着。
     *
     * <p><b>什么时候才允许打开</b>：dev-board#434 已经把注销传导补上（注销先调官网
     * {@code delete-account} 再删本地，官网不可达就不删），剩下的前置条件是官网那侧的
     * action 真的上线、本机 {@code mobile.billing.base-url/secret} 配好；都齐了再把
     * {@code mobile.billing.recharge-enabled}（env {@code MOBILE_BILLING_RECHARGE_ENABLED}）置 true。
     */
    private void requireRechargeEnabled() {
        if (!rechargeEnabled) {
            throw new MobileBillingFailureException(MobileBillingKind.DISABLED, LangText.of(
                    "此服务器未开通统一账户充值",
                    "Unified account top-up is not enabled on this server"));
        }
    }

    private static void requireSold(boolean sold) {
        if (!sold) {
            throw new MobileBillingFailureException(MobileBillingKind.DISABLED, LangText.of(
                    "此项目目前不出售", "This is not for sale at the moment"));
        }
    }

    /**
     * 未绑定：用已验证身份 resolve 并落绑定。手机号优先（大陆主路径），其次已验证邮箱。
     *
     * <p><b>标识回退</b>（复审）：第一版无条件 {@code phone != null ? null : email}，于是
     * 「同时有手机号和已验证邮箱」的用户在国际站被硬拒——官网对不匹配站点能力的标识回
     * {@code 400 phone_not_supported_on_site}，而那条路没有第二次机会。现在按顺序试，
     * <b>只有 REJECTED 才换下一个标识</b>：那是官网在拒绝这个"标识"本身（站点不把手机号
     * 当账号、号码/邮箱形态不合法），这个标识从来就用不了，换一个不构成"换了个人"。
     * <b>NOT_FOUND 绝不回退</b>——那是官网权威地回答"按这个身份没有账户"，回退过去等于把
     * 用户悄悄关联到另一个官网账户上。
     */
    private String bindFromVerifiedIdentity(User user, boolean create) {
        return saveBinding(user.getId(), resolveVerifiedIdentity(user, create));
    }

    /**
     * 懒绑定的出网那一半，给要同时锁多个账号行的写事务在<b>拿任何行锁之前</b>调用（dev-board#2701 复审第 6 轮 R6-1）。
     * 已绑定、账号不存在或这次解析不出来都回 null，不写任何东西；之后持锁的那条路照旧回答（解析不出来时照旧再问一次官网）。
     */
    public String resolveUnboundAccountId(Long userId) {
        if (accountBindingRepository.findByUserId(userId).isPresent()) return null;
        User user = userRepository.findById(userId).orElse(null);
        if (user == null) return null;
        try {
            return resolveVerifiedIdentity(user, false);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 写入 {@link #resolveUnboundAccountId} 事先解析出的绑定；调用方已持有这个人的账号行锁。
     * 写不进去（账号已注销、统一账户已归别人）时照旧抛出，与持锁后懒绑定失败的结果一致：
     * 锁账号行的短事务并入了调用方的事务，吞掉异常只会让外层事务提交时报回滚。
     */
    public void bindResolvedAccountId(Long userId, String accountId) {
        saveBinding(userId, accountId);
    }

    private String resolveVerifiedIdentity(User user, boolean create) {
        String phone = trimToNull(user.getPhone());
        // 资料字段 email 不唯一也未必验过，只认 verifiedEmail
        String email = trimToNull(user.getVerifiedEmail());
        if (phone == null && email == null) {
            throw new MobileBillingFailureException(MobileBillingKind.NOT_CONNECTED, LangText.of(
                    "该账号还没有已验证的手机号或邮箱，无法关联统一账户",
                    "This account has no verified phone or email yet, so it cannot be linked to a unified account"));
        }

        // {phone, email}：恰好一个非 null，顺序即优先级
        List<String[]> attempts = new ArrayList<>(2);
        if (phone != null) attempts.add(new String[]{phone, null});
        if (email != null) attempts.add(new String[]{null, email});

        String accountId = null;
        for (int i = 0; i < attempts.size(); i++) {
            try {
                accountId = billing.resolveAccountId(attempts.get(i)[0], attempts.get(i)[1], create);
                break;
            } catch (MobileBillingClient.MobileBillingException e) {
                if (e.getKind() == MobileBillingKind.REJECTED && i + 1 < attempts.size()) {
                    log.info("统一账户 resolve 拒绝了第 {} 个标识，换下一个再试：userId={}, error={}",
                            i + 1, user.getId(), HttpMobileBillingClient.logCategory(e.getMachineError()));
                    continue;
                }
                throw resolveFailure(e);
            }
        }

        if (!StringUtils.hasText(accountId)) {
            // 200 但没给 accountId：上游异常，不是"这个人没有账户"（红线 7）
            log.warn("官网 resolve 未返回 accountId：userId={}", user.getId());
            throw new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE, LangText.of(
                    "账户关联失败，请稍后重试", "Failed to link the account, please try again later"));
        }
        return accountId.trim();
    }

    /**
     * resolve 的失败翻译：官网回"按这个身份查无账户"（{@code create=false} 时的带 body 404）
     * 表示<b>这个登录账号还没有统一账户</b>，那是 NOT_CONNECTED 而不是 NOT_FOUND——
     * NOT_FOUND 的语义留给"绑定指向的账户没了"。其余原样透传。
     */
    private MobileBillingFailureException resolveFailure(MobileBillingClient.MobileBillingException e) {
        if (e.getKind() == MobileBillingKind.NOT_FOUND) {
            return new MobileBillingFailureException(MobileBillingKind.NOT_CONNECTED, LangText.of(
                    "该账号还没有关联的统一账户",
                    "This account is not linked to a unified account yet"));
        }
        return translate(e);
    }

    /**
     * 落绑定。{@code account_binding} 对 external_account_id 有唯一约束：
     * 已被<b>别的</b> userId 绑走时直接拒绝，绝不改绑——改绑就是把充值记到另一个人头上。
     *
     * <p>本方法刻意不带 {@code @Transactional}：锁账号行与写入在一个短事务里，撞唯一约束后
     * 那个事务回滚，再在事务外读回对方已提交的行；外层若有事务会被标 rollback-only
     * （教训见 mobile-sync.md 地雷 6）。
     */
    private String saveBinding(Long userId, String accountId) {
        try {
            if (ownership == null) return insertBinding(userId, accountId);
            // 在账号行锁里决定：官网注销通知已删掉这个人时不能再给他留一条绑定（复审第 3 轮 P1）
            return ownership.underUserLock(userId, alive -> {
                if (!alive) {
                    throw new MobileBillingFailureException(MobileBillingKind.NOT_CONNECTED, LangText.of(
                            "账号不存在或已注销", "The account does not exist or has already been deleted"));
                }
                return insertBinding(userId, accountId);
            });
        } catch (DataIntegrityViolationException e) {
            // 并发首调：另一个请求已写入，读回它的结果即可
            return accountBindingRepository.findFirstByUserIdOrderByIdAsc(userId)
                    .map(AccountBinding::getExternalAccountId)
                    .orElseThrow(() -> new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE,
                            LangText.of("账户关联失败，请稍后重试",
                                    "Failed to link the account, please try again later")));
        }
    }

    private String insertBinding(Long userId, String accountId) {
        // 一个人只留一条当前绑定（复审第 4 轮 F2）：在账号行锁里看这个人是不是已经被别的请求绑上了。
        // 两个并发解析可能拿到不同的官网账户，后到的那个不能再插一条 X→U 旁边的 Y→U。
        Optional<AccountBinding> mine = accountBindingRepository.findFirstByUserIdOrderByIdAsc(userId);
        if (mine.isPresent() && !accountId.equals(mine.get().getExternalAccountId())) {
            log.warn("这个账号已关联另一个统一账户，沿用已有关联、不再新建：userId={}", userId);
            return mine.get().getExternalAccountId();
        }
        Optional<AccountBinding> owner = accountBindingRepository.findByExternalAccountId(accountId);
        if (owner.isPresent()) {
            if (userId.equals(owner.get().getUserId())) {
                return accountId;
            }
            log.warn("统一账户已绑定到另一个用户，拒绝改绑：userId={} 已绑 userId={}",
                    userId, owner.get().getUserId());
            throw new MobileBillingFailureException(MobileBillingKind.REJECTED, LangText.of(
                    "该统一账户已与另一个登录账号关联，请用原账号登录后充值",
                    "This unified account is already linked to another login; please sign in with that account"));
        }
        AccountBinding row = new AccountBinding();
        row.setUserId(userId);
        row.setExternalAccountId(accountId);
        row.setCreatedAt(LocalDateTime.now());
        // flush：撞唯一约束要在这里抛出来，由 saveBinding 读回对方的行
        accountBindingRepository.saveAndFlush(row);
        log.info("手机端统一账户绑定建立：userId={}", userId);
        return accountId;
    }

    // ==================== 内部 ====================

    private void cacheBalance(Long userId, MobileBillingClient.BalanceResult value, long nowMillis) {
        if (balanceCache.size() >= MAX_CACHE_ENTRIES) {
            balanceCache.entrySet().removeIf(e -> !e.getValue().fresh(nowMillis));
        }
        balanceCache.put(userId, new CachedBalance(value, nowMillis + BALANCE_TTL.toMillis()));
    }

    /** 测试与"换账号"场景用：作废某个用户的余额缓存。 */
    void invalidateBalance(Long userId) {
        balanceCache.remove(userId);
    }

    /**
     * 换壳成 {@link MobileBillingFailureException}（全局处理器 →
     * HTTP 200 + {@code {code:1, kind, outTradeNo?, message}}）。
     *
     * <p><b>kind 与 outTradeNo 必须原样带过去</b>（复审 C2/C4）。第一版这里只留 message，
     * 把 Kind 和官网 409 一起回的 outTradeNo 全丢了——用户刚付过钱却被告知"充值请求被拒绝"，
     * 且再也拿不到单号去查单；三端则只能去猜中文串。
     */
    private MobileBillingFailureException translate(MobileBillingClient.MobileBillingException e) {
        return new MobileBillingFailureException(e.getKind(), e.getMessage(), e.getOutTradeNo());
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
