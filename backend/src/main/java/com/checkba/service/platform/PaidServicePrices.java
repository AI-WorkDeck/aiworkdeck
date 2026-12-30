// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.platform;

import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.mcp.UserMcpConnectionService;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * 按次收费、从余额扣的服务：第一次用之前先给价格（dev-board#2827）。
 *
 * <p>对话、Word 窗格和桌面窗口共用这一处：哪项服务花余额、现在什么价、用户看过价格点过「继续」没有。
 * 价格只来自官网：先取实时价，取不到就用同一站点 24 小时内取到过的，再没有就是不知道——不编数字，也不当免费。
 */
@Service
@Slf4j
public class PaidServicePrices {

    private static final Map<String, String> TOOL_SERVICES = Map.of(
            "law_search", ExternalServiceProvider.PKULAW,
            "case_search", ExternalServiceProvider.PKULAW,
            "law_recognition", ExternalServiceProvider.PKULAW,
            "get_law_article", ExternalServiceProvider.PKULAW,
            "qichacha_query", ExternalServiceProvider.QICHACHA,
            "qichacha_equity_penetration", ExternalServiceProvider.QICHACHA,
            "qichacha_ipr", ExternalServiceProvider.QICHACHA);

    private static final Duration LAST_PRICE_IS_GOOD_FOR = Duration.ofHours(24);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, Map<String, String>> TEXT = load();

    /** 一项单价，金额是该站货币的分。 */
    public record Row(String service, String op, String unit, double cents) {}

    /** 一次查价的结果；rows 是开放的那几行，live = 官网当次的回答，payer = 价格是给谁看的（{@link #payer()}）。 */
    public record Quote(String site, List<Row> rows, boolean live, String payer) {
        /** 用这一项会不会扣钱。官网当次说没开放（它会拒绝，不扣费）或标价 0 的不会；其余一律当会。 */
        public boolean charges(String service) {
            return !live || rows.stream().anyMatch(r -> service.equals(r.service()) && r.cents() != 0);
        }
    }

    private record Saved(long at, List<Row> rows) {}

    private final ExternalProviderResolver resolver;
    private final SystemSettingService settings;
    private final AccountService accountService;
    private final PlatformGatewayClient gateway;
    private final SiteProfileService sites;
    private volatile UserMcpConnectionService userConnections;

    LongSupplier now = System::currentTimeMillis;
    Duration wait = Duration.ofSeconds(5);

    public PaidServicePrices(ExternalProviderResolver resolver, SystemSettingService settings,
                             AccountService accountService, PlatformGatewayClient gateway, SiteProfileService sites) {
        this.resolver = resolver;
        this.settings = settings;
        this.accountService = accountService;
        this.gateway = gateway;
        this.sites = sites;
    }

    @Autowired(required = false)
    public void setUserConnections(UserMcpConnectionService userConnections) {
        this.userConnections = userConnections;
    }

    /** 这个 AI 工具花的是哪项服务；不按次收费的是 null。 */
    public static String serviceOfTool(String tool) {
        return tool == null ? null : TOOL_SERVICES.get(tool);
    }

    /** 这项服务是不是从余额扣：连着账户、走官方通道、用户没有接自己的账号。 */
    public boolean spendsBalance(String service, Long userId) {
        if (!resolver.platformAvailable() || accountService.currentKeyOrNull() == null
                || resolver.resolve(service) != ExternalServiceProvider.PLATFORM) return false;
        UserMcpConnectionService own = userConnections;
        return own == null || !PlatformAiUserScope.call(userId, () -> own.hasOverride(service));
    }

    /** 其中哪几项用之前要先给价格。 */
    public Set<String> toAsk(Set<String> services, Long userId) {
        String payer = payer();
        return services.stream().filter(s -> spendsBalance(s, userId) && !agreed(payer, s)).collect(Collectors.toSet());
    }

    /** 现在付款的账户与这次连接（{@link AccountService#payer()}）。 */
    public String payer() {
        return accountService.payer();
    }

    /** 知道是哪个账户；没登录、账户 id 还没拿到时是 false，那时谁也没有同意过。 */
    public static boolean known(String payer) {
        return payer != null && !payer.isEmpty() && !payer.contains(":?#");
    }

    /** 用这个账户付款时，看过这项服务的价格并点了「继续」。同一个账户重新登录不用再问；早先只按站点记的不算。 */
    public boolean agreed(String payer, String service) {
        return known(payer) && "true".equals(settings.get(agreedKey(payer, service), null));
    }

    public void agree(String payer, String service) {
        if (known(payer)) settings.set(agreedKey(payer, service), "true");
    }

    private static String agreedKey(String payer, String service) {
        return "price.agreed." + payer.substring(0, payer.lastIndexOf('#')) + "." + service;
    }

    /**
     * 界面上的按钮去用付费服务：seen 是用户看价格时的账户（price-notice 回的 payer），已经不是它就不调用；
     * 没带来就当没看过，不许花余额。不走官方通道的部署没有余额可花，照常执行。
     */
    public <T, X extends Exception> T spend(String seen, PaidCallScope.Work<T, X> body) throws X {
        if (!resolver.platformAvailable()) return body.run();
        if (seen != null && !seen.equals(payer())) throw PlatformGatewayClient.accountChanged();
        return PaidCallScope.call(seen == null ? "" : seen, body);
    }

    /** 现在的价格；最多等 {@link #wait}。迟到的回答仍会存下，下一次用得上。查价期间换了账户或网站、或不知道是哪个账户时不给价格。 */
    public Quote lookUp() {
        String site = sites.currentSite();
        String asked = payer();
        Quote quote = null;
        try {
            quote = CompletableFuture.supplyAsync(() -> {
                if (!asked.isEmpty() && !known(asked)) learnAccount();
                return read(site, gateway.getPricing((int) Math.max(1, wait.toSeconds())));
            }, PaidServicePrices::inBackground).get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.info("官网价格没有取到：{}", e.getClass().getSimpleName());
        }
        String payer = payer();
        if (!site.equals(sites.currentSite()) || !connection(asked).equals(connection(payer)) || !payer.isEmpty() && !known(payer)) {
            return new Quote(site, List.of(), false, payer);
        }
        return quote != null ? new Quote(site, quote.rows(), quote.live(), payer) : new Quote(site, lastRows(site), false, payer);
    }

    private static String connection(String payer) {
        return payer.substring(payer.lastIndexOf('#') + 1);
    }

    /** 老版本留下的账户文件没有账户 id：问一次官网（拿到后会存下）。 */
    private void learnAccount() {
        try {
            accountService.profileIdentity();
        } catch (RuntimeException e) {
            log.info("账户 id 没有取到：{}", e.getClass().getSimpleName());
        }
    }

    private static void inBackground(Runnable task) {
        Thread thread = new Thread(task, "price-lookup");
        thread.setDaemon(true);
        thread.start();
    }

    /** 官网对 site 的一次回答：存下来，24 小时内取不到时还用得上。 */
    public Quote read(String site, JsonNode root) {
        if (!site.equals(sites.currentSite())) throw new IllegalStateException("site changed");
        List<Row> rows = rowsOf(root);
        remember(site, rows);
        return new Quote(site, rows, !root.path("pricing").isEmpty(), payer());
    }

    public String currentSite() {
        return sites.currentSite();
    }

    /** 官网单价表里开放的那几行；金额看不懂的记 -1（不知道）。 */
    private static List<Row> rowsOf(JsonNode root) {
        List<Row> rows = new ArrayList<>();
        for (JsonNode row : root.path("pricing")) {
            JsonNode exact = row.path("exactCentsPerUnit");
            double cents = (exact.isNumber() ? exact : row.path("creditsPerUnit")).asDouble(-1);
            if (!row.path("enabled").asBoolean(false)) continue;
            rows.add(new Row(row.path("service").asText(""), row.path("op").asText("*"), row.path("unit").asText(""), cents));
        }
        return rows;
    }

    private void remember(String site, List<Row> rows) {
        if (rows.isEmpty()) return;
        try {
            settings.set("price.last." + site, MAPPER.writeValueAsString(new Saved(now.getAsLong(), rows)));
        } catch (Exception e) {
            log.warn("价格没有存下：{}", e.getClass().getSimpleName());
        }
    }

    private List<Row> lastRows(String site) {
        String json = settings.get("price.last." + site, null);
        if (json == null || json.isBlank()) return List.of();
        try {
            Saved saved = MAPPER.readValue(json, Saved.class);
            long age = now.getAsLong() - saved.at();
            return age >= 0 && age <= LAST_PRICE_IS_GOOD_FOR.toMillis() && saved.rows() != null ? saved.rows() : List.of();
        } catch (Exception unreadable) {
            return List.of();
        }
    }

    /** 「法规、案例检索  ¥0.6 / 次」，写法与 frontend/src/utils/prices.js 一致；不知道价格时是 null。 */
    public String priceText(Quote quote, String service) {
        double base = cents(quote, service, "*");
        if (!(base > 0)) return null;
        String price = money(base, quote.site());
        if (ExternalServiceProvider.QICHACHA.equals(service) && cents(quote, service, "eci_info") > base) {
            price = text("from").replace("{price}", price);
        }
        String line = serviceName(service) + "  " + text("perCall").replace("{price}", price);
        return "intl".equals(quote.site()) ? line + "\n\n" + text("rounded") : line;
    }

    /**
     * 精确 op 单价展示（例如 {@code ("qichacha", "search_tenders")} → {@code "¥0.36 / 次"}，
     * 国际站亚美分精确价如 {@code 5.3683272} 美分 → {@code "$0.0537 / 次"}）。
     * 仅匹配精确 {@code op}（绝不回退到 {@code "*"}，避免把 1 积分知产价误当 3 积分标讯价），
     * 价格未知或未开放时返回 {@code null}，绝不硬编码数字。
     */
    public String exactOpPriceText(Quote quote, String service, String op) {
        if (quote == null || service == null || op == null) return null;
        double exact = exactOpCents(quote, service, op);
        if (!(exact > 0)) return null;
        return text("perCall").replace("{price}", exactMoney(exact, quote.site()));
    }

    /** 从本机 24 小时内缓存的官网单价表读取精确 op 价格（无网络阻塞）；未知时返回 null。 */
    public String cachedExactOpPriceText(String service, String op) {
        String site = sites.currentSite();
        List<Row> rows = lastRows(site);
        if (rows.isEmpty()) return null;
        return exactOpPriceText(new Quote(site, rows, false, payer()), service, op);
    }

    private static double exactOpCents(Quote quote, String service, String op) {
        for (Row row : quote.rows()) {
            if (service.equals(row.service()) && op.equals(row.op()) && row.cents() > 0) {
                return row.cents();
            }
        }
        return 0;
    }

    /** 与官网 findPricing 一致：先找精确 op，再找通配。 */
    private static double cents(Quote quote, String service, String op) {
        double any = 0;
        for (Row row : quote.rows()) {
            if (!service.equals(row.service()) || !(row.cents() > 0)) continue;
            if (op.equals(row.op())) return row.cents();
            if ("*".equals(row.op())) any = row.cents();
        }
        return any;
    }

    private static String money(double cents, String site) {
        BigDecimal value = BigDecimal.valueOf(Math.max(1, Math.round(cents))).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY);
        return "cn".equals(site) ? "¥" + value.stripTrailingZeros().toPlainString() : "$" + value.toPlainString();
    }

    /**
     * 精确 op 金额格式化：整分沿用两位小数（如 {@code ¥0.36} / {@code $0.36}），
     * 国际站含亚美分小数（如 {@code 5.3683272} 美分）保留至多 4 位小数（如 {@code $0.0537}）而非粗暴截断成 {@code $0.05}。
     */
    private static String exactMoney(double cents, String site) {
        boolean wholeCent = Math.abs(cents - Math.rint(cents)) < 1e-6;
        if (wholeCent) {
            return money(cents, site);
        }
        BigDecimal value = BigDecimal.valueOf(cents)
                .movePointLeft(2)
                .setScale(4, RoundingMode.HALF_UP)
                .stripTrailingZeros();
        if (value.scale() < 2) {
            value = value.setScale(2, RoundingMode.UNNECESSARY);
        }
        return "cn".equals(site) ? "¥" + value.toPlainString() : "$" + value.toPlainString();
    }

    public static String serviceName(String service) {
        return text(ExternalServiceProvider.QICHACHA.equals(service) ? "company" : "law");
    }

    /** /i18n/price-notice.json 里的一句，按当前界面语言。 */
    public static String text(String token) {
        return LangText.of(TEXT.get(token));
    }

    /** 这句话在任何一种界面语言里的写法。 */
    public static boolean isText(String token, String said) {
        return TEXT.get(token).containsValue(said);
    }

    private static Map<String, Map<String, String>> load() {
        try (var input = PaidServicePrices.class.getResourceAsStream("/i18n/price-notice.json")) {
            if (input == null) throw new IllegalStateException("Price notice messages missing");
            return new ObjectMapper().readValue(input, new TypeReference<>() {});
        } catch (java.io.IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }
}
