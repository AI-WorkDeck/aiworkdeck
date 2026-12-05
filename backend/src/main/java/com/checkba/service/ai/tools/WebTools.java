// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Web Tools for the Agent.
 * Includes:
 * 1. Web Search (Bocha AI API)
 * 2. Browse URL (Content Extraction via Playwright)
 */
@Component
@Slf4j
public class WebTools implements AgentToolComponent {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(WebTools.class);

    private static final String USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private static final String BOCHA_API_URL = "https://api.bochaai.com/v1/web-search";
    
    @Value("${bocha.api.key:}")
    private String bochaApiKey;

    @Value("${security.local-mode:false}")
    private boolean localMode;

    // 桌面打包版不注入 BOCHA_API_KEY，环境变量默认为空；管理员可在设置页
    // （external.bocha.apiKey）填 key，DB 值优先于环境变量/配置文件。
    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.SystemSettingService systemSettingService;

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.platform.ExternalProviderResolver externalProviderResolver;

    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.platform.PlatformGatewayClient platformGatewayClient;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.platform.ExternalServiceAvailability externalServiceAvailability;

    /** 搜索的上游超时。**不沿用账户通道的 5 秒**——博查返回 10 条带摘要的结果经常要十几秒。 */
    private static final int SEARCH_TIMEOUT_SECONDS = 30;

    /**
     * 平台档没连账户时不把 search_web 下发给模型（dev-board#750）——它每次都只会回
     * 「尚未连接 AI WorkDeck 账户」，而模型会为此白花一整轮。{@code browse_url} 走本机
     * Playwright，与账户无关，永远照常下发。
     */
    @Override
    public java.util.Set<String> currentlyUnusableTools() {
        if (externalServiceAvailability != null
                && !externalServiceAvailability.usable(
                        com.checkba.service.platform.ExternalServiceProvider.SEARCH)) {
            return java.util.Set.of("search_web");
        }
        return java.util.Set.of();
    }

    @ToolMeta(displayName = "网络搜索", category = "web")
    @Tool("用博查搜索网页，返回搜索结果摘要，适合最新新闻、监管动态、案例，以及中国大陆以外法域的法律。\n"
            + "何时不用：中国大陆法律法规用 law_search / get_law_article（权威库），并据此引用。")
    public String search_web(@P("搜索关键词") String query) {
        log.info("Tool: search_web called for query='{}'", query);

        // 平台代采档：走网关，成本折算 Credits。失败**绝不静默回落 BYOK**——
        // 那会去花用户自己的 Key（同 licensing-billing 地雷 8）。
        if (externalProviderResolver.resolve(
                com.checkba.service.platform.ExternalServiceProvider.SEARCH)
                == com.checkba.service.platform.ExternalServiceProvider.PLATFORM) {
            return searchViaPlatform(query);
        }

        String apiKey = systemSettingService.get("external.bocha.apiKey", bochaApiKey);
        if (apiKey == null || apiKey.isBlank()) {
            return "错误：网络搜索未配置：当前部署未提供博查（Bocha AI）搜索的 API Key"
                    + "（环境变量 BOCHA_API_KEY，可在 bochaai.com 申请）。本次已跳过网络搜索，请基于已有信息继续完成任务。";
        }
        try {
            // Build request body
            String requestBody = objectMapper.writeValueAsString(
                java.util.Map.of(
                    "query", query,
                    "summary", true,
                    "count", 10,
                    "freshness", "noLimit"
                )
            );

            Request request = new Request.Builder()
                    .url(BOCHA_API_URL)
                    .post(RequestBody.create(requestBody, MediaType.parse("application/json")))
                    .addHeader("Authorization", "Bearer " + apiKey)
                    .addHeader("Content-Type", "application/json")
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    log.error("Bocha API returned error: {} - {}", response.code(), response.message());
                    return "Error searching web: Bocha API returned " + response.code() + " " + response.message();
                }

                String responseBody = response.body().string();
                log.debug("Bocha API response: {}", responseBody);

                JsonNode root = objectMapper.readTree(responseBody);
                
                // Check for error in response
                if (root.has("error")) {
                    String errorMsg = root.get("error").asText();
                    log.error("Bocha API error: {}", errorMsg);
                    return "Error searching web: " + errorMsg;
                }

                return formatSearchResults(root, query);
            }

        } catch (Exception e) {
            log.error("Failed to search web via Bocha API", e);
            return "Error searching web: " + e.getMessage();
        }
    }

    /**
     * 平台代采档：把搜索交给网关，官网持凭证调博查并按次扣 Credits。
     *
     * <p>账户错误保留机器分类，由 ToolRegistry 通知前端登录或充值，再回喂跳过说明。
     * 其余故障直接给模型说明文本，让它基于已有信息继续，不打断整轮对话。
     */
    private String searchViaPlatform(String query) {
        try {
            com.checkba.service.platform.PlatformGatewayClient.Result result =
                    platformGatewayClient.call("search", "web",
                            java.util.Map.of("query", query, "count", 10),
                            SEARCH_TIMEOUT_SECONDS);
            return formatSearchResults(result.data(), query);
        } catch (com.checkba.service.platform.GatewayException e) {
            switch (e.getKind()) {
                case NOT_CONNECTED, UNAUTHORIZED, NO_CREDITS -> throw e;
                default -> { }
            }
            log.warn("平台搜索失败 kind={}: {}", e.getKind(), e.getMessage());
            return "网络搜索本次不可用：" + e.getMessage() + e.userHint()
                    + " 本次已跳过网络搜索，请基于已有信息继续完成任务。";
        }
    }

    /** 博查响应 → 给模型看的摘要文本。两条档位共用，避免格式漂移。 */
    private String formatSearchResults(JsonNode root, String query) {
        // Response structure: { "data": { "webPages": { "value": [...] } } }
        // 网关档下 root 已经是 data 那一层，所以两种形态都试一次。
        JsonNode webPages = root.path("data").path("webPages").path("value");
        if (webPages.isMissingNode() || !webPages.isArray() || webPages.size() == 0) {
            webPages = root.path("webPages").path("value");
        }

        if (webPages.isMissingNode() || !webPages.isArray() || webPages.size() == 0) {
            return "No search results found for: " + query;
        }

        StringBuilder summary = new StringBuilder("Search Results for '" + query + "':\n\n");
        int count = 0;
        for (JsonNode page : webPages) {
            if (count >= 5) break;

            String title = page.path("name").asText("No Title");
            String url = page.path("url").asText("");
            String snippet = page.path("snippet").asText("");
            String siteName = page.path("siteName").asText("");
            String datePublished = page.path("datePublished").asText("");

            // Limit snippet length
            if (snippet.length() > 300) {
                snippet = snippet.substring(0, 300) + "...";
            }

            summary.append(count + 1).append(". ").append(title);
            if (!siteName.isEmpty()) {
                summary.append(" [").append(siteName).append("]");
            }
            summary.append("\n");
            summary.append("   Link: ").append(url).append("\n");
            if (!datePublished.isEmpty()) {
                summary.append("   Published: ").append(datePublished).append("\n");
            }
            summary.append("   Snippet: ").append(snippet).append("\n\n");
            count++;
        }

        return summary.toString();
    }

    @ToolMeta(displayName = "浏览网页", category = "web")
    @Tool("打开一个网址并提取其正文。\n"
            + "何时用：已有具体 URL；还没有网址先 search_web。")
    public String browse_url(@P("要打开的网页地址；不带协议时按 https 处理") String url) {
        log.info("Tool: browse_url called for url='{}'", url);
        if (url == null || url.isBlank()) {
            return "Error: url is required.";
        }
        // Ensure URL has protocol
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + url;
        }
        // URL 由 LLM 填写，属不可信输入：先挡掉内网/回环/云元数据目标
        String blocked = com.checkba.util.SsrfGuard.rejectIfBlocked(url);
        if (blocked != null) {
            log.warn("browse_url blocked by SSRF guard: url='{}'", url);
            return blocked;
        }

        // 桌面端绝不在运行时下载浏览器（dev-board#1951）：Playwright 1.43 首次 create() 会拉
        // Chromium+Firefox+WebKit（Windows 实测 677 MB），主 CDN 已对这批旧版本回 400，镜像很慢，
        // 对话随之卡住数分钟还在计费。桌面改用本机已装的 Edge/Chrome，都没有再退回纯 HTTP 抓取。
        if (localMode) {
            return browseOnDesktop(url);
        }
        try (com.microsoft.playwright.Playwright playwright = com.microsoft.playwright.Playwright.create()) {
            com.microsoft.playwright.Browser browser = playwright.chromium().launch(browserLaunchOptions());
            return renderWithBrowser(browser, url);
        } catch (Exception e) {
             log.error("Failed to browse url {} with Playwright", url, e);
             return "Error browsing URL with Playwright: " + e.getMessage();
        }
    }

    static final String SKIP_BROWSER_DOWNLOAD_ENV = "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD";
    private static final int SYSTEM_BROWSER_LAUNCH_TIMEOUT_MS = 15_000;
    private static final int PLAIN_FETCH_MAX_REDIRECTS = 5;
    private static final long PLAIN_FETCH_MAX_BYTES = 5L * 1024 * 1024;

    private static com.microsoft.playwright.BrowserType.LaunchOptions browserLaunchOptions() {
        return new com.microsoft.playwright.BrowserType.LaunchOptions()
                .setHeadless(true)
                .setArgs(java.util.Arrays.asList("--disable-gpu", "--no-sandbox", "--disable-dev-shm-usage"));
    }

    /** 桌面端建 Playwright：驱动随 jar 自带，浏览器一律不下载。 */
    static com.microsoft.playwright.Playwright.CreateOptions desktopCreateOptions() {
        return new com.microsoft.playwright.Playwright.CreateOptions()
                .setEnv(java.util.Map.of(SKIP_BROWSER_DOWNLOAD_ENV, "1"));
    }

    /** 本机浏览器的尝试顺序：Windows 必带 Edge，macOS 多数装了 Chrome。 */
    static java.util.List<String> systemBrowserChannels(String osName) {
        boolean windows = osName != null && osName.toLowerCase(java.util.Locale.ROOT).contains("win");
        return windows ? java.util.List.of("msedge", "chrome") : java.util.List.of("chrome", "msedge");
    }

    private String browseOnDesktop(String url) {
        try (com.microsoft.playwright.Playwright playwright = com.microsoft.playwright.Playwright.create(desktopCreateOptions())) {
            for (String channel : systemBrowserChannels(System.getProperty("os.name"))) {
                com.microsoft.playwright.Browser browser;
                try {
                    browser = playwright.chromium().launch(browserLaunchOptions()
                            .setChannel(channel).setTimeout(SYSTEM_BROWSER_LAUNCH_TIMEOUT_MS));
                } catch (Exception e) {
                    log.info("browse_url: system browser '{}' unavailable: {}", channel, e.getMessage());
                    continue;
                }
                try {
                    return renderWithBrowser(browser, url);
                } finally {
                    try { browser.close(); } catch (Exception ignored) { }
                }
            }
        } catch (Exception e) {
            log.warn("browse_url: Playwright driver unavailable on desktop, using plain fetch: {}", e.getMessage());
        }
        return fetchWithoutBrowser(httpClient, url, com.checkba.util.SsrfGuard::rejectIfBlocked);
    }

    private String renderWithBrowser(com.microsoft.playwright.Browser browser, String url) {
        com.microsoft.playwright.Page page = browser.newPage();
        
        // Set User Agent
        page.setExtraHTTPHeaders(java.util.Collections.singletonMap("User-Agent", USER_AGENT));

        // 每个请求都复校一次：首次检查挡不住 302 跳内网，也挡不住页面自己发的子请求
        page.route("**/*", route -> {
            if (com.checkba.util.SsrfGuard.rejectIfBlocked(route.request().url()) != null) {
                log.warn("browse_url aborted a request to a blocked target: {}", route.request().url());
                route.abort();
            } else {
                route.resume();
            }
        });

        // 导航失败与「等待加载状态超时」必须分开处理。旧代码把两者裹在同一个 catch 里
        // 一律「continue, content might be partially loaded」，于是域名解析失败、连接被拒、
        // 或被 SSRF 路由拦掉时，page.content() 拿到的是 about:blank 或 Chromium 自己的
        // 错误页，照样拼成 "Page Title: …\n\nContent:…" 返回——模型以为自己读到了网页。
        com.microsoft.playwright.Response navResponse;
        try {
            navResponse = page.navigate(url);
        } catch (Exception e) {
            log.warn("browse_url navigation failed for {}: {}", url, e.getMessage());
            return "Error browsing URL: navigation failed (" + e.getMessage()
                    + "). The page was NOT loaded — do not treat this as empty content.";
        }
        try {
            // 网络空闲等待超时是可以容忍的：SPA 常年有长连接，此时页面正文其实已经在了
            page.waitForLoadState(com.microsoft.playwright.options.LoadState.NETWORKIDLE,
                    new com.microsoft.playwright.Page.WaitForLoadStateOptions().setTimeout(20000));
        } catch (Exception e) {
            log.warn("Playwright wait-for-networkidle timed out for {} (continuing with loaded content): {}",
                    url, e.getMessage());
        }
        if (navResponse != null && navResponse.status() >= 400) {
            return "Error browsing URL: the site returned HTTP " + navResponse.status()
                    + ". The page was NOT loaded — do not treat this as empty content.";
        }

        // Get standard HTML
        String html = page.content();
        
        // Use Jsoup to parse and clean the rendered HTML
        Document doc = Jsoup.parse(html);
        String title = doc.title();

        // Basic extraction: remove script, style, nav, footer
        doc.select("script, style, nav, footer, header, aside, .ads, .advertisement, noscript, iframe").remove();

        String bodyText = doc.body() == null ? "" : doc.body().text();

        return renderBrowseResult(url, title, bodyText);
    }

    /**
     * 没有可用浏览器时的退路：纯 HTTP 取页面（不跑 JS）。重定向逐跳过 SSRF 守卫，正文上限 5 MB，
     * 只收 HTML/纯文本。{@code guard} 返回非 null 即拦截（与 {@link com.checkba.util.SsrfGuard#rejectIfBlocked} 同口径），
     * 抽成参数是为了单测能用本机测试服务器。
     */
    static String fetchWithoutBrowser(OkHttpClient baseClient, String url,
                                      java.util.function.Function<String, String> guard) {
        OkHttpClient client = baseClient.newBuilder().followRedirects(false).followSslRedirects(false).build();
        String current = url;
        for (int hop = 0; hop <= PLAIN_FETCH_MAX_REDIRECTS; hop++) {
            String blocked = guard.apply(current);
            if (blocked != null) {
                return blocked;
            }
            Request request = new Request.Builder().url(current).header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.1").build();
            try (Response response = client.newCall(request).execute()) {
                if (response.isRedirect()) {
                    String location = response.header("Location");
                    HttpUrl next = location == null ? null : response.request().url().resolve(location);
                    if (next == null) {
                        return "Error browsing URL: redirect without a valid Location. The page was NOT loaded — do not treat this as empty content.";
                    }
                    current = next.toString();
                    continue;
                }
                if (response.code() >= 400) {
                    return "Error browsing URL: the site returned HTTP " + response.code()
                            + ". The page was NOT loaded — do not treat this as empty content.";
                }
                ResponseBody body = response.body();
                String type = body == null || body.contentType() == null ? "" : body.contentType().toString().toLowerCase(java.util.Locale.ROOT);
                boolean html = type.isEmpty() || type.contains("html");
                if (!html && !type.startsWith("text/plain")) {
                    return "Error browsing URL: " + current + " is not a web page (" + type
                            + "). The page was NOT loaded — do not treat this as empty content.";
                }
                okio.BufferedSource source = body.source();
                source.request(PLAIN_FETCH_MAX_BYTES + 1);
                if (source.getBuffer().size() > PLAIN_FETCH_MAX_BYTES) {
                    return "Error browsing URL: the page is larger than 5 MB. The page was NOT loaded — do not treat this as empty content.";
                }
                java.nio.charset.Charset charset = body.contentType() == null ? null : body.contentType().charset();
                String text = source.getBuffer().readString(charset == null ? StandardCharsets.UTF_8 : charset);
                if (!html) {
                    return renderBrowseResult(current, "", text);
                }
                Document doc = Jsoup.parse(text, current);
                String title = doc.title();
                doc.select("script, style, nav, footer, header, aside, .ads, .advertisement, noscript, iframe").remove();
                return renderBrowseResult(current, title, doc.body() == null ? "" : doc.body().text());
            } catch (IOException e) {
                return "Error browsing URL: navigation failed (" + e.getMessage()
                        + "). The page was NOT loaded — do not treat this as empty content.";
            }
        }
        return "Error browsing URL: too many redirects. The page was NOT loaded — do not treat this as empty content.";
    }

    @jakarta.annotation.PostConstruct
    public void init() {
        // Desktop document startup must not unpack/run a browser it does not use.
        // browseUrl creates its own Playwright/browser on demand; this dry run is not a shared instance.
        if (localMode) return;
        log.info("WebTools initializing: Checking and downloading Playwright browsers if needed...");
        // Define specific env vars to force download if needed, though default behavior is usually sufficient.
        // We launch a browser dry-run to trigger the download mechanism.
        new Thread(() -> {
            try (com.microsoft.playwright.Playwright playwright = com.microsoft.playwright.Playwright.create()) {
                log.info("Playwright created. Launching dry-run browser to ensure binaries are ready...");
                com.microsoft.playwright.Browser browser = playwright.chromium().launch(new com.microsoft.playwright.BrowserType.LaunchOptions()
                        .setHeadless(true)
                        .setArgs(java.util.Arrays.asList("--disable-gpu", "--no-sandbox", "--disable-dev-shm-usage"))
                );
                browser.close();
                log.info("WebTools initialization: Playwright browser is ready.");
            } catch (Exception e) {
                log.error("WebTools initialization warning: Failed to pre-warm Playwright. It will try again on first request.", e);
            }
        }).start();
    }

    /**
     * 把抓到的标题/正文拼成给模型的结果；**抓不到正文时绝不伪装成成功**。
     *
     * <p>抽成静态纯函数是为了能单测：browse_url 本身要拉起 Playwright + Chromium，
     * 单元测试里跑不动，而这里正是判「有没有真读到东西」的地方。
     *
     * <p>为什么空正文必须报错：旧实现无论如何都返回 "Page Title: …\n\nContent:\n…"，
     * 即使正文是空的。这个串**非空**，所以既不会被编排器的空输出归一拦住，
     * 也不会被 ToolResult.success() 判成失败——模型收到一个「成功但什么都没有」的结果，
     * 转头就当这个网页确实没内容。
     */
    static String renderBrowseResult(String url, String title, String bodyText) {
        String body = bodyText == null ? "" : bodyText.trim();
        if (body.isEmpty()) {
            String t = title == null ? "" : title.trim();
            return "Error browsing URL: loaded " + url + " but extracted no readable text"
                    + (t.isEmpty() ? "" : " (page title: " + t + ")")
                    + ". The page may be JS-gated, login-walled, or a PDF/binary — "
                    + "do not treat this as 'the page is empty'.";
        }
        return "Page Title: " + (title == null ? "" : title) + "\n\nContent:\n" + body;
    }
}
