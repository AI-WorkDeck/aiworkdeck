# sidebar-shell / 资源管理器：搜索、新建、右键、标签视图与快览

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 资源管理器内的搜索（dev-board#1471）

搜索入口在资源管理器标题栏、新建之前；`plugin-search` 仍是搜索态的面板 key，旧 `search` 别名和菜单调用继续走原路。`isExplorerPane` 将 files / plugin-search 统一为资源管理器标题与 rail 高亮，顶部按钮可返回文件目录。FileTree 继续用 v-show 保活，搜索期间不重建树；`syncFileTreeSelectionWithActiveTab` 在搜索态跳过隐藏树定位，打开结果不改变返回目录的位置。搜索本体仍为原 PluginPane + search 插件，启停、全文、标签、打开文件及取消请求契约不变；SearchPanel 挂载时聚焦输入框。

独立搜索图标在 `panelDocking.applyPanelDocks` 最后过滤，不能从 dynamicPlugins 删除，也不能只滤 base 数组（停靠 extras 会补回来）。搜索按钮遵循插件可用性；禁用/卸载仍按动态插件加载链回落 files。

回归：`frontend/tests/project-home/explorer-search.test.mjs`（真实模板/事件、菜单、停靠回补、旧 key、隐藏树定位），搜索业务与打包浏览器测试仍使用原入口。

## 新建空白文档与文件比对（dev-board#1102）

`LocalFileStorageService.createFromTemplate` 在配置模板不存在时使用 POI 生成有效的空白 DOCX，不能落成零字节文件，否则 Tika 全文读取与比对会失败；读取缺失文件仍抛错，不在读路径创建模板。回归 `BlankTemplateCompareRegressionTest` 覆盖有内容 A、空白 B 及真实缺失负例。

`onCompareDialogConfirm` 先保存本次两份文档已打开且待保存的 Office 实例，最后重查 dirty/saving；失败保留对话框重试，不保存无关文档。等待期间取消、换比较对象或切项目，不打开过期比对。回归 `compare-flush-before-diff.test.mjs`。差异数等待 Monaco `onDidUpdateDiff` 更新，不能只在 `nextTick` 读取尚未完成的结果（dev-board#1104）；关闭标签释放监听。

## 资源管理器新建菜单（dev-board#1444/#1445）

顶部新建由 `FileTree.openCreateMenu` 打开 `ExplorerCreateMenu.vue`：Word / PPT / Excel / Markdown（.md）/ 纯文本（.txt）/ 录音。空白处右键的新建文件带相同文件类型子菜单，文件夹直接建 `Untitled Folder`（同目录重名从 `Untitled Folder 2` 递增），不弹命名框；文件保留命名框与 Word 插件模板入口。MD/TXT 复用命名、落点与重名处理；LocalFileStorageService 为两者创建零字节文本，不能回落到 DOCX 模板（dev-board#1557）。工具栏使用选中项对应目录，空白右键使用当前浏览层级；打开菜单时捕获落点，回收站不提供新建。

新建文件夹成功后通过 `revealFile` 定位到新条目（dev-board#1469）；标签视图切回文件夹视图。定位成功同步 `activeFolderId`，后续新建文档落在当前选中的新目录。定位时既展开父目录，也补足目标和父目录所在的每目录 100 项渲染窗口，然后在当前 FileTree 实例内滚动，不能只刷新列表后提示成功。`loadFiles` 保留最新请求的 Promise，创建定位等待当前请求与下一帧标签选中态同步；旧请求被通知/聚焦刷新作废时不能提前定位或提示成功。创建或刷新期间切换项目，不选择旧项目的新条目。回归 `file-tree-created-folder-visible.test.mjs`；`created-folder-visible-ui.mjs` 用真实 Uni 工作台、合成 API 验证 148 个同级文件夹后的根目录/子目录创建、选中与可见滚动、继续在新目录创建文档，不代表用户客户端或真实落盘已验。

子菜单按实际尺寸贴近主项，靠右边缘时向左翻转、垂直限制在视口内；`utils/menuAim.js` 判断鼠标到子菜单近侧上下角的安全三角区，穿越其他行时暂不关闭，停留 350ms 或离开三角区后切换。这是 [safe polygon/menu aim](https://floating-ui.com/docs/useHover#safepolygon) 思路，没有固定“三角形比例”；按鼠标与实际菜单位置计算。支持键盘方向键、Enter、Escape 和焦点返回。浮层按每实例 holder 接入 `overlayState`，由工作台统一隐藏原生 BrowserView，关闭/卸载必须释放。

录音由 `explorerRecording.js` 接收可信宿主点击，打开 voice 插件录音 tab、检查原有转写告知并调用全局 recorder。沿用 `recording-focus` 排队消息，不引用已经移出工作台的旧面板 ref；插件自行发起的录音仍走原有确认。插件未启用引导现有详情页；已有录音只定位，启动中离页通过 signal 取消，真正开始后切面板不断录。用户首次麦克风授权仍由系统处理。

欢迎页快捷栏的“开始录音”同样走 `explorerRecording.onWelcomeStartRecording`（dev-board#1618）：无项目时先准备既有随手工作区，准备期间复用启动锁和离页取消；已有项目沿用当前写权限。左右欢迎标签均接线，文案复用 `meeting.startRecording`。

空白 PPTX/XLSX 在 `LocalFileStorageService.createFromTemplate` 按扩展名生成一张幻灯片／一个工作表，不能复用 Word 模板。`BlankOfficeTemplateTest` 实际重新解析文件。前端回归：`file-tree-new-file-naming`、`file-tree-create-target`、`menu-aim`、`meeting-recorder/explorer-recording`；`tests/project-home/explorer-create-ui.mjs` 用隔离浏览器和合成 HTTP 验实际工作台入口、三格式创建、目录编号、子菜单斜向路径和键盘操作，不代表正式客户端与真实麦克风权限已验。

## 页面路由（frontend/src/pages.json，全部 navigationStyle: custom）（节选）

**newproject 已 IDE 化（2026-07-31）**：桌面态三动作「打开文件夹/新建项目文件夹/打开文件」走 `window.checkbaDesktop.fs.showOpenDialog` + `POST /api/projects/open-local`（同一 localRoot 重复打开复用项目并幂等重扫导入，见 `LocalProjectService`）；浏览器降级为托管空白项目（BLANK）；成功后 reLaunch 进 overview，单文件过渡版带 `openFileId` 查询参数（`fileOpenTabs.js` 的 `openPendingLocalFile`）。项目类型选择表单已删除（`config/projectTypes.js` 仅剩 `getProjectTypeLabel` 供存量项目卡片显示）。FileTree 右键新增「在访达中显示」（`reveal-file` → overview `onRevealFile` → `/local-path` 端点 + `fs.showItemInFolder` IPC）。

**文件「发送…」（dev-board#382，2026-09-02）**：FileTree 右键（仅文件）`share-file` → overview `onShareFile` → 同一个 `/local-path` 端点 → `host.fs.shareFile(path)`（`fs:shareFile` IPC，`desktop/main/file-service.js` 的 `shareFile(platform, path, win)`）；菜单「文件 > 发送…」（`file.share` → `wb:shareFile` → `menuShareFile`）复用同一条。分平台：macOS `new ShareMenu({filePaths})` 弹系统分享面板（隔空投送/信息/邮件/微信/QQ/钉钉……都在里面，选微信后由微信自己弹对话选择器）；Windows 微信没有任何第三方接口也不是系统分享目标，退化为 PowerShell `Set-Clipboard -LiteralPath` 放剪贴板 + 按注册表拉起微信 + toast 提示 Ctrl+V；其他平台返回 `unsupported`。两个地雷：(1) 第三方分享扩展要用户在「系统设置 > 通用 > 登录项与扩展 > 共享」里勾选后才出现在面板里，未勾选时面板只有苹果自家项；(2) 被 WeChatTweak 之类 ad-hoc 重签过的微信，其 WeChatMacShare.appex 无法向 pluginkit 登记，面板里永远没有微信——排查用 `pluginkit -m -v -p com.apple.share-services`。测试 `desktop/tests/share-file.test.js`。

**文件右键「加入 AI 对话」（dev-board#794 K15，2026-09-22）**：FileTree 右键（文件与文件夹都给）`add-to-ai` → overview `onAddFileToAiContext` → **先 `await this.resolveChatInterface()`** → 既有的 `addDraggedFileToAiContext`。那一步 await 是必须的：AI 面板此刻可能根本没开（或右侧停在别的面板上），`$refs.chatInterface` 不在就等于「点了菜单什么都没发生」——拖拽那条路没有这个问题是因为用户正拖在面板上。文件夹的 10 文件上限判据已收进 `frontend/src/utils/aiContextFiles.js`（`countDescendantFiles` + `AI_CONTEXT_FOLDER_FILE_LIMIT`），overview 里那段手写递归删了；同一份判据还服务 AI 输入框的 `@` 引用与「+」对话框的「从项目选择」页签，见 ref/ai-chat/chat-ui-input.md。

**隐藏系统文件夹的单一名单**：`frontend/src/utils/fileTreeBuild.js` 的 `HIDDEN_SYSTEM_FOLDER_NAMES`（`.stagezone` / `__staging_area__`）。文件树只要不展示那个文件夹就够了（`groupByParent` 跳过它，子树自然到不了），但**凡是扁平清单都必须连子树一起剔**——`aiContextFiles.excludeSystemFolders` 干这件事，Cmd+P 快速打开与 AI 的两个「挑一份文件」入口都过它。不这么做的话暂存区里的文件会一条条列出来（真机实测：「从项目选择」页签第一行就是 `__staging_area__`）。

## PDF 路由（2026-10-10，dev-board#1178）

`isEditorOpenableFile` 必须在 `wpsFileId` 兼容兜底之前明确排除 PDF；FileTree 会为导入文件合成这个旧字段，不能据此把 PDF 送进 Writer。PDF 继续走 FilePreview 的 Chromium iframe，不改导出字节。回归 `project-home/pdf-editor-routing.test.mjs` 包括有/无旧ID及大写扩展名。

## 资源管理器右键转 PDF 与多选合并为 PDF（dev-board#1291，2026-10-15）

- 前端 `FileTree.vue` 与 `utils/fileTreePdfActions.js`：单选可转 PDF 文件（`doc/docx/ppt/pptx/xls/xlsx` 及图片）右键菜单显示「转为 PDF」；多选（含已有 `pdf`）2 个及以上文件时右键菜单显示「合并为 PDF」。
- 后端 `ProjectFileController`（`POST /api/projects/{projectId}/files/{fileId}/convert-pdf`、`POST /api/projects/{projectId}/files/batch/merge-pdf`）与 `ProjectFilePdfService`：Office 文档优先调本机 LibreOffice，不可用时走内置 POI + PDFBox 中文字体渲染兜底，在原目录生成同名（自动递增序号）PDF 并刷新文件树。回归：`ProjectFilePdfServiceTest`、`fileTreePdfActions.test.mjs`。
- 进度文字（dev-board#2485、#2486）：单个文件写「正在转为 PDF」，不写份数；合并写「正在合并 PDF：第 n / N 份」，N 是全部份数（已是 PDF 的也算，与结果文件名一致）。n 是真实进度：合并请求带随机 `progressId`，`ProjectFilePdfService` 每开始一份就在内存里记下序号，前端 `trackMergeProgress` 定时读 `GET …/files/batch/merge-pdf/progress`（按用户和项目隔离，合并结束即清）。
- 内置引擎转 PDF 的进度条 `.pdf-export-recovery` 在 `.editors-container` 里绝对定位、贴底居中，只占编辑区的宽度，**不占位**：出现、消失都不许改变编辑器高度，也不许盖住标签栏和 AI 面板。外壳 `.pdf-export-recovery-host` 是常驻的 live region，按钮必须是原生 `button`（uni 的 `<button>` 键盘到不了）。
- 合并 PDF 的进度提示全局只有一条，`FileTree._mergeRun` 挡住第二次合并；换项目、卸载时用 `stopMergeProgress()` 收起。

## 资源管理器右键：打印 / 移动到… / 压缩为 ZIP / 解压到此处（2026-11-10）

- 判定在 `frontend/src/utils/fileTreeExtraActions.js`：「打印…」单选、扩展名同可合并 PDF 集合（PDF/Office/图片）；「解压到此处」单选 zip/7z/rar 且非只读；「移动到…」「压缩为 ZIP」单选多选都给（文件夹连子孙勾着时只算文件夹，同 `contextTargetItems`）；回收站一律不给。
- 打印：`GET /api/projects/{p}/files/{id}/print-pdf`（只读权限、`@CloudMeteredDownload`、不落新文件，`ProjectFilePdfService.renderPrintablePdf`）→ `printPdfBlob` 把 Blob 放进隐藏 iframe 调 `contentWindow.print()`，走 Chromium 内置 PDF 引擎。
- 移动到…：复用批量选择的「选择文件夹」弹窗；对象存在 `contextActionIds`，`executeBatchAction` 优先用它、用完清空，`openBatchAction` 也会清，避免和勾选串味。
- 压缩：`POST /api/projects/{p}/files/batch/zip`（写权限）→ `ProjectFileService.compressToZip`，先写临时文件再流进存储，条目数/总量沿用解压护栏（5000 条、1GB）；同一 zip 内重名条目加「 (2)」。解压复用既有 `archive/extract`。
- 回归：`ProjectFileServiceArchiveTest`（compressToZip*）、`frontend/tests/project-home/file-tree-extra-menu.test.mjs`。
- 菜单版式：六个 `.context-menu-group`（AI/内容 → 编辑 → 事项与权限 → 输出与转换 → 位置与历史+其他 → 删除），分隔线只画在非空组之间（`:empty` 隐藏全被 v-if 掉的组，依赖 Vue 把空白文本节点压掉）；行高 32、4px 内边距、accent 悬停，同 `ExplorerCreateMenu`。打开后 `clampContextMenu` 把菜单挪回视口。
- 子菜单「识别文字（OCR）」「其他」悬停展开为侧边浮层（`ctxSub` + `.context-menu-flyout`，放不下翻到左侧），离开触发行走 `utils/menuAim.js` 的斜移宽限。「其他」里放「复制路径」（桌面、仅文件，走 `/local-path`）与「复制相对路径」（父链拼项目内路径）。刻意不做「下载」「用其他应用打开」（本地应用，访达里就有）。
- 现有测试按「`<view v-if=` 紧挨 `$t('key')`」在模板里找菜单项（BUG-73），菜单项保持模板逐行写法，不要改成数据驱动渲染。

## 文件标签浏览（dev-board#1446）

主资源管理器给 FileTree 传 `enable-tag-view`，显示下方标签分组；选择器等复用方默认关闭。
标签视图跨折叠目录列出已标记文件，显示原父目录，多选标签 AND，不改文件实际位置和文件夹展开状态。
资源管理器共用 `TagFilter.vue` 的 `sidebar` 形态（dev-board#1491）：取消顶部“文件夹／标签”切换，在文件列表下方显示可折叠的“标签”分组，圆点+名称；超过 8 项才出现名称过滤。点击标签进入跨目录筛选，清空/返回文件夹恢复目录，`showAllTaggedFiles` 单独处理“空 ids + 标签视图”的全部已标记文件。折叠保留所选条件，回收站和其他嵌入文件树不显示此入口；搜索沿用默认形态，契约见 ref/utility-tools/search-and-tags.md。
过滤改变时清空选择；后台刷新移除命中项时清除隐藏选择，并关闭含失效目标的右键菜单。
`fileOpenTabs.syncFileTreeSelectionWithActiveTab` 不能重新选中筛选外文件；批量操作取当前可见选择。
标签列表按一个根窗口分页，键盘跨第 100 项必须同步扩展根窗口，不再按文件原父目录计数。
右键加减标签同步 allFiles、当前列表与快照并发 `awd:files-changed`；项目标签管理关闭后重载文件及弹窗目标，
后续加减标签以最新文件数据为准，防止已删除标签被旧弹窗重新带回。项目切换/卸载丢弃迟到的标签加载。
回归 `file-tree-tag-filter` / `file-tab-focus`；`file-tag-filter-ui.mjs` 在真实 Uni H5 配合合成 API
验证右键变更、鼠标/键盘、220/260/420px 与双主题，尚非正式 Electron 安装包验收。

## Finder 式图片快览（dev-board#1359，2026-10-19）

图片单击只选中；已有普通图片预览标签时单击/上下键安全替换当前图片，不增加标签、不覆盖编辑文档。
空格打开 `QuickLookDialog`，上下键沿树的可见文件切换，空格/Esc关闭并恢复树焦点；双击打开正式标签。树的外框用 `@click.capture` 拿键盘，别改回冒泡：点中文档时行会把键盘交给编辑器，冒泡会再抢回来，打的字就丢了（dev-board#3089，见 `doc-editor.md`）。
其他文档原单击打开习惯保留。FileTree 新事件 `file-navigate` / `quick-look` / `file-open` 接至
`fileOpenTabs` 方法组；双击在真实DOM根委托，避免uni的事件包装。输入框、重命名、回收站和选择模式有守卫。
弹窗复用 FilePreview、独立 overlay holder，`quick-look-open` 只以 visibility 隐藏后台 pane-content 原生画布；
不能隐藏弹窗自己的预览。所有蒙层 no-drag；卸载按 holder 释放，不清其他弹窗的状态。
回归 `file-tree-keyboard` / `file-tab-focus`；`finder-preview-ui.mjs` 使用真实工作台
与合成API验证原生键鼠、首次单击不建标签、双击标签、上下联动、关闭焦点及overlay模块实际状态。
