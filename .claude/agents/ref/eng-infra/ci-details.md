# eng-infra / CI 细节：缓存、测试时序与跳过规则

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 持续契约检查

`TaskViewContractTest` 与 `ClientDerivedTextHttpTest.taskViewSchema` 在每次 PR 的既有后端测试中核对事项投影和序列化字段。
`frontend/tests/lowa-e2e/saved-text-preservation.mjs`、`docx-untouched-text.mjs`（没碰过的文字与修订，dev-board#3141）、`docx-read-keeps-content.mjs`（AI 读过再存，dev-board#3162）与 `docx-header-wrap.mjs`（页眉高图片不让存盘停住，dev-board#3164）在既有 LOWA job 中每次 PR 运行，较长的旧引擎套件仍按改动区域选择。
合成 Word（全部文字 story、长文与重复目标）、Excel、PPT 由真实引擎编辑保存，再用 Python 标准库独立读取 OOXML；无模型调用。
PPT 母版/版式仅对固定合成夹具保留精确已知结果（`fixtures/presentation-text-contract.mjs`），额外文字变化或故障修复都会失败，修复时必须移除对应预期。
该检查不代表 Office/WPS 原生宿主、桌面自动保存上传、输入法组合态、链接格式或嵌入对象字节已经验证。

## CI（.github/workflows/）（节选）

`runtime-compat.electron.cjs` 在 BrowserView 历史导航后先等订阅交付首张非空帧，随即结束订阅；只插入一次合成标记，两个 rAF 仅作调度准备，最后调用一次生产截图 API `capturePage`，严格核新标记和页面背景像素。首帧等待、标记调度和截图共用 10 秒总期限，不重置、不重试；到期后禁止继续发起截图或写入成功证据。失败保留回调、窗口状态及首末图，正式构建上传全部合成 JSON/PNG。`did-finish-load` / DOM / rAF 不等于画面已绘制，不得用固定等待、重试截图、强制前台或关闭 GPU/sandbox 代替像素断言。#1643 的0.75.3正式Mac、0.75.4正式Windows均出现只交付旧首帧而无后续标记帧；产品本身不使用持续视频订阅，截图正确性以单次实际捕获的新像素为准，不能据此宣称底层视频帧中断或原生遮挡根因已修复。

Mac 后台打包会实跑 `UserMcpStdioClientTest`。其进程树夹具的 child PID 只由父进程写完后原子发布；子进程不能再写同一路径，否则撤权可能打断截断后的写入。撤权前取得完整正数 PID，仍须核父子进程及读取线程退出（#1644）；不能重跑碰绿或删除进程退出断言代替修复测试握手。

原生编辑器批次测试（#1646）等待第三次实际 `check_revision_batch` 的调用信号后，再等待该 `session.queue` 任务收尾，仍精确核对 `[25,25,10]`、输入让行和旧模型不得发布。后续批次经 `setTimeout(0)` 才入队，当前 queue 的完成不代表后续批次已登记；禁止用固定15毫秒等待代替完成信号。第三批缺失仍须在2秒测试期限内失败，不延长休眠或改产品调度来让测试通过。

- **Maven cache and Central fallback (dev-board#1816)**: every Linux Maven job uses `.github/actions/maven-setup`. It restores the `maven-warm-*` cache read-only, installs `ci-settings.xml` as `~/.m2/settings.xml`, and sets one short retry. In those settings Central comes first and Google's Central mirror is the second repository for dependencies and plugins. `maven-cache-warm.yml` is the only writer. It builds everything from an empty `~/.m2` (plugin-api, the official plugins CI builds, backend `verify` with tests, the SBOM goal) on master pom changes and nightly, and saves only after a full success. Landmine: never put back `setup-java cache: maven` or an `actions/cache` save on `~/.m2` in another Linux job. Jobs that build only part of the project (`-DskipTests` packages, dependency-only jobs) save a partial cache, an exact key hit never re-saves it, and each run then fetches the missing plugins from Central, which answers 429 (2026-11-25). New Maven steps in CI must also be added to the warm job. `desktop-build.yml` (macOS/Windows) keeps its own per-OS cache and uses the setup with `restore: 'false'`. Pinned in `desktop/tests/workflow-release-gating.test.js`.

构建字体来源补充（2026-10-27）：NotoSansKhmer 的旧 jsDelivr/googlefonts 路径实际返回 403；`fetch-lowa-assets.js` 仅该字体改为规范仓 notofonts/noto-fonts 的固定提交 raw URL，仍执行原字体校验，不影响运行时离线加载。

外部 action 钉提交号（dev-board#3100）：`.github/` 下的外部 `uses:` 一律写 40 位提交号，后面用注释写版本（`# v4.4.0`）；`scripts/check-action-pins.mjs` 在 ci.yml 的 SPDX job 里守，写成 `@v4` 或提交号后没有版本注释都会红。提交号用 `git ls-remote --tags https://github.com/<owner>/<repo>` 取，带注释的标签取 `^{}` 那行。升级由 `.github/dependabot.yml` 每周合成一个 PR 提出，只管 GitHub Actions；npm、Maven、pip 不开版本更新，漏洞看 Dependabot 告警。Dependabot 会提大版本升级，合并前看改动说明；`prebuilt-backend.test.mjs` 等测试对 action 版本有断言，升级时一起改。

## 已知地雷（节选）

- **Windows 上 node:test 的 teardown 删「被本进程 HTTP 服务读流碰过的」临时目录，必须用异步
  `fs.promises.rm(dir, {recursive, force, maxRetries, retryDelay})`，不能用 rmSync**（PR#436，
  drawio-server.test.js 的 rmrf 帮手是范本）：读流 autoClose 的 fs.close 回调可能还排在事件
  循环里，rmSync 的 maxRetries 是同步忙等、会把事件循环连同那个 close 一起卡死，给多大预算
  都是 ENOTEMPTY 跑穿（run 32237671073 实测证伪过 rmSync 重试版）。纯文件读写的测试不受影响。
- **drawio-server 测试在 CI 按改动面跳过（PR#612）**：这组用例真起 HTTP 服务+真读写 Temp
  目录，Windows runner 的 Defender 会拿排他句柄锁临时文件 → teardown EPERM（hookFailed），
  外层重试只是把 8 秒的步骤拖成几分钟再挂，v0.26.0 首发 run 更锁死 110 分钟（force-cancel
  才解）。desktop-build.yml 的「Detect drawio changes」在 PR/push 区间未碰
  `desktop/main/drawio-server.js` / `desktop/tests/drawio-server.test.js` /
  `desktop/scripts/fetch-drawio-assets.js` 时注入 `SKIP_DRAWIO_TESTS=1`（测试文件顶层早退）；
  **tag 发版与 workflow_dispatch 永远全量**。Desktop unit tests 步骤有 `timeout-minutes: 15`
  兜底。改动这三份文件之一时，自查该 PR 的 Detect 步骤输出应为 FULL。
