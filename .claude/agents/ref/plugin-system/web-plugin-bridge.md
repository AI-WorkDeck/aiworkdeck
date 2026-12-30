# plugin-system / 三方 Web 插件与桥协议

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

### 三方 Web 插件（规范 v2.5，docs/PLUGIN_SPEC.md §8）

`manifest.frontendEntry` 从「预留」激活。两种形态在 PluginPane 里**行为刻意不同**：

- **`web/` 相对路径** = Web 插件。后端 `GET /api/plugin-web/{id}/**` 静态服务 `plugins/<id>/web/`；PluginPane 给 iframe 加 `sandbox="allow-scripts allow-forms"`，与插件只走 postMessage 桥。
  `PluginWebController` 保留全局 CORS filter 已设置的来源，仅缺失时使用静态资源的既有 `*` 回退；叠加成 `null, *` 会让 opaque iframe 的 ES module/CSS 被浏览器拒绝。回归必须经过 filter + MVC，不能只直调 controller。
- **`http(s)://` 绝对 URL** = 旧形态。不发握手、不响应桥调用。判据是 URL 里有没有 `/api/plugin-web/`（`PluginPane.isWebPlugin`）。S26 起也带 sandbox：`allow-scripts allow-forms allow-same-origin allow-popups allow-modals allow-downloads`——保留外站自己的源（登录态/存储），只收走顶层导航（不带 sandbox 的外站 iframe 能把整个工作台导航走）。外站与应用页不同源，这里的 allow-same-origin 碰不到宿主；下一条禁令针对 Web 插件。

**绝不给 sandbox 加 `allow-same-origin`。** 同源的 iframe 能读 localStorage 里的 `X-Session-Id` 并打全部 `/api/*`，等于白送宿主权限。

桥协议（`PluginPane.vue` 宿主端 / `sdk/plugin-sdk/awd-plugin-sdk.js` 插件端 / 官网模板与宿主模拟器，**三处同一份契约**）：`init` 握手 → `call{seq,method,params}` → `result{seq,ok,result|error}`；双向来源校验（宿主认 `event.source === iframe.contentWindow`，插件认 `window.parent`），targetOrigin 只能 `'*'`（opaque origin）。v1 方法：`context.get` / `files.list` / `files.read` / `ui.toast` / `storage.get` / `storage.set`；错误码 `permission_denied` / `unknown_method` / `quota_exceeded` / `not_found`。

**v2.5 新增三方法**（`PluginPane.handleCall`，SDK 版本 `1.0.0`→`1.1.0`，老宿主对新方法一律回 `unknown_method`，插件要能降级）：`tools.invoke {name, args?}` -> `{output}`——经直调端点 `POST /api/plugins/{id}/tools/{tool}`（`PluginController.invokeTool`）调本插件自己的 JAR 工具，安全闸自上而下是登录会话 → 项目写权限（`ProjectMemberService.hasWritePermission`）→ 工具名必须是该插件 manifest `tools` 声明的 → 插件启用未封禁，再落到 `ToolRegistry.execute` 走 manifest permissions/宿主 SPI 配额/`ToolContext` 服务端定 projectId·userId 这套 AI 链路同款闸；`chat.send {prompt}`（≤4000 字）-> `{}`——把 prompt 当可见用户消息发进 AI 对话，与 PluginGuidePane quickActions 同一条 kickoff 路；`ui.openFile {path}` -> `{}`（需 `file_read`）——复用 `awd:open-evidence-target` 事件链把项目文件开到工作台中栏。新增错误码 `invalid_params` / `invoke_failed`。设计意图：Web 面板做结构化操作时直调自家工具绕过模型，但一步都不绕过安全闸。

**v2.6 主题通道**（dev-board#274，SDK `1.1.0`→`1.2.0`，照 VS Code 给 webview 注入 `--vscode-*` 的机制）：`init.context` 新增 `themeTokens`（当前主题全部 `--awd-*` 令牌值，名单=宿主 `utils/appTheme.js` 的 `THEME_TOKEN_NAMES`）；宿主切主题时 `PluginPane.pushTheme()` 推 `{awd:1, type:'theme', theme, tokens}`。SDK 收到即自动挂 `data-theme`/body class 并把令牌写成 iframe 内 CSS 变量——插件写 `var(--awd-surface, #fff)` 即可跟随主题（fallback 兼容老宿主）；脚本联动用 `awd.theme.get()/onChange(cb)`。双向兼容：老 SDK 忽略未知 type，老宿主下新 SDK 停在握手快照（无 themeTokens 则只挂 data-theme）。

**v2.7 生态路线 P0-P2（dev-board#280/281/282，宿主 0.27.4 起）**：设计定稿在 `docs/superpowers/specs/2026-08-29-plugin-p0/p1/p2` 三篇，总路线 `docs/PLUGIN_API_ROADMAP.md`。要点：
- **P0 治理**：manifest `minHostVersion`（`PluginService.computeIncompatibleReason`，不兼容 = `isEnabled` 返回 false——既有全部消费点免改自动生效；enable/市场安装/dev 直装三处明确拒绝；宿主版本来自 `telemetry.app-version`←`AWD_APP_VERSION`，dev 态 `"dev"` 跳过）；实验 API `x-` 前缀（`PluginPane.handleCall` 只对 `devInstalled` 放行，`.awd-dev` 标记经 PluginView 透传）；只加不改章程与四处同步纪律 = PLUGIN_SPEC §12。semver 比较用新建的 `com.checkba.util.Semver`（另两份包私有旧拷贝不动）。
- **P1 doc.\*+事件**：桥 `doc.exec`（白名单 `frontend/src/config/pluginDocActions.js` = `PluginHostImpl.DOC_ACTIONS` 同一份，`doc-actions-parity.test.mjs` 对拍；写入带 `__agent`）、`doc.active`；事件通道 `events.subscribe`/`type:'event'`（`PLUGIN_EVENTS` 表：files.changed 需 file_read/500ms、selection.changed 需 editor/300ms、project.switched；事件源 = `FileTree.loadFiles()` 发 `uni.$emit('awd:files-changed')`、`LibreOfficeEditor` selection 分支发 `awd:selection-changed`，PluginPane 按订阅转发，payload 刻意为空）。
- **P2 ai.request**：桥 → `POST /api/plugins/{id}/ai/complete`（`PluginController.aiComplete`，闸序同 invokeTool + `ai` 权限；**projectId 可选**：带了就查项目写权限（数字或数字串，乱填一律 403），全局视图不带则按用户记账、项目为空，dev-board#2069 + 16000 字符 + `PluginHostQuota.acquireAi` 10 次/分钟）→ `PlatformAiUserScope` 里调辅助模型 + `TokenUsageService` 记账（pluginId 只进日志）。manifest 权限值新增 `ai`（KNOWN_PERMISSIONS 与 PluginDevService.ALLOWED_PERMISSIONS 两处都加了）。
- SDK `1.3.0`；测试：`PluginServiceTest`（minHostVersion 五条+dev 标记）、`PluginControllerAiCompleteTest`、`PluginHostQuotaTest`、`events-channel.test.mjs`。

## 现有插件清单（节选）

**这是 manifest permissions 第一次成为真实边界**：缺 `file_read` 时 `files.*` 直接 `permission_denied`；`network` 决定 PluginWebController 下发的 CSP 是 `connect-src 'none'` 还是 `connect-src https:`。JAR 插件同 JVM 同权限，做不到这一点。

插件级 KV 存宿主 `localStorage` 的 `awd_plugin_kv_<pluginId>`，总量 64 KB、每设备各一份——大数据用 `docs.*`（见下一段）；`files.read` 文本上限 5 MB（超限截断且 `truncated:true`，不报错），扩展名不在可抽取文本白名单里的按二进制拒绝。

`manifest.packs: ["<packId>"]`（v2.3）：在线安装成功后 `PluginMarketService` 逐个 `NativePackService.installAsync`，**装不上不回滚插件只记 WARN**。

示例：`examples/hello-web-plugin/`；SDK 源头 `sdk/plugin-sdk/`（官网模板里那份是分发副本，必须逐字节一致）。
