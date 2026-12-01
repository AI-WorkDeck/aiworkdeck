---
name: team-vault
description: 团队知识库（vault）领域。任务涉及本机 Markdown vault（兼容 Obsidian）、/api/vault/*、wiki 链接/反向链接索引、vault 文件夹监听、vault 标签与「存入知识库」、后续的团队同步（A2）与 AI 检索（A3）时，先读本文档再动代码。
---

# 团队知识库（vault）领域地图

来源：dev-board#1895（用户 2026-12-01 决定：本机真实 Markdown 文件夹、兼容 Obsidian、后续经 AWD 云端团队同步）。A1 = 本机 vault（本文档）；A2 同步、A3 AI 检索不在 A1 内。

## 关键文件

| 层 | 文件 | 作用 |
|---|---|---|
| 后端 | `backend/.../service/vault/VaultService.java` | 位置解析、列表/读/写（期望版本）/新建/重命名（改写入链）/删除（进 `.trash/`）/搜索、索引与监听 |
| 后端 | `service/vault/VaultPaths.java` | **唯一**的路径入口：相对路径→磁盘路径，拒绝 `..`、绝对路径、反斜杠、任何 `.` 开头的段、路径上的符号链接；realpath 复核 |
| 后端 | `service/vault/VaultLinks.java` / `VaultLinkIndex.java` | Obsidian 语法解析（跳过代码与 front-matter）、链接解析、反向链接、未解析链接、重命名改写 |
| 后端 | `service/vault/VaultEventService.java` | SSE：`ready` / `vault_changed{paths}` / `vault_reset` / `ping` |
| 后端 | `service/vault/VaultDocumentConverter.java` | 「存入知识库」的文档→Markdown：docx 用 POI（标题/列表/表格/粗斜体），PDF 走 `PdfEditService.extractMarkdown`，其余走既有纯文本抽取 |
| 后端 | `controller/VaultController.java` | `/api/vault/*`，仅 `security.local-mode`；错误回 `{code:-1,error:<机器码>}` |
| 前端 | `components/vault/VaultWorkspace.vue` | 标签内容：树 + `PlainTextEditor`（`vault` 适配器）+ 反向链接栏 |
| 前端 | `utils/vaultLinks.js` | `[[` 补全、链接样式、Cmd/Ctrl+点击、markdown-it 的 wiki 链接/图片嵌入插件 |
| 前端 | `pages/project-overview/vaultTab.js` | 单例标签 `tabType:'vault'`、id `'vault'`；rail 键 `vault` 是启动器（`panelSwitching` 直接 `openVaultTab()`） |
| 前端 | `components/vault/VaultSaveDialog.vue` | 存入知识库（AI 回答 `message-action: save-vault`；文件树右键 `save-to-vault`） |
| 前端 | `components/settings/VaultLocationSetting.vue` | 设置里的位置（更改/恢复默认），仅桌面端 |

## 契约

- **位置**：`SystemSettingService` 键 `vault.path.<scope>`（空=默认）；`vault.scope` 缓存 `<scopeKey>\n<团队名>`。scope 为 `team:<id>` 或 `personal`，只在 `GET /api/vault/info?refresh=true` 经既有 `AccountService.fetchTeam()` 刷新，失败沿用缓存。默认 `${user.home}/AI WorkDeck Vault/<团队名|Personal>`——桌面端给后端 `-Duser.home=<AWD_HOME>`，隔离自动成立。
- **版本号** = 文件 mtime 毫秒。`PUT /note` 带 `expectedRevision`，不一致回 409 `conflict`（含当前 `revision`；文件已删时为 0），前端给「载入磁盘版本 / 保留我的修改」。
- **不碰 Obsidian 配置**：`.obsidian/`、`.trash/`、`.git/` 及任何 `.` 开头条目不列出、不读写、不触发事件；自身临时文件也以 `.` 开头。
- **文件名**：拒绝 `# ^ [ ] |`（会打断 Obsidian 链接）；自动命名（存入知识库）把它们换成空格，重名加「 1」「 2」。
- **链接解析**（对齐 Obsidian）：大小写不敏感；无扩展名补 `.md`；含 `/` 按路径后缀；多处同名依次取 根相对路径完全一致 → 与源同文件夹 → 层级最浅 → 字典序。生成链接用最短唯一形式。
- **监听**：`io.methvin` DirectoryWatcher + `FileHasher.LAST_MODIFIED_TIME`（不读穿 iCloud 占位文件，同 `LocalRootWatchService`），300 ms 防抖，按路径增量更新索引；OVERFLOW 全量重建。vault 首次被访问时才打开（不在启动时为没用过的人建文件夹）。
- 无出站请求；无 AI 工具（A3）；无同步（A2）。

## 已知地雷

- 本机在含空格的 worktree 路径里跑 `mvn test` 会挂（surefire fork）；拷到无空格目录跑，见 KB `awd-ci-and-pr-hygiene`。
- `<img src>` 嵌入直连 `/api/vault/raw`：单机模式 `getUserIdFromSession` 恒为本机用户，所以不需要会话头。服务器模式下该接口 404。
- rail 新增「团队知识库」会改变工作台截图：Marketing screenshots 基线需按 KB 更新。

## 验证

- 后端：`mvn -o -q test -Dtest='Vault*Test'`（路径安全、链接解析、重命名改写、冲突、`.trash`、监听实测、docx 转换）。
- 前端：`npm run test:vault`；`check:nav`、`check:nav:full`、`check:emits`、`check:locales`。
