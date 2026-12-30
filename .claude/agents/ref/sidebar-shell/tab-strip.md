# sidebar-shell / 标签栏与工具栏的滚动、拖拽与分屏

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## CSS 体系（节选）

- **编辑器标签（`.tab-item`）在 project-overview.scss 里只有一份定义了**。此前有两份：
  靠前那份是 VS Code 式贴合标签，被靠后那份整个覆盖成死代码，实际生效的是一排
  10px 全圆角 + 四面描边 + `min-width:100px` 的「筛选 chip」，与下方编辑器完全断开。
  死代码那 140 行已删（`.tab-icon` 与 close 的 hover/active 配色是其中唯一还活着的
  片段，已折进现存那份）。现在的形制：36px 满高、方角、无四面描边、右侧 1px 分隔线、
  激活态白底 + 2px mint 顶线、12px/500 文件名、× 悬停或激活才显形。
  **`.tab-item` 的高度写死 36px 不用 `height:100%`**：中间隔着 uni `scroll-view`
  的内层包裹元素，那条 100% 链断了标签会塌成 0 高。
- **标签支持鼠标中键关闭（2026-08-21，dev-board#97）**：`.tab-item` 上挂
  `@mousedown="onTabMouseDown"` + `@auxclick="onTabAuxClick"`（两个方法在
  `fileOpenTabs.js`，紧挨 `closeFile`），中键走的就是 `closeFile(file.id, pane)`——
  与点 × 同一条路径，脏改动落盘/BrowserView 销毁等闸门一个不少。mousedown 与 auxclick
  两处都对 `button===1` preventDefault（压掉 Linux/Windows 的中键自动滚动）。
  uni-h5 的 `<view>` 默认 inheritAttrs，原生 `auxclick` 直接落到 `<uni-view>` 上。
  标签没有「固定/不可关」概念，所以没有例外分支；要加固定标签时先在这里加判断。
  app-e2e J6.3 末尾用 `page.mouse.click(..., { button: 'middle' })` 关设置标签兼作覆盖。
- **标签栏与工具栏的悬浮细滑轨 `.awd-hairline-scroll`（2026-09-09，dev-board#543）**：
  定义在 **`App.vue` 的全局 `<style>`**（不是 scoped——uni `<scroll-view>` 真正
  overflow 的是内层 `div.uni-scroll-view`，组件的 scope id 只落在 `<uni-scroll-view>`
  根元素上），**4px** 轨、thumb 圆角、静止透明、容器 `:hover` 才用
  `--awd-border-strong` 显形。用在 `.etb-scroll`（EditorToolbar）与左右两条
  `.tabs-scroll`；`:show-scrollbar="false"` 与那几条 `display:none` 兜底一起删掉了
  （它们会让 uni 给内层元素挂 `.uni-scroll-view-scrollbar-hidden`，把细滑轨也灭掉）。
  **直接滚动容器（dev-board#1575）**：侧栏复用时发现，当前 Chrome 仅设置
  `:hover::-webkit-scrollbar-thumb` 可能不刷新直接滚动容器的滑块，而内层滚动结构正常。
  现由宿主设置 `--awd-scrollbar-thumb`（静止透明、hover 为边框色），伪元素读变量。
  回归 `hairline-scroll-ui.mjs` 对照直接/内层、横/纵向；不能将不显形先入为主归为截图局限。
  **标准属性 `scrollbar-width` 被关在 `@supports not selector(::-webkit-scrollbar)` 里**：
  Chromium 一看到它就整个忽略 `::-webkit-scrollbar` 那套，4px 会退化成 thin（约 8px），
  把按 4px 算好的两处偏移带歪。
  滑轨占的 4px 是从内容盒里扣的，两处各自的补偿不一样，**改这个数前先看这两条**：
  - `.etb-scroll` 是 `height: calc(100% - 8px)` + `margin-bottom: -4px`。按
    「行高 38 / 行内内容 26 / 滑轨 4」算：边框盒 = 26+4 = 30px（= `100% - 8px`），
    负外边距让外边距盒回到 26px，`align-items:center` 之后内容盒恰好 y6..32，与
    `.etb-right` 对齐，且**有没有滑轨都一样**（不定高的话两种情况会各偏，正是 #502
    那种错位）。三个数任何一个变了都要重算，别只改滑轨那一项。
  - `.tabs-scroll` 是 `height: calc(100% + 4px)` + `position: relative; **z-index: 2**`
    （`.tab-item` 是写死的 36px，内容盒少 4px 会被 uni 挂的 `overflow-y:hidden` 裁掉
    激活标签那块白底；多出的 4px 溢出到编辑区头上，`.editors-container` 与
    `.editor-pane` 都是 `position:relative` 且有背景色、排在更后面，**z-index 只到 1
    时下面 3px 会被盖掉**——真渲染对照实测：z2 时 hover 后 y79.0..82.5 全是
    `#C3BCA9`，改回 z1 只剩 y79.0..79.5 那 1px，其余是编辑器白底）。
  z-index 只给 `.tabs-scroll`，**不要给 `.etb-scroll` 或 `.etb-wrap`**——工具栏下拉是
  `position:fixed` 弹层，多一个层叠上下文就把它们框住了。
  **截图验证边界**：#543 的历史环境曾出现 CDP 截图拍不到滑轨、系统截图可见的
  对照。#1575 在 Chrome 156 中实测，Puppeteer 显式去掉默认 `--hide-scrollbars`
  后可拍到原生滑块；测试必须先确认没有隐藏滑轨，再联合截图、真实 hover 与滚动验证。
  若当前环境仍拍不到，可用系统区域截图做对照，不要直接断言所有 CDP 截图都不支持。
- **工具栏那一行里带边框的定高控件必须 `box-sizing: border-box`（dev-board#543）**：
  本仓没有全局 `* { box-sizing }`（uni 只给 `uni-page-wrapper/uni-page-body` 设了），
  `.etb-field` 与 `.etb-stepper` 写的是 `height: 26px` + `1px` 边框，边框盒因此是 28px，
  成了 `.etb-row` 里最高的一件，把整行撑到 28、26px 的按钮在里面一居中就比右侧
  `.etb-right` 低 1px（走查实测 leftTop 93 / rightTop 92；两个都加 border-box 之后
  940 / 1240 / 1640 三种窗口宽下差值都是 0）。往这一行加新控件时照此办理。
- **`.tab-item` 必须有 `flex-shrink: 0`（dev-board#543）**：没有它，标签一多是整行被
  压扁而不是溢出，滚动条永远不出现。`max-width` 同轮从 200px 收到 160px——它是
  **content-box**，不含左右 20px 内边距与 1px 右边框，实测渲染宽 181px，按「标签实际
  多宽」调的时候要连带算上那 21px。
- **活动标签滚入视野（dev-board#543）**：两条 `.tabs-scroll` 各有一个
  `:scroll-into-view="tabsScrollIntoView{Left,Right}"` + `scroll-with-animation`，
  锚点是每个 `.tab-item` 上的 `:id="tabDomId(pane, file.id)"`（`fileOpenTabs.js`
  的模块级纯函数，非法字符换下划线——uni 对这个 id 的形状有硬要求
  `/^[_a-zA-Z][-_a-zA-Z0-9:]*$/`，不合只 `console.error` 然后什么都不做）。
  驱动挂在 **`activeFileIdLeft/Right` 的 watcher** 上，不是 `activateTab` 里：
  `openFile`、`moveTabTo`、`closeFile` 的相邻接管、按模式恢复都是直接写
  `activeFileId*` 的，watcher 才是唯一入口。`ensureActiveTabVisible` 先把值清空再在
  `$nextTick` 里赋（同一个 id 再次激活时属性值不变，uni 那个 watch 不会重新触发），
  并且**本来就整条可见就不滚**（scroll-into-view 是对齐到容器最左，点一个眼前的标签
  也会把整条抽一下）。
  **`tabDomId` 刻意不 export**：`tab-middle-click-close` 一类测试用
  `new Function` 把整个 mixin 源码包起来跑，模块级 `export` 会让那个工厂语法出错。
- **标签跨窗格拖拽 = 移动，按住 Alt/Option 才是复制，可编辑文档除外（2026-09-09，dev-board#542；#987）**：
  `moveTabTo(fileId, fromPane, toPane, beforeFileId, opts = { copy: false })`。
  默认从源列表 splice 掉再插进目标（源侧若移走的是活动标签，按 `closeFile` 同一条
  `min(idx, len-1)` 规则让相邻的顶上，空了置 null）；`copy:true` 才 `{ ...source }`
  留下双开那一份（`.tab-dual-open` 样式与 `isOpenInOtherPane` 保持不变，`closeFile`
  里那条「另一侧还开着就不销毁 BrowserView」的判断照旧成立）。
  修饰键在 dragstart 记进 `draggingTab.copy` 并写进 dataTransfer payload。
  **跨窗格移动前必须先落盘**（`flushTabBeforePaneMove`，两个 drop 落点共用的
  `commitTabDrop` 调它）：移动会把源侧的编辑器实例卸掉，而
  `LibreOfficeEditor.beforeUnmount` 自己写着「export 需要活的 webview，从这里保存
  已经太晚」——落不下来就不搬，toast `editor.moveTabSaveFailed`。
  **可编辑文档不许双开（dev-board#987）**：`commitTabDrop` 经 `canDualOpenTab` 判，
  会各自整份写回的实例（`useLibreEditor` / `isPlainTextFile` / `isDrawioFile` /
  非只读的 `merge-review` 标签）Alt 拖拽一律降成移动
  （照样先落盘）并 toast `editor.dualOpenEditableBlocked`；只读类（pdf / 图片 / 浏览器等）
  照旧双开。理由：两侧各一个活实例，一侧落盘后另一侧仍是旧内容、再保存就整份覆盖；
  `reloadFromBackend` 无条件丢本地未保存态且不保留光标，不能充当同步。
  单测 `tests/project-home/tab-dual-open-editable.test.mjs`。
- **关闭分屏 = 右窗格标签并入左窗格末尾（v0.49.0 C9-02）**：`toggleSplitMode` 关分屏时
  先对右侧每个标签走 `flushTabBeforePaneMove`（落不下就不关分屏，toast
  `editor.closeSplitSaveFailed`），再把右侧标签追加进 `leftFiles`（左右双开同一份只留左侧那个）、
  清空 `rightFiles`/`activeFileIdRight`；焦点在右或左侧没有活动标签时，右侧活动标签接任左侧活动标签。
  **不许退回「只置 splitMode=false」**：右窗格是 v-if，留着的标签看不见却仍被
  `pickActiveContextTab` 当成 AI「当前文档」，资源管理器点它还会让 `openFile` 把分屏自己打开。
  单测 `frontend/tests/project-home/split-close-merge.test.mjs`。
  `closeFile` 关掉右侧最后一个标签后自动走 `toggleSplitMode` 退出分屏（教程问题 76，dev-board#1713）；
  左侧关空不退出。单测 `split-auto-exit-on-right-empty.test.mjs`。
- **工具栏下拉在布局变化时收起（v0.49.0 C9-01）**：`EditorToolbar` 的下拉是打开瞬间的
  `position:fixed` 快照；除 #999 的 mousedown/Esc/blur/横滚四路收口外，另挂 `window resize`
  → `closeMenus`。工作台布局变化（分屏开关、标签跨窗格、面板开合）经 `triggerWorkbenchResize`
  派发 window resize，真实窗口缩放本身也是 window resize，菜单加速键开分屏这类不经 mousedown
  的路径靠它收口。已知、可接受：`triggerWorkbenchResize` 250ms 后的补派发会把这 250ms 内刚打开的下拉关掉。
  单测在 `frontend/tests/project-home/editor-toolbar-overflow.test.mjs` 的 BUG-70 段。
- **标签按文件类型着色（2026-09-09，dev-board#504）**：Word 蓝 / PPT 橙 / Excel 绿 /
  PDF 红 / Markdown 灰 / 图片紫，六色令牌 `--awd-file-*` 在 App.vue 里浅深各一套
  （也进了 `appTheme.js` 的 `THEME_TOKEN_NAMES`）。fileType → kind key 的**唯一出处**
  是零依赖纯函数 `pages/project-overview/fileKind.js`（`fileKindKey` / `fileKindClass`），
  经 `fileOpenTabs.js` 的 `tabKindClass(file)` 落成模板上的 `kind-*` class，
  **左右两个窗格的 `:class` 都要带**（数组语法，`[tabKindClass(file), { active: … }]`）。
  样式只在 `.tab-item` 那一份里：每个 `kind-*` 只设一个局部变量 `--awd-tab-kind`，
  图标 `color` 与激活指示条 `&::before` 各消费一次，缺席时用 `var(…, 回落)` 落回
  原来的 inherit / `--awd-accent-text` / `--awd-mint`——所以**非文件标签（浏览器、
  设置、插件、版本对比…）与未收录的扩展名一个像素都不变**。着色只落在图标与那条
  2px 顶线上，**文件名保持墨色不染**（12px 彩字在浅色外壳上读着吃力）。
  加类型：`fileKind.js` 加映射 + App.vue 加两处令牌 + scss 加一行 `&.kind-x`，
  单测 `frontend/tests/tab-visibility/file-kind.test.mjs` 里那条「三处一一对上」的
  断言会拦下只改一头的改法（`npm run test:tab-visibility`）。
