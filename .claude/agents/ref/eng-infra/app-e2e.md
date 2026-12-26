# eng-infra / app-e2e 全应用测试

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 测试命令总表（节选）

  - **冷启动全配方（2026-08-19 实测走通）**：① 隔离后端起法必须 `cd backend/` 再起 jar——`ai.skills.dir: skills` 是相对 cwd 的，cwd 落在仓库根会把内置 skill 全丢掉（症状：`Skill 不存在: desensitize`）；② 全新 H2 与 user.home 保持默认未登录起点；dev-board#1027 后无首启解锁门，不播 trial 票据，不加 legacy-grace-until；主动 AI 入口应请求登录；③ 5174 可能被别的 worktree 的旧 dev 服务占着（症状：断言全打在旧代码上），自起专用端口并设 `APP_E2E_BASE`；④ `APP_E2E_JAR` 一律绝对路径（runner 在临时目录 spawn，相对路径必挂 J11）；⑤ **自起专用端口的 dev server 必须同时带 `VITE_API_BASE_URL` 指向同一个隔离后端**（`npx uni --port 5175` 若不带这个环境变量，编译进浏览器包的 `api.js` 在 `localhost`/`127.0.0.1` 场景会硬编码回退到 `http://localhost:9696`——跟 `APP_E2E_BASE`/`APP_E2E_BACKEND` 完全是两码事，后两个只管 Node 脚本自己的 fetch 与 `page.goto` 目标；漏了这一步的症状是浏览器控制台刷屏「网络请求失败…端口 9696」，J1-J10 因为多数步骤不硬依赖响应内容而看着照样绿，到 J11 云端协作因为真的要读写数据才开始大面积报错，很容易误判成回归）；⑥ 隔离后端要带 `SECURITY_BROWSER_PROXY_E2E_ALLOWED_HOSTS=127.0.0.1`，否则 SsrfGuard 拦回环、J6.7 浏览器面板四步整组 skip（不是回归，v0.39.0 同样如此）。**发版前看一眼 skip 清单有没有新面孔**：#809 把 AI 过程卡挪进默认收起的 TurnActivityPanel 后，J12「过程卡工具名不含中文」恒走 skip、发版门静默失效（dev-board#593 改为点开这一轮的活动面板再断言，只有面板报这一轮 0 条动作才 skip，其余一律判红）。dev-board#646 把过程卡挪回消息流后 TurnActivityPanel 整体删除，J12 改为等发送键退出停止态 → 展开这一轮助手消息上的每条 `.activity-summary` → 在 `.activity-details .process-card .tool-name` 上断言无 CJK，skip 判据同样只认「这一轮没有活动条 / 活动条里没有过程卡」。
  - **J13（资源包安装）另起隔离后端时，同一台隔离后端不能只改 `ai.packs.base-urls`/`ai.plugins.registry-public-key` 就完事**：`--ai.skills.dir` 也必须显式给绝对路径（指向 `backend/skills` 的一份拷贝，不要指向原路径，防意外写入污染仓库文件）——隔离后端的 cwd 不是 `backend/`，相对路径解析不到内置 skill；命令行覆盖用 Spring 的 `--ai.packs.base-urls[0]=` 这种下标写法实测可行（`-D` 系统属性同理），构建测试用 pack 源与签名密钥对的公用逻辑在 `frontend/tests/_lib/pack-stub.mjs`（`startPackStub()`）。UI 侧把浏览器指到隔离后端不需要另起一个 dev server，新开一个 `browser.newPage()` 并在 `evaluateOnNewDocument` 里注入 `window.checkbaDesktop.apiBaseUrl`（`host.js` 的 `getApiBaseUrl()` 对它的优先级高于 `VITE_API_BASE_URL`，与真实 Electron 壳换后端端口同一条注入路径）即可。
**app-e2e 离开页面前自动等流式结束（dev-board#826）**：run.mjs 给 `page.goto` / `page.reload` 套了一层 `quiesceAiStream`——`.stop-btn` 还在就先等（上限 120s，超时只记 note 不判红）再导航。所以 AI 轮进行中的导航「变慢」是刻意的，不是回归；发版门里「断流计数应为 0」的信号靠它才是开关而不是噪音。判据与 settleAiTurn 同源（`aiStreaming`），改停止键选择器要两处一起改。

**app-e2e 文件编号（dev-board#521）**：`createFile` 新建的测试文件允许 `wpsFileId=null`；J9/J10 的字节覆盖助手必须与 J4/真实编辑器一致，**只用数字 `id`** 调上传端点（dev-board#1035 起 `/api/files/{x}/...` 只认数字主键，前端与 e2e 不再传 `wpsFileId`）。强制要求 `wpsFileId` 会让合法落盘文件被判不存在，随后 MODIFY、分稿与协作步骤连锁失败。

## 已知地雷（节选）

- **app-e2e 的两类陈旧断言**（2026-08-18 扫出来的，各红过一轮）：
  ① **左栏 rail 的标题直接抄了 i18n 文案**，而文案会改——「EasyVoice」在 #389 改成「语音合成」，
  J6 那条 `[title="EasyVoice"]` 就一直等不到。改文案时记得回看 J6 那一行；标题的真源是
  `src/config/leftSidebarPlugins.js` 的 `label`（i18n 键 `config.sidebar.*`）。
  ② **界面上出现 ≠ 已经落库**：概览档案那步 `waitText` 一过就立刻读 `/profile` 接口，
  可 @blur 触发的 PUT 还在飞、ProfileHeader 又是乐观更新的，于是间歇性读到一条全 null 的记录。
  凡是"改了界面再回接口对账"的断言，都要轮询到后端认账为止，别赌那一拍。
  （这一类和 #403「不再赌时间」是同一个毛病，写新断言前先问一句：我等的是渲染还是持久化？）
