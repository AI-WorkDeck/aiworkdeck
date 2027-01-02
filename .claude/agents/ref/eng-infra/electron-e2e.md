# eng-infra / Electron 端到端测试与真机走查

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 已知地雷（节选）

**真机走查/门禁的三条环境地雷（2026-09-13，0.42.0 发版前实测）**：
① Electron 的 `app.getPath('home')` 在 macOS 上走 passwd 条目、**不认 `HOME` 环境变量**——隔离 HOME 起 dev 壳时，
`~/.aiworkdeck/logs/desktop.log` 这类按 home 派生的路径仍落在维护者真实目录；隔离只对后端（`-Duser.home`）有效。
现在一律用 `AWD_HOME`（见 eng-infra.md「隔离实例：AWD_HOME」），不要再拼 `CFFIXED_USER_HOME` / `JAVA_TOOL_OPTIONS` 那套。
② 模拟断网别只给 JVM `-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=1`：`SystemProxyRefresher` 每 60 秒把代理属性改回
机器真实系统代理（日志「检测到系统代理已变更 … 已就地更新」），之后请求真的出网、拿回 401 被分类成非网络错误，
看起来像「断网提示没生效」。要加 `--network.proxy.auto-refresh=false`。测试平时就不该出网：桌面壳的环境用 `localOnlyEnv()`（见 backend-tests.md「测试后端只连本机」）。
③ 主检出 `frontend/node_modules` 若是 `npm ci --ignore-scripts`/手工装的，uni-h5 的 scroll-view 空判补丁（6.5.3）没打上，
`dev:h5` 控制台常驻 `setting 'scrollTop'` + 未处理 rejection，app-e2e 末尾护栏判死；判据 `grep -c` 三个锚点是否已 guarded，
处置直接跑 `node frontend/scripts/patch-uni-h5-scrollview.mjs`。

**装好的应用开着，三套 Electron e2e 全起不来（2026-08-23 修）**：`main.js` 的
`requestSingleInstanceLock` 按 userData 目录判重，dev 实例与 `/Applications/AI WorkDeck.app`
默认同一个目录，第二个进程被 `app.quit()` 当场顶掉。现象极不好认——Electron 起来、
打了 `DevTools listening`、随即无声退出，套件只看见「CDP 端点未就绪」或连 ws 时
`ECONNREFUSED`。`tests/_lib/electron-cdp.mjs` 的 `spawnElectron` 现在给 dev 实例挑
自己的 `--user-data-dir`（按 CDP 端口取名），`waitForCdpWs` 收下子进程句柄、进程先退
就立刻报退出码。**新 profile 是空的**：`appLanguage` 对全新安装按 `navigator.language`
猜语言（Electron 常报 en-*），断言中文字面量的套件必须像 desktop-e2e 那样先写
`localStorage.awd_app_language='zh-CN'` 再整页 `goto`（只改 hash 是同文档导航，模块不重来）。

- **e2e 起 Electron 必须整棵进程树一起收，CDP 端口不能写死**（2026-08-17 定位）：
  `spawn('npx', ['electron', ...])` 之后 `elec.kill()` 只打得到 npx，真正的 Electron 是**孙子进程**，
  收不到信号会活下来继续占着 CDP 端口（实测跑完一轮之后它还在 LISTEN，端口不释放）。下一轮撞上它有两种死法：
  残留还应答 CDP → 你连上去驱动的是**上一轮那个窗口**；残留只占端口不应答 → 干等 60 秒报「CDP 端点未就绪」。
  正解三件套（desktop-e2e 已落）：① `detached: true` 起进程组 + `process.kill(-pid)` 整组收（并挂 `process.on('exit'/'SIGINT')`）；
  ② 每轮现挑一个空闲端口（`DESKTOP_E2E_CDP_PORT` 可覆盖），别写死 9333——维护者常年多开，并行会话必撞；
  ③ 连之前用 `lsof` 核一遍持端口的 pid 在不在自己那棵树里，不是就当场报死。
  这三件套 + 输入加固已收进 **`frontend/tests/_lib/electron-cdp.mjs`**，desktop / feedback / meeting
  三套共用（以前各抄一份，同一个坑要踩三次）。**app-e2e / lowa-e2e 不受影响**——它们用
  `puppeteer.launch()` 自己起无头 Chrome，进程由 puppeteer 管，也自带下面那三个开关。
- **"点了没反应"先分清是输入通道坏了还是界面坏了**：`page.mouse.click()` 之后在 `window` 捕获期录
  pointerdown/mousedown/mouseup/click，**一个都没有 = 输入通道的问题**，同坐标重试没有意义。
  这一档故障的特征很干净也很反直觉：**`mouseMoved` 照常送达，`mousePressed`/`mouseReleased`/`dispatchKeyEvent`
  被静默丢弃**，而渲染器一切正常（evaluate、布局度量、elementFromPoint、`$refs`、页面栈全对），且一旦坏了整轮不恢复。
  已逐条实测排除：窗口被遮挡/隐藏、别的 App 抢焦点、无边框标题栏的 app-region 拖拽带、页面栈堆两个工作台、
  坐标重排点空、OOPIF/webview 盖住、连错了别人的 Electron。
  **`visibilityState: hidden` 不是故障信号**——这台机器上窗口本来常年 hidden（被终端盖着），通过的轮次同样是 hidden，
  别再拿它当线索（上一版这条记错了，害人查了一轮窗口可见性）。
  主因就是上面那条进程泄漏：修掉之后失败率从 **6/36 掉到 1/61**；剩下的极少数还没定位到 Chromium 内部机制。
  desktop-e2e 的处置是**一次诚实的恢复**：整页重载让浏览器重建这一页的输入路径，然后仍旧用真实鼠标重点一次，
  恢复不了就报死并在错误里点明"是输入通道坏了不是界面问题"。
  **不要退回"页面内 `dispatchEvent` 伪造点击"兜底**（#390 曾这么干，已撤）——桌面端就这一条真实输入的覆盖，
  换成假的之后这一步就再也挡不住真的界面回归了。
  **根因已坐实（2026-08-18）**：是"这一页没被当成有焦点/活动窗口"。把加固摘掉重跑 120 轮，
  复现 3 轮、共 8 次判定，**每一次都是**：掉事件时 press=false → 开
  `Emulation.setFocusEmulationEnabled` → press=true。按下与按键跟焦点绑定、`mouseMoved` 不绑定，
  所以现象才是"移动送得到、点击和按键送不到"。
  解药两层，都在 `_lib/electron-cdp.mjs`：起 Electron 带
  `--disable-backgrounding-occluded-windows` / `--disable-renderer-backgrounding` /
  `--disable-background-timer-throttling`（`puppeteer.launch` 自带，手动 spawn 再 connect 就没有），
  连上页面后开 `hardenPageInput`（即焦点仿真），导航多的地方用 `reassertFocusEmulation` 再压一次
  （emulation 挂在 CDP 会话上，会话/导航都可能把它丢掉）。
  **同一批现场还证伪了「整页重载」这个解药**：重载三次按下通道仍然是死的，那一轮照红不误。
  所以恢复路径必须先补焦点仿真，重载只能算兜底的兜底——别再把重载当主力。

- **meeting-e2e 曾在 master 上整轮红（10/10），四个坑叠在一起**（2026-08-17 修复）：
  ① 用的还是"写 `checkba_last_project_id` → reload 直达工作台"的老配方，而 2026-08 起启动一律落
  项目列表页，于是第一步就卡死——改成 desktop-e2e 同款"轮询到真进工作台为止，在列表上就点卡片"；
  ② 拿「资源管理器」当工作台就绪判据，但**左栏面板是记住上次的**，上一轮把它切到「会议录音」之后
  下一轮永远等不到这四个字——改用 `.page-project-overview` 这种与面板无关的根节点；
  ③ rail 按钮是**开关**，面板已经开着时再点一下正好关上——改成"确保打开"而不是"点一下"；
  ④ **没钉死界面语言**，Electron 常带 `--lang=en-GB`，rail 会变成 "Meeting Recording"，
  中文选择器全失配（现象很像"skill 没启用"，极易误判）——补上 `awd_app_language=zh-CN`。
  ②③是同一类：**上一轮留下的状态破坏下一轮**，写这类断言前先问"上一轮跑完留下了什么"。

## 模型校验与准备阶段取消（2026-10-21，dev-board#1386）（节选）

正式安装验收的 renderer 诊断保留有界 warn/error 与 Error description。普通“业务错误”对象仅取第二参数的自有 `code`/`message` 标量数据属性，拒绝 getter、继承属性和对象强制转换；限制长度、移除 URL 查询串并记录捕获时间，不收集 `data`、`fullResponse` 或请求头。4011 走 API 的独立分支，不能把不明业务错误一律归为匿名账户提示；无法取值时明确记 unavailable，继续保留原业务断言与超时。
