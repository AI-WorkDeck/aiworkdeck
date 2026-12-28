# plugin-system / 宿主 SPI（plugin-api）

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 宿主 SPI（plugin-api，规范 v2.4，dev-board#109）

JAR 插件拿宿主能力的唯一契约：`com.checkba:plugin-api:1.1.0`（1.0.0 编译的插件照常加载，接口只增不改），源码 `backend/plugin-api/`
（**独立 Maven 工程**，不是 backend 的子模块；backend 以普通依赖引用）。方法表与鉴权/配额规则在
`docs/PLUGIN_SPEC.md` §11，这里只记落点与地雷。

- **先 install 再构建 backend**：`mvn -q -f backend/plugin-api/pom.xml install`。它不在任何远端仓库，
  新机器 / 新 worktree 上 `mvn` backend 报 `Could not resolve com.checkba:plugin-api` 就是漏了这步。
  CI（`ci.yml`）与桌面打包（`desktop-build.yml` 两个平台）都已加这一步。
- 宿主实现：`service/plugin/PluginHostFactory`（按插件 id 缓存 `PluginHost`、持有调用上下文 ThreadLocal、
  集中注入全部宿主服务）、`PluginHostImpl`（八个子接口的内部类）、`PluginHostQuota`（工具线程 60 次/分钟/插件，后台任务线程 1200 次——`PluginHostFactory.bindJob` 标记的 JobContext 期间）、
  `PluginJobService`（后台任务，每插件 2 线程池）+ `PluginJobController`（`/api/plugin-jobs`）+ 实体 `PluginJob`。
- 注入链：`PluginService.loadJar` 实例化后 `injectHostIfAware` → `HostAware.setHost(factory.forPlugin(id))`。
  `PluginService` 经 `ObjectProvider<PluginHostFactory>` 懒取（构造器注入会成启动死环）。
- 调用上下文：`ToolRegistry.execute` 在 `tool.fromPlugin()` 分支 `pluginHostFactory.bindCall(ctx)`，
  结束时还原进入前的绑定（嵌套调用）或 `clear()`（最外层），与 `ToolContextHolder` 同一处。字段注入 `required=false`——
  `new ToolRegistry(...)` 的测试与 EvalHarness 不受影响；后台任务体由 `Jobs.start` 的包装重新绑定快照。
- `ProjectFileService.ensureFolderPath(projectId, userId, segments)` 是「逐级确保文件夹」的单一出处：
  插件 `Files.createFolderPath`、`FileTools.move_file` 目标目录补建、会议录音目录三处都走它。
- 插件 `Files.write` 新建文件走 `ProjectFileService.createFileWithContent`：登记与正文一次写成，写失败整笔撤回，
  不留空登记与 0 字节文件（dev-board#2858）；别改回「先 createFile 再 save」。
- `Settings.projectStyleProfileJson` 当前是 H 的过渡实现（项目 `_模板/画像.json` > SystemSetting
  `dd.styleProfile.default` > classpath `house-default.json`）；单元 I 合并后改调 `StyleProfiles.resolveForProject`。
- **地雷**：`Docs.*` 依赖 `EditorBridgeService` 自己的 ThreadLocal 会话——后台任务线程上是空的，
  `PluginHostImpl` 按 `call().conversationId()` 临时绑定再还原，别绕开它直接调 bridge。
  `Llm.complete` 的温度 / maxTokens 由通道侧模型配置决定（`ChatModelFactory` 给的是预建实例），
  `LlmOptions` 里这两个字段目前是声明性的。
- `PluginJobService.finish` 先更新内存终态再持久化；测试断言终态落库必须等待 repository 保存回执，不能仅等 `status=done`（dev-board#1100）。
- 测试：`PluginJobServiceTest`、`PluginHostImplTest`、`ProjectFileServiceEnsureFolderPathTest`。
  示例：`examples/hello-plugin` 的 `helloListFiles`。

## 验证（节选）

- **`Evidence.linkAtQuote(projectId, docFileId, anchorQuote, targets)`（SPI 1.1.0 新增）**：插件按引文建链的唯一正路。宿主内部走 `EvidenceAnchorService`（查引文必须恰好命中一次 → set_selection → bookmark_selection（书签名 = linkKey）→ 内部超链接 → get_bookmark_context → 落库），与 AI 工具 `doc_link_evidence` **同一份实现**。插件**不要**自己用 `Docs.exec` 拼这套原语——书签名规则、超链接 scheme、章节路径口径都是契约，两份实现必然漂移。
