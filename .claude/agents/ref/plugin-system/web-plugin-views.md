# plugin-system / 插件视图、标签与宿主入口

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 现有插件清单（节选）

**动态 JAR / Web 插件（dev-board#1531，2026-10-27）**：入口按 `contributes.views` 决定，不以安装或权限数量强制分配侧栏与标签。`views` 缺省/null 才保留旧版 rail + 简介导航 + `frontendEntry` / guide 工作区；显式 `[]` 无独立界面；sidebar-only 只开 panel；workspace-only 的 rail 按钮直接打开单例标签，不强制展开空 panel；两者都有则 rail 开 panel，插件按需用 SDK 1.8 `awd.ui.openWorkspace()` 打开自己的已声明工作区。旧宿主对新桥返回 `unknown_method`，源码支持与客户端发版分开记录。

- 工作区仍使用 `pluginWorkspaceTabs.js` 的 `openPluginTab(pluginId)`，身份跨左右窗格保持单例；只挂当前声明允许的工作区。显式空数组或 sidebar-only 不得因为保留 `frontendEntry` 被自动补出标签。
- 皮肤等轻量插件在主题切换等贡献点使用，保留插件中心预览/管理；`frontendEntry` 可以只是预览文件，不等于主界面。三款官方皮肤声明 `views: []`。
- SDK `ui.openWorkspace {}` 无参数，不加权限名，只能打开当前 iframe 自己的已声明 workspace；当前清单不可用、未声明工作区或作用域不允许时返回 `unavailable`。权限与视图声明各自校验，不能通过传其他插件 ID 或 URL 越界。
- **全局视图的项目上下文（本地分支 plugin-global-view-project，未发版）**：全局视图 `projectId` 仍为 null（lawfirm/im/services/ai 及日历、剪贴板等全局官方插件行为不变），另传 `openProjectId`（工作台打开的命名项目，暂存区不算）：只有 `files.*`、`ui.openFile`、`chat.addFile`、`files.prepareDrag`、`tools.invoke` 用它，成员权限照旧逐次校验。`ui.openWorkspace { projectId }` 先查 `/api/projects/my`，不在清单 `permission_denied`，否则 `leaveWorkbench` → `?id=&openPlugin=` 再开本插件标签（`pluginWorkspaceTabs.js` 的 `openPluginWorkspaceInProject` / `pendingPluginWorkspace`）。插件靠 `context.capabilities` 识别；**地雷**：插件自带的旧 SDK 副本的 `openWorkspace()` 不传参数，要用 `awd.call('ui.openWorkspace', { projectId })`。测试 `frontend/tests/plugin-sdk/global-view-project.test.mjs`、`workspace-opening.test.mjs`。
- 左右工作区分别按标签 `v-for/v-show` 保留实例，普通标签切换不丢输入；关闭、禁用、卸载、封禁、不兼容或视图不再提供工作区时清理。跨窗格移动可能重建，不承诺未持久化表单保活。插件禁止 Alt 双开。
- 标签只保存身份，实时 URL/permissions/devInstalled 从 `dynamicPlugins` 解析；快照恢复与插件清单加载两条完成路径都协调清理，清单失败不视为空列表。尚未核验时不挂 iframe。项目视图需要项目，全局视图可以在无项目态使用。
- 不再走 `openFile({fileType:'plugin'})`：文件类型闸不支持它。`fileKind` 把插件列入非文档，避免误入编辑器/AI 文档上下文。
- 新插件参照 `docs/PLUGIN_SPEC.md §8.1.1 / §17.2` 与 `backend/skills/plugin-dev/prompt.md`，按实际贡献点验证安装→启用→主要操作→禁用/卸载；轻量插件验证无多余入口，panel 验窄栏，工作区验单例、保活与关闭。不能只验安装接口。

## 宿主通用入口「审阅」（C1，dev-board#1873，0.92）

插件在**全局工作区视图**上声明 `"entryPoint": "reviews"`（目前唯一取值；校验三处同口径：`PluginManifestContractValidator.VIEW_ENTRY_POINTS`、`frontend/src/utils/pluginViews.js` 的 `VIEW_ENTRY_POINTS`、`scripts/plugin-dev.mjs` + `manifest.schema.json`），再经 `awd.call('ui.setEntry', { entry, visible, badge })` 报告是否适用与待处理数（`badge` 0–99 整数，类型不对 `invalid_params`；未声明入口 `permission_denied`；未连账户 `unavailable`）。
- 状态**只在本机**：`composables/useHostEntries.js` 按官网 accountId 存 uni storage（`awd.hostEntries.v1`，最多 20 个账户）；不上传任何服务器（待处理法律事项数不出本机，CEO 11-28）。切账户先清空 accountKey 再重读。
- 显示（`pages/project-overview/reviewsEntry.js`）：一个插件适用 → 徽标挂它自己的 rail 按钮 + 欢迎页一行；两个以上 → rail 末尾多一个 `host-reviews` 通用项，点开 `uni.showActionSheet` 选插件。插件名不改。
- SDK 便利方法没加：`awd-plugin-sdk.js` 有 10 份必须逐字相同的副本（含 6 个官方插件），改它要连带插件发版；下次 SDK 同步时再补 `awd.ui.setEntry`。
- 文案规则（owner）：只说「审阅」，不用 审定 / 定稿 / finalise。

## 已知地雷（节选）

- **Manifest icon fallback (dev-board#2134)**: plugins without an entry in `frontend/src/config/pluginIcons.js` show their own manifest `icon` in the rail, tabs and Marketplace. Backend `GET /api/plugin-web/{id}/__icon` (`PluginService.resolvePackageIcon`) serves only the file the manifest names: relative image path (png/jpg/webp/gif/svg), canonical path inside the plugin dir, at most 2 MB, CSP `default-src 'none'`, `private, max-age=300`; served for installed-but-disabled plugins too (Marketplace lists them). Registry `icon` is often an emoji, so only an installed copy's manifest path counts (`isPackageIconPath` / `resolvePluginIconUrl`). Render with `<image>`/`<img>` only, never inline SVG markup; on load error the rail clears `avatarUrl` and tabs/Marketplace use `markPluginIconBroken`, so the glyph (generic grid at worst) shows.
