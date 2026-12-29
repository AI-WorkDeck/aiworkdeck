# utility-tools / 搜索与标签

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）（节选）

**搜索**：`SearchPanel.vue`；后端 `controller/SearchController.java`（POST /api/projects/{id}/search）。
`ContentSearchService` 的全文抽取已改为复用 `DocumentTextService`（PDF 走 PDFBox3 原生
API），不再自建 `new Tika()` 解析 PDF——项目 classpath 锁 PDFBox 3.0.1，Tika 2.9.1 的
PDFParser 调 PDFBox2 已删除的 `PDDocument.load` 会抛 `NoSuchMethodError`（Error，能穿透
`catch(Exception)`），一个 PDF 曾经就能把整个搜索请求打挂；`AutoTaggingService` 的自动打标签
抽取同款同因，一并改掉了。逐文件循环的 catch 也收紧为 `catch(Throwable)` 做防御。
性能（v0.49.0 BUG-12）：抽取结果走 `ProjectFileTextCacheService`（`project_file_text_cache`，
键 fileId、失效判据物理 mtime+size，与 AI 读文件共用），未命中的文件在服务内一个共用的有界线程池
（2-4 线程）里并行抽取+匹配，结果按文件原顺序收集再按匹配数稳定排序。**写缓存判据必须与
`ProjectFileTextExtractor` 一致**：PDF 文字层 `PdfTextLayer.isUsable` 为假（扫描件残渣）不写，
否则 AI 读这份文件会拿残渣顶替 OCR。前端 `SearchPanel` 防抖 300ms，`performSearch` 先撤防抖、
再 `abort()` 上一次在途请求（`searchProjectContent(..., { signal })` → `request()` 的
`options.signal` → `uni.request` 的 `RequestTask.abort()`，以 `AbortError` 拒绝且不打「网络请求失败」
日志），`beforeUnmount` 收尾。守护：`ContentSearchServiceCacheTest`、
`frontend/tests/project-home/search-panel-debounce-abort.test.mjs`。
大项目搜索（dev-board#1468）：先发 `filenameOnly:true`，同步匹配文件名，不读正文、
不进入全文线程池，再发完整查询。两阶段都走同一项目权限和标签/格式过滤；
`ProjectFileAccessService.readFilterForProject` 只在本次请求解析一次项目权限/客户身份，
逐文件仍核对项目、删除状态、所有者和客户可见标记，不能跨请求缓存权限。
名字结果在全文等待、失败或停止等待时仍可打开，必须明确其尚非完整结果；新查询清空旧结果。
全文 HTTP 与插件 SDK 两层均为 300 秒，名字阶段 60 秒；输入法 composition 期间不启动查询，
停止等待还要清除输入防抖。HTTP abort 仅终止等待，当前同步后端扫描不保证立即中断。
正文解析失败不能吞掉已匹配的文件名。搜索插件版本与构建产物一起更新，保证随附安装器升级旧副本。
回归：`ContentSearchServiceAccessSnapshotTest`、`search-panel-progress.test.mjs`，另验实际打包插件桥。
标签筛选区曾默认折叠、按命中频次排序，作为历史数据膨胀的界面兜底：
`/api/files/{id}/upload` 同时是编辑器自动保存的落点，挂在 legacy 分支上的
`AutoTaggingService.autoTagFile` 因此每存一次盘就跑一次 LLM，每轮 5 个措辞不同的新词，
而 `getOrCreateSystemTag` 只按精确字符串去重（实测单个文件积到 338 个标签）。
生成侧的闸在 `AutoTaggingService`（已有系统标签就跳过），存量数据由
`service/maintenance/DuplicateAutoTagCleanup` 一次性修（`ApplicationReadyEvent` +
`maintenance.autoTagDedup.done` 标志）：**按文件保留最早 5 条自动标签关联、删掉后续重复批次，
自动标签不超过 5 个的文件一行不动**（健康安装零变化），再清掉零引用的自动标签；
手工标签一律不碰。改这段前先读它的 javadoc——那是一段会在每台存量机器上自动跑一次的删数据代码。
**标签检索（dev-board#1446）**：`TagFilter.vue` 为搜索与资源管理器共用的筛选控件，
默认展开，名称过滤框常驻，候选列表限高 144px 滚动，避免标签墙挤走结果；已选项在折叠时仍显示。
组内按「已选 → 命中文件数 → 名称」排序，零结果不移除项目里的其他候选标签。多选统一 AND，
界面明确显示「同时包含所选标签」。空关键词允许纯标签搜索，统计只显示文件数。
`pluginBusinessServices` 的 search/query 与组件均不再硬编码格式白名单；后端标签检索支持所有格式，
图片/音视频带关键词时只匹配文件名，显式 fileTypes 仍须生效，文件夹/已删除/无权限文件不进入结果。
`awd:files-changed` 刷新标签与当前查询；请求序号、取消、项目切换和卸载守卫保留。
搜索失败显示持续的重试提示并隐藏旧结果；标签加载失败保留已选条件。
回归：`ContentSearchServiceTagFilterTest`、`search-panel-tag-filter.test.mjs`、
`plugins/business-services.test.mjs`；`plugins/tag-filter-browser.mjs` 以构建后的 opaque iframe
和真实宿主服务桥配合合成 API 验证媒体筛选、键盘、打开结果、刷新及失败重试，不能替代正式客户端验收。
搜索插件清单同步升至 `1.0.1`；`PluginBundledInstaller` 仅在更高版本时替换宿主安装的旧包，
只更新 web 文件会使原 `1.0.0` 用户继续读旧界面。`PluginBundledInstallerTest` 使用实际随包清单和资源验证旧版更新。

**标签类型维度（2026-08-20，dev-board#63）**：`Tag.type` = `NORMAL`/`PARTY`（当事人）/
`ISSUE`（争议焦点），**可空且 null 视同 NORMAL**（存量行零迁移）——前端判断一律走
`utils/tagTypes.js` 的 `normalizeTagType()`，别手写 `tag.type === 'PARTY'`；后端白名单校验在
`TagService.validateType`，`updateTag` 收到 null type 是「不改型」不是清空（前端改型总是显式传值，
含改回 NORMAL）。同名唯一约束不分型：`TagService.getOrCreateTag` 撞同名不同型时**复用不改型**
（改型是用户在标签管理里的决定）。新建默认色按类型（PARTY `#B45309` / ISSUE `#9B1C31` /
NORMAL `#3B82F6`，`tagTypes.js` 与 TagService 两处同值）。分组展示在 TagSelector（可选列表三组）
与 TagFilter（当事人、争议焦点、其他标签三组，共用过滤与排序）。AI 工具 `service/ai/tools/TagTools.java`
三件：`tag_list`（描述里强制先查再打、防同义词膨胀）/ `tag_file`（`ToolFileGuard` 校验归属，
幂等）/ `tag_remove_from_file`（只解关联）；接线同步 `RealToolBeans` 与前端 `toolDisplayNames.js`。
`AutoTaggingService` 刻意不产类型标签（当事人/争点判定不适合挂在每次自动保存的便宜档链路上）。
测试：`TagServiceTest` / `TagToolsTest`。
