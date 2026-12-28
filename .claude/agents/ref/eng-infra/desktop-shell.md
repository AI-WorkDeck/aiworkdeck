# eng-infra / 关于窗口、导航白名单与菜单名

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关于窗口与更新准备状态（dev-board#1401/#1402）

`app-menu.js` 的关于入口使用 `about-window.js` 独立本地窗口，原生 About 的固定 copyright 区无法容纳完整双语许可文案。新窗口正文可换行/滚动、版本仅显示一次；保留版权、AGPL、源码/许可证/商标链接与说明。无脚本、sandbox/contextIsolation 开启，只允许三个固定法律链接交给系统浏览器，重复打开复用窗口。浅色/深色从 `design/tokens/awd-palette.json` 生成 --awd-* 角色令牌快照，测试逐项对拍；更新色源须同步该快照。验证：`desktop/tests/about-window.test.js`，真实窗口用 Electron 运行 `desktop/tests/about-window.electron.js`（独立 profile，不启动产品后端）。

主体告示（dev-board#1748）：当前权利主体为北京公富；About 的版权/商标文案通过 `app-language.t()` 读取 `desktop/main/legal-notices.json`，与 `frontend/src/locales/*/admin.js` 对齐。仅更新产品署名，下面实际签名团队及验证仍沿用现有证书，须平台迁移完成后另改。

主窗口导航白名单（S26，`desktop/main/navigation-guard.js`）：主窗口带完整 preload 桥，顶层导航到外站时 preload 会在新页面再注入一次，所以 `will-navigate` / `will-redirect` 只放行应用页（打包态前端目录内的 file://、开发态 dev server 同源）；`checkba:` 交渲染层；http(s)/mailto 拦下后交 `shell.openExternal`（重定向不自动外开）；其余拦下。`setWindowOpenHandler` 一律 deny：http(s) 照旧发 `checkba:browser-open-new-tab` 给工作区浏览器标签，其余 scheme（含 about:blank）不再建继承 preload 的子窗口。`will-attach-webview` 只认 LOWA（zetaoffice preload + `persist:zetaoffice` + 本机 http）与人机验证（captcha preload + 默认分区 + https，本机联调允许 loopback http），并强制 nodeIntegration 关、contextIsolation/sandbox 开、去掉 allowpopups——新增 `<webview>` 形态要先在 `webviewKinds` 登记。主窗口显式 `sandbox: true`。渲染层 Markdown 链接带 target/rel，点击经 `utils/externalLink.js` 的 `handleRenderedLinkClick` 交系统浏览器。回归：`desktop/tests/navigation-guard.test.js`、`main-window-lifecycle.test.js`、`frontend/tests/markdown-table/mdLinks.test.mjs`、`frontend/tests/desktop-e2e/external-link-navigation.mjs`（真 Electron）。

完整更新字节与哈希校验后、`prepareInstaller` 返回前，`update-service.js` 必须广播 `preparing`，只有原生准备成功才 `ready`。准备过程分阶段（dev-board#1713，问题 92）：`full-update.js` 的 `prepare(file, version, onStage)` 依次报 `mount`（hdiutil 挂载）/ `package`（ditto 转 ZIP）/ `verify`（Squirrel 验签准备；Windows 只有这一段），`update-service` 写进 `progress.stage` 并再广播 `preparing`，前端 `shell.updatePreparing{Mount,Package,Verify}` 提示当前阶段与「通常需要几分钟」。前端顶部/设置均覆盖该阶段；主页面就绪不自动弹重启确认，用户点击沿用已有保存/退出守卫。缺平台安装包退回手动下载时也必须广播最终 idle/major-available 快照，不能停在 checking。

## 已知地雷（节选）

- **macOS 菜单栏左上角那个应用名只认 .app 包的 `CFBundleName`**，跟 `app.name`、跟菜单模板
  第一项的 label 都无关（实测 `app.setName('AI WorkDeck')` 之后菜单栏照旧写 Electron）。
  打包版由 electron-builder 按 `build.productName` 写好；dev 跑的是 node_modules 里的
  Electron.app，所以要靠 `scripts/brand-dev-electron.js` 就地改名（Electron 的 dist 包是
  linker-signed adhoc，`Info.plist=not bound`，改它不破坏签名）。**做官网/README 截图前
  务必确认这一步跑过**，否则截出来的图左上角是 Electron。
