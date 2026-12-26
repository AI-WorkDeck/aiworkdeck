# version-control / 版本对比与单文件历史

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 大项目提交收尾的增量暂存（dev-board#1653）（节选）

**纯文本版本内容提取（dev-board#2454）**：`VersionController.versionText` 对工作台 `PlainTextEditor` 支持的扩展名（txt/md/markdown/json/js/mjs/css/html/htm/yml/yaml，大小写不敏感）使用 Tika `TXTParser`，保留字符编码检测与原文本；其余格式继续自动检测，表格仍排除打印页眉页脚。不能对这些纯文本文件仅按文件头猜格式：普通 `P1 ` 开头会被识别为 PBM 图片并成功返回空文本，导致比较界面空白、0/0，添加文件名 metadata 也不能修复。凭据和 iframe worker 策略与此缺陷无关。`VersionFileTextTest` 覆盖误判前缀、编码、空文件、图片及 Word/Excel；`tests/journeys/version-comparison.mjs` 通过真实后端写两份内容、在工作台保存两版并点击历史比较，断言两份非空完整 Monaco 模型、可见变化与差异计数，已接入 Journeys。可选 `COMPARISON_CANVAS` 指向真实桌面比较服务用于 iframe 路径；该夹具不等于签名客户端验收。

## 关键文件地图（节选）

- `VersionCompareTab.vue` —— 第 2 期新增，「和上一版对比」的桌面 docx 展示宿主，**只读、绝无保存路径**：不订阅 `lo-relay` 的 `modified` 信号、不进保活池（`_libreRefs`/LRU 一概不注册）、`beforeUnmount` 只 `dispose executor` + 移除 `<webview>`。流程：并行下载新旧字节 + 启动引擎 → `load_document` 新版 → `compare_document` 一次性生成修订并自动切只读。
- `frontend/src/pages/project-overview/fileOpenTabs.js` 的 `onVersionCompareFile({path, sha, newRef, oldRef, name, oldLabel, newLabel})`：**两处来源共用同一个入口**——① `VersionNodeDetail` 的「和上一版对比」冒泡 `{path, sha}`，`newRef=sha`、`oldRef=sha+'^'`，标签走默认「上一版/这一版」；② 第 3 期新增，`AdoptConflictDialog` 的「对比」冒泡 `{path, newRef, oldRef, oldLabel, newLabel}`，两个 ref 已经是主线侧/稿侧的具体 sha，不需要再推导，「上一版/这一版」在这个场景里说不通（两边不是先后关系）改用调用方传入的标签。`桌面 + docx/doc` 走 `openVersionCompareTab`（`VersionCompareTab.vue`，LOWA 修订稿），其余走 `openVersionTextDiffTab`（`DocDiffViewer.vue` 的 `versionSpec` 模式，Monaco 红绿文本对比降级）。两个标签都是 `leftFiles`/`rightFiles` 里的普通标签页。**标签现在与左栏面板完全解耦，不需要再为新标签类型「放行」任何面板**（dev-board#394）：`project-overview.vue` 的 `isTabVisible()` 委托 `pages/project-overview/tabVisibility.js` 的 `isTabVisibleInPane`，规则只剩一条「只要标签存在就可见」。此前那里是一张按 `leftPaneKey` 放行的白名单（最初只放 `files`，每发现一个功能「点了没反应」就补一项），版本对比标签当年正是因为漏了 `version` 而被整块藏死（第 2 期终审 C1）——那张名单已经整个撤掉，函数保留只是为了把契约钉在一个可单测的纯函数上。
- `frontend/src/components/FileTree.vue` 右键菜单「这份文件的历史」（`@tap="$emit('file-history', contextMenu.targetItem); closeContextMenu()"`）→ `project-overview.vue` 的 `onFileHistory(file)`：设置 `versionFileFilter = {fileId, name}` 并把左栏切到 `version` 面板。右键菜单本身绑定的是原生 `@contextmenu.prevent`（不是 uni `@tap`），真实鼠标右键能直接触发（见下方「验证」一节的 e2e 配方）。

## 核心契约（节选）

**对比方向**：两处入口方向不同，不要混淆。① `VersionNodeDetail` 的「和上一版对比」：`fileOpenTabs.js` 的 `onVersionCompareFile({path, sha})` 里 `newRef = sha`（当前打开的这个版本，「这一版」）、`oldRef = sha + '^'`（它的直接父提交，「上一版」）——**永远是「点开的版本」对「它的上一版」**，不是「点开的版本」对「当前 HEAD」。② `AdoptConflictDialog` 的「对比」（采纳冲突场景）：方向是**主线 → 稿**，即 `oldRef = mainlineTip`（基线，标签「主线上的」）、`newRef = draftTip`（增量，标签「这一稿的」）——这里没有「先后版本」的概念，两边是平行分叉，选定「主线是基线、稿是在此之上的改动」这个方向纯粹是为了跟「用主线的/用这一稿的/两份都留」三选一的措辞顺序保持一致，早期实现一度把方向搞反过（见提交历史「翻转冲突对比弹窗方向」）。`VersionCompareTab.vue` 用 `newRef` 走 `load_document`、`oldRef` 走 `compare_document` 的 `baseBytes`；`DocDiffViewer.vue` 的降级分支同样按 `oldLabel`/`newLabel` 渲染工具栏副标题（见 `openVersionTextDiffTab`）。

**比较修订署名统一为「版本对比」**：`office_thread.js` 的 `compare_document` 在派发 `.uno:CompareDocuments` 前显式 `setRedlineAuthor('版本对比')`；不会泄漏成上一次操作者的真名，是因为 `execCommand()`（office_thread.js）**每次派发任何命令前都会先重设一次作者**（`p.__agent` 为真→AI WorkDeck，否则→人工用户名），`compare_document` 内部的显式设置是在这个通用重设之后再覆盖一次——两层保险，不依赖调用顺序。

## 已知地雷（节选）

12. **对比宿主（`VersionCompareTab.vue`）绝不能接自动保存/保活池**——它展示的是历史版本的字节，一旦被 autosave/保活复用逻辑当成普通编辑器实例对待，就会把「历史稿」当成「当前稿」的一次编辑写回真实文件路径，等于用旧版本覆盖当前工作——比 revert 的静默失败更糟（那是数据事故，不是体验问题）。所以它不订阅 `lo-relay` 的 `modified` 信号、不注册 `_libreRefs`/LRU，销毁即销毁，没有任何「保留实例下次复用」的优化空间，改这个组件时**不要**为了性能顺手把它接进 `librePool.js` 的保活体系。
13. **`compare_document` 每个引擎实例只能调一次**——命令末尾会派发 `.uno:CompareDocuments` 生成修订后再派发 `.uno:EditDoc` 切只读，而 `.uno:EditDoc` 是**开关（toggle）语义**，不是幂等的「设为只读」；同一个实例上第二次调用 `compare_document`（比如失败重试）会把已经切到只读的文档重新打回可编辑。失败重试的唯一正确做法是让宿主换一个新 `key` 整体重建 `VersionCompareTab` 实例（新引擎/新 webview），组件内部不做、也不应该做重试。
14. **单文件历史不能用 JGit 的 `addPath`**——那是 git 的默认历史简化，会把「相对第一父提交 TREESAME」的合并提交整条剪掉；而结束工作用的正是 NO_FF 合并、主线在工作期间不动时合并提交对工作分支这一父天然 TREESAME，结果是律师命名的工作段节点在单文件视图里**全部消失**，只剩自动存档。`logForPath()` 现在自己走全量 `log()`，逐条按「相对第一父提交的 diff」（根提交对空树）判断是否触及该 path——对合并节点来说这份 diff 正是这段工作对该文件的净变化。护栏 `ProjectRepoHistoryTest.logForPathKeepsNamedWorkSessionMergeNodes`（造真实 NO_FF 合并段，断言合并节点在过滤结果里）。
15. **`VersionCompareTab` 的 `<webview>` 宿主容器必须始终渲染**（状态卡片是 `position:absolute` 的覆盖层，`v-show="!ready"`）。曾经写成宿主 `v-show="ready"`：整个 boot 期间宿主是 `display:none`，Electron 的 `<webview>` 在隐藏子树里常常压根不 attach，`dom-ready` 永不到达，律师只能等到 150 秒超时。同一条经验在 `LibreOfficeEditor` 里已经是 overlay 模式，新写编辑器宿主直接照抄它。

## 比对时新版自身已带修订（台账 B12，2026-11-14）
- `VersionCompareTab` 走 `compare_document`（不是 `build_comparison_document`）：以前直接拿新版原样比，新版里原有的修订（如 AI 的 5→2）与比对修订叠在一起，律师看到「52050%」、共 5 处。
- 现在默认 `compare_document{acceptExisting:true}`：先在对比专用实例里接受新版原有修订再比（旧版一侧原生比较本就按最终文本读），返回 `acceptedExisting`；横幅说明「已按接受后的正文比对」，并可「显示原有修订」切回原样（每台实例只能比一次，切换即整台重建）。
- 回归：`frontend/tests/lowa-e2e/compare-accepted.mjs`（接受模式 2 处、只有「版本对比」署名；原样模式 5 处、含原 AI 修订）。
