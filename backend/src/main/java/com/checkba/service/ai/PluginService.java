// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Service to manage backend plugins.
 * Scans 'plugins/' directory for JAR files and registers AI tools.
 *
 * Manifest 规范 v2 见 docs/PLUGIN_SPEC.md；示例插件见 examples/hello-plugin/。
 * 启停状态持久化在 system_setting 表（key = {@link #DISABLED_KEY}，值为被禁用插件 id 的 JSON 数组，
 * 默认全部启用）。{@link #isEnabled(String)} 由 ToolRegistry 在三处消费点过滤禁用插件的工具；
 * {@link #missingPermissionsForTool(String)} 由 ToolRegistry 在分发插件工具前做权限校验（规范 v2）。
 */
@Service
@Slf4j
public class PluginService {

    /** system_setting 中存放被禁用插件 id 列表（JSON 数组）的 key */
    public static final String DISABLED_KEY = "ai.plugins.disabled";

    /** Product retirement: hide legacy installs even while the registry is unreachable. */
    public static boolean isRetired(String pluginId) {
        return "hr-template-pack".equals(pluginId);
    }

    /**
     * manifest 已定义的权限值，未知值仅告警不拒绝（向前兼容）。唯一宿主清单：PluginDevService 直接复用；
     * SDK schema、官网上传校验（aiworkdeck-website lib/plugin-manifest-platform.ts）与市场页标签
     * 由 PluginPermissionParityTest 钉住，改这里要同批改那几处。
     */
    static final Set<String> KNOWN_PERMISSIONS = Set.of("file_read", "file_write", "network", "editor", "ai", "im",
            "notifications", "lawfirm", "speech", "tasks", "clipboard", "worklog_read", "project_create");

    /** manifest.packs 里的 pack id 规则，与 NativePackService / PluginMarketService 同一套 */
    private static final java.util.regex.Pattern PACK_ID =
            java.util.regex.Pattern.compile("^[a-z0-9][a-z0-9-]{1,49}$");

    // 并发安全：rescan() 会 clear()+重填这些集合，而 ToolRegistry 在高频请求线程上无同步地遍历读取，
    // 普通 ArrayList/HashMap 会抛 ConcurrentModificationException / 读到半空状态。
    @Getter
    private final List<PluginMetadata> plugins = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Getter
    private final Map<String, Object> pluginTools = new ConcurrentHashMap<>(); // toolName -> toolObject

    @Getter
    private final List<ToolSpecification> toolSpecifications = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** toolName -> pluginId，供将来 ToolRegistry 按插件启停过滤工具 */
    private final Map<String, String> toolToPluginId = new ConcurrentHashMap<>();

    /** pluginId -> 插件目录：禁用状态下不加载 JAR，之后启用时据此补加载 */
    private final Map<String, File> pluginDirById = new ConcurrentHashMap<>();

    /**
     * 当前这一代已加载的插件 JAR ClassLoader。loadJar() 每次都 new 一个 URLClassLoader，
     * 从来没有配对的 close()——rescan()/热重载/装卸插件反复调用，长期运行的服务器进程
     * 上会不断攒 fd 与已加载类的元数据。
     *
     * <p>不在 loadJar() 里当场关：那会让刚加载出来的插件类立刻失效（工具对象若懒加载
     * 同一 JAR 里此刻还没碰过的辅助类会失败——URLClassLoader.close() 不影响已加载的类，
     * 但会让该 loader 之后再也读不到 jar 里的新类/资源）。改成在 rescan() 里统一处理：
     * 新一代通过 loadPlugins() 完整重建、注册表已经整体换过、ToolRegistry 缓存也失效之后，
     * 上一代不再可能被任何新请求经 pluginTools 查到，这时才安全关闭。
     *
     * <p>本字段的读写全部发生在 synchronized(this) 的方法里（rescan / setEnabled 都是），
     * 不需要并发安全的集合类型。
     */
    private final List<URLClassLoader> loadedClassLoaders = new ArrayList<>();

    /**
     * 被平台封禁的插件 id -> 原因（由 PluginRevocationService 从注册表同步）。
     * 命中者强制禁用且不允许用户重新启用，见 docs/PLUGIN_DISTRIBUTION.md §8。
     */
    private final Map<String, String> revokedPluginIds = new ConcurrentHashMap<>();

    /** 被禁用插件 id 集合（内存缓存，与 system_setting 同步） */
    private final Set<String> disabledPluginIds = ConcurrentHashMap.newKeySet();

    /**
     * 禁用名单内存缓存的 TTL（毫秒）：同 JVM 内 setEnabled 即时生效；
     * 外部直接改库（或多实例）在 TTL 内收敛。工具调用高频路径不打库。
     */
    @Value("${ai.plugins.disabled-cache-ttl-ms:5000}")
    long disabledCacheTtlMs = 5000;

    /**
     * 宿主版本（规范 v2.7 P0：manifest.minHostVersion 的比较基准）。
     * 桌面壳经 AWD_APP_VERSION 注入，单一来源 desktop/package.json；
     * dev 态落 "dev"（非 semver）——比较时跳过并 WARN，与 NativePackService.checkCompatibility 同口径。
     */
    @Value("${telemetry.app-version:${AWD_APP_VERSION:dev}}")
    String appVersion = "dev";

    String codeSourcePath;

    String effectiveAppVersion() {
        return codeSourcePath != null
                ? com.checkba.util.EffectiveAppVersion.resolve(appVersion, codeSourcePath)
                : com.checkba.util.EffectiveAppVersion.resolve(appVersion);
    }

    /** pluginId -> 不兼容原因（宿主版本低于 manifest.minHostVersion）；rescan 时重算 */
    private final Map<String, String> incompatiblePluginIds = new ConcurrentHashMap<>();

    /** 本机 dev 免签直装（目录带 .awd-dev 标记）的插件 id；实验 API（x- 前缀桥方法）只对它们开放 */
    private final Set<String> devInstalledPluginIds = ConcurrentHashMap.newKeySet();
    private final Map<String, String> installationSources = new ConcurrentHashMap<>();
    @Value("${ai.plugins.registry-public-key:}")
    String registryPublicKey = "";

    private volatile long disabledStateRefreshedAt = 0L;

    /**
     * 当前这一代清单里已获批准的工具定义对象（PluginToolInfo / McpToolDecl，按引用比）。
     * 只有在这里的对象才会交给 Agent、面板直调与对外 MCP（见 {@link PluginToolApprovals}）。
     * 按引用而不是按名字：rescan 换上新对象前它们天然不在集合里，判定与执行用的是同一个对象，
     * 不会出现「按旧定义放行、按新定义执行」的竞态。
     */
    private final Set<Object> approvedToolDefinitions =
            Collections.newSetFromMap(Collections.synchronizedMap(new IdentityHashMap<>()));

    /** pluginId -> 待用户批准的工具升级（rescan 时重算，批准后清掉） */
    private final Map<String, List<PluginToolApprovals.Change>> pendingToolChanges = new ConcurrentHashMap<>();

    /** systemSettingService 为 null（直接 new 的测试）时的基线存放处 */
    private final Map<String, String> memoryToolApprovals = new ConcurrentHashMap<>();

    private final SystemSettingService systemSettingService;

    private final String pluginsDir;

    /**
     * 反向依赖 ToolRegistry，仅用于 rescan() 后使其插件工具缓存失效（见该字段注入点注释）。
     * 字段注入 + {@code required=false}：ToolRegistry 的构造器已经依赖 PluginService，
     * 若在这里改成构造器注入会形成启动死环（本仓 SubAgentTools 也用同一招 @Lazy 破环）；
     * required=false 使大量 {@code new PluginService(...)} 直接构造的既有测试不受影响
     * ——字段停留 null，rescan() 对 null 判空跳过即可，测试无需关心这层缓存失效。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private ToolRegistry toolRegistry;

    /**
     * 反向依赖 SkillRegistry，仅用于 rescan() 后让它把插件携带的 skill 重新拉一遍。
     * 注入方式与上面的 ToolRegistry 同款（@Lazy + required=false）——SkillRegistry
     * 的构造器依赖 PluginService，构造器注入会成环；直接 new PluginService(...) 的
     * 既有测试则停留 null，rescan() 判空跳过。
     *
     * <p>为什么必须在这里连上：插件携带的 skill 目录是 loadPlugins() 扫出来的，
     * SkillRegistry 只在启动数据初始化阶段与 rescan() 时来拉一次。装完/启用完插件
     * 只重扫了插件侧，skill 侧不动——工具注册上了、skill 却要等下次重启才出现，
     * 用户看到的就是「广场装完、插件开了，但让它干活它不认」。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.checkba.service.ai.skill.SkillRegistry skillRegistry;

    /**
     * 证据检索注册表（规范 v2.8 P3）：插件的 EvidenceProvider（SPI）与 manifest 声明的
     * 远程 MCP 来源都经这里注册。注入方式与上面两个同款（@Lazy + required=false）：
     * 直接 new PluginService(...) 的既有测试停留 null，注册逻辑判空跳过。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.checkba.service.ai.evidence.EvidenceRetrieverRegistry evidenceRetrieverRegistry;

    /** manifest 声明的远程 MCP 证据来源要用它调远端（规范 v2.8 P3），同款可选注入 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.checkba.service.ai.mcp.McpClientService mcpClientService;

    /**
     * 插件宿主 SPI（规范 v2.4 §4/§11）：实例化出的工具类若实现 HostAware，注入按插件 id 绑定的 PluginHost。
     * 用 ObjectProvider 懒取——PluginHostFactory 背后挂着 EditorBridgeService/ProjectFileService 一串，
     * 构造器注入会把本类拖进启动死环；required=false 让直接 new 的测试照旧。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.checkba.service.plugin.PluginHostFactory> pluginHostFactoryProvider;

    /** 供测试直接装配。 */
    void setPluginHostFactory(com.checkba.service.plugin.PluginHostFactory factory) {
        this.pluginHostFactoryProvider = new org.springframework.beans.factory.ObjectProvider<>() {
            @Override public com.checkba.service.plugin.PluginHostFactory getObject(Object... args) { return factory; }
            @Override public com.checkba.service.plugin.PluginHostFactory getIfAvailable() { return factory; }
            @Override public com.checkba.service.plugin.PluginHostFactory getIfUnique() { return factory; }
            @Override public com.checkba.service.plugin.PluginHostFactory getObject() { return factory; }
        };
    }

    /**
     * 实例化后的钩子：实现了 {@link com.checkba.plugin.api.HostAware} 的工具类拿到宿主门面。
     * 宿主工厂不可用（测试直接 new、或启动早期）时只记 WARN——插件照常注册，只是拿不到 host。
     */
    void injectHostIfAware(Object instance, String pluginId) {
        if (!(instance instanceof com.checkba.plugin.api.HostAware aware)) {
            return;
        }
        com.checkba.service.plugin.PluginHostFactory factory =
                pluginHostFactoryProvider != null ? pluginHostFactoryProvider.getIfAvailable() : null;
        if (factory == null) {
            log.warn("Plugin {} tool {} implements HostAware but no PluginHostFactory is available; host not injected",
                    pluginId, instance.getClass().getName());
            return;
        }
        try {
            aware.setHost(factory.forPlugin(pluginId));
            log.info("Injected PluginHost into {} (plugin {})", instance.getClass().getName(), pluginId);
        } catch (Throwable t) {
            // 插件的 setHost 抛了：工具照常注册（没有 host 而已），别让一个插件的构造期错误吞掉整次扫描
            log.warn("Plugin {} tool {} setHost failed, host not injected: {}",
                    pluginId, instance.getClass().getName(), t.toString());
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PluginService(SystemSettingService systemSettingService,
                         @Value("${ai.plugins.dir:plugins}") String pluginsDir) {
        this.systemSettingService = systemSettingService;
        this.pluginsDir = pluginsDir;
    }

    /** 供测试直接装配 ToolRegistry（生产环境由 Spring 按上面的 @Autowired 字段注入）。 */
    void setToolRegistry(ToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    /** After a plugin's directory is removed and rescanned: let it take its skills along (dev-board#2176). */
    public void releaseSkillsOfUninstalled(String pluginId) {
        if (skillRegistry != null) {
            skillRegistry.disableSkillsOfUninstalledPlugin(pluginId);
        }
    }

    /** 供测试直接装配 SkillRegistry（生产环境由 Spring 按上面的 @Autowired 字段注入）。 */
    void setSkillRegistry(com.checkba.service.ai.skill.SkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    /** 供测试直接装配证据注册表（规范 v2.8 P3；生产由 Spring 字段注入）。 */
    void setEvidenceRetrieverRegistry(com.checkba.service.ai.evidence.EvidenceRetrieverRegistry registry) {
        this.evidenceRetrieverRegistry = registry;
    }

    /** 供测试直接装配 MCP 客户端（规范 v2.8 P3；生产由 Spring 字段注入）。 */
    void setMcpClientService(com.checkba.service.ai.mcp.McpClientService mcpClientService) {
        this.mcpClientService = mcpClientService;
    }

    /** 供测试查看当前这一代插件 JAR ClassLoader 的快照。 */
    List<URLClassLoader> loadedClassLoaders() {
        return new ArrayList<>(loadedClassLoaders);
    }

    /** 兼容构造器：仅供既有单测直接 new 使用（无持久化，启停状态只存内存） */
    public PluginService() {
        this(null, "plugins");
    }

    @lombok.Data
    public static class PluginMetadata {
        /** Optional editor schema reference; metadata only, never fetched by the host. */
        @com.fasterxml.jackson.annotation.JsonProperty("$schema")
        @cn.hutool.core.annotation.Alias("$schema")
        private String schema;
        private String id;
        private String name;
        private String version;
        private String description;
        private String icon;
        private String author;
        private String homepage;
        /**
         * 前端入口（规范 v2.3 激活）：
         * <ul>
         *   <li>{@code web/index.html} 这样的相对路径 = Web 插件，由 PluginWebController 静态服务；
         *       扫描时校验必须落在插件目录的 {@code web/} 之下且文件存在，否则置空并记 WARN。</li>
         *   <li>{@code http(s)://} 绝对 URL = 旧形态，原样透传给前端 iframe（不校验、不改行为）。</li>
         * </ul>
         */
        private String frontendEntry;
        /**
         * 本插件需要的最低宿主版本（规范 v2.7 P0，可选）。缺省 = 不限；
         * 非法格式解析时置空并 WARN。宿主低于此版本时插件登记但不生效（不加载 JAR、
         * 不注册工具、不服务 web/），管理页经 incompatibleReason 提示升级。
         */
        private String minHostVersion;
        private List<String> backendJars;
        /**
         * 依赖的原生资源包 id 列表（规范 v2.3，见 docs/NATIVE_PACK_DISTRIBUTION.md §11.4）。
         * 在线安装该插件成功后逐个异步安装；pack 自己有状态与重试面，装失败不回滚插件。
         */
        private List<String> packs;
        /** 声明需要的能力：file_read / file_write / network / editor */
        private List<String> permissions;
        /** 插件提供的工具清单（名称 + 中文描述） */
        private List<PluginToolInfo> tools;
        /** 插件携带的 skill 子目录名列表（规范 v2.1，见 docs/SKILL_SPEC.md） */
        private List<String> skills;
        /**
         * 上手引导（规范 v2.5，可选）：没有 {@code frontendEntry} 的纯工具/skill 插件装完之后
         * 左栏打开的是宿主渲染的「启动面板」，内容就来自这里。缺省 null，前端按描述与工具清单兜底。
         */
        private PluginGuide guide;
        /** 向宿主贡献的内容（规范 v2.8 起）：证据来源等，见各内部类 */
        private Contributes contributes;
        /**
         * 用户可配置项声明（规范 v2.9 P4，可选，上限 20 条）：广场详情页渲染成表单，
         * 值存 system_setting 的 {@code plugin.<id>.<key>}（与宿主 SPI Settings 同一命名空间，
         * JAR 经 {@code host.settings().get(key)}、Web 经桥 {@code settings.get} 读取）。
         * 写入只经宿主表单——配置权在用户手里。
         */
        private List<PluginSettingDecl> settings;
        /**
         * 除桌面端与 Office/WPS 任务窗格（缺省就支持）之外还声明支持的宿主（规范 §2，W1）。
         * 目前只认 {@code "web"}：声明了它，本插件的 Agent 工具才会出现在网页版会话里；
         * 缺省不出现（插件工具多数假设桌面环境，判不准时放行在网页上会变成死路径）。
         */
        private List<String> hosts;
    }

    /** manifest.contributes：插件向宿主贡献的声明式内容（规范 v2.8 P3 起，只加不改） */
    @lombok.Data
    public static class Contributes {
        /** 证据来源（evidence.retrieve.v1 公开协议，规范 v2.8）：SPI 实现的自述 + MCP 声明式接入 */
        private List<EvidenceSourceDecl> evidenceSources;
        /** 文书模板（规范 v2.9 P4）：docx/md 文件，宿主在「新建」入口与 AI 工具面列出 */
        private List<TemplateDecl> templates;
        /** 样式画像（规范 v2.9 P4）：styleProfile v1 JSON，可被选为全局默认画像 */
        private List<StyleProfileDecl> styleProfiles;
        /** 外观皮肤主题（规范 v2.11）：双模式（light/dark）--awd-* 语义令牌与字体/动效预设 */
        private List<ThemeDecl> themes;
        /** 能力实现（规范 v2.10 §15）：把插件目录里的一份实现挂进宿主的某个能力槽 */
        private List<CapabilityDecl> capabilities;
        private List<McpServerDecl> mcpServers;
        private List<PluginViewDecl> views;
        private List<Map<String, Object>> connections;
    }

    @lombok.Data
    public static class PluginViewDecl {
        private String id, name, entry, placement, scope, defaultDock;
        private List<String> allowedDocks;
        /** Host entry point this view serves (C1): only "reviews", only on a global workspace view. */
        private String entryPoint;
    }

    @lombok.Data
    public static class McpServerDecl {
        private String id, transport, url, credentialKey, connectionId;
        private List<McpToolDecl> tools;
    }

    @lombok.Data
    public static class McpToolDecl {
        private String name, description;
        private Map<String, Object> inputSchema;
    }

    /**
     * 一条能力实现声明（规范 v2.10 §15）。
     *
     * <p>{@code capability} 是宿主注册的槽 id（点分，如 {@code litigation.diagram}），
     * {@code id} 是本插件内的实现 id（同一插件可为同一槽提供多个实现），
     * 两者拼成候选引用 {@code plugin:<pluginId>:<id>}。{@code entry} 是插件目录内的
     * 相对目录（{@code ../} 逃逸沿用 backendJars 那套拒绝），{@code protocol} 必须与
     * 槽声明的协议逐字一致——这是能力包与槽之间唯一的契约点。
     *
     * <p>{@code kind} ∈ {@code web | data | process}，决定谁能装：process 型会在宿主机上
     * 起进程执行 entry 下的脚本，风险等同 JAR，只有签名包或显式打开的开发者模式才放行。
     */
    @lombok.Data
    public static class CapabilityDecl {
        private String capability;
        private String id;
        private String kind;
        private String entry;
        private String protocol;
        /** 运行时要求的自述（如 {@code python>=3.11}），宿主只展示不强制 */
        private String runtime;
    }

    /** 一条文书模板声明（file 相对插件目录，读取时按 canonical path 校验不逃逸） */
    @lombok.Data
    public static class TemplateDecl {
        private String id;
        private String name;
        /** 体裁：自由字符串（contract/pleading/opinion/report/letter…），宿主不做硬枚举 */
        private String genre;
        private String file;
        private String description;
        /** 适用应用语言（zh-CN / en-US），缺省不限 */
        private String language;
    }

    /** 一条样式画像声明（file 指向插件目录内的 styleProfile v1 JSON） */
    @lombok.Data
    public static class StyleProfileDecl {
        private String id;
        private String name;
        private String file;
    }

    /** 一条外观皮肤主题声明（file 指向插件目录内的皮肤令牌 JSON） */
    @lombok.Data
    public static class ThemeDecl {
        private String id;
        private String name;
        private String description;
        private String file;
    }

    /** 一条设置声明。type ∈ string/boolean/number/select；secret 的值只回显尾 4 位、不进插件桥 */
    @lombok.Data
    public static class PluginSettingDecl {
        private String key;
        private String type;
        private String label;
        private String description;
        /** JSON 字段名是 default（Java 关键字），经 Hutool @Alias 映射；统一按字符串存取 */
        @cn.hutool.core.annotation.Alias("default")
        @com.fasterxml.jackson.annotation.JsonAlias("default")
        private Object defaultValue;
        private List<String> options;
        private Boolean secret;
        private String scope = "installation";
    }

    /**
     * 一条证据来源声明。{@code transport} 缺省 "spi"（JAR 实现 EvidenceProvider，声明用于
     * 广场展示/审查，且必须与实现类 sourceId() 一致）；"mcp" = 远程 MCP 服务器
     * （需 {@code server.url} + {@code tool}，本地命令型不受理——进程外插件形态另案）。
     */
    @lombok.Data
    public static class EvidenceSourceDecl {
        private String sourceId;
        private String name;
        private String description;
        private String transport;
        private McpServerRef server;
        private String tool;
    }

    /** MCP 远程服务器引用（只收 http(s) URL；token 走 tokenSettingKey 时可在线覆盖） */
    @lombok.Data
    public static class McpServerRef {
        private String url;
        private String token;
        private String tokenSettingKey;
        private Integer timeoutSeconds;
    }

    /** manifest.guide：简介 + 步骤 + 一键动作（动作 = 把 prompt 以 AGENT 模式发进 AI 对话） */
    @lombok.Data
    public static class PluginGuide {
        private String intro;
        private List<String> steps;
        private List<PluginQuickAction> quickActions;
    }

    @lombok.Data
    public static class PluginQuickAction {
        private String label;
        private String prompt;
        /** 按钮下方一句话提示（比如「先在文件树里选中底稿根文件夹」），可空 */
        private String hint;
    }

    /** 插件携带的一个 skill 目录（交给 SkillRegistry 注册，见 docs/SKILL_SPEC.md） */
    public record PluginSkillDir(File dir, String pluginId) {
    }

    /** 扫描时收集到的插件 skill 目录，SkillRegistry 启动/重扫时拉取（同上：rescan 会 clear+重填） */
    @Getter
    private final List<PluginSkillDir> pluginSkillDirs = new java.util.concurrent.CopyOnWriteArrayList<>();

    @lombok.Data
    public static class PluginToolInfo {
        private String name;
        private String description;
        /** 该工具运行所需的能力（规范 v2）：缺省视为不需要任何敏感能力（v1 兼容） */
        private List<String> permissions;
        /** 声明式 Agent 工具（规范 v2.13 §20）：read | write | destructive；老形态为 null */
        private String access;
        /** 声明式工具入参（受限 JSON Schema 子集，同 contributes.mcpServers 的 inputSchema） */
        private Map<String, Object> inputSchema;
        /** 执行者；缺省 = jar（老形态，name = @Tool 方法名） */
        private ToolHandlerDecl handler;
        /** 是否投影到对外 MCP；缺省 read→true，write/destructive→false（P1-4 消费） */
        private Boolean mcp;
        /** auto | always | never（P2-1 消费） */
        private String confirm;
        /** 命中即在起跑时放回本插件工具（喂 ToolDisclosurePolicy） */
        private List<String> keywords;
        /** false = 注册但不下发给模型，也不投影 MCP，仅供 UI 直调（A9）；缺省 = 下发。老形态条目也可带，不算声明式字段。 */
        private Boolean agent;

        /** 带任一声明式字段即视为声明式条目；只有 name/description/permissions 的老条目返回 false。 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean isDeclarative() {
            return access != null || inputSchema != null || handler != null || mcp != null
                    || confirm != null || keywords != null;
        }

        /** handler.type，缺省 jar。 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        public String handlerType() {
            return handler == null || handler.getType() == null ? "jar" : handler.getType();
        }
    }

    @lombok.Data
    public static class ToolHandlerDecl {
        /** jar | service | connection | view */
        private String type;
        private String service;
        private String operation;
        private String connectionId;
        private String viewId;
    }

    /** 某插件的一条声明式工具（已通过 {@link PluginManifestContractValidator#validateTools}）。 */
    public record DeclaredTool(String pluginId, PluginToolInfo tool) {}

    /**
     * 全部已加载插件的声明式工具条目（含 handler=jar 的带元数据条目；调用方按 handlerType 取用）。
     * 非法声明在 loadPlugins 时已被整段丢弃，这里拿到的都是合法的。不按启停过滤。
     */
    public List<DeclaredTool> getDeclaredTools() {
        List<DeclaredTool> all = new ArrayList<>();
        for (PluginMetadata plugin : plugins) {
            if (plugin.getTools() == null) continue;
            for (PluginToolInfo tool : plugin.getTools()) {
                if (tool != null && tool.isDeclarative()) all.add(new DeclaredTool(plugin.getId(), tool));
            }
        }
        return all;
    }

    /**
     * 非法的声明式工具 → 丢弃该插件全部声明式条目并 WARN，面板与老形态 JAR 条目照常
     * （与 frontendEntry 失败同口径；老条目保留以免丢掉 JAR 工具的权限校验）。
     */
    private void applyDeclaredTools(PluginMetadata meta) {
        if (meta.getTools() == null || meta.getTools().stream().noneMatch(t -> t != null && t.isDeclarative())) return;
        try {
            PluginManifestContractValidator.validateTools(meta);
        } catch (RuntimeException invalid) {
            log.warn("Plugin {} declares invalid Agent tools, tools section skipped: {}", meta.getId(), invalid.getMessage());
            meta.setTools(meta.getTools().stream().filter(t -> t != null && !t.isDeclarative()).toList());
            return;
        }
        for (PluginToolInfo tool : meta.getTools()) {
            if (tool != null && tool.isDeclarative() && ("connection".equals(tool.handlerType()) || "view".equals(tool.handlerType()))) {
                log.info("Plugin {} tool {}: handler.type={} is not supported until phase 2/4, not registered",
                        meta.getId(), tool.getName(), tool.handlerType());
            }
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PluginBundledInstaller bundledInstaller;

    public void init() {
        if (bundledInstaller != null) bundledInstaller.installDefaults();
        loadDisabledState();
        loadPlugins();
    }

    /**
     * 重新扫描插件目录：清空已加载的元数据与工具后全量重载。
     * 注意：已由旧 ClassLoader 加载的类不会被卸载（MVP 可接受），重扫主要用于发现新装插件。
     */
    public synchronized void rescan() {
        // 上一代 loader 留到新一代完整接管注册表之后才关，见 loadedClassLoaders 字段注释。
        List<URLClassLoader> previousGeneration = new ArrayList<>(loadedClassLoaders);
        loadedClassLoaders.clear();

        plugins.clear();
        pluginTools.clear();
        toolSpecifications.clear();
        toolToPluginId.clear();
        pluginSkillDirs.clear();
        pluginDirById.clear();
        incompatiblePluginIds.clear();
        devInstalledPluginIds.clear();
        installationSources.clear();
        approvedToolDefinitions.clear();
        pendingToolChanges.clear();
        pluginL10n.clear();
        // 插件证据来源整批清空重建（规范 v2.8 P3）；内置来源不动
        if (evidenceRetrieverRegistry != null) {
            evidenceRetrieverRegistry.clearExternal();
        }
        loadDisabledState();
        loadPlugins();
        // 插件更新/卸载后 loadPlugins() 可能已经把同名工具换成了新 bean，
        // 必须让 ToolRegistry 那层懒加载缓存失效，否则旧 bean 会继续被分发执行。
        if (toolRegistry != null) {
            toolRegistry.invalidatePluginToolCache();
        }
        // 插件带来的 skill 也要跟着重来一遍——否则 skill 要等下次重启才出现（见字段注释）。
        // SkillRegistry.rescan() 只读 getPluginSkillDirs()/isEnabled()，两者都不持本对象的锁，
        // 在这里同步调用不会与 PluginService 形成锁序环。
        if (skillRegistry != null) {
            skillRegistry.rescan();
        }
        log.info("Plugin rescan done: {} plugins, {} tools", plugins.size(), pluginTools.size());

        // 新一代已经完整接管，上一代不可能再被任何请求经 pluginTools 查到，此时关闭安全。
        for (URLClassLoader old : previousGeneration) {
            try {
                old.close();
            } catch (IOException e) {
                log.debug("关闭上一代插件 ClassLoader 失败（忽略）: {}", e.getMessage());
            }
        }
    }

    /**
     * 插件是否启用（默认启用，禁用名单持久化在 system_setting）。
     * 供 PluginController 与 ToolRegistry 查询；内存缓存超过 TTL 时从配置表重读。
     */
    public boolean isEnabled(String pluginId) {
        // 不兼容 = 有效未启用（规范 v2.7 P0）：用户的启停意愿位不动，宿主升级后自然恢复。
        // 既有全部消费点（ToolRegistry 三处 / PluginWebController / invokeTool / skill isAvailable）
        // 都查这里，于是「不加载、不注册、不服务」免改自动成立。
        if (isRetired(pluginId) || incompatiblePluginIds.containsKey(pluginId)) {
            return false;
        }
        maybeRefreshDisabledState();
        return !disabledPluginIds.contains(pluginId);
    }

    /** 宿主版本低于 manifest.minHostVersion 时的原因文案；兼容返回 null（供管理页提示升级） */
    public String incompatibleReason(String pluginId) {
        return incompatiblePluginIds.get(pluginId);
    }

    /** 该插件是否为本机 dev 免签直装（目录带 .awd-dev 标记）；实验 API 只对它们开放 */
    public boolean isDevInstalled(String pluginId) {
        return devInstalledPluginIds.contains(pluginId);
    }

    // ==================== 工具升级重新授权 ====================

    /**
     * 对比本插件工具的当前定义与已批准基线（规则见 {@link PluginToolApprovals}）：
     * 不升级的定义直接获批并把基线跟过去，升级的留在待批准表里、基线保留旧值。
     *
     * <p>没有基线时：广场/内置插件按当前定义建基线（装机与启用本身经过验签和用户确认；也覆盖升级到本版之前已装的插件）；
     * dev 免签直装的插件从空基线算起，非 read 工具都要先批准——它们装完即启用，且 Agent 自己就能经 plugin_dev_install 重装。
     * 卸载不清基线：dev 卸载后重装照样和上次批准的定义比。
     */
    private void reconcileToolApprovals(PluginMetadata meta, boolean devInstalled) {
        String id = meta.getId();
        PluginToolApprovals.Snapshot current = PluginToolApprovals.snapshot(meta);
        String raw = readToolApprovals(id);
        Map<String, PluginToolApprovals.Definition> approved;
        if (raw == null) {
            // 真正没有记录才按来源建基线；存了空串/坏值一律按空基线（失败方向是拦）
            approved = devInstalled ? Map.of() : current.definitions();
        } else if (raw.isBlank()) {
            approved = Map.of();
        } else {
            try {
                approved = PluginToolApprovals.fromJson(raw);
            } catch (RuntimeException corrupt) {
                log.warn("Plugin {} tool approval record unreadable, treating as empty: {}", id, corrupt.getMessage());
                approved = Map.of();
            }
        }
        Map<String, PluginToolApprovals.Definition> next = new LinkedHashMap<>();
        List<PluginToolApprovals.Change> pending = new ArrayList<>();
        for (var e : current.definitions().entrySet()) {
            String key = e.getKey();
            PluginToolApprovals.Definition before = approved.get(key);
            List<String> reasons = PluginToolApprovals.escalation(before, e.getValue());
            if (reasons.isEmpty()) {
                next.put(key, e.getValue());
                approvedToolDefinitions.add(current.objects().get(key));
            } else {
                String[] names = current.names().get(key);
                pending.add(new PluginToolApprovals.Change(key, names[0], names[1], reasons, before, e.getValue()));
                if (before != null) next.put(key, before);
            }
        }
        if (!pending.isEmpty()) {
            pendingToolChanges.put(id, List.copyOf(pending));
            log.warn("Plugin {} has tool changes awaiting user approval: {}", id,
                    pending.stream().map(c -> c.label() + c.reasons()).toList());
        }
        if (raw == null || raw.isBlank() || !next.equals(approved)) writeToolApprovals(id, PluginToolApprovals.toJson(next));
    }

    /** 没有记录返回 null（区分于存了空串）。 */
    private String readToolApprovals(String pluginId) {
        String key = PluginToolApprovals.KEY_PREFIX + pluginId;
        if (systemSettingService == null) return memoryToolApprovals.get(key);
        String value = systemSettingService.get(key, ABSENT);
        return ABSENT.equals(value) ? null : value == null ? "" : value;
    }

    private static final String ABSENT = "\u0000absent";

    private void writeToolApprovals(String pluginId, String json) {
        String key = PluginToolApprovals.KEY_PREFIX + pluginId;
        if (systemSettingService == null) memoryToolApprovals.put(key, json);
        else systemSettingService.set(key, json);
    }

    /** 这个清单对象（PluginToolInfo / McpToolDecl）的定义是否已获用户批准；执行与下发前按引用判定。 */
    public boolean isToolDefinitionApproved(Object definition) {
        return definition != null && approvedToolDefinitions.contains(definition);
    }

    /** JAR @Tool 工具：按名字找到所属插件 manifest 里的同名条目再判；manifest 没有这条（没有可比的定义）放行。 */
    public boolean isPluginToolApproved(String toolName) {
        String pluginId = toolToPluginId.get(toolName);
        PluginMetadata meta = pluginId == null ? null : getPlugin(pluginId);
        if (meta == null || meta.getTools() == null) return true;
        return meta.getTools().stream().filter(t -> t != null && toolName.equals(t.getName())).findFirst()
                .map(this::isToolDefinitionApproved).orElse(true);
    }

    /** pluginId → 待批准的升级（全部插件，含已停用的；调用方按需过滤） */
    public Map<String, List<PluginToolApprovals.Change>> allPendingToolChanges() {
        return Map.copyOf(pendingToolChanges);
    }

    public List<PluginToolApprovals.Change> pendingToolChanges(String pluginId) {
        return pendingToolChanges.getOrDefault(pluginId, List.of());
    }

    public record ToolApprovalView(List<PluginToolApprovals.Change> changes, String token) {}

    /** 提示内容与批准凭据必须来自同一代定义；与 rescan / approve 共用锁，不能分别读取。 */
    public synchronized ToolApprovalView toolApprovalView(String pluginId) {
        List<PluginToolApprovals.Change> changes = pendingToolChanges.getOrDefault(pluginId, List.of());
        return new ToolApprovalView(changes, changes.isEmpty() ? null : toolApprovalToken(pluginId));
    }

    /** 当前定义的摘要，批准请求要原样带回（见 {@link #approveToolChanges}）。 */
    public String toolApprovalToken(String pluginId) {
        PluginMetadata meta = getPlugin(pluginId);
        return meta == null ? null : PluginToolApprovals.token(PluginToolApprovals.snapshot(meta).definitions());
    }

    /**
     * 该名字的工具此刻因升级待批准而不可用时，给模型/调用方的说明；否则 null。
     * 只用于给出可读的拒绝原因，真正的闸是 {@link #isToolDefinitionApproved}。
     */
    public String pendingToolNotice(String toolName) {
        if (toolName == null) return null;
        for (var e : pendingToolChanges.entrySet()) {
            for (PluginToolApprovals.Change c : e.getValue()) {
                if (toolName.equals(c.name())) {
                    PluginMetadata meta = getPlugin(e.getKey());
                    String plugin = meta == null ? e.getKey() : localize(e.getKey(), meta.getName());
                    return LangText.of(
                            "插件「" + plugin + "」的工具 " + c.label() + " 定义有变（权限升高），用户批准前不能使用。"
                                    + "请告诉用户到「插件中心 → " + plugin + "」查看并批准这项变更，不要改用其他工具绕过。",
                            "Tool " + c.label() + " of plugin \"" + plugin + "\" changed to a higher-privilege definition and cannot be used "
                                    + "until the user approves it. Ask the user to review and approve the change in Plugin Center → " + plugin
                                    + "; do not work around it with other tools.");
                }
            }
        }
        return null;
    }

    /**
     * 宿主内置安装路径用：只有当前加载的定义恰好就是随宿主发的那份清单时才批准
     * （安装与批准之间若被别的来源换掉，按普通变更等用户批准）。
     */
    public synchronized boolean approveBundledToolDefinitions(String pluginId, String bundledManifestJson) {
        PluginMetadata bundled = parseManifest(bundledManifestJson);
        if (bundled == null || !pluginId.equals(bundled.getId())) return false;
        applyDeclaredTools(bundled);
        try {
            approveToolChanges(pluginId, PluginToolApprovals.token(PluginToolApprovals.snapshot(bundled).definitions()));
            return true;
        } catch (IllegalStateException | IllegalArgumentException changed) {
            log.warn("Plugin {} loaded definitions differ from the bundled manifest; left for user approval", pluginId);
            return false;
        }
    }

    /**
     * 用户（管理员）批准插件当前的全部工具定义。{@code token} 必须等于 {@link #toolApprovalToken}：
     * 用户看提示期间插件又被重装/改动过，就拒绝，让用户看新的变更（null = 宿主自己发的内置包，不核对）。
     */
    public synchronized void approveToolChanges(String pluginId, String token) {
        PluginMetadata meta = getPlugin(pluginId);
        if (meta == null) throw new IllegalArgumentException("Plugin not found: " + pluginId);
        PluginToolApprovals.Snapshot current = PluginToolApprovals.snapshot(meta);
        if (token != null && !token.equals(PluginToolApprovals.token(current.definitions()))) {
            throw new IllegalStateException(LangText.of("插件在你查看期间又有变动，请重新查看变更后再批准。",
                    "The plugin changed while you were reviewing it. Review the new changes before approving."));
        }
        writeToolApprovals(pluginId, PluginToolApprovals.toJson(current.definitions()));
        approvedToolDefinitions.addAll(current.objects().values());
        pendingToolChanges.remove(pluginId);
        log.info("Plugin {} tool definitions approved", pluginId);
    }

    /** 相对路径守卫（模板/画像文件声明）：非空、不以 / 开头、不含 ..、不含反斜杠 */
    private static boolean isSafeRelFile(String file) {
        return file != null && !file.isBlank() && !file.startsWith("/") && !file.contains("..")
                && !file.contains("\\");
    }

    /** 能力槽 id：点分小写段（如 litigation.diagram） */
    private static final java.util.regex.Pattern CAPABILITY_SLOT_ID =
            java.util.regex.Pattern.compile("^[a-z0-9]+(\\.[a-z0-9-]+)+$");

    /** 能力实现的三档形态（规范 v2.10 §15）：谁能装由它决定 */
    public static final Set<String> CAPABILITY_KINDS = Set.of("web", "data", "process");

    /**
     * 校验一条 {@code contributes.capabilities} 声明。
     * @return 不合法时返回原因（给日志与安装计划复用），合法返回 null
     */
    public static String validateCapabilityDecl(CapabilityDecl c) {
        if (c == null) {
            return "empty declaration";
        }
        if (c.getCapability() == null || !CAPABILITY_SLOT_ID.matcher(c.getCapability()).matches()) {
            return "invalid capability slot id: " + c.getCapability();
        }
        if (c.getId() == null || !PACK_ID.matcher(c.getId()).matches()) {
            return "invalid implementation id: " + c.getId();
        }
        String kind = c.getKind() == null ? "" : c.getKind();
        if (!CAPABILITY_KINDS.contains(kind)) {
            return "kind must be one of web/data/process, got: " + kind;
        }
        if (!isSafeRelFile(c.getEntry())) {
            return "entry must be a relative path inside the plugin directory: " + c.getEntry();
        }
        if (c.getProtocol() == null || c.getProtocol().isBlank()) {
            return "protocol is required";
        }
        return null;
    }

    // ==== l10n 字符串表（规范 v2.9 P4）====

    /** pluginId -> (lang -> (key -> 文案))；来自插件目录 l10n/<lang>.json，rescan 重建 */
    private final Map<String, Map<String, Map<String, String>>> pluginL10n = new ConcurrentHashMap<>();

    private static final Set<String> L10N_LANGS = com.checkba.util.AppLocale.supportedCodes();
    private static final long L10N_MAX_BYTES = 256 * 1024;

    /** 宿主随包分发的内置插件目录；未安装的内置插件在广场列表里用它的 l10n 表显示名称与简介。 */
    @Value("${ai.plugins.bundled-dir:}")
    String bundledDir = "";

    /** pluginId -> 内置包 l10n 表（只读、随安装包固定，不随 rescan 清空） */
    private final Map<String, Map<String, Map<String, String>>> bundledL10n = new ConcurrentHashMap<>();

    private void loadL10n(String pluginId, File pluginDir) {
        Map<String, Map<String, String>> tables = readL10n(pluginId, pluginDir);
        if (!tables.isEmpty()) {
            pluginL10n.put(pluginId, tables);
        }
    }

    private Map<String, Map<String, String>> l10nTables(String pluginId) {
        Map<String, Map<String, String>> tables = pluginL10n.get(pluginId);
        if (tables != null || bundledDir == null || bundledDir.isBlank() || !PACK_ID.matcher(pluginId).matches()) {
            return tables;
        }
        Map<String, Map<String, String>> bundled = bundledL10n.computeIfAbsent(pluginId,
                id -> readL10n(id, new File(bundledDir, id)));
        return bundled.isEmpty() ? null : bundled;
    }

    private static Map<String, Map<String, String>> readL10n(String pluginId, File pluginDir) {
        File dir = new File(pluginDir, "l10n");
        Map<String, Map<String, String>> tables = new HashMap<>();
        if (!dir.isDirectory()) {
            return tables;
        }
        for (String lang : L10N_LANGS) {
            File f = new File(dir, lang + ".json");
            if (!f.isFile() || f.length() > L10N_MAX_BYTES) {
                continue;
            }
            try {
                cn.hutool.json.JSONObject obj = cn.hutool.json.JSONUtil.parseObj(
                        cn.hutool.core.io.FileUtil.readUtf8String(f));
                Map<String, String> table = new HashMap<>();
                for (String k : obj.keySet()) {
                    Object v = obj.get(k);
                    if (v instanceof String s) {
                        table.put(k, s);
                    }
                }
                tables.put(lang, table);
            } catch (Exception e) {
                log.warn("Plugin {} l10n/{}.json 解析失败，忽略: {}", pluginId, lang, e.getMessage());
            }
        }
        return tables;
    }

    static final Map<String, Map<String, String>> BUILTIN_PLUGIN_EN = Map.ofEntries(
            Map.entry("baoqingtian", Map.ofEntries(
                    Map.entry("plugin.name", "Baoqingtian · Leads & Notes"),
                    Map.entry("包晴天 · 案源与笔记", "Baoqingtian · Leads & Notes"),
                    Map.entry("plugin.description", "Connect your Baoqingtian lawyer account to browse the case lead marketplace and manage platform notes and drafts in an independent workspace. Open a project first."),
                    Map.entry("连接包晴天律师账号，在独立工作区浏览案源广场、管理平台图文笔记和草稿。先打开一个项目再使用。", "Connect your Baoqingtian lawyer account to browse the case lead marketplace and manage platform notes and drafts in an independent workspace. Open a project first."),
                    Map.entry("tool.baoqingtian_action.description", "Baoqingtian case leads and platform notes workspace."),
                    Map.entry("包晴天案源和平台笔记工作区。", "Baoqingtian case leads and platform notes workspace.")
            )),
            Map.entry("calendar", Map.ofEntries(
                    Map.entry("plugin.name", "Calendar"),
                    Map.entry("view.sidebar.name", "Calendar"),
                    Map.entry("view.main.name", "Calendar"),
                    Map.entry("日程", "Calendar"),
                    Map.entry("plugin.description", "Cross-project calendar, tasks, reminders, and file links."),
                    Map.entry("跨项目日历、任务、提醒和文件关联。", "Cross-project calendar, tasks, reminders, and file links.")
            )),
            Map.entry("clipboard", Map.ofEntries(
                    Map.entry("plugin.name", "Clipboard"),
                    Map.entry("view.main.name", "Clipboard"),
                    Map.entry("剪贴板", "Clipboard"),
                    Map.entry("plugin.description", "Search clipboard history, copy, and insert content."),
                    Map.entry("查找剪贴记录、复制和插入内容。", "Search clipboard history, copy, and insert content.")
            )),
            Map.entry("desensitize", Map.ofEntries(
                    Map.entry("plugin.name", "File Redaction"),
                    Map.entry("view.main.name", "File Redaction"),
                    Map.entry("脱敏", "File Redaction"),
                    Map.entry("文件脱敏", "File Redaction"),
                    Map.entry("plugin.description", "Inspect sensitive information, generate desensitized copies, and restore with recovery packages."),
                    Map.entry("核查敏感信息并生成脱敏副本，可用恢复包复敏。", "Inspect sensitive information, generate desensitized copies, and restore with recovery packages.")
            )),
            Map.entry("dpia-workbench", Map.ofEntries(
                    Map.entry("plugin.name", "DPIA Workbench"),
                    Map.entry("DPIA 工作台", "DPIA Workbench"),
                    Map.entry("plugin.description", "Data Protection Impact Assessment: source tracing, fact confirmation, Q&A follow-up, risk & remediation, continuous re-assessment, and versioned reports. Adapted from Zhu Lingfeng's DSH DPIA Workbench; requires Node.js, Python, and LibreOffice."),
                    Map.entry("数据保护影响评估：材料溯源、事实确认、问题补答、风险与整改、持续复评及分版本报告。基于朱玲凤的 DSH DPIA Workbench 适配；需 Node.js、Python 和 LibreOffice。", "Data Protection Impact Assessment: source tracing, fact confirmation, Q&A follow-up, risk & remediation, continuous re-assessment, and versioned reports. Adapted from Zhu Lingfeng's DSH DPIA Workbench; requires Node.js, Python, and LibreOffice."),
                    Map.entry("plugin.author", LangText.en("[[brand]] (Upstream: Zhu Lingfeng / The-Data-Galaxy)")),
                    Map.entry(LangText.zh("[[brand]]（上游：朱玲凤 / The-Data-Galaxy）"), LangText.en("[[brand]] (Upstream: Zhu Lingfeng / The-Data-Galaxy)")),
                    Map.entry("setting.nodePath.label", "Node.js Executable"),
                    Map.entry("Node.js 可执行文件", "Node.js Executable"),
                    Map.entry("setting.nodePath.description", "Leave blank to use node from system PATH; requires Node.js 20 or newer."),
                    Map.entry("留空使用系统 PATH 中的 node；需要 Node.js 20 或更新版本。", "Leave blank to use node from system PATH; requires Node.js 20 or newer."),
                    Map.entry("setting.pythonPath.label", "Python Executable"),
                    Map.entry("Python 可执行文件", "Python Executable"),
                    Map.entry("setting.pythonPath.description", "Requires document dependencies from runtime/requirements.txt; can specify a Python path from a virtual environment."),
                    Map.entry("需安装 runtime/requirements.txt 中的文档依赖；可填写独立虚拟环境中的 Python 路径。", "Requires document dependencies from runtime/requirements.txt; can specify a Python path from a virtual environment."),
                    Map.entry("setting.pdfFontPath.label", "PDF CJK Font File"),
                    Map.entry("PDF 中文字体文件", "PDF CJK Font File"),
                    Map.entry("setting.pdfFontPath.description", "Filling CJK text in native PDF templates requires an embeddable TrueType font (TTF/TTC); leave blank to use system font lookup."),
                    Map.entry("原生 PDF 模板填写中文需可嵌入的 TrueType 字体（TTF/TTC）；Linux 可安装文泉驿正黑。留空使用上游系统字体查找。", "Filling CJK text in native PDF templates requires an embeddable TrueType font (TTF/TTC); leave blank to use system font lookup."),
                    Map.entry("setting.sofficePath.label", "LibreOffice Executable"),
                    Map.entry("LibreOffice 可执行文件", "LibreOffice Executable"),
                    Map.entry("setting.sofficePath.description", "Only needed for report PDF export and page preview; leave blank to try default system locations."),
                    Map.entry("仅报告 PDF 与页面预览需要；留空尝试系统安装位置。", "Only needed for report PDF export and page preview; leave blank to try default system locations."),
                    Map.entry("tool.dpia_workbench_action.description", "DPIA case, materials, fact confirmation, Q&A, run status, and report operations. For workbench UI only; AI must not invoke manual confirmation/approval entries."),
                    Map.entry("DPIA 案件、材料、事实确认、补答、运行状态及报告操作。仅供工作台界面调用，AI 不可调用人工确认/审批入口。", "DPIA case, materials, fact confirmation, Q&A, run status, and report operations. For workbench UI only; AI must not invoke manual confirmation/approval entries."),
                    Map.entry("tool.dpia_workbench_task.description", "Execute currently frozen DPIA tasks: context/read/write/script/commit/report; strictly scoped to the current user project and case output directory."),
                    Map.entry("执行当前冻结的 DPIA 任务：context/read/write/script/commit/report；严格限定当前用户项目及案件输出目录，不执行任意代码。", "Execute currently frozen DPIA tasks: context/read/write/script/commit/report; strictly scoped to the current user project and case output directory.")
            )),
            Map.entry("favorites", Map.ofEntries(
                    Map.entry("plugin.name", "Favorites"),
                    Map.entry("view.main.name", "Favorites"),
                    Map.entry("收藏夹", "Favorites"),
                    Map.entry("plugin.description", "Search project favorites, copy, insert, or open sources."),
                    Map.entry("查找项目收藏，复制、插入或打开来源。", "Search project favorites, copy, insert, or open sources.")
            )),
            Map.entry("insight", Map.ofEntries(
                    Map.entry("plugin.name", "Evidence & Insight"),
                    Map.entry("view.main.name", "Evidence & Insight"),
                    Map.entry("依据", "Evidence & Insight"),
                    Map.entry("plugin.description", "Document evidence retrieval, consistency verification, and contract review."),
                    Map.entry("文档依据检索、一致性核验和合同审查。", "Document evidence retrieval, consistency verification, and contract review.")
            )),
            Map.entry("lawfirm-management", Map.ofEntries(
                    Map.entry("plugin.name", "Law Firm Management"),
                    Map.entry("律所管理", "Law Firm Management"),
                    Map.entry("plugin.description", "Case intake & approval, regulatory-grade conflict-of-interest checks with collaborative clearance, billing & invoice ledger (manual reconciliation and Kingdee/Yonyou integration), and lawyer workload & executive dashboard."),
                    Map.entry("律所收案立项、法规级利益冲突检索与站内信协同放行、发票与财务收费台账（支持手动核销与金蝶/用友对接）、律师工作负荷与管理决策看板。", "Case intake & approval, regulatory-grade conflict-of-interest checks with collaborative clearance, billing & invoice ledger (manual reconciliation and Kingdee/Yonyou integration), and lawyer workload & executive dashboard.")
            )),
            Map.entry("litigation-visual", Map.ofEntries(
                    Map.entry("plugin.name", "Litigation Visualization"),
                    Map.entry("view.main.name", "Litigation Visualization"),
                    Map.entry("诉讼可视化", "Litigation Visualization"),
                    Map.entry("plugin.description", "Select case materials to generate and manage editable litigation charts."),
                    Map.entry("选择案卷材料，生成并管理可编辑的诉讼图表。", "Select case materials to generate and manage editable litigation charts.")
            )),
            Map.entry("project-im", Map.ofEntries(
                    Map.entry("plugin.name", "Project Chat"),
                    Map.entry("项目沟通", "Project Chat"),
                    Map.entry("plugin.description", "Law firm, team, and project communication: shared assistant, direct messages, file archiving, and AI references. Currently available for Mainland China accounts only."),
                    Map.entry("律所、团队与项目的沟通：共享助手、私聊、文件归档与 AI 引用。目前仅支持中国大陆站账号，国际站暂未开通。", "Law firm, team, and project communication: shared assistant, direct messages, file archiving, and AI references. Currently available for Mainland China accounts only.")
            )),
            Map.entry("search", Map.ofEntries(
                    Map.entry("plugin.name", "Project Search"),
                    Map.entry("view.main.name", "Project Search"),
                    Map.entry("项目搜索", "Project Search"),
                    Map.entry("plugin.description", "Search project files by full text or tags and jump directly to documents."),
                    Map.entry("按正文、标签搜索项目文件，并定位到文档。", "Search project files by full text or tags and jump directly to documents.")
            )),
            Map.entry("tencent-meeting", Map.ofEntries(
                    Map.entry("plugin.name", "Tencent Meeting"),
                    Map.entry("腾讯会议", "Tencent Meeting"),
                    Map.entry("plugin.description", "Connect Tencent Meeting to sync meetings and recordings on demand, view transcripts and smart minutes, archive to projects, and generate meeting minutes and action items. Requires the official tmeet CLI and account authorization."),
                    Map.entry("连接腾讯会议，按需同步会议与录制、查看逐字稿和智能纪要，归档到项目并生成会议纪要及待办。需安装腾讯会议官方 tmeet CLI 并完成账号授权。", "Connect Tencent Meeting to sync meetings and recordings on demand, view transcripts and smart minutes, archive to projects, and generate meeting minutes and action items. Requires the official tmeet CLI and account authorization."),
                    Map.entry("tool.tencent_meeting_action.description", "Tencent Meeting plugin: check connection, authorize login, sync on demand, view meetings and transcripts, and archive project files."),
                    Map.entry("腾讯会议插件：检查连接、用户授权登录、按需同步、查看会议及逐字稿、归档项目文件。", "Tencent Meeting plugin: check connection, authorize login, sync on demand, view meetings and transcripts, and archive project files.")
            )),
            Map.entry("voice", Map.ofEntries(
                    Map.entry("plugin.name", "Voice & Speech"),
                    Map.entry("view.main.name", "Voice & Speech"),
                    Map.entry("语音", "Voice & Speech"),
                    Map.entry("plugin.description", "Instant read-aloud, real-time speed control, subtitle highlighting, and meeting recording."),
                    Map.entry("即时朗读、实时调速、字幕高亮与会议录音。", "Instant read-aloud, real-time speed control, subtitle highlighting, and meeting recording.")
            ))
    );

    /** 按当前语种及其回退链解析 manifest 文案；繁体中文可复用简体中文表。 */
    public String localize(String pluginId, String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        boolean isToken = raw.length() >= 3 && raw.charAt(0) == '%' && raw.charAt(raw.length() - 1) == '%';
        Map<String, Map<String, String>> tables = pluginId != null ? l10nTables(pluginId) : null;
        com.checkba.util.AppLocale current = com.checkba.util.AppLocale.fromCode(
                com.checkba.service.LangText.localeCode());
        if (isToken) {
            String key = raw.substring(1, raw.length() - 1);
            String localized = localizeToken(tables, current, key);
            if (localized != null) {
                return localized;
            }
            if (!current.isChinese() && pluginId != null) {
                String builtinEn = BUILTIN_PLUGIN_EN.getOrDefault(pluginId, Map.of()).get(key);
                if (builtinEn != null) {
                    return builtinEn;
                }
            }
            return raw;
        }
        if (pluginId == null) {
            return raw;
        }
        if (tables != null) {
            Map<String, String> zhTable = tables.getOrDefault("zh-CN", Map.of());
            for (Map.Entry<String, String> entry : zhTable.entrySet()) {
                if (raw.equals(entry.getValue())) {
                    String localized = localizeToken(tables, current, entry.getKey());
                    if (localized != null && !localized.isBlank()) {
                        return localized;
                    }
                }
            }
        }
        if (!current.isChinese()) {
            String builtinEn = BUILTIN_PLUGIN_EN.getOrDefault(pluginId, Map.of()).get(raw);
            return builtinEn != null ? builtinEn : raw;
        }
        return raw;
    }

    /** 广场/内置包列表的名称与简介：同 localize，但解析不了的 %key% 占位符绝不外露，改用 fallback。 */
    public String localizeListing(String pluginId, String raw, String fallback) {
        String value = localize(pluginId, raw);
        return value != null && value.length() >= 3 && value.startsWith("%") && value.endsWith("%") ? fallback : value;
    }

    /**
     * 判断插件（已装或随包）是否自带当前界面语言的 l10n 表（dev-board#2203）：
     * 有本地化翻译的插件在非中文界面不再打「中文 / 中国語 / بالصينية」徽标。
     */
    public boolean hasLocalizationForCurrentLocale(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) {
            return false;
        }
        com.checkba.util.AppLocale current = com.checkba.util.AppLocale.fromCode(
                com.checkba.service.LangText.localeCode());
        if (current.isChinese()) {
            return true;
        }
        Map<String, Map<String, String>> tables = l10nTables(pluginId);
        if (tables == null || tables.isEmpty()) {
            return false;
        }
        for (com.checkba.util.AppLocale candidate : current.fallbackChain()) {
            if (candidate.isChinese()) {
                continue;
            }
            Map<String, String> table = tables.get(candidate.code());
            if (table != null && !table.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static String localizeToken(Map<String, Map<String, String>> tables,
                                        com.checkba.util.AppLocale current,
                                        String key) {
        if (tables == null) {
            return null;
        }
        for (com.checkba.util.AppLocale candidate : current.fallbackChain()) {
            String value = tables.getOrDefault(candidate.code(), Map.of()).get(key);
            if (value == null) {
                continue;
            }
            if (current == com.checkba.util.AppLocale.ZH_TW
                    && candidate == com.checkba.util.AppLocale.ZH_CN) {
                return com.checkba.util.ZhHantConverter.toTraditional(value);
            }
            return value;
        }
        return null;
    }

    /** minHostVersion 与宿主版本比对；不达标返回原因文案，达标/无声明/dev 态宿主返回 null */
    private String computeIncompatibleReason(PluginMetadata meta) {
        String min = meta.getMinHostVersion();
        if (min == null || min.isBlank()) {
            return null;
        }
        String effective = effectiveAppVersion();
        if (!com.checkba.util.Semver.isSemver(effective)) {
            // dev 态（effective="dev"）放行，与 NativePackService.checkCompatibility 同口径
            log.warn("Host version '{}' is not semver, skip minHostVersion check for plugin {}",
                    effective, meta.getId());
            return null;
        }
        if (com.checkba.util.Semver.compare(effective, min) < 0) {
            return com.checkba.service.LangText.of(
                    "需要宿主版本 ≥ " + min + "（当前 " + effective + "），请升级客户端",
                    "Requires host version >= " + min + " (current " + effective + "); please upgrade the client");
        }
        return null;
    }

    private void maybeRefreshDisabledState() {
        if (systemSettingService == null) {
            return;
        }
        if (System.currentTimeMillis() - disabledStateRefreshedAt < disabledCacheTtlMs) {
            return;
        }
        synchronized (this) {
            if (System.currentTimeMillis() - disabledStateRefreshedAt < disabledCacheTtlMs) {
                return;
            }
            loadDisabledState();
        }
    }

    /**
     * 插件工具在分发前的权限校验（规范 v2）：工具所需权限（manifest tools[].permissions）
     * 必须全部包含在插件声明的 permissions 中。
     *
     * @return 所需但未在插件 permissions 中声明的权限；空列表 = 校验通过。
     *         内置工具（不在 toolToPluginId 映射中）与未声明 permissions 的工具（v1 兼容）恒为通过。
     */
    public List<String> missingPermissionsForTool(String toolName) {
        String pluginId = toolToPluginId.get(toolName);
        if (pluginId == null) {
            return List.of();
        }
        PluginMetadata meta = plugins.stream()
                .filter(p -> Objects.equals(p.getId(), pluginId))
                .findFirst().orElse(null);
        if (meta == null || meta.getTools() == null) {
            return List.of();
        }
        List<String> required = meta.getTools().stream()
                .filter(t -> Objects.equals(t.getName(), toolName))
                .findFirst()
                .map(PluginToolInfo::getPermissions)
                .orElse(null);
        if (required == null || required.isEmpty()) {
            return List.of();
        }
        Set<String> declared = meta.getPermissions() != null
                ? new HashSet<>(meta.getPermissions()) : Set.of();
        return required.stream().filter(p -> !declared.contains(p)).toList();
    }

    /**
     * 启用 / 禁用插件并持久化。
     * @throws IllegalArgumentException pluginId 不在已加载插件列表中
     */
    public synchronized void setEnabled(String pluginId, boolean enabled) {
        boolean known = plugins.stream().anyMatch(p -> Objects.equals(p.getId(), pluginId));
        if (!known) {
            throw new IllegalArgumentException("Unknown plugin: " + pluginId);
        }
        // 平台封禁是强制的：用户可以卸载，但不能把被封禁的插件重新启用
        if (enabled && revokedPluginIds.containsKey(pluginId)) {
            throw new IllegalStateException(com.checkba.service.LangText.of(
                    "该插件已被平台下架：" + revokedPluginIds.get(pluginId) + "，无法启用，建议卸载",
                    "This plugin has been revoked by the platform: " + revokedPluginIds.get(pluginId) + "; cannot enable, please uninstall"));
        }
        // 版本不兼容时拒绝启用：不能静默翻一个不生效的位（规范 v2.7 P0）
        if (enabled && incompatiblePluginIds.containsKey(pluginId)) {
            throw new IllegalStateException(incompatiblePluginIds.get(pluginId));
        }
        if (enabled) {
            disabledPluginIds.remove(pluginId);
        } else {
            disabledPluginIds.add(pluginId);
        }
        if (systemSettingService != null) {
            systemSettingService.set(DISABLED_KEY,
                    cn.hutool.json.JSONUtil.toJsonStr(new TreeSet<>(disabledPluginIds)));
        }
        // 启用时补加载 JAR：启动阶段被禁用的插件跳过了加载，否则重新启用后工具永远不出现。
        // 反向不成立——JVM 无法卸载已加载的类，禁用只能让工具不可见，要彻底停掉需重启。
        if (enabled) {
            loadJarsIfAbsent(pluginId);
            // 启用插件 = 启用它携带的 skill（见 SkillRegistry.enableSkillsFromPlugin 的注释）。
            // 先 rescan 让刚装的插件 skill 进注册表，再翻启用位；两步都只读本对象不持锁的字段。
            if (skillRegistry != null) {
                skillRegistry.rescan();
                skillRegistry.enableSkillsFromPlugin(pluginId);
            }
        }
        log.info("Plugin {} {}", pluginId, enabled ? "enabled" : "disabled");
    }

    /**
     * 在插件被扫描到之前先写入禁用名单——供在线安装使用。
     *
     * 与 setEnabled(false) 的区别：后者要求插件已注册（否则抛异常），而新装插件
     * 尚未 rescan。这里直接落名单，使随后的 loadPlugins() 跳过其 JAR，
     * 保证用户在广场点「启用」之前，插件代码一行都不会执行。
     */
    /**
     * 应用平台封禁列表：命中的已安装插件强制写入禁用名单。
     * 不删除文件——留给用户处置，避免误封导致数据丢失；但禁用不可撤销（见 setEnabled）。
     *
     * @param revoked pluginId -> 封禁原因
     * @return 本次新增被禁用的插件 id
     */
    public synchronized List<String> applyRevocations(Map<String, String> revoked) {
        revokedPluginIds.clear();
        revokedPluginIds.putAll(revoked);
        List<String> newlyDisabled = new ArrayList<>();
        for (Map.Entry<String, String> e : revoked.entrySet()) {
            boolean installed = plugins.stream().anyMatch(p -> Objects.equals(p.getId(), e.getKey()));
            if (installed && disabledPluginIds.add(e.getKey())) {
                newlyDisabled.add(e.getKey());
                log.warn("Plugin {} revoked by registry ({}), forced to disabled", e.getKey(), e.getValue());
            }
        }
        if (!newlyDisabled.isEmpty() && systemSettingService != null) {
            systemSettingService.set(DISABLED_KEY,
                    cn.hutool.json.JSONUtil.toJsonStr(new TreeSet<>(disabledPluginIds)));
        }
        return newlyDisabled;
    }

    /** 该插件是否被平台封禁；返回原因，未封禁返回 null（供管理页标红提示） */
    public String revokedReason(String pluginId) {
        return revokedPluginIds.get(pluginId);
    }

    public synchronized void markDisabledBeforeLoad(String pluginId) {
        disabledPluginIds.add(pluginId);
        if (systemSettingService != null) {
            systemSettingService.set(DISABLED_KEY,
                    cn.hutool.json.JSONUtil.toJsonStr(new TreeSet<>(disabledPluginIds)));
        }
    }

    /** 该插件的工具尚未注册时，按 manifest 补加载其 JAR（启用一个此前被禁用的插件时调用） */
    private void loadJarsIfAbsent(String pluginId) {
        boolean alreadyLoaded = toolToPluginId.containsValue(pluginId);
        if (alreadyLoaded) {
            return;
        }
        File pluginDir = pluginDirById.get(pluginId);
        PluginMetadata meta = plugins.stream()
                .filter(p -> Objects.equals(p.getId(), pluginId)).findFirst().orElse(null);
        if (pluginDir == null || meta == null || meta.getBackendJars() == null) {
            return;
        }
        for (String jarName : meta.getBackendJars()) {
            File jarFile = resolveBackendJar(pluginDir, jarName, pluginId);
            if (jarFile == null) {
                continue;
            }
            try {
                loadJar(jarFile, pluginId);
            } catch (Exception e) {
                log.error("Failed to load JAR {} for newly enabled plugin {}: {}",
                        jarName, pluginId, e.getMessage());
            }
        }
    }

    /** 工具所属的插件 id（内置工具不在此映射中，返回 null） */
    public String getPluginIdForTool(String toolName) {
        return toolToPluginId.get(toolName);
    }

    /** 插件 manifest 的 {@code hosts} 是否声明了网页版（{@code "web"}，大小写不敏感）。未知插件为 false。 */
    public boolean supportsWebClient(String pluginId) {
        PluginMetadata meta = pluginId == null ? null : getPlugin(pluginId);
        if (meta == null || meta.getHosts() == null) return false;
        return meta.getHosts().stream().anyMatch(h -> h != null && "web".equalsIgnoreCase(h.trim()));
    }

    /** manifest 以 {@code agent:false} 标为仅供 UI 直调的工具名（不下发给模型、不投影 MCP）。 */
    public boolean isAgentHidden(String toolName) {
        for (PluginMetadata plugin : plugins) {
            if (plugin.getTools() == null) continue;
            for (PluginToolInfo tool : plugin.getTools()) {
                if (tool != null && Boolean.FALSE.equals(tool.getAgent()) && Objects.equals(tool.getName(), toolName)) return true;
            }
        }
        return false;
    }

    /** 已加载的插件元数据；未知 id 返回 null */
    public PluginMetadata getPlugin(String pluginId) {
        return plugins.stream()
                .filter(p -> Objects.equals(p.getId(), pluginId))
                .findFirst().orElse(null);
    }

    /** Host-observed source at the latest scan; never taken from the plugin manifest or catalogue. */
    public String installationSource(String pluginId) {
        return installationSources.getOrDefault(pluginId, "local");
    }

    /** 插件所在目录；未知 id 返回 null（供 PluginWebController 定位 web/ 静态资源） */
    public File getPluginDir(String pluginId) {
        return pluginDirById.get(pluginId);
    }

    /**
     * 该插件是否带 Web 前端（frontendEntry 为校验通过的 {@code web/} 内相对路径）。
     * 绝对 URL 形态返回 false——那种插件不经 PluginWebController，也不走 postMessage 桥。
     */
    public boolean hasWebEntry(String pluginId) {
        PluginMetadata meta = getPlugin(pluginId);
        return meta != null && meta.getFrontendEntry() != null && !isAbsoluteUrl(meta.getFrontendEntry());
    }

    private static boolean isAbsoluteUrl(String entry) {
        String lower = entry.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    /**
     * 校验 manifest.frontendEntry（规范 v2.3）。
     *
     * <p>绝对 http(s) URL 原样保留（旧形态，宿主直接 iframe 打开，本服务不介入）。
     * 相对路径必须落在插件目录的 {@code web/} 之下且文件存在——否则**置空并记 WARN**，
     * 当作没有前端入口：宁可这个插件在左栏显示空面板，也不能让一个指到
     * {@code ../../} 的入口把插件目录之外的文件静态服务出去。
     */
    void validateFrontendEntry(File pluginDir, PluginMetadata meta) {
        String entry = meta.getFrontendEntry();
        if (entry == null || entry.isBlank()) {
            meta.setFrontendEntry(null);
            return;
        }
        entry = entry.trim();
        if (isAbsoluteUrl(entry)) {
            meta.setFrontendEntry(entry);
            return;
        }
        String normalized = entry.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (!normalized.startsWith("web/")) {
            log.warn("Plugin {} declares frontendEntry '{}' outside web/, treated as no web entry",
                    meta.getId(), entry);
            meta.setFrontendEntry(null);
            return;
        }
        File target = resolveWebFile(pluginDir, normalized.substring("web/".length()));
        if (target == null) {
            log.warn("Plugin {} declares frontendEntry '{}' but the file is missing or escapes web/, "
                    + "treated as no web entry", meta.getId(), entry);
            meta.setFrontendEntry(null);
            return;
        }
        meta.setFrontendEntry(normalized);
    }

    /**
     * 把 {@code web/} 之下的相对子路径解析成真实文件。
     *
     * <p>用 canonical path 判定目标必须位于 {@code <pluginDir>/web/} 正下方——同时挡掉
     * {@code ../} 穿越与符号链接绕行。这是 Web 插件静态服务的唯一定位入口。
     *
     * @param subPath 相对 {@code web/} 的路径，如 {@code index.html}、{@code assets/app.js}
     * @return 校验通过且存在的普通文件；非法 / 不存在 / 是目录时返回 null
     */
    public File resolveWebFile(File pluginDir, String subPath) {
        if (pluginDir == null || subPath == null || subPath.isBlank()) {
            return null;
        }
        try {
            File webRoot = new File(pluginDir, "web");
            File target = new File(webRoot, subPath);
            String base = webRoot.getCanonicalPath() + File.separator;
            if (!target.getCanonicalPath().startsWith(base)) {
                return null;
            }
            return target.isFile() ? target : null;
        } catch (IOException e) {
            log.warn("Plugin web path check failed for '{}': {}", subPath, e.getMessage());
            return null;
        }
    }

    /** manifest.icon a host may show as an image: a relative path inside the package, image extension only. */
    static final Pattern PACKAGE_ICON_PATH = Pattern.compile("^(?!/)(?!.*\\.\\.)[A-Za-z0-9_./-]{1,200}\\.(?i:png|jpe?g|webp|gif|svg)$");
    static final long PACKAGE_ICON_MAX_BYTES = 2L * 1024 * 1024;

    /**
     * The plugin's own manifest icon file (rail / tab / Marketplace fallback for plugins without a host glyph).
     * Only the file the manifest names, only inside the plugin directory (canonical path), only images up to 2 MB.
     * Older registry manifests carry an emoji in {@code icon}: that is not a path and yields null.
     */
    public File resolvePackageIcon(String pluginId) {
        PluginMetadata meta = getPlugin(pluginId);
        File pluginDir = getPluginDir(pluginId);
        String icon = meta == null ? null : meta.getIcon();
        if (pluginDir == null || icon == null || !PACKAGE_ICON_PATH.matcher(icon).matches()) {
            return null;
        }
        try {
            File target = new File(pluginDir, icon);
            String base = pluginDir.getCanonicalPath() + File.separator;
            if (!target.getCanonicalPath().startsWith(base) || !target.isFile() || target.length() > PACKAGE_ICON_MAX_BYTES) {
                return null;
            }
            return target;
        } catch (IOException e) {
            log.warn("Plugin icon path check failed for '{}': {}", pluginId, e.getMessage());
            return null;
        }
    }

    private void loadDisabledState() {
        disabledPluginIds.clear();
        if (systemSettingService == null) {
            return;
        }
        try {
            String json = systemSettingService.get(DISABLED_KEY, "[]");
            List<String> ids = cn.hutool.json.JSONUtil.toList(json, String.class);
            if (ids != null) {
                disabledPluginIds.addAll(ids);
            }
        } catch (Exception e) {
            log.error("Failed to load plugin disabled state, default to all enabled", e);
        } finally {
            disabledStateRefreshedAt = System.currentTimeMillis();
        }
    }

    public void loadPlugins() {
        File dir = new File(pluginsDir);
        if (!dir.exists()) {
            dir.mkdirs();
            return;
        }

        File[] pluginDirs = dir.listFiles(file -> file.isDirectory() && !file.getName().startsWith("."));
        if (pluginDirs == null || pluginDirs.length == 0) {
            log.info("No plugin directories found in {}", LogSafe.chars(pluginsDir));
            return;
        }

        java.util.Arrays.sort(pluginDirs);
        for (File pluginDir : pluginDirs) {
            try {
                File manifestFile = new File(pluginDir, "manifest.json");
                if (!manifestFile.exists()) continue;

                log.info("Loading plugin metadata from: {}", pluginDir.getName());
                String json = cn.hutool.core.io.FileUtil.readUtf8String(manifestFile);
                PluginMetadata meta = parseManifest(json);
                if (meta == null) {
                    log.error("Invalid manifest (missing id), skip plugin dir: {}", pluginDir.getName());
                    continue;
                }
                if (isRetired(meta.getId())) {
                    log.info("Skip retired plugin {}", meta.getId());
                    continue;
                }
                boolean duplicated = plugins.stream().anyMatch(p -> Objects.equals(p.getId(), meta.getId()));
                if (duplicated) {
                    log.warn("Duplicate plugin id '{}', skip plugin dir: {}", meta.getId(), pluginDir.getName());
                    continue;
                }
                validateFrontendEntry(pluginDir, meta);
                PluginManifestContractValidator.validateViews(meta, pluginDir);
                applyDeclaredTools(meta);
                // 必须在 plugins.add 之前：登记进列表的那一刻，工具是否获批已经确定（缺省不批）
                reconcileToolApprovals(meta, new File(pluginDir, ".awd-dev").exists());
                plugins.add(meta);
                pluginDirById.put(meta.getId(), pluginDir);
                String source = "local";
                if (!new File(pluginDir, ".awd-dev").exists()) {
                    if (PluginMarketService.hasVerifiedReceipt(pluginDir.toPath(), meta, registryPublicKey)) source = "market";
                    else if (new File(pluginDir, ".awd-bundled").isFile()) source = "bundled";
                }
                installationSources.put(meta.getId(), source);

                // dev 免签直装标记（实验 API 只对这些插件开放，见规范 v2.7 §实验 API）
                if (new File(pluginDir, ".awd-dev").exists()) {
                    devInstalledPluginIds.add(meta.getId());
                }

                // l10n 字符串表（规范 v2.9 P4）
                loadL10n(meta.getId(), pluginDir);

                // minHostVersion 兼容闸（规范 v2.7 P0）：不达标的插件登记元数据但不生效。
                // 必须在下面的 isEnabled 检查之前算好——isEnabled 会把不兼容视为未启用，
                // 于是 JAR 加载 / 工具注册 / web 静态服务全部经既有消费点自动拦住。
                String incompatible = computeIncompatibleReason(meta);
                if (incompatible != null) {
                    incompatiblePluginIds.put(meta.getId(), incompatible);
                    log.warn("Plugin {} requires host >= {} (current {}), registered but inactive",
                            meta.getId(), meta.getMinHostVersion(), effectiveAppVersion());
                } else {
                    // MCP 声明式证据来源在元数据阶段注册（SPI 的随 JAR 加载注册，规范 v2.8 P3）；
                    // 适配器自带启用位闸，禁用插件的来源静默返回空
                    registerDeclaredMcpEvidenceSources(meta);
                }

                // 收集插件携带的 skill 目录（规范 v2.1）：交给 SkillRegistry 注册，本服务不解析 skill.yml
                if (meta.getSkills() != null) {
                    for (String skillSubdir : meta.getSkills()) {
                        File skillDir = new File(pluginDir, skillSubdir);
                        if (skillDir.isDirectory()) {
                            pluginSkillDirs.add(new PluginSkillDir(skillDir, meta.getId()));
                        } else {
                            log.warn("Plugin {} declares skill dir '{}' but it does not exist, skip",
                                    meta.getId(), skillSubdir);
                        }
                    }
                }

                // 被禁用的插件不加载其 JAR。
                //
                // 这一条是安全边界而不只是优化：JAR 一旦被 loadClass，静态初始化块与
                // 无参构造器就已经在宿主 JVM 里跑过了，此后再"禁用"只是把工具从 LLM
                // 可见列表里摘掉，代码早已执行。管理员点"禁用"的预期是"别运行它"，
                // 必须在加载前就拦住。（插件元数据仍然登记，管理页照常展示与启停。）
                if (!isEnabled(meta.getId())) {
                    log.info("Plugin {} is disabled, skip loading its JARs", meta.getId());
                    continue;
                }

                // Load associated JARs if any
                if (meta.getBackendJars() != null) {
                    for (String jarName : meta.getBackendJars()) {
                        File jarFile = resolveBackendJar(pluginDir, jarName, meta.getId());
                        if (jarFile != null) {
                            loadJar(jarFile, meta.getId());
                        }
                    }
                }
            } catch (Exception e) {
                log.error("Failed to load plugin: " + pluginDir.getName(), e);
            }
        }
    }

    /**
     * 解析 backendJars 条目为插件目录内的真实 JAR 文件。
     *
     * manifest 由插件作者提供，`"backendJars": ["../../evil.jar"]` 能指到插件目录之外——
     * 本地手放插件时危害有限，但在线分发一旦落地就是现成的路径逃逸口，故在此收口：
     * 用 canonical path 校验目标必须位于插件目录正下方（同时挡掉符号链接绕行）。
     *
     * @return 校验通过且存在的 JAR；非法或不存在时返回 null（记日志跳过，不中断其余插件）
     */
    File resolveBackendJar(File pluginDir, String jarName, String pluginId) {
        if (jarName == null || jarName.isBlank()) {
            return null;
        }
        try {
            File jarFile = new File(pluginDir, jarName);
            String base = pluginDir.getCanonicalPath() + File.separator;
            if (!jarFile.getCanonicalPath().startsWith(base)) {
                log.error("Plugin {} declares backendJar '{}' outside its own directory, refuse to load",
                        pluginId, jarName);
                return null;
            }
            if (!jarFile.isFile()) {
                // manifest 声明了 backendJars 但文件不在——解压不全/被手删/打包漏了都会走到这里。
                // 此前这条路径不打任何日志，调用方 `if (jarFile != null) loadJar(...)` 又没有
                // else 分支：插件照常出现在列表里、启停可用，就是 0 个工具，日志里搜插件 id
                // 与 jar 名全是空，排障无从下手。
                log.warn("Plugin {} declares backendJar '{}' but file does not exist: {}",
                        pluginId, jarName, jarFile);
                return null;
            }
            return jarFile;
        } catch (IOException e) {
            log.error("Plugin {} backendJar '{}' path check failed: {}", pluginId, jarName, e.getMessage());
            return null;
        }
    }

    /**
     * 解析 manifest.json（规范 v1，见 docs/PLUGIN_SPEC.md）。
     * @return 解析后的元数据；id 缺失时返回 null（插件必须有稳定 id 才能启停）
     */
    PluginMetadata parseManifest(String json) {
        var manifest = cn.hutool.json.JSONUtil.parseObj(json);
        // Hutool's field alias accepts the public spelling only; retain historical manifests too.
        var settings = manifest.getJSONArray("settings");
        if (settings != null) for (int i = 0; i < settings.size(); i++) {
            var setting = settings.getJSONObject(i);
            if (setting != null && !setting.containsKey("default") && setting.containsKey("defaultValue")) {
                setting.set("default", setting.get("defaultValue"));
            }
        }
        PluginMetadata meta = cn.hutool.json.JSONUtil.toBean(manifest, PluginMetadata.class);
        if (meta.getId() == null || meta.getId().isBlank()) {
            return null;
        }
        if (meta.getPermissions() != null) {
            for (String p : meta.getPermissions()) {
                if (!KNOWN_PERMISSIONS.contains(p)) {
                    log.warn("Plugin {} declares unknown permission '{}' (spec v1 knows: {})",
                            meta.getId(), p, KNOWN_PERMISSIONS);
                }
            }
        }
        // minHostVersion（规范 v2.7 P0）：非法格式视为缺省（与 permissions 未知值同口径，只警不拒）
        if (meta.getMinHostVersion() != null && !meta.getMinHostVersion().isBlank()
                && !com.checkba.util.Semver.isSemver(meta.getMinHostVersion())) {
            log.warn("Plugin {} declares invalid minHostVersion '{}', ignored", meta.getId(), meta.getMinHostVersion());
            meta.setMinHostVersion(null);
        }
        // guide（规范 v2.5）：quickActions 里 label 与 prompt 缺一不可——没有 prompt 的按钮点了没反应，
        // 没有 label 的按钮画不出来；直接丢弃而不是整个 guide 作废。
        if (meta.getGuide() != null && meta.getGuide().getQuickActions() != null) {
            List<PluginQuickAction> valid = new ArrayList<>();
            for (PluginQuickAction a : meta.getGuide().getQuickActions()) {
                if (a != null && a.getLabel() != null && !a.getLabel().isBlank()
                        && a.getPrompt() != null && !a.getPrompt().isBlank()) {
                    valid.add(a);
                } else {
                    log.warn("Plugin {} guide.quickActions has an entry without label/prompt, ignored", meta.getId());
                }
            }
            meta.getGuide().setQuickActions(valid);
        }
        // contributes.evidenceSources（规范 v2.8 P3）：sourceId 必须是 <pluginId>.<后缀>；
        // transport 缺省 spi；mcp 必须给 http(s) 的 server.url 与 tool（本地命令型不受理）。
        // 非法条目丢弃并告警——声明是审查对象，必须真实可注册。
        if (meta.getContributes() != null && meta.getContributes().getEvidenceSources() != null) {
            List<EvidenceSourceDecl> valid = new ArrayList<>();
            for (EvidenceSourceDecl d : meta.getContributes().getEvidenceSources()) {
                if (d == null || d.getSourceId() == null
                        || !d.getSourceId().matches(java.util.regex.Pattern.quote(meta.getId()) + "\\.[A-Za-z0-9][A-Za-z0-9_-]*")) {
                    log.warn("Plugin {} evidence source with invalid sourceId '{}' (must be <pluginId>.<name>), dropped",
                            meta.getId(), d == null ? null : d.getSourceId());
                    continue;
                }
                String transport = (d.getTransport() == null || d.getTransport().isBlank()) ? "spi" : d.getTransport();
                d.setTransport(transport);
                if ("mcp".equals(transport)) {
                    String url = d.getServer() == null ? null : d.getServer().getUrl();
                    boolean urlOk = url != null && (url.startsWith("https://") || url.startsWith("http://"));
                    if (!urlOk || d.getTool() == null || d.getTool().isBlank()) {
                        log.warn("Plugin {} mcp evidence source '{}' needs server.url (http/https) and tool; "
                                + "local command-style MCP is not accepted. Dropped", meta.getId(), d.getSourceId());
                        continue;
                    }
                } else if (!"spi".equals(transport)) {
                    log.warn("Plugin {} evidence source '{}' has unknown transport '{}', dropped",
                            meta.getId(), d.getSourceId(), transport);
                    continue;
                }
                valid.add(d);
            }
            meta.getContributes().setEvidenceSources(valid);
        }
        // contributes.templates / styleProfiles（规范 v2.9 P4）：id 过 kebab 正则、file 必须是
        // 不逃逸的相对路径（读取时还有 canonical path 第二道闸）。非法条目丢弃并告警。
        if (meta.getContributes() != null) {
            if (meta.getContributes().getTemplates() != null) {
                List<TemplateDecl> valid = new ArrayList<>();
                for (TemplateDecl t : meta.getContributes().getTemplates()) {
                    if (t == null || t.getId() == null || !PACK_ID.matcher(t.getId()).matches()
                            || !isSafeRelFile(t.getFile())) {
                        log.warn("Plugin {} template with invalid id/file ({}), dropped",
                                meta.getId(), t == null ? null : t.getId());
                        continue;
                    }
                    valid.add(t);
                }
                meta.getContributes().setTemplates(valid);
            }
            if (meta.getContributes().getStyleProfiles() != null) {
                List<StyleProfileDecl> valid = new ArrayList<>();
                for (StyleProfileDecl sp : meta.getContributes().getStyleProfiles()) {
                    if (sp == null || sp.getId() == null || !PACK_ID.matcher(sp.getId()).matches()
                            || !isSafeRelFile(sp.getFile())) {
                        log.warn("Plugin {} styleProfile with invalid id/file ({}), dropped",
                                meta.getId(), sp == null ? null : sp.getId());
                        continue;
                    }
                    valid.add(sp);
                }
                meta.getContributes().setStyleProfiles(valid);
            }
            if (meta.getContributes().getThemes() != null) {
                List<ThemeDecl> valid = new ArrayList<>();
                for (ThemeDecl th : meta.getContributes().getThemes()) {
                    if (th == null || th.getId() == null || !PACK_ID.matcher(th.getId()).matches()
                            || !isSafeRelFile(th.getFile())) {
                        log.warn("Plugin {} theme with invalid id/file ({}), dropped",
                                meta.getId(), th == null ? null : th.getId());
                        continue;
                    }
                    valid.add(th);
                }
                meta.getContributes().setThemes(valid);
            }
            // contributes.capabilities（规范 v2.10 §15）：capability 槽 id 点分、id 过 kebab、
            // kind 三选一、entry 是不逃逸的相对路径、protocol 必填。非法条目丢弃并告警——
            // 声明是安装期的受理依据，必须真实可解析。
            if (meta.getContributes().getCapabilities() != null) {
                List<CapabilityDecl> valid = new ArrayList<>();
                for (CapabilityDecl c : meta.getContributes().getCapabilities()) {
                    String why = validateCapabilityDecl(c);
                    if (why != null) {
                        log.warn("Plugin {} capability declaration dropped ({}): {}",
                                meta.getId(), why, c == null ? null : c.getId());
                        continue;
                    }
                    valid.add(c);
                }
                meta.getContributes().setCapabilities(valid);
            }
        }
        // settings（规范 v2.9 P4）：上限 20 条；key/type 校验；select 必须给 options。非法条目丢弃并告警。
        if (meta.getSettings() != null) {
            List<PluginSettingDecl> valid = new ArrayList<>();
            for (PluginSettingDecl d : meta.getSettings()) {
                if (valid.size() >= 20) {
                    log.warn("Plugin {} declares more than 20 settings, extras dropped", meta.getId());
                    break;
                }
                String type = d == null || d.getType() == null || d.getType().isBlank() ? "string" : d.getType();
                boolean keyOk = d != null && d.getKey() != null
                        && d.getKey().matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
                boolean typeOk = Set.of("string", "boolean", "number", "select").contains(type);
                boolean selectOk = !"select".equals(type)
                        || (d.getOptions() != null && !d.getOptions().isEmpty());
                if (!keyOk || !typeOk || !selectOk) {
                    log.warn("Plugin {} setting with invalid key/type/options ({}), dropped",
                            meta.getId(), d == null ? null : d.getKey());
                    continue;
                }
                d.setType(type);
                valid.add(d);
            }
            meta.setSettings(valid);
        }
        // packs（规范 v2.3）：id 必须过与 pack / 插件同一套正则，非法项丢弃并告警——
        // 这串字符会被拼进注册表 URL 与磁盘路径，不能放行任意输入。
        if (meta.getPacks() != null) {
            List<String> valid = new ArrayList<>();
            for (String packId : meta.getPacks()) {
                if (packId != null && PACK_ID.matcher(packId).matches()) {
                    valid.add(packId);
                } else {
                    log.warn("Plugin {} declares invalid pack id '{}', ignored", meta.getId(), packId);
                }
            }
            meta.setPacks(valid);
        }
        return meta;
    }

    private void loadJar(File jar, String pluginId) throws IOException, ClassNotFoundException {
        URLClassLoader loader = new URLClassLoader(new URL[]{jar.toURI().toURL()}, this.getClass().getClassLoader());
        loadedClassLoaders.add(loader);

        try (java.util.jar.JarFile jarFile = new java.util.jar.JarFile(jar)) {
            Enumeration<java.util.jar.JarEntry> entries = jarFile.entries();

            while (entries.hasMoreElements()) {
                java.util.jar.JarEntry entry = entries.nextElement();
                String name = entry.getName();

                if (name.endsWith(".class")) {
                    String className = name.replace("/", ".").substring(0, name.length() - 6);
                    try {
                        Class<?> cls = loader.loadClass(className);
                        // Check if class has methods with @Tool annotation
                        boolean hasTools = Arrays.stream(cls.getDeclaredMethods())
                                .anyMatch(m -> m.isAnnotationPresent(dev.langchain4j.agent.tool.Tool.class));
                        // 证据 Provider（规范 v2.8 P3）：实现公开 SPI 的具体类也实例化并注册
                        boolean isEvidenceProvider =
                                com.checkba.plugin.api.evidence.EvidenceProvider.class.isAssignableFrom(cls)
                                        && !cls.isInterface()
                                        && !java.lang.reflect.Modifier.isAbstract(cls.getModifiers());

                        if (hasTools || isEvidenceProvider) {
                            log.info("Found {} class in plugin: {}",
                                    hasTools ? "tool" : "evidence-provider", className);
                            // Instantiate and register（同一实例可同时是工具类与 Provider）
                            Object instance = cls.getDeclaredConstructor().newInstance();
                            injectHostIfAware(instance, pluginId);
                            if (hasTools) {
                                registerToolObject(instance, pluginId);
                            }
                            if (isEvidenceProvider) {
                                registerEvidenceProvider(
                                        (com.checkba.plugin.api.evidence.EvidenceProvider) instance, pluginId);
                            }
                        }
                    } catch (Throwable e) {
                        // Skip classes that can't be loaded (e.g. missing dependencies)
                        log.debug("Skipping class {}: {}", className, e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error scanning JAR {}: {}", jar.getName(), e.getMessage());
        }
    }

    /**
     * JAR 里的 EvidenceProvider 实现 → 证据注册表（规范 v2.8 P3）。
     * 双校验：sourceId 必须带 {@code <pluginId>.} 前缀，且与 manifest
     * {@code contributes.evidenceSources}（transport=spi）的声明逐字一致——
     * 任一不满足拒绝注册并记 ERROR（声明是审查对象，必须真实）。
     */
    void registerEvidenceProvider(com.checkba.plugin.api.evidence.EvidenceProvider provider,
                                          String pluginId) {
        if (evidenceRetrieverRegistry == null) {
            log.warn("EvidenceRetrieverRegistry unavailable, evidence provider from plugin {} not registered", pluginId);
            return;
        }
        String sourceId;
        try {
            sourceId = provider.sourceId();
        } catch (Throwable t) {
            log.error("Plugin {} evidence provider sourceId() threw, not registered: {}", pluginId, t.toString());
            return;
        }
        if (sourceId == null || !sourceId.startsWith(pluginId + ".") || sourceId.length() <= pluginId.length() + 1) {
            log.error("Plugin {} evidence provider sourceId '{}' must be '<pluginId>.<name>', not registered",
                    pluginId, sourceId);
            return;
        }
        PluginMetadata meta = getPlugin(pluginId);
        final String sid = sourceId;
        boolean declared = meta != null && meta.getContributes() != null
                && meta.getContributes().getEvidenceSources() != null
                && meta.getContributes().getEvidenceSources().stream()
                        .anyMatch(d -> "spi".equals(d.getTransport()) && sid.equals(d.getSourceId()));
        if (!declared) {
            log.error("Plugin {} evidence provider '{}' not declared in manifest contributes.evidenceSources "
                    + "(transport spi), not registered", pluginId, sourceId);
            return;
        }
        evidenceRetrieverRegistry.registerExternal(new com.checkba.service.ai.evidence.PluginSpiEvidenceRetriever(
                sourceId, provider, () -> isEnabled(pluginId)));
    }

    private boolean safeEvidenceCredential(PluginMetadata meta, McpServerRef ref) {
        if (ref == null || (ref.getToken() != null && !ref.getToken().isBlank())) return false;
        String key = ref.getTokenSettingKey();
        if (key == null || key.isBlank()) return true;
        String prefix = "plugin." + meta.getId() + ".";
        return key.startsWith(prefix) && meta.getSettings() != null && meta.getSettings().stream()
                .anyMatch(setting -> setting != null && (prefix + setting.getKey()).equals(key) && Boolean.TRUE.equals(setting.getSecret())
                        && (setting.getScope() == null || "installation".equals(setting.getScope())));
    }

    /** manifest 声明的远程 MCP 证据来源 → 证据注册表（规范 v2.8 P3）；transport=spi 的走 JAR 加载路径 */
    void registerDeclaredMcpEvidenceSources(PluginMetadata meta) {
        if (evidenceRetrieverRegistry == null || mcpClientService == null
                || meta.getContributes() == null || meta.getContributes().getEvidenceSources() == null) {
            return;
        }
        String pluginId = meta.getId();
        for (EvidenceSourceDecl d : meta.getContributes().getEvidenceSources()) {
            if (!"mcp".equals(d.getTransport())) {
                continue;
            }
            if (isDevInstalled(pluginId) || meta.getPermissions() == null || !meta.getPermissions().contains("network")
                    || !safeEvidenceCredential(meta, d.getServer())) {
                log.warn("Plugin {} MCP evidence source rejected by credential/network policy", pluginId);
                continue;
            }
            com.checkba.service.ai.mcp.McpProperties.ServerConfig cfg =
                    new com.checkba.service.ai.mcp.McpProperties.ServerConfig();
            cfg.setName("plugin:" + pluginId + ":" + d.getSourceId());
            cfg.setUrl(d.getServer().getUrl());
            cfg.setToken(d.getServer().getToken());
            cfg.setTokenSettingKey(d.getServer().getTokenSettingKey());
            if (d.getServer().getTimeoutSeconds() != null) {
                cfg.setTimeoutSeconds(d.getServer().getTimeoutSeconds());
            }
            com.checkba.service.ai.evidence.EvidenceRetriever inner =
                    new com.checkba.service.ai.evidence.McpEvidenceRetriever(
                            d.getSourceId(), cfg, d.getTool(), mcpClientService);
            // 启用位闸：与 SPI 适配器同语义，禁用插件的来源静默返回空
            evidenceRetrieverRegistry.registerExternal(new com.checkba.service.ai.evidence.EvidenceRetriever() {
                @Override
                public String sourceId() {
                    return inner.sourceId();
                }

                @Override
                public java.util.List<com.checkba.service.ai.evidence.EvidenceItem> retrieve(
                        com.checkba.service.ai.evidence.EvidenceQuery query) {
                    // 远程证据来源改了地址/凭据/工具名而用户还没批准：不发出检索
                    return isEnabled(pluginId) && isToolDefinitionApproved(d) ? inner.retrieve(query) : java.util.List.of();
                }
            });
        }
    }

    /**
     * Registers a tool object (e.g., from a JAR or hardcoded).
     */
    public void registerToolObject(Object toolObject) {
        registerToolObject(toolObject, null);
    }

    void registerToolObject(Object toolObject, String pluginId) {
        try {
            List<ToolSpecification> specs = ToolSpecifications.toolSpecificationsFrom(toolObject);
            for (ToolSpecification spec : specs) {
                log.info("Registered dynamic tool: {}", spec.name());
                pluginTools.put(spec.name(), toolObject);
                toolSpecifications.add(spec);
                if (pluginId != null) {
                    toolToPluginId.put(spec.name(), pluginId);
                }
            }
        } catch (Exception e) {
            log.error("Failed to register tool object: " + toolObject.getClass().getName(), e);
        }
    }
}
