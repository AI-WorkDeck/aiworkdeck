# sidebar-shell / 文件拖入、拖出与移动

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 地雷：uni-app H5 把 `<view>` 上的事件重建成普通对象，`button` 一类字段全丢（节选）

**drag 系事件是重灾区（dev-board#363，2026-09-02）**：`dragover/drop/dragleave` 的
`dataTransfer` / `relatedTarget` 在 `<view>` 上一律拿不到——文件树内部拖拽一直是靠
`document.__checkbaDraggedFile` 那个全局兜底在跑，`FileStagingArea.onDrop` 为 #74 加的
「第 3 分支读 `e.dataTransfer.files`」在真机上也是死的。统一修法在
`utils/fileTreeExternalDrop.js`：`nativeDataTransfer(e)`（回调自带优先，否则 `window.event`）
+ `isExternalFileDrag(dt)`（dragover 阶段 `files` 恒空，只能看 `types` 含 `'Files'`）+
`claimExternalDrop(native)`（同一原生事件在节点与容器各到一次，只认领一次）。
**Finder / 微信文件拖进资源管理器**就靠它：`FileTree.handleDrop` / `onRootDrop` 各加了 Case 0、
`.tree-content` 上新加容器级 `onTree*` 四个处理器（空白区落项目根、`externalDragActive`
点亮根投放区与容器描边），落点定了统一走 `importExternalDrop`。App.vue 那条「拖单个文件夹到
窗口 = 打开为项目」的 capture 段 drop 现在**对落点在 `.file-tree` 里的事件让路**——拖文件夹
进目录节点是导入进去。单测 `tests/project-home/file-tree-external-drop.test.mjs`
（`npm run test:project-home`）。

**落点定了之后只有一条路：import-local（dev-board#409 立，#513 收敛为唯一通道）**。
`importExternalDrop(dt, targetParentId)` 在 drop 同步阶段用 `captureDroppedFiles` 取 `dataTransfer.files`（为空则回退 `items.getAsFile()`）里的**顶层条目**
（每条可能是文件，也可能是目录），逐个由共享 helper 用 `host.fs.getPathForFile`（
Electron 的 webUtils）解析出本机绝对路径，交给
**`POST /api/projects/{id}/files/import-local`**（`{sourcePath, parentId}`，
`ProjectFileController.importLocal` → `ProjectFileService.importLocalFile`），
让后端把它**复制**进项目目录；**目录由后端递归建行、递归复制**，前端不再用
`webkitGetAsEntry` 展开目录。纯浏览器没有 `host.fs` 时提示 `fileTree.importDesktopOnly`（「拖入导入仅桌面端支持」）——工作台的 H5 部署
已于 2026-08-19 下线，资源管理器是桌面端专属。逐条循环 + 一次 `loadFiles()` 收尾的
`importDroppedLocalFiles(fileList, parentId)` 是**公开方法**，暂存区
（`stagingArea.js#onStagingDropFiles`）直接调它，不另起一套。
理由是老的 HTTP 上传路那两颗雷：① 微信/Finder 拖过来的 File 指向那一次拖拽的临时目录，
等 `createFile` 那一趟往返回来 blob 常常已经失效（Chromium `ERR_UPLOAD_FILE_CHANGED`，
xhr 只给一句 `Network Error`，后端看到 `ClientAbortException`），三次重试全挂；
② `createFile` 早就按模板物化出一份空白 docx 躺在用户目录里，那行还点得开，
编辑器把空白模板当正文加载、自动保存再写回磁盘——同名时是**静默的内容丢失**。
桌面端项目本来就是本机的一个文件夹，同机 copy 既没有这个窗口，也不必让 5GB 证据包
绕一圈 HTTP。import-local **只在 `security.local-mode=true` 开放**（它让调用方指名
服务器磁盘上的绝对路径，只有「服务器就是用户这台电脑」时才成立；同 open-local 那道闸的
理由），拒符号链接、同名仍是**报错**（不改名不覆盖），行由 `createFile` 建、
后置钩子（RAG 增量索引 + 自动打标签）与上传完成时同源。
**这条路径不插乐观行**——没有传输阶段，返回时字节已经在目录里，`loadFiles()` 一刷即最终形态。
后端测试 `ProjectFileServiceImportLocalTest` / `ProjectFileControllerImportLocalTest`。

**无路径 File 的兼容（dev-board#1182）**：树、暂存区和 AI 对话共用 `captureDroppedFiles`，在原生 drop 回调返回前提取 files/items，并立刻开始读取无路径 File 的字节（暂存区创建文件夹可能先 await）。真实本机路径仍直接 import-local。仅有非空可读字节时，桌面 `fs:stageDroppedFile` 写入独立临时目录，返回当前窗口所属的随机 token；import-local 成功或失败后均 `releaseDroppedFile(token)`，窗口销毁也清理。只收字节与单段文件名，不收读写路径；100 MB/批字节预算不限制原生路径的大文件。无路径的空壳、目录、不可读 File、仅 file URL 文本或仅 promise 声明均不创建项目行，明确提示先保存到本机文件夹再拖入，不能误说“仅桌面端支持”。**file URL 文本不是本机文件读取授权**，不得解析后直接交 import-local。当前合成来源/隔离 Electron 已验证 items-only、字节无路径和 Finder 等价的磁盘 File；未采集微信原生 payload，不宣称覆盖全部微信来源，未增加 NSFilePromiseReceiver 原生桥。回归：`file-tree-external-drop.test.mjs`、`drop-byte-import.test.mjs`、`chat-external-drop.test.mjs`、`staging-drop-external-files.test.mjs`、`desktop/tests/dropped-files.test.js`。

**拖进 AI 对话区是另一条路，别与文件树那条混用（dev-board#779 K6，2026-09-22）**：
落点是整块 `.side-panel-ai`（`handleAiDrop`），但**高亮画在输入框卡片上**——
ChatInterface 的 `.input-card.is-drop-target`，由新 prop `:drag-active="dragOverAiPanel"`
驱动；原来是整块面板描边，而输入框占位文案写的是「拖拽文件/文件夹至此」，提示与高亮
指两处。ChatInterface 里那两块 `isDragging` 的 `Drop files here` 浮层是**永不为真的死 UI**
（全文没有赋值点也没绑 drag 事件），连同 ref 一并删了，别照着它推断组件自己处理拖拽。
`handleAiDrop` 现在按四种来源依次判：
1. **编辑器标签页**（`this.draggingTab`，排在最前）——标签拖拽写的是 `application/json` +
   `draggingTab`，与下面三种文件树格式全对不上，原来一路落到 else 弹「未获取到拖拽数据」。
   按 fileId 在 `leftFiles/rightFiles` 里取那条 tab；**非文件标签静默忽略**（同 dev-board#220
   的口径），判据是 `activeTabContext.js` 的 `isContextEligibleTab`。
2. `application/x-checkba-file` / 3. `text/checkba-file-json` / 4. 全局兜底
   `document.__checkbaDraggedFile`——**全局这一条消费后必须立刻置 null**（`// Consume`，
   同 FileTree.vue / LibreOfficeEditor.vue 两处既有消费点）。不清的话下一次落空的 drop
   会捡到上一个文件，用户拖了别的东西却看见「已添加: 上一个文件」（实测复现过）。
5. **本机文件**（Finder / 资源管理器）：三种应用内格式都落空才轮到它，`dataTransfer` 走
   `utils/fileTreeExternalDrop.js` 的 `nativeDataTransfer(e)` 取（uni 重建 `<view>` 事件对象
   的老地雷）。**桌面壳同样走 `import-local`，无路径 File 走上述受限字节暂存；纯浏览器才保留 HTTP 上传**：对话区加材料的
   落点是「项目里多一份文件 + 挂进本轮上下文」，复用 ChatInterface 暴露的
   `uploadLocalFilesAndAddContext(fileList)`（内部与上传对话框共用 `uploadFilesAndAttach`：
   桌面 import-local + addFile；纯浏览器 createFile + uploadFileContent + addFile）。**落点固定项目根目录**——工作台没有「当前
   文件夹」这个概念（文件树的选中项跟着编辑器标签走，是一份文件不是一个目录），toast 里
   点名落点。目录条目在 `dataTransfer.files` 里是 0 字节空壳，照传会在项目里建出空文件，
   所以先用 `webkitGetAsEntry` 挡一道，请用户拖到左侧资源管理器（那条有整套递归导入）。
全都落空时不再说「未获取到拖拽数据」（用户看不懂、也不知道下一步），改
`workbench.dragUnsupported`。`handleAiDragOver` 也照 drop 的口径排掉 rail 排序 /
面板停靠的拖拽——高亮画在输入框上就是一句「松手即进上下文」的承诺，不能对不接收的拖拽亮。

**资源管理器的「上传」概念整体撤除（dev-board#513，2026-09-09）**：上传对话框（含文件夹
上传）、`btn-upload` 底栏按钮与面板头快捷键、分片/断点续传队列（`confirmUpload` /
`uploadSingleFile` / `processChunkedUpload` / `resumeUpload` / `saveUploadState` 一整套）、
行内进度条、左下角 `.upload-status-footer-fixed` 底栏（dev-board#462 那轮
`activeUploads` / `showInterruptedOnly` 计数加固随之一起删）、`upload_state_v2_project_<id>`
的落盘恢复、`upload-status` 轮询、以及 `fileTree.upload*` 那批文案全部删除；
`file-tree-upload-zombie.test.mjs` 一并删。文件树的文件夹选择器只剩批量移动/复制/剪切
一种用途（`folderSelectorMode` 随之消失）。**`/api/files/{id}/upload` 本身没动**——
它仍是编辑器保存正文的通道（LibreOfficeEditor 的 `uploadBytes`）。

## 资源管理器与暂存区文件向外拖拽（dev-board#1288）

`FileTree` 与 `FileStagingArea` 支持将文件直接拖到软件窗口外部（如微信聊天、Finder/资源管理器）。微信等外部桌面应用只认 OS 级文件拖拽（macOS `NSFilenamesPboardType` / Windows `CF_HDROP`），不认 Chromium HTML5 `dataTransfer`。

- 桌面主进程 `desktop/main/file-service.js` 注册 `fs:startDrag`（`ipcMain.on` + `ipcMain.handle`），校验路径为已存在的本地文件后调 `event.sender.startDrag({ files, icon })`（内置非空 32×32 PNG `nativeImage` 图标），preload 暴露 `host.fs.startDrag(path)`，用 `ipcRenderer.invoke` 返回实际启动结果（只表示已调用原生 API，不表示用户已经松手）。
- 前端 `utils/fileLocalDrag.js` 在行悬停/按下时通过 `prefetchLocalFilePath(file)` 调 `/files/{id}/local-path` 预取并缓存本地绝对路径（`file.localPath` 已有时直接复用），`dragstart` 同步解析路径并在写入应用内 `dataTransfer` 后调 `startExternalFileDrag`。
- `webContents.startDrag` 会向 `dataTransfer.types` 注入 `'Files'`、将 `effectAllowed` 锁为 `'copy'`，且拖到软件外松手时可能吞掉 DOM `dragend`：① `isExternalFileDrag(dt)` 在 `document.__checkbaDraggedFile` 存在时返回 `false`，避免应用内文件树把自己拖出的文件误判为外部上传；② 内部树移动/暂存区拖回/编辑器建链统一走 `compatibleDropEffect(dt, preferred)`，当 `effectAllowed === 'copy'` 时返回 `'copy'` 防止目标区拒绝落点；③ `installExternalDragCleanup` 监听窗口级 `mousemove (buttons === 0)` / `mousedown` / `dragend` / `drop`，兜底清理 `document.__checkbaDraggedFile` 与拖拽残留态。
- 回归：`desktop/tests/file-drag.test.js`、`frontend/tests/project-home/file-tree-external-drop.test.mjs`。


## 资源管理器基本键盘操作与多选外拖（dev-board#1306/#1307/#1308）

`FileTree.handleKeyDown` 只在当前树获得焦点且不在输入/对话框/菜单中处理按键。上下按 `displayFiles` 选择，不调用 `handleItemClick` 打开文件或改变复选框；左右展开/收起文件夹和进入子项/回到父项。超过每目录 100 项渲染窗口时先补 `revealCounts` 再滚动。Delete 与 Mac Backspace（含 Cmd+Delete）复用原删除确认和回收站逻辑；Enter 仅单选时重命名；重命名 Enter 提交原生输入值，Esc 取消，IME 组合期不提交。焦点用本实例 `$el`，不可全局找第一棵树；行 click 后补焦点以覆盖浏览器 mousedown 默认行为。uni-h5 Input 的 Enter keyup 会触发 confirm 并 blur，所以重命名显式 `confirm-hold`、忽略 keyup confirm，仅 keydown 提交，避免打开重命名的同一次 Enter 立即把输入框关闭。

外拖以 `externalDragItems` 取当前有效选区：起拖项在选区则传整组，否则只传起拖项。`fileLocalDrag` 整组解析/去重，不允许漏掉缺路径的一项后部分拖出。preload `fs.startDrag` 接受字符串或字符串数组，主进程校验所有路径后以 `webContents.startDrag({files,icon})` 交给系统。文件夹混选或路径不可用提示失败；不自动发送微信消息。

原生拖拽开始前登记清理，全部路径解析成功后，必须在同步 `dragstart` 内先对捕获的原生事件 `preventDefault()`，再调用 `fs.startDrag`；否则浏览器默认拖拽和系统拖拽同时启动，可能令宿主吞掉点击，清除 Vue 蒙层也不能修复（#1307 复测追修）。文件树与暂存区都传 `nativeEv`，保留全局文件身份供原生内部 drop 消费。非桌面、文件夹和路径解析失败不取消 HTML 拖拽；取消默认后原生启动失败则清理并提示，不能再宣称恢复了已经取消的 HTML 会话。两个组件均消费异步启动结果，成功回执不提前清理。

**左键已抬起就不开原生会话（dev-board#916）**：极小距离误拖时 dragstart 只需移动几像素，用户随即松手；startDrag 经一次 IPC 才到主进程，到那时左键已抬起，macOS 照样开会话、等一个永远不来的 mouseUp——拖拽徽标卡在光标上、吞掉所有点击，直到按 Esc。主进程 `file-service.trackPointerButtons` 在每个 webContents（`web-contents-created` + 启动时已有的）上听 `input-event` 的左键 mouseDown/mouseUp（鼠标事件先进主进程，IPC 到达时一定已见过那次抬起；Electron 45 实测会报），`startFileDrag` 与权限引导的 `startAppBundleDrag` 见「本次按下后已抬起」即回 `{ok:false, reason:'released'}` 不开会话；一次按键都没见过（未知）不拦。渲染层对 `released` 与 `unsupported` 一样不弹「拖出失败」，照常清理。回归 `desktop/tests/file-drag.test.js`、`tests/permissions-service.test.js`、`frontend/tests/project-home/external-drag-released.test.mjs`。

除 DOM dragend/drop 外，宿主回焦、松开鼠标/pointer、Esc 也撤销拖拽状态并发 `file-drag-end`，解除编辑器 `evidenceDropArmed` 透明层。暂存区即使全局身份已被消费者清空也必须广播结束；新拖拽替换旧清理器时将旧闭包标为完成，防止旧 IPC 迟到失败清掉新会话。不要在 blur 时立即清理，鼠标可能仍按住跨窗拖动；焦点监听只处理窗口本身，不能把内部控件 focus 当拖拽结束。

回归：`file-tree-keyboard.test.mjs`、`file-tree-external-drop.test.mjs`、`staging-drop-external-files.test.mjs`、桌面 `file-drag.test.js`。2026-10-19 隔离 Electron 30.5.1 原生鼠标对照：无取消默认时拖后宿主按钮不响应，取消默认后按钮响应；该最小窗口未完成真实文件接收，不能代表完整工作台/微信端到端通过。微信接收端与正式安装版本需要分别验收，不把原生 API 桩和浏览器合成环境称为真实微信投放。

## 多选移动与磁盘状态刷新（dev-board#1381/#1383）

`FileTree.handleDragStart` 固定完整选区；内部节点/根目录落点的多选使用 `batchMoveFiles`，文件夹及其选中子孙折叠为最上层，禁止整组移入选中文件夹或后代，同父条目不重复搬动。原地判定按文件 id，不能比较可能已被后台刷新重排的行下标。旧移动请求不得清除新拖拽的选区/状态（`dragSequence`）。

文件树刷新按请求序号只接收最新响应，刷新开始与完成均失效原生拖出路径缓存；`fileLocalDrag` 的预取回填/清理须核对 Promise 身份，避免旧路径在清除后被迟到响应重新写回。宿主 `not-found` 回执仅失效本次仍匹配的缓存路径。不能靠一分钟 TTL 等待恢复。

桌面文件树挂载时经 `services/api.subscribeLocalProjectFileChanges` 订阅本机项目 `/api/projects/{id}/files/changes`。`ready` 补读，`files_changed` 在 watcher 对账返回后重读，心跳不拉树；切项目/卸载清理旧订阅，旧项目事件不刷新当前树。后端只在 local-mode、项目有 localRoot、具备读取权限且非客户端成员时开放；长连接排除 OSIV，发送前再次校验权限。具体流契约见 version-control.md。

单文件同目录排序最终会走 `ProjectFileService.movePhysicalFile`，旧新路径相同时必须直接返回，保留排序元数据更新；否则“复制再删除”会删除自身。回归必须使用真实 `LocalFileStorageService` 与临时文件核对字节，存储 mock 无法发现该问题。

验证：`npm --prefix frontend run test:project-home`、`ProjectFileMovePhysicalTest`、`LocalRootWatchNotificationTest`、`LocalProjectFileChangeControllerTest`、`LocalProjectFileChangeOsivTest`。浏览器组件夹具不等于正式 Electron/Finder 原生拖放验收。
