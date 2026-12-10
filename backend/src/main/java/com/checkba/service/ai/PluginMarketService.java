// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import cn.hutool.core.io.FileUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.service.LangText;
import com.checkba.service.market.MarketPurchaseGate;
import com.checkba.service.market.RegistryReply;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 在线插件广场客户端（官网注册表，配置 ai.plugins.registry-url）。
 * 契约见 docs/PLUGIN_DISTRIBUTION.md §6/§7。
 *
 * 与 Skill 广场的本质区别：插件是可执行代码、与宿主同 JVM 同权限，因此
 * **安装前必须验签**——平台用 Ed25519 私钥对「包内每个文件的 SHA-256」签名，
 * 这里用内置公钥验证，任一环节不符即中止且不落任何文件。
 *
 * 安装后插件默认处于禁用状态，需用户在广场手动启用。配合
 * PluginService「禁用即不加载 JAR」，这意味着用户确认之前插件代码一行都不会执行。
 *
 * <h3>付费项（PR-D）</h3>
 * bundle 与 file 两个端点对 {@code priceCents > 0} 的插件都要求 {@code Authorization: Bearer awdk_}
 * 且已购，否则 402。判定与文案统一在 {@link MarketPurchaseGate}；
 * <b>付费与否不改变验签链路</b>——签名、逐文件 SHA-256 比对一步不少。
 * 免费项（含官网旧格式缺 priceCents 字段）不查账户、不带鉴权头，下载请求逐字节与改造前一致；
 * 唯一的增量是 {@link #install} 会先查一次注册表列表拿价格（价格必须服务端自证），免费项也走这一步。
 */
@Service
@Slf4j
public class PluginMarketService {

    private static final Pattern PLUGIN_ID = Pattern.compile("^[a-z0-9][a-z0-9-]{1,49}$");
    private static final String PRERELEASE_ID = "(?:0|[1-9][0-9]*|[0-9]*[A-Za-z-][0-9A-Za-z-]*)";
    private static final Pattern SEMVER = Pattern.compile(
            "(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)"
                    + "(?:-(" + PRERELEASE_ID + "(?:\\." + PRERELEASE_ID + ")*))?"
                    + "(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?");

    /** 单个文件下载上限，防御恶意注册表用超大响应打爆内存 */
    private static final long MAX_FILE_BYTES = 50L * 1024 * 1024;
    static final String SIGNED_RECEIPT = ".awd-market-receipt";

    private final String registryUrl;
    private final String publicKeyPem;
    private final String pluginsDir;
    private final PluginService pluginService;
    private final MarketPurchaseGate purchaseGate;

    /** 宿主版本（规范 v2.7 P0：安装前 minHostVersion 闸的比较基准；dev 态 "dev" 非 semver 时跳过） */
    @org.springframework.beans.factory.annotation.Value("${telemetry.app-version:${AWD_APP_VERSION:dev}}")
    String appVersion = "dev";

    String codeSourcePath;

    String effectiveAppVersion() {
        return codeSourcePath != null
                ? com.checkba.util.EffectiveAppVersion.resolve(appVersion, codeSourcePath)
                : com.checkba.util.EffectiveAppVersion.resolve(appVersion);
    }

    /**
     * 插件 manifest 声明的 pack 依赖由它去装。setter 注入而非构造器参数：
     * pack 联动是安装后的可选副作用，缺了它安装链路必须照常工作（既有单测直接
     * {@code new PluginMarketService(...)}，不该被迫编造一个 pack 服务）。
     */
    private com.checkba.service.pack.NativePackService nativePackService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNativePackService(com.checkba.service.pack.NativePackService nativePackService) {
        this.nativePackService = nativePackService;
    }

    public PluginMarketService(
            @Value("${ai.plugins.registry-url:https://www.aiworkdeck.com/api/registry/plugins}") String registryUrl,
            @Value("${ai.plugins.registry-public-key:}") String publicKeyPem,
            @Value("${ai.plugins.dir:plugins}") String pluginsDir,
            PluginService pluginService,
            MarketPurchaseGate purchaseGate) {
        this.registryUrl = registryUrl;
        this.publicKeyPem = publicKeyPem;
        this.pluginsDir = pluginsDir;
        this.pluginService = pluginService;
        this.purchaseGate = purchaseGate;
    }

    /** 广场条目：注册表元数据 + 本地是否已安装 */
    @lombok.Data
    public static class MarketPluginView {
        private String id;
        private String name;
        private String description;
        private String icon;
        private String version;
        private String author;
        private String authorDisplayName;
        private List<String> permissions = new ArrayList<>();
        private List<Map<String, Object>> tools = new ArrayList<>();
        /** 注册表多语言块：i18n['zh-hant']（X47）与 i18n['en']（W40）的 name/description */
        private Map<String, Object> i18n;
        /** 搜索用：所有语言的名称/简介（patrol 1204-0720，见 MarketSearchTerms）；不展示 */
        private List<String> searchTerms = new ArrayList<>();
        /** W40：插件内容（提示词/模板）只有中文时注册表给 "zh"，英文界面标「仅中文内容」 */
        private String contentLanguage;
        private Long size;
        private Integer downloads;
        private String publishedAt;
        private String homepage;
        /**
         * 售价（分），0 = 免费。**官网旧格式没有这个字段 → 反序列化得 null → 归一为 0（免费）**，
         * 绝不能因为字段缺失把免费项锁住。
         */
        private Integer priceCents;
        /** 计价方式，当前只有 "once"（一次性买断）；缺失同样按 once 处理 */
        private String pricingModel;
        private boolean installed;
        /** 本机扫描到的版本；未安装时为 null，不能由注册表指定。 */
        private String installedVersion;
        /** 已安装且本地版本低于注册表版本 */
        private boolean updatable;
        /** 付费项且账户权益里有 plugin:{id}（免费项恒 false，前端按 priceCents 判免费） */
        private boolean purchased;
        /** "private": listed only for allowlisted accounts; install and download then send the account key (dev-board #1933). */
        private String visibility;
        /** W39: the registry's minHostVersion for the version this entry describes (absent on older registries). */
        private String minHostVersion;
        /** W39: set (to minHostVersion) only when this app is too old to install that version; never taken from the registry. */
        private String requiresHostVersion;
        /** dev-board#1941: this edition (Clean Enterprise Build) leaves the plugin out; shown, never installable. */
        private boolean notIncluded;
    }

    private String currentRegistryUrl() {
        String resolved = purchaseGate.registryUrl(registryUrl, "plugins");
        return resolved == null ? registryUrl : resolved;
    }

    /**
     * 拉取在线插件列表并标注安装 / 已购状态。
     * @throws IllegalStateException 注册表不可达或返回无法解析（调用方转 {code:1}，不阻断本地功能）
     */
    public List<MarketPluginView> listMarket() {
        if (!purchaseGate.mayContact(currentRegistryUrl())) return new ArrayList<>();   // 没选站前不连任何站点
        var connection = purchaseGate.connectionSnapshot();
        String url = currentRegistryUrl();
        // A connected account's own site also lists the private plugins this account may install (dev-board #1933).
        String key = siteKey(connection, url);
        String body = key == null ? httpGet(url) : readText(url, key, "plugins", 0);
        purchaseGate.assertConnection(connection);
        List<MarketPluginView> list;
        try {
            list = JSONUtil.toList(JSONUtil.parseArray(body), MarketPluginView.class);
        } catch (Exception e) {
            throw new IllegalStateException(LangText.of("注册表返回内容无法解析: ", "Failed to parse registry response: ") + e.getMessage());
        }
        list.removeIf(view -> PluginService.isRetired(view.getId()));
        for (MarketPluginView view : list) view.setNotIncluded(com.checkba.service.pack.BuildProfile.excludesPlugin(view.getId()));
        for (MarketPluginView view : list) {
            view.setSearchTerms(MarketSearchTerms.of(view.getI18n(), view.getName(), view.getDescription()));
            if (view.getId() != null) {
                String rawName = view.getName();
                String rawDescription = view.getDescription();
                view.setName(pluginService.localizeListing(view.getId(), rawName, view.getId()));
                view.setDescription(pluginService.localizeListing(view.getId(), rawDescription, ""));
                // W40: registry English only where the plugin's own l10n left Chinese text. A localized Japanese
                // text keeps its kanji, so "still Chinese" also means "unchanged by l10n" (dev-board#2177).
                if (RegistryEn.active()) {
                    if (RegistryEn.hasChinese(view.getName()) && java.util.Objects.equals(view.getName(), rawName)) {
                        view.setName(RegistryEn.text(view.getI18n(), "name", view.getName()));
                    }
                    if (RegistryEn.hasChinese(view.getDescription()) && java.util.Objects.equals(view.getDescription(), rawDescription)) {
                        view.setDescription(RegistryEn.text(view.getI18n(), "description", view.getDescription()));
                    }
                }
                // W40 (b): on intl the base fields follow the site default (English); a Chinese UI takes
                // the registry's canonical Simplified i18n.zh where the text is still not Chinese
                if (!RegistryEn.active()) {
                    if (!RegistryEn.hasChinese(view.getName())) view.setName(RegistryEn.zhText(view.getI18n(), "name", view.getName()));
                    if (!RegistryEn.hasChinese(view.getDescription())) view.setDescription(RegistryEn.zhText(view.getI18n(), "description", view.getDescription()));
                }
                if (RegistryZhHant.active()) {
                    view.setName(RegistryZhHant.text(view.getI18n(), "name", view.getName()));
                    view.setDescription(RegistryZhHant.text(view.getI18n(), "description", view.getDescription()));
                }
            }
            // 安装状态只由本机扫描决定，不能接受远端同名字段。
            view.setInstalled(false);
            view.setInstalledVersion(null);
            view.setUpdatable(false);
            view.setPriceCents(MarketPurchaseGate.normalizePrice(view.getPriceCents()));
            if (view.getPricingModel() == null || view.getPricingModel().isBlank()) {
                view.setPricingModel("once");
            }
            view.setPurchased(view.getPriceCents() > 0 && view.getId() != null
                    && purchaseGate.purchased(MarketPurchaseGate.pluginFeature(view.getId())));
            view.setRequiresHostVersion(hostTooOldFor(view.getMinHostVersion(), effectiveAppVersion()));
            pluginService.getPlugins().stream()
                    .filter(p -> p.getId() != null && p.getId().equals(view.getId()))
                    .findFirst()
                    .ifPresent(local -> {
                        view.setInstalled(true);
                        view.setInstalledVersion(local.getVersion());
                        view.setUpdatable(view.getRequiresHostVersion() == null
                                && compareSemver(view.getVersion(), local.getVersion()) > 0);
                    });
        }
        purchaseGate.assertConnection(connection);
        return list;
    }

    /** The account key, only when the registry is the connected account's own site; otherwise null. */
    private static String siteKey(com.checkba.service.account.AccountService.ConnectionSnapshot connection, String url) {
        if (connection == null || connection.key() == null || connection.baseUrl() == null) return null;
        return url.startsWith(connection.baseUrl().replaceAll("/+$", "") + "/") ? connection.key() : null;
    }

    /** 广场列表响应带回的账户连接状态：未连接时前端把付费项显示为「需连接账户」。 */
    public boolean accountConnected() {
        return purchaseGate.accountConnected();
    }

    /**
     * 安装（或更新）一个在线插件。
     *
     * 流程严格按 docs/PLUGIN_DISTRIBUTION.md §7：验签 → 逐文件下载并比对 SHA-256
     * → 全部匹配后原子落盘 → 标记为禁用等待用户确认。失败不留半成品，升级失败恢复旧版。
     *
     * @return 安装的插件 id
     * @throws IllegalArgumentException id 非法
     * @throws IllegalStateException 未配置公钥 / 注册表不可达 / 付费项未连接账户或未购买 / 验签失败 / 哈希不匹配 / 落盘失败
     */
    public synchronized String install(String id) {
        // dev-board#1941: refused before any registry contact
        if (com.checkba.service.pack.BuildProfile.excludesPlugin(id)) {
            throw new IllegalStateException(LangText.of("本版本（企业洁净版）不包含该插件，无法安装",
                    "This plugin is not included in this edition (Clean Enterprise Build) and cannot be installed"));
        }
        var connection = purchaseGate.connectionSnapshot();
        String registryUrl = currentRegistryUrl();
        purchaseGate.assertConnection(connection);
        requireValidId(id);
        if (PluginService.isRetired(id)) {
            throw new IllegalStateException(LangText.of("该插件已下架，无法安装", "This plugin has been retired and cannot be installed"));
        }
        if (publicKeyPem == null || publicKeyPem.isBlank()) {
            throw new IllegalStateException(LangText.of(
                    "未配置插件注册表公钥（ai.plugins.registry-public-key），拒绝安装",
                    "Plugin registry public key not configured (ai.plugins.registry-public-key); installation refused"));
        }

        MarketPluginView listing = findRegistryEntry(id);
        int priceCents = listing == null ? 0 : MarketPurchaseGate.normalizePrice(listing.getPriceCents());
        String itemName = listing == null || listing.getName() == null ? id : listing.getName();
        // 免费项 bearer 为 null：不带鉴权头，与改造前逐字节一致。
        // listing == null 是「价格没查到」而不是「免费」：本机有 Key 就带上，见 bearerForUnknownPrice
        String bearer = listing == null
                ? purchaseGate.bearerForUnknownPrice()
                : purchaseGate.bearerFor(priceCents, itemName);
        purchaseGate.assertConnection(connection);
        if (listing != null && "private".equals(listing.getVisibility())) bearer = siteKey(connection, registryUrl);
        if (bearer != null && connection != null) bearer = connection.key();

        JSONObject bundle;
        try {
            String response = readText(registryUrl + "/" + id + "/bundle", bearer, itemName, priceCents);
            purchaseGate.assertConnection(connection);
            bundle = JSONUtil.parseObj(response);
        } catch (IllegalStateException | com.checkba.service.account.AccountException e) {
            // AccountException：付费项未连账户（402 降级路径），原样上抛成 4011，别裹成「清单无法解析」
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(LangText.of("安装清单无法解析: ", "Failed to parse install manifest: ") + e.getMessage());
        }

        String version = bundle.getStr("version");
        String publishedAt = bundle.getStr("publishedAt");
        String signature = bundle.getStr("signature");
        JSONObject filesObj = bundle.getJSONObject("files");
        if (version == null || publishedAt == null || signature == null || filesObj == null || filesObj.isEmpty()) {
            throw new IllegalStateException(LangText.of("安装清单缺少必需字段", "Install manifest is missing required fields"));
        }

        // 键按字典序重建 canonical JSON——必须与官网 lib/plugin-signing.ts 逐字节一致
        Map<String, String> files = new TreeMap<>();
        for (String key : filesObj.keySet()) {
            files.put(key, filesObj.getStr(key));
        }
        if (!verifySignature(id, version, publishedAt, files, signature)) {
            throw new IllegalStateException(LangText.of(
                    "签名验证失败，已中止安装（包可能被篡改或来源不可信）",
                    "Signature verification failed; installation aborted (the package may have been tampered with or is from an untrusted source)"));
        }
        log.info("Plugin {} v{} signature verified", id, version);

        // 先下到临时目录，全部校验通过再整体搬过去，避免半成品被扫描到
        Path staging;
        try {
            Path root = Path.of(pluginsDir).toAbsolutePath();
            Files.createDirectories(root);
            staging = Files.createTempDirectory(root, ".awd-plugin-" + id + "-");
        } catch (Exception e) {
            throw new IllegalStateException(LangText.of("创建临时目录失败: ", "Failed to create temp directory: ") + e.getMessage());
        }
        try {
            for (Map.Entry<String, String> entry : files.entrySet()) {
                String relPath = entry.getKey();
                if (!isSafeRelPath(relPath)) {
                    throw new IllegalStateException(LangText.of("清单包含非法路径: ", "Manifest contains an invalid path: ") + relPath);
                }
                purchaseGate.assertConnection(connection);
                byte[] data = readBinary(registryUrl + "/" + id + "/file?path=" + urlEncode(relPath),
                        bearer, itemName, priceCents);
                String actual = sha256Hex(data);
                if (!actual.equalsIgnoreCase(entry.getValue())) {
                    throw new IllegalStateException(LangText.of(
                            "文件校验失败: " + relPath + "（内容与签名清单不符）",
                            "File verification failed: " + relPath + " (content does not match the signed manifest)"));
                }
                Path dest = staging.resolve(relPath).normalize();
                if (!dest.startsWith(staging)) {
                    throw new IllegalStateException(LangText.of("清单路径越界: ", "Manifest path escapes the target directory: ") + relPath);
                }
                Files.createDirectories(dest.getParent());
                Files.write(dest, data);
            }

            JSONObject manifest = JSONUtil.parseObj(Files.readString(staging.resolve("manifest.json")));
            if (!id.equals(manifest.getStr("id")) || !version.equals(manifest.getStr("version"))) {
                throw new IllegalStateException(LangText.of(
                        "插件标识或版本与签名清单不一致", "Plugin ID or version does not match the signed manifest"));
            }
            // minHostVersion 闸（规范 v2.7 P0）：staging 落齐后、上位前校验——宁可装不上，不可装成半残
            checkMinHostVersion(staging);
            checkDeclaredTools(staging);
            // Retain the verified statement, not a catalogue ID or an unsigned source flag.
            Files.writeString(staging.resolve(SIGNED_RECEIPT), JSONUtil.toJsonStr(Map.of(
                    "id", id, "version", version, "publishedAt", publishedAt,
                    "files", files, "signature", signature)));

            purchaseGate.assertConnection(connection);
            replaceInstalledPlugin(staging, id, version);
        } catch (RuntimeException e) {
            FileUtil.del(staging.toFile());
            throw e;
        } catch (Exception e) {
            FileUtil.del(staging.toFile());
            throw new IllegalStateException(LangText.of("写入插件文件失败: ", "Failed to write plugin files: ") + e.getMessage(), e);
        }

        log.info("Installed market plugin '{}' v{} (disabled until user confirms)", id, version);
        installDeclaredPacks(id);
        return id;
    }

    /** 升级先保留旧目录；替换或扫描失败时恢复文件及原启用状态。 */
    private void replaceInstalledPlugin(Path staging, String id, String version) throws IOException {
        // 与手动 rescan / 启停互斥，避免新目录在写入禁用状态前被扫描加载。
        synchronized (pluginService) {
            Path target = Path.of(pluginsDir, id).toAbsolutePath();
            Path backup = null;
            boolean wasEnabled = pluginService.getPlugin(id) != null && pluginService.isEnabled(id);
            if (Files.exists(target)) {
                Path candidate = target.resolveSibling(".awd-plugin-backup-" + UUID.randomUUID());
                Files.move(target, candidate, StandardCopyOption.ATOMIC_MOVE);
                backup = candidate;
            }
            boolean stateChanged = false;
            try {
                moveStagingToTarget(staging, target.toFile());
                // 新装和升级均等待调用方确认权限后显式启用。
                stateChanged = true;
                pluginService.markDisabledBeforeLoad(id);
                pluginService.rescan();
                PluginService.PluginMetadata installed = pluginService.getPlugin(id);
                if (installed == null || !version.equals(installed.getVersion())) {
                    throw new IllegalStateException(LangText.of(
                            "插件安装后未能加载正确版本", "The installed plugin version could not be loaded"));
                }
            } catch (IOException | RuntimeException failure) {
                try {
                    FileUtil.del(target.toFile());
                    if (backup != null) {
                        Files.move(backup, target, StandardCopyOption.ATOMIC_MOVE);
                    }
                    if (stateChanged) {
                        pluginService.rescan();
                        if (wasEnabled) pluginService.setEnabled(id, true);
                    }
                } catch (Exception rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    log.error("Could not restore plugin {}; previous files retained at {}", id, backup, rollbackFailure);
                }
                throw failure;
            }
            if (backup != null) {
                try {
                    FileUtil.del(backup.toFile());
                } catch (Exception e) {
                    log.warn("Plugin {} updated; could not remove backup {}", id, backup, e);
                }
            }
        }
    }

    /**
     * 把校验通过的 staging 目录整体落到插件目录：优先原子 move，跨文件系统时退化为拷贝。
     *
     * <p>抽成独立方法只为了可测——install() 本身要走网络下载与验签，太重，不好在单测里
     * 单独触发"拷贝兜底也失败"这条分支。
     *
     * <p>不变式：任一步失败都不留半成品。拷贝兜底失败时 target 可能已经是半成品（拷贝到
     * 一半就断了），必须把它一并清掉再把异常抛给调用方；升级时由调用方恢复备份，
     * 新装时也不能让残缺目录永久留在盘上。
     */
    void moveStagingToTarget(Path staging, File target) throws java.io.IOException {
        try {
            Files.move(staging, target.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception atomicFailed) {
            // 跨文件系统时原子移动不可用，退化为拷贝
            try {
                FileUtil.copyContent(staging.toFile(), target, true);
            } catch (Exception copyFailed) {
                FileUtil.del(target);
                throw copyFailed;
            }
            FileUtil.del(staging.toFile());
        }
    }

    /**
     * 装完插件后补装它声明的原生资源包（manifest.packs，见
     * docs/NATIVE_PACK_DISTRIBUTION.md §11.4）。
     *
     * <p>刻意**不回滚插件**：pack 是独立分发物，有自己的状态机、进度条与重试面
     * （{@code /api/packs/{id}/status}）。这里下不动网就把插件也删掉，等于让一次
     * 网络抖动吃掉用户刚装好的插件——记 WARN，把重试留给 pack 自己那套。
     */
    private void installDeclaredPacks(String pluginId) {
        if (nativePackService == null) {
            return;
        }
        PluginService.PluginMetadata meta = pluginService.getPlugin(pluginId);
        List<String> packs = meta == null ? null : meta.getPacks();
        if (packs == null || packs.isEmpty()) {
            return;
        }
        for (String packId : packs) {
            try {
                nativePackService.installAsync(packId);
                log.info("Plugin {} declares pack '{}', install queued", pluginId, packId);
            } catch (Exception e) {
                log.warn("Plugin {} declares pack '{}' but queuing its install failed: {}",
                        pluginId, packId, e.getMessage());
            }
        }
    }

    /** 卸载：删除 plugins/<id>/ 并 rescan */
    public synchronized void uninstall(String id) {
        requireValidId(id);
        File pluginsRoot = new File(pluginsDir);
        File dir = new File(pluginsRoot, id);
        try {
            if (!dir.getCanonicalPath().startsWith(pluginsRoot.getCanonicalPath() + File.separator)) {
                throw new IllegalArgumentException(LangText.of("非法插件目录: ", "Invalid plugin directory: ") + id);
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException(LangText.of("路径检查失败: ", "Path check failed: ") + e.getMessage());
        }
        if (!dir.isDirectory()) {
            throw new IllegalArgumentException(LangText.of("插件未安装: ", "Plugin not installed: ") + id);
        }
        FileUtil.del(dir);
        pluginService.rescan();
        pluginService.releaseSkillsOfUninstalled(id);
        log.info("Uninstalled plugin '{}'", id);
    }

    /** 封禁列表条目 */
    public record RevokedPlugin(String id, String version, String reason, String revokedAt) {}

    /**
     * 拉取平台封禁列表。version 为 "*" 表示该 id 全部版本被封禁。
     * @throws IllegalStateException 注册表不可达（调用方应容忍，不影响本地功能）
     */
    public List<RevokedPlugin> fetchRevoked() {
        if (!purchaseGate.mayContact(currentRegistryUrl())) throw new IllegalStateException("site not chosen yet");   // 调用方容忍，不清空已知封禁
        var connection = purchaseGate.connectionSnapshot();
        String body = httpGet(currentRegistryUrl() + "/revoked");
        List<RevokedPlugin> result = new ArrayList<>();
        try {
            for (Object o : JSONUtil.parseArray(body)) {
                JSONObject j = (JSONObject) o;
                result.add(new RevokedPlugin(
                        j.getStr("id"), j.getStr("version"), j.getStr("reason"), j.getStr("revokedAt")));
            }
        } catch (Exception e) {
            throw new IllegalStateException(LangText.of("封禁列表无法解析: ", "Failed to parse the revocation list: ") + e.getMessage());
        }
        purchaseGate.assertConnection(connection);
        return result;
    }

    // ==================== 签名验证 ====================

    /**
     * 重建 canonical JSON 并用内置公钥验签。
     *
     * 这个字符串必须与官网 lib/plugin-signing.ts 的 canonicalPayload() 逐字节一致：
     * 顶层键按字典序 files < id < publishedAt < version，files 内部键同样排序，无多余空白。
     */
    boolean verifySignature(String id, String version, String publishedAt,
                            Map<String, String> sortedFiles, String signatureB64) {
        return verifySignature(publicKeyPem, id, version, publishedAt, sortedFiles, signatureB64);
    }

    private static boolean verifySignature(String publicKeyPem, String id, String version, String publishedAt,
                                            Map<String, String> sortedFiles, String signatureB64) {
        try {
            // 用 LinkedHashMap 保序输出；Hutool 的 JSONObject 默认不保证顺序，故手工拼装
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("files", new LinkedHashMap<>(sortedFiles));
            payload.put("id", id);
            payload.put("publishedAt", publishedAt);
            payload.put("version", version);
            String canonical = JSONUtil.toJsonStr(payload);

            PublicKey key = parsePublicKey(publicKeyPem);
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return verifier.verify(Base64.getDecoder().decode(signatureB64));
        } catch (Exception e) {
            log.error("Signature verification error for plugin {}: {}", id, e.getMessage());
            return false;
        }
    }

    /** Called during plugin scans, never on the repeated catalogue/list request path. */
    static boolean hasVerifiedReceipt(Path directory, PluginService.PluginMetadata meta, String publicKeyPem) {
        if (publicKeyPem == null || publicKeyPem.isBlank()) return false;
        try {
            Path root = directory.toRealPath();
            Path receipt = root.resolve(SIGNED_RECEIPT);
            if (!Files.isRegularFile(receipt, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || Files.size(receipt) > 1024 * 1024) return false;
            JSONObject signed = JSONUtil.parseObj(Files.readString(receipt));
            JSONObject entries = signed.getJSONObject("files");
            if (!meta.getId().equals(signed.getStr("id")) || !java.util.Objects.equals(meta.getVersion(), signed.getStr("version"))
                    || entries == null || !entries.containsKey("manifest.json")) return false;
            Map<String, String> files = new TreeMap<>();
            entries.forEach((name, hash) -> files.put(name, String.valueOf(hash)));
            if (!verifySignature(publicKeyPem, meta.getId(), meta.getVersion(), signed.getStr("publishedAt"),
                    files, signed.getStr("signature"))) return false;
            for (var entry : files.entrySet()) {
                if (!isSafeRelPath(entry.getKey())) return false;
                Path file = root.resolve(entry.getKey()).normalize();
                if (!file.startsWith(root) || !file.toRealPath().startsWith(root)
                        || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || Files.size(file) > MAX_FILE_BYTES) return false;
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (InputStream input = Files.newInputStream(file)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
                }
                if (!java.util.HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(entry.getValue())) return false;
            }
            // Additional payload files are not covered by the signature either.
            try (var paths = Files.walk(root)) {
                return paths.allMatch(path -> !Files.isSymbolicLink(path) && (Files.isDirectory(path)
                        || path.equals(receipt) || files.containsKey(root.relativize(path).toString().replace('\\', '/'))));
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    private static PublicKey parsePublicKey(String pem) throws Exception {
        String base64 = pem.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        byte[] der = Base64.getDecoder().decode(base64);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
    }

    static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 清单里的相对路径同样要防逃逸——注册表也可能被攻陷 */
    static boolean isSafeRelPath(String p) {
        if (p == null || p.isBlank() || p.length() > 255) return false;
        if (p.startsWith("/") || p.startsWith("\\") || p.contains("\\") || p.matches("^[a-zA-Z]:.*")) return false;
        for (String seg : p.split("/")) {
            if (seg.equals("..") || seg.equals(".") || seg.isBlank() || seg.equals(SIGNED_RECEIPT)) return false;
        }
        return true;
    }

    /**
     * 安装前的 minHostVersion 闸（规范 v2.7 P0）：读 staging 里的 manifest.json，
     * 宿主低于要求时抛异常中止安装（staging 由调用方清理）。manifest 缺失/解析失败
     * 不在这里拦——那是既有验签与 rescan 链路的职责。
     */
    void checkMinHostVersion(java.nio.file.Path staging) {
        java.nio.file.Path manifestPath = staging.resolve("manifest.json");
        if (!Files.isRegularFile(manifestPath)) {
            return;
        }
        String min;
        try {
            min = cn.hutool.json.JSONUtil.parseObj(Files.readString(manifestPath)).getStr("minHostVersion", null);
        } catch (Exception e) {
            return;
        }
        if (min == null || min.isBlank() || !com.checkba.util.Semver.isSemver(min)) {
            return;
        }
        String effective = effectiveAppVersion();
        if (!com.checkba.util.Semver.isSemver(effective)) {
            log.warn("Host version '{}' is not semver, skip minHostVersion install gate", effective);
            return;
        }
        if (com.checkba.util.Semver.compare(effective, min) < 0) {
            throw new IllegalStateException(LangText.of(
                    "插件需要宿主版本 ≥ " + min + "（当前 " + effective + "），请先升级客户端再安装",
                    "Plugin requires host >= " + min + " (current " + effective + "); upgrade the app first"));
        }
    }

    /** 声明式 Agent 工具的安装前校验（规范 v2.13 §20）：非法声明拒装，而不是装了不生效。 */
    void checkDeclaredTools(java.nio.file.Path staging) {
        java.nio.file.Path manifestPath = staging.resolve("manifest.json");
        if (!Files.isRegularFile(manifestPath)) {
            return;
        }
        try {
            PluginManifestContractValidator.validateTools(cn.hutool.json.JSONUtil.toBean(
                    Files.readString(manifestPath), PluginService.PluginMetadata.class));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(LangText.of("插件声明的 Agent 工具无效: ", "Invalid Agent tool declaration: ") + e.getMessage());
        } catch (IOException e) {
            // 读不出 manifest 属验签与 rescan 链路的职责，同 checkMinHostVersion
        }
    }

    /**
     * W39: the minHostVersion this app does not meet, else null. Same rule as the install gate
     * ({@link #checkMinHostVersion}): unknown or non-semver values on either side never block.
     */
    static String hostTooOldFor(String minHostVersion, String appVersion) {
        if (minHostVersion == null || minHostVersion.isBlank() || !com.checkba.util.Semver.isSemver(minHostVersion)) return null;
        if (appVersion == null || !com.checkba.util.Semver.isSemver(appVersion)) return null;
        return com.checkba.util.Semver.compare(appVersion, minHostVersion) < 0 ? minHostVersion : null;
    }

    /** 无法识别任一版本时返回 0（未知，不宣称有更新）；build metadata 不影响优先级。 */
    static int compareSemver(String a, String b) {
        if (a == null || b == null) return 0;
        Matcher pa = SEMVER.matcher(a);
        Matcher pb = SEMVER.matcher(b);
        if (!pa.matches() || !pb.matches()) return 0;
        for (int i = 1; i <= 3; i++) {
            int compared = new BigInteger(pa.group(i)).compareTo(new BigInteger(pb.group(i)));
            if (compared != 0) return compared;
        }
        String preA = pa.group(4);
        String preB = pb.group(4);
        if (preA == null || preB == null) {
            return preA == preB ? 0 : preA == null ? 1 : -1;
        }
        String[] idsA = preA.split("\\.");
        String[] idsB = preB.split("\\.");
        for (int i = 0; i < Math.min(idsA.length, idsB.length); i++) {
            boolean numericA = idsA[i].matches("[0-9]+");
            boolean numericB = idsB[i].matches("[0-9]+");
            int compared = numericA && numericB
                    ? new BigInteger(idsA[i]).compareTo(new BigInteger(idsB[i]))
                    : numericA != numericB ? (numericA ? -1 : 1) : idsA[i].compareTo(idsB[i]);
            if (compared != 0) return compared;
        }
        return Integer.compare(idsA.length, idsB.length);
    }

    private static void requireValidId(String id) {
        if (id == null || !PLUGIN_ID.matcher(id).matches()) {
            throw new IllegalArgumentException(LangText.of("非法插件 id: ", "Invalid plugin ID: ") + id);
        }
    }

    private static String urlEncode(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * 安装前查一次注册表元数据拿价格。
     *
     * 价格必须由服务端自己确认——前端传来的 priceCents 只是显示值，拿它决定「要不要带 Bearer」
     * 就等于让客户端决定付费闸门什么时候生效。
     *
     * 列表不可达 / 条目已下架时返回 null，按免费继续尝试：真付费项官网仍会 402 兜底，
     * 而在这里直接失败会把一次网络抖动变成免费项也装不上。
     */
    private MarketPluginView findRegistryEntry(String id) {
        try {
            return listMarket().stream()
                    .filter(v -> id.equals(v.getId()))
                    .findFirst().orElse(null);
        } catch (Exception e) {
            log.debug("安装前拉取注册表元数据失败，按免费项继续: {}", e.getMessage());
            return null;
        }
    }

    /** 带付费闸门的文本读取：402 翻成明确中文，其余非 200 沿用原有措辞。 */
    private String readText(String url, String bearer, String itemName, int priceCents) {
        RegistryReply reply = httpGet(url, bearer);
        if (reply.status() == 402) {
            throw purchaseGate.paymentRequired(reply.body(), itemName, priceCents);
        }
        if (reply.status() != 200) {
            throw new IllegalStateException(LangText.of("注册表请求失败 (HTTP ", "Registry request failed (HTTP ") + reply.status() + ")");
        }
        return reply.body();
    }

    /** 带付费闸门的二进制读取（含 50 MB 上限，防恶意注册表打爆内存）。 */
    private byte[] readBinary(String url, String bearer, String itemName, int priceCents) {
        RegistryReply reply = httpGetBytes(url, bearer);
        if (reply.status() == 402) {
            throw purchaseGate.paymentRequired(reply.body(), itemName, priceCents);
        }
        if (reply.status() != 200) {
            throw new IllegalStateException(LangText.of("下载失败 (HTTP ", "Download failed (HTTP ") + reply.status() + ")");
        }
        byte[] data = reply.data();
        if (data == null) {
            throw new IllegalStateException(LangText.of("下载内容为空", "Downloaded content is empty"));
        }
        if (data.length > MAX_FILE_BYTES) {
            throw new IllegalStateException(LangText.of("文件超过 50 MB 上限", "File exceeds the 50 MB limit"));
        }
        return data;
    }

    /** 无鉴权 HTTP GET 文本；非 200 直接抛（listMarket / fetchRevoked 用） */
    protected String httpGet(String url) {
        RegistryReply reply = httpGet(url, null);
        if (reply.status() != 200) {
            throw new IllegalStateException(LangText.of("注册表请求失败 (HTTP ", "Registry request failed (HTTP ") + reply.status() + ")");
        }
        return reply.body();
    }

    /**
     * HTTP GET 文本 seam（单测覆写此方法打桩）。
     * @param bearer 非空时带 {@code Authorization: Bearer}；付费项 bundle 端点需要
     */
    protected RegistryReply httpGet(String url, String bearer) {
        HttpResponse resp;
        try {
            HttpRequest req = HttpRequest.get(url).setConnectionTimeout(5000).setReadTimeout(15000);
            if (bearer != null && !bearer.isBlank()) {
                req.header("Authorization", "Bearer " + bearer);
            }
            resp = req.execute();
        } catch (Exception e) {
            // The technical cause (proxy, DNS, timeout...) stays in the log; the UI gets a plain sentence.
            log.warn("Plugin/skill registry unreachable: {}: {}", e.getClass().getSimpleName(), e.getMessage());
            throw new IllegalStateException(LangText.of("暂时连不上插件广场，请检查网络或代理设置后重试。", "Can't reach the plugin marketplace right now. Check your network or proxy settings and try again."));
        }
        return new RegistryReply(resp.getStatus(), resp.bodyBytes());
    }

    /**
     * HTTP GET 二进制 seam（单测覆写此方法打桩）。
     * @param bearer 非空时带 {@code Authorization: Bearer}；付费项 file 端点需要
     */
    protected RegistryReply httpGetBytes(String url, String bearer) {
        HttpResponse resp = null;
        try {
            HttpRequest req = HttpRequest.get(url).setConnectionTimeout(5000).setReadTimeout(60000);
            if (bearer != null && !bearer.isBlank()) {
                req.header("Authorization", "Bearer " + bearer);
            }
            resp = req.execute();
            // 病灶：原来是 resp.bodyBytes() 把整份响应先吃进内存，MAX_FILE_BYTES 只在
            // readBinary() 里事后判 data.length——恶意/异常大响应（被拒绝之前）已经把
            // 堆占满了，注释里"防御恶意注册表打爆内存"的说法名不副实。改成边读边计数，
            // 超限立即掐断连接，不等整份读完。
            return new RegistryReply(resp.getStatus(), readCapped(resp.bodyStream()));
        } catch (IllegalStateException e) {
            throw e; // 50MB 上限异常：原样透传，message 已经是最终提示
        } catch (Exception e) {
            throw new IllegalStateException(LangText.of("下载失败: ", "Download failed: ") + e.getMessage());
        } finally {
            if (resp != null) {
                resp.close();
            }
        }
    }

    /**
     * 流式读取并边读边计数，超过 MAX_FILE_BYTES 立即掐断——不像 resp.bodyBytes() 那样
     * 先把整份响应吃进内存再判长度。包可见：供测试直接驱动，不依赖真实网络/50MB 数据。
     */
    static byte[] readCapped(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(chunk)) != -1) {
            total += n;
            if (total > MAX_FILE_BYTES) {
                throw new IllegalStateException(LangText.of("文件超过 50 MB 上限", "File exceeds the 50 MB limit"));
            }
            buf.write(chunk, 0, n);
        }
        return buf.toByteArray();
    }
}
