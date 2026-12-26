# sidebar-shell / 应用内对话框 AwdDialog

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 应用内对话框（AwdDialog，dev-board#849）

`utils/dialog.js` 的 `showDialog`/`showSheet` 两个 Promise 入口 + 对 `uni.showModal`/
`uni.showActionSheet` 的全局接管，纯逻辑拆在同目录零依赖的 `dialogCore.js`（好让单测
`tests/dialog/awd-dialog.test.mjs` 用 node 直接 import）。

- **接管方式是 `uni.addInterceptor`，不是直接改写 `uni.showModal`——这是地雷**：发行构建
  默认开摇树（manifest 没关 `h5.optimization.treeShaking`），uni 的 vite 插件
  （`@dcloudio/uni-h5-vite/dist/plugins/inject.js`）会把源码里每一处 `uni.showModal`
  静态改写成 `import { showModal } from '@dcloudio/uni-h5'` 的直接引用，而 `window.uni`
  在发行包里只是个空对象（`plugins/pagesJson.js` 的 `registerGlobalCode`）——运行时去改
  `uni.showModal` 这个属性，开发服务器上看着生效，打出来的桌面包里一处都不生效。
  拦截器表是两条路径共用查询点：uni 的 `promisify` → `invokeApi` 每次调用都会查它，
  `invoke` 返回 `false` 即放弃原生弹窗（`uni-h5.es.js` 的 `queue()`）。所以现有 71 处
  调用点**一行不改**，开发与发行两种构建行为一致。装配入口 `installUniDialogBridge()`
  只在 `main.js` 调一次。
- **宿主挂 body，不写进 App.vue 模板**：uni-h5 的 `setupApp` 会把 `App` 组件的 `render`
  整个换成 `LayoutComponent`（`comp2.render = render`），App.vue 模板里写的任何元素都不会
  被渲染。所以 `AwdDialogHost.vue` 照 `utils/feedbackWidget.js` 的先例，由 `dialog.js` 的
  `ensureHost()` 在 `document.body` 下单独 `createApp` 挂载（容器 id `awd-dialog-host`），
  全应用一个实例；同一时刻只显示队首那一个，关掉后下一个接上（uni 原生是后一个直接覆盖
  前一个、前一个的回调永远不回）。
- **调用点零改动**：缺省按钮走 `common.confirm`/`common.cancel`（i18n），修的病灶是
  uni-h5 原生缺省给的是写死的英文 OK/Cancel；传空串也按缺省处理。`danger:true` 或
  `confirmColor` 命中 `dialogCore.js` 的 `DANGER_COLORS` 集合（几种历史写法 + `red`/
  `var(--awd-danger)`）映射危险态样式。
- **键位语义**（`resolveDialogKey`）：Esc → 取消（`showCancel:false` 也照样关，回包按
  取消）；Enter 且焦点在对话框内某个按钮上 → 按那个按钮（danger 打开时焦点在「取消」，
  回车因此是安全的取消而不是确认）；Enter 且焦点不在按钮上 → confirm（sheet 没有确认）；
  Tab/Shift+Tab → 组件内循环焦点；输入法组字中的回车不算（是上屏不是提交）。
- **新代码想直接用就不必经 uni.showModal**：`import { showDialog, showSheet } from
  '@/utils/dialog.js'`，两个 Promise 入口直接返回 `{confirm, cancel, content?}` /
  `{tapIndex}`。
- **全局字体令牌与 `<html lang>` 同步**（同一轮 dev-board#849 顺带修的）：App.vue 的
  `--awd-font-serif/-sans/-mono` 与 `uni.scss` 的 `$awd-font-serif/-sans/-mono` 逐字一致，
  `html, body { font-family: var(--awd-font-sans) }`——此前只有正文元素吃令牌，`uni.showModal`
  生成的 `<uni-modal>` 却直接掉到浏览器默认衬线字。`index.html` 的 `<html lang="zh-CN">`
  只是首帧写死值，运行时由 `utils/appLanguage.js` 的 `syncDocumentLang()` 跟应用语言走
  （浏览器按 `lang` 选 CJK 字形与断行规则，标成 en 时中文会落到日文/西文字形回退上）。
- **toast 仍是原生弹层，只改样式**：`App.vue` 挂的 `awd-uni-modal-zfix` style 现在只剩
  `uni-toast { z-index: 10001 !important; }`——`uni-modal` 那一半已经不需要了，
  `uni.showModal` 整个转发给 AwdDialog，`<uni-modal>` 不会再出现。
