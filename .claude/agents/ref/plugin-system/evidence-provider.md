# plugin-system / 证据来源插件（evidence.retrieve）

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 现有插件清单（节选）

**v2.8 生态路线 P3（dev-board#283，宿主 0.28 起）**：evidence.retrieve.v1 升格公开 Provider 协议（PLUGIN_SPEC §13）。要点：
- **两条通道**：JAR 实现 `com.checkba.plugin.api.evidence.EvidenceProvider`（plugin-api 1.1.0→1.2.0 新增 evidence 包，`loadJar` 扫描 `isAssignableFrom` 检出并实例化）；manifest `contributes.evidenceSources` 声明远程 MCP（transport=mcp，只收 http(s) url——**本地命令型子进程不受理**，现有 MCP 设施也只有 streamable-http）。
- **双校验**：`sourceId()` 必须 `<pluginId>.<name>` 且与 manifest 声明（transport=spi）逐字一致，否则拒注册记 ERROR（`PluginService.registerEvidenceProvider`）。
- **适配层**：`PluginSpiEvidenceRetriever`（10s 超时+异常降级空列表+启用位闸——禁用插件的来源静默）；MCP 走 `McpEvidenceRetriever` 新增的 ad-hoc ServerConfig 构造器 + `McpClientService.callTool(ServerConfig,...)` 新重载。`EvidenceRetrieverRegistry` 新增 registerExternal/unregisterExternal/clearExternal（外部来源独立 ConcurrentHashMap，内置表不动；rescan 整批清空重建）。
- conformance：`EvidenceProviderConformanceKit`（plugin-api 内零依赖执行器，返回空列表=通过）；示例 `examples/hello-evidence-plugin/`（SPI+conformance 全绿）。dev 免签直装**不收** evidenceSources（PluginDevService 校验直接报错）。
- 地雷：插件别实现内部接口 `service.ai.evidence.EvidenceRetriever`（不是契约）；`registerDeclaredMcpEvidenceSources` 在元数据阶段注册（不兼容插件跳过）、SPI 的随 JAR 加载注册——两条路都吃 registry 判空（直接 new PluginService 的测试不受影响）。
