# plugin-system / 声明式贡献点：模板、画像、设置、皮肤

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 现有插件清单（节选）

**v2.9 生态路线 P4（dev-board#284，宿主 0.28 起）**：声明式长尾四贡献点（PLUGIN_SPEC §14）。要点：
- **落点**：`PluginContributionService`（模板清单/落地、画像选择与降级、设置校验与掩码、外观皮肤 `contributes.themes` 解析与选择、声明文件 canonical 逃逸闸）+ `PluginService.localize`（l10n %key%，表在 `pluginL10n`，rescan 重建）+ `StyleProfileResolver` 插档（可选注入，选中的插件画像在「项目画像」与「系统默认」之间）。
- **外观皮肤（dev-board#1480，PLUGIN_SPEC §14.6）**：`contributes.themes` 声明皮肤 JSON（`roles.light` / `roles.dark`、`fonts`、`effects`、`previewSwatches`），后端 `PluginContributionService` 归一化 `--awd-*` 键并以 `UNSAFE_CSS_VALUE` 过滤 CSS 注入，选择位存 `ui.theme.selected`（`GET /api/plugins/contributed/themes`、`POST /api/plugins/contributed/themes/select`）。前端 `utils/appTheme.js` 的 `setActiveSkin()` 将当前明暗模式对应的皮肤令牌与字体栈挂到 `document.documentElement` 并广播 `APP_THEME_EVENT`（Web 插件 iframe 经 `collectThemeTokens()` 自动同步）；`MarketDetailPane.vue` 与工作台顶部 `.theme-menu`（`themeSwitch.js`）均可一键切换。广场预览 iframe 仅 `allow-scripts`，明暗与令牌由宿主通过现有 `theme` 消息单向推送，禁止 `allow-same-origin` 或读取 parent.document；全局选择位写入沿用管理员闸。正式包 `extraResources` 必须包含皮肤 manifest/web/themes/l10n，既有内置插件也包含 l10n。首批随包内置 3 款官方皮肤插件（`PluginBundledInstaller.IDS`；该清单另含 search/voice/desensitize/litigation-visual/calendar/favorites/clipboard/insight/tabular-review，`desktop/tests/plugin-bundle-context.test.js` 钉住 IDS 与 desktop `extraResources` 的 manifest/web/l10n 一一对应）：`theme-inkwash-zen`（东方水墨 · 飞白禅圆）、`theme-anime-twilight`（日漫晨昏 · 逢魔之时）、`theme-aurora-glass`（深海极光 · 冰刃琉璃），三款皮肤通过显式 `contributes.views: []` 不占 rail 或工作区，主题菜单与插件中心预览继续可用。
- **模板**：`FileTree.handleCreateWord` 变成选择（空白永远第一项，actionsheet 只列前 5；老行为在 `createBlankWord`）；AI 工具 `ContributedTemplateTools`（list/create 两枚，已进 RealToolBeans 与 toolDisplayNames）。
- **设置**：值直存 `plugin.<id>.<key>`（与 SPI Settings 同命名空间，JAR 免转接）；写入只经广场详情页表单（`MarketDetailPane.loadContribution/doSaveSettings`，admin 同启停口径）；保存后 `uni.$emit('awd:plugin-settings-changed')` → PluginPane 只转发给设置所属插件的 `settings.changed` 事件；**secret 不进桥**（桥 settings.get 回 permission_denied），表单里掩码值原样未动 = 不回写。
- **地雷**：manifest `settings[].default` 是 Java 关键字，PluginSettingDecl 用 Hutool `@Alias("default")` 映射（`PluginContributionServiceTest.settingsRoundTrip` 钉着）；dev 直装仍要求 frontendEntry，纯声明插件走广场/手动安装。SDK `1.4.0`；示例 `examples/hello-declarative-plugin/`。

## HR 用工模板包下架（2026-09-15，dev-board#649）

`hr-template-pack` 已从三站注册表下架；`PluginService.isRetired` 在离线扫描与启用判定中拒绝该 ID，`PluginMarketService` 隐藏旧列表并拒绝直接安装。保留插件磁盘文件及用户已创建文书。其他通用插件机制不受影响。上线验证与回退备份位置见 `docs/dev-notes/hr-template-retirement.md`。

### 主题画廊分发与语言（dev-board#1527）

三主题 1.0.2 的 `web/index.html` 使用包内相对 SDK、gallery runtime 与生成的 20 语词典；`official-plugins/build-theme-plugins.sh` 从 canonical SDK 和各包 l10n 重建、打 ZIP，禁止引用不存在的 `/api/plugins/sdk/awd-plugin-sdk.js`。真实静态路由是 `/api/plugin-web/{id}/**`。宿主 0.72.1 的 MarketDetailPane/PluginPane 通过既有 theme 消息携带当前应用 language，监听 APP_LANGUAGE_EVENT 并卸载清理；PluginPane 初次 init.context.language 保持原契约。0.72.0 预览缺语言时明确以 en-US 回退，不能用 navigator 冒充应用偏好。iframe 保持 opaque origin，语言/主题消息只接受 parent。Node 渲染回归见 theme-gallery.test.mjs；浏览器脚本必须连接真实隔离后端，不能伪造 SDK 路由。浏览器受宿主禁用时只报告 HTTP/Node 验证，不称 UI 实测。
