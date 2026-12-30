# sidebar-shell / uni-h5 的元素与事件地雷

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 地雷：uni-h5 内置元素的默认版式（2026-11 设置页/插件版式排查）

- **`<button>` → `<uni-button>`，自带 `margin-left/right: auto` 且是块级**：在 flex 行里被挤到中间，
  在块容器里撑满整行。按钮类一律写 `margin: 0`（`.comp-btn` / `.btn-save` 已补）。
- **`<form>` → `<uni-form><span>…</span></uni-form>`**：写在 form 上的 flex/grid/gap 只作用到中间那层 span，
  子元素全挤在一起。`App.vue` 已全局 `uni-form > span { display: contents }`，不要删。
- **`<form @submit>` 在应用里不会提交（QA D1 第二轮）**：uni-button 只有 `form-type="submit"` 才触发表单提交
  （`type="submit"` 被忽略），uni-input 回车只发 `@confirm`，uni-form 的 submit 事件对象没有 `preventDefault`。
  表单里的按钮一律 `type="button"` + `@click` 直接调处理函数（输入框回车用 `@confirm`）。同理模板里的
  `<textarea>`/`<input>` 是 uni 组件，input 事件的值在 `detail.value`，读 `$event.target.value` 会丢字
  （消息中心输入框曾因此永远点不亮「发送」）；要原生元素就写 `<component :is="'textarea'">`。jsdom/Chrome
  单测里挂的是原生元素，派发 submit 照样全绿——守卫 `frontend/tests/design-system/uni-form-buttons.test.mjs`
  （CI 首个 job）静态拦这两类；真页面回归 `npm run test:message-center-e2e`（uni 编译产物 + 真实鼠标点击）。
- **模板里用了类名却没写样式不会报错**（团队看板 `scope-tab` 曾渲染成三行裸大字），
  `<text>` 不设字号会继承 16px。新组件交付前按 `sdk/plugin-sdk/UI-GUIDELINES.md` 第 8 条截图自检。
- `var(--awd-xxx)` 名字写错同样静默失效；`scripts/check-design-system.mjs` 只查 MIGRATED_FILES 里的文件。

## 地雷：uni-app H5 把 `<view>` 上的事件重建成普通对象，`button` 一类字段全丢

uni-h5 的 `createNativeEvent` 收到 `<view>`（以及别的内置元素）上的原生事件后，
**重新造一个普通对象**交给回调，只有 `{ type, timeStamp, target, currentTarget,
detail }` 加两个转发方法；随后按类型补字段，而补的分支只有四类——
`click` / `mouse` 开头（含 `contextmenu`）/ `touch` 系 / 键盘——**并且补的只是坐标**
（`normalizeMouseEvent` 抄 pageX/clientY 一类，`button` 谁都没抄）。

后果：`@auxclick`、`@mousedown` 这类靠 `e.button` 分左右中键的写法在 H5/桌面端**恒不成立**。
dev-board#97 的「中键关闭标签」就这么静默失效了一整轮：auxclick 确实派发到了标签上、
`onTabAuxClick` 确实被调用，但 `e.button === undefined`，`e.button !== 1` 恒真一路 return。

判定与修法（`fileOpenTabs.js` 的 `mouseButtonOf`）：键位从**当前正在派发的原生事件**
（`window.event`）上取，回调里带 `button` 时优先用回调的（原生事件没被包装的平台走那条）。
同理，凡是要读 `dataTransfer` / `clientX` / `key` 一类原生字段的 `<view>` 事件处理器，
先确认这一类在不在上面那四个补字段分支里；`tabDragSplit.js` 的 `onTabDragStart`
就是靠 `if (evt && evt.dataTransfer)` 兜住的（拖拽状态记在组件上，不依赖 dataTransfer）。

**wheel 是最狠的一个：`currentTarget` 被换成普通对象，`@wheel` 整条没救
（dev-board#543，2026-09-09）**。重建后的 `currentTarget` 是
`{ id, dataset, offsetTop, offsetLeft }`——不是 DOM，没有 `querySelectorAll`、
没有 `scrollWidth`；`wheel` 又不在那四个补字段分支里，连 `deltaX/deltaY` 都没有。
于是「从 currentTarget 找滚动容器」第一道守卫就 return，横滚彻底是死的。
真渲染对照实验：同一套算法用原生 `addEventListener` 挂到真实 DOM 上，同一次滚轮
`scrollLeft` 0 → 600；走模板 `@wheel` 时 0 → 0。
**所以横滚一律不写模板事件**，改成 **`frontend/src/utils/horizontalWheel.js` 的
`bindHorizontalWheel(el)`**（返回 unbind，按元素幂等——重复绑定返回同一个函数；
内部先 `wheelDeltaOf(evt)` 取位移，再找真正 overflow 的元素，**滚不动就不
`preventDefault`**；`{ passive: false }` 不能省，否则 Chromium 按 passive 处理，
横滚的同时页面还会纵向滚一下）。两个挂载点：`EditorToolbar` 的
`mounted → bindToolbarWheel`（`this.$el.querySelector('.etb-scroll')`）、
工作台的 `mounted → rebindTabsWheel`（`tabDragSplit.js`，
`bindHorizontalWheelAll(this.$el, '.tabs-scroll')`，**`splitMode` 的 watcher 里还要
再挂一次**——右侧那条标签栏是分屏开关新建出来的元素，老监听留在旧元素上），
两处都在 `beforeUnmount` 摘。位移本身仍在 `utils/wheelDelta.js` 的 `wheelDeltaOf`
（回调自带 delta 优先，否则回退 `window.event`；`|deltaX| > |deltaY|` 取 deltaX；
都没有返回 0）。`altKey` 同理——标签拖拽的修饰键判定在
`tabDragSplit.js` 的 `altKeyOf`，且**只能在 dragstart 那一下取**（dragover/drop
阶段连原生事件都没有），起手记进 `draggingTab.copy`，drop 时读那一份。
