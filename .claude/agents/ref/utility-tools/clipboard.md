# utility-tools / 剪贴板

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）（节选）

**剪贴板**：`ClipboardPanel.vue`；desktop 主进程 1 秒轮询：定时器与推送在 main.js `startClipboardWatcher`，单次 tick 的判定逻辑在 `desktop/main/clipboard-watch.js`（指纹去重与 main.js `emitClipboard` 共用，首 tick 只记指纹、图文混合优先图）、推送 `checkba:clipboard-copied`；后端 `controller/ClipboardController.java`（/api/clipboard：GET /、POST /text、POST /file、POST /file-local、GET /{id}/file、DELETE /{id}）。**复制文件走按路径存**（dev-board B14）：采集桥 FILE 分支只把本机路径 POST 给 `/file-local`（仅 local-mode，路径校验与 import-local 共用 `ProjectFileService.resolveLocalSourcePath`，单文件上限同 multipart 上限），服务端自己 copy 进 `clipboard/{userId}/{uuid}`；渲染进程不再经 `host.utils.readFile` 把整个文件读进内存。IMAGE 分支照旧解码上传。回归 `ClipboardLocalFileTest`、`tests/clipboard/fileByPath.test.mjs`。
  **重启后采集又停住（2026-09-07，dev-board#455）**：先区分「页面没订阅」与「主窗引用丢失」。
  实机 0.35 已有 IPC 订阅但本会话无事件，既有窗口截图接口却报 `window not ready`：
  macOS `activate` 可抢在异步启动链之前建窗，随后又建第二个；旧窗关闭回调无条件把
  `mainWindow` 清空，仍可操作的另一个窗口便收不到复制事件，原生失败弹窗也无处显示。
  `createMainWindow` 必须幂等、`closed` 必须校验自身身份，启动完成前的激活交给启动链建首窗。
  回归 `desktop/tests/main-window-lifecycle.test.js` 执行真实建窗/监听函数，覆盖首 tick 不回灌、
  复制目标、旧窗迟到关闭与 Dock 重开。不要把「没有新纪录」一律归咎于登录闸门。
  **采集链路的登录态红线（dev-board#455）**：**桌面免登（PR-A 去登录）后 `checkba_user`
  这个本地存储恒空，任何面板都不能拿它当登录态判据**。`getCurrentUser()` 只是
  `uni.getStorageSync('checkba_user')`，全前端只有登录页 `saveSession` 与设置页
  `setSessionUser` 写它，桌面 launch → unlock → 工作台一次都不写。采集桥
  `clipboardBridge.js` 的 `bindClipboardListener()` 开头曾是 `if (!user) return`，
  于是整座桥（桌面 IPC 订阅 + H5 copy/paste/keydown 三路兜底）在第一行就关掉，
  Cmd+C / pbcopy 一条都不入库；而后端在 local-mode 下无视 header 一律解析为本机用户
  （`AuthController`），GET / 照常返回存量，症状伪装成「最新条目停在某一天」。
  现在的闸是 `if (!isDesktopHost() && !getCurrentUser()) return`——浏览器态仍必须挡住，
  否则未登录时每次复制都打一次 4010。**同一条闸也意味着桌面端入库失败不能直弹 toast**：
  主进程是 1 秒轮询系统剪贴板、捕获的是机器级每一次复制，指向团队案件库服务器却没有
  有效凭证时 401 在 `status !== 200` 处就被 reject，照直弹就是每按一次 Cmd+C 弹一个
  toast——所以失败提示按 `window.__checkbaClipSaveFailNotified` 每会话只出一次。
  **删除失败提示走 `host.app.confirm` 原生弹窗**（同收藏面板：toast 在 DOM 层、被原生
  BrowserView 整个盖住），删除确认气泡也**不再 5 秒自动收起**——超时后用户点「确定」
  点到的是卡片本身的 `@tap="copy(it.text)"`，表现正是「卡片仍在、什么也没发生」。
  `ProjectFavoritesPanel.vue` / `VariablePanel.vue` / `userprofile/PersonalFavoritesPanel.vue`
  的同款气泡也已去掉自动收起（BUG-63，`tests/clipboard/deleteConfirmSiblings.test.mjs`）。
  **卡片本体的点击走 `onCardTap`**：确认气泡开着时点偏落到卡片上只收起气泡、不复制；
  已点「确定」、DELETE 与重拉未回的那张卡（`deletingId`）也不复制。
  **实时刷新（BUG-62）**：采集桥入库成功后 `uni.$emit('awd:clipboard-saved')`，面板订阅后
  `refreshSilently()`（不切加载态、失败不弹 toast）——不能只靠 `$refs.clipboardPanel`，
  抢到这次复制的可能是页面栈里另一个实例。**同文本去重在后端 `ClipboardService.saveText`**：
  最近 `DEDUP_WINDOW` 条里有同文本的 TEXT 记录就只把它的 `createdAt` 顶到现在，不新增、不删除。
  回归用例 `frontend/tests/clipboard/`（`npm run test:clipboard`）、`ClipboardDedupTest`。
  **免费额度（PR-C）**：未拥有 `clipboard.unlimited` 时 GET / 只返回「最近 20 条 且 3 天内」，两条同时生效取更严者。**实现是查询侧过滤，绝不删除记录**——超出的行留在库里，解锁后原样可见。GET / 返回体从裸数组改为 `{items, limited, hiddenCount, maxItems, retentionDays}`（`ClipboardListResult`），hiddenCount 只算「因额度看不见」的（= 总数 − min(3天内条数, 20)），不含被分页 limit 挡住的。常量在 `ClipboardService.FREE_MAX_ITEMS/FREE_RETENTION_DAYS`。**额度只在 local-mode（桌面单机版）执行**：`EntitlementService` 是按本机的（无 userId 维度），团队案件库服务器上权益恒为空集，照执行会把每个接入成员截到 20 条且永远无法解锁。

  **全部清空 / 暂停记录（dev-board#1713）**：剪贴板插件面板（`frontend/plugin-app/clipboard/Panel.vue`，改完 `node scripts/build-business-plugins.mjs clipboard` 并升 `official-plugins/clipboard/manifest.json` 版本）经宿主服务 `clipboard.clear` → `DELETE /api/clipboard`（`ClipboardService.deleteAll`，用户主动清空，连额度下看不见的一起删、文件对象一并删）、`clipboard.capture {paused?}` → 宿主动作 `clipboardCapture`（`clipboardBridge.js`）→ preload `clipboard.getPaused/setPaused` → IPC `checkba:clipboard-get-paused/set-paused`。暂停状态落 `~/.aiworkdeck/prefs.json` 的 `clipboardCapturePaused`，`startClipboardWatcher` 首次启动时读；**没存过选择 = 暂停**（dev-board#1979：系统级采集须用户点「开始记录」，按钮暂停时显示 `cpStartCapture`，`legal/PRIVACY.md` 有披露）；暂停时不起轮询、`emitClipboard`（应用内 copy/cut）也不推送。网页端没有系统级采集，`capture` 返回 `supported:false`，面板不显示开关与「会记录你在所有软件里复制的内容」说明。回归 `desktop/tests/clipboard-watch.test.js`、`frontend/tests/plugins/collections-services.test.mjs`、`ClipboardBlobCleanupTest`。

## 已知地雷（节选）

- 剪贴板去重靠指纹+window 级状态，改动监听逻辑先读 PR#148/#151 教训。
- **剪贴板轮询不许每 tick 整图解码（dev-board#869）**：`readImage()` 在 macOS 上是「TIFF 解码 → PNG 编码 → PNG 解码」整一趟
  （2010x1466 实测 71ms/次），图躺在剪贴板里时旧轮询让主进程空闲 CPU 常驻 7–11%。现在 macOS 由常驻
  `/usr/bin/osascript`（JXA，`clipboard-watch.js` 的 `startChangeCounter`）每 0.5 秒读 `NSPasteboard.changeCount`，
  序号没变就不读图；Windows/Linux 或 helper 退出时 `getChangeCount()` 为 null，走兜底：`availableFormats()` 与上一 tick 相同则整图
  每 `IMAGE_RECHECK_TICKS`（5）个 tick 才重读一次，格式集一变当 tick 重读——代价是「图换图且格式集不变」最多晚 5 秒被发现。
  helper 父进程没了会自己退；`stopClipboardWatcher` 负责杀它。回归 `desktop/tests/clipboard-watch.test.js`。
- **`checkba_user` 在桌面免登下恒空，不是登录态判据**：拿它当闸门会静默关掉整个功能，
  而后端在 local-mode 无视 header 一律解析本机用户，读接口照常有数据，症状伪装成
  「数据停在某一天」而不是「未登录」。剪贴板采集就这么断了半个月（dev-board#455），
  详见上面剪贴板段的「采集链路的登录态红线」。
