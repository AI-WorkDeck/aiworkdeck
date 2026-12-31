# eng-infra / Windows 安装器

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 发版链路（节选）

- **Windows 缺依赖验收准备顺序（dev-board#1762）**：`desktop/scripts/dependency-clean-windows/run.ps1` 必须在启动标准用户探针前完成 Node、LibreOffice MSI 下载及固定 SHA256、Authenticode 校验；真正安装仍在探针确认依赖缺失之后。探针保持同一生产对象存活及原有 25 分钟安装等待限制，不把网络下载或证书验证耗时算进恢复窗口。`stage-timings.log` 随失败证据保留下载、哈希、验签及安装边界的 UTC 和累计耗时；本地静态检查不代替真实 Windows 验收。

6.5. **win 安装器美术管线**（`desktop/scripts/render-installer-art.mjs`，安装器 UI 重设计新增）：`build/win/*.html`（美术源文件）→ headless Chrome 截图 → ImageMagick 转 24 位 BMP3 入库为 `brand/aiworkdeck/art/installer-sidebar.bmp`/`installer-header.bmp`。**sips 只能出 32 位 BMP，NSIS/MUI2 只认无 alpha 的经典 BMP，必须用 `magick`**——这是个地雷，脚本会校验 BM 头与色深不合格宁可失败也不入库。只有维护者改美术时手动跑一次，产物入库后 CI 与用户构建都不需要 Chrome/ImageMagick。
6.5.1. **一键安装 UI 位图管线**（`desktop/scripts/render-oneclick-art.mjs`，dev-board#339）：`build/win/oneclick-*.html` → Chrome（`--force-device-scale-factor`）→ 24 位 BMP3，zh/en × 100/125/150/200% 共 24 张/产品，**产物不入库**（gitignore `generated/`），构建现场渲染：桌面端由 desktop-build.yml 的「Render one-click installer art」步骤（缺了它 NSIS 编译 File 找不到位图直接失败）、插件端由 build-installers.mjs 调用。三个地雷：makensis 的相对 File 路径按**脚本所在目录**解析（所有 -D 路径给绝对路径）；直接调 makensis 必须 `-INPUTCHARSET UTF8`（脚本内含中文字符串）；BMP 尺寸校验必须是基准×倍率，错一像素热区全歪。视觉回归用 `.github/workflows/installer-ui-smoke.yml`（Windows runner 编译 `build/win/ui-harness.nsi` 测试壳真跑全流程，`desktop/scripts/installer-smoke.ps1` 按基准坐标点击热区逐阶段截图上传 artifact）——没有 Windows 真机时唯一的视觉验证手段。
   **本机 makensis 不能用来预检**（2026-09-01 实测，Darwin 27）：homebrew 的 v3.12 与
   electron-builder 缓存的 v3.04 两个 mac 构建都一样——非 ASCII 源码报 `Bad text encoding`，
   纯 ASCII 脚本走到写产物时 `std::bad_alloc` 崩。**未改动的 HEAD 文件同样复现**，不是谁改坏的，
   别在这上面查半天。改 NSIS 只能靠 installer-ui-smoke。**要出插件安装器 exe 走
   `.github/workflows/addin-installer.yml`**（workflow_dispatch，Windows runner 上跑
   `build-installers.mjs --skip-mac`，按 `desktop/package.json` 的版本号出国内/国际两份，
   分目录上传避免同名覆盖）——v0.31.0 发版实测：引擎修好了本机却出不了包，这条路是补上的。
   mac 那一半（swiftc + Developer ID 签名 + 公证）仍只能在维护者 Mac 上跑 `--skip-win`。
6.5.2. **磁盘空间闸**（dev-board#350）：引擎新增两个可选契约 `AWD_UI_REQUIRED_KB` /
   `AWD_UI_REQUIRED_EXTRA_KB`，只有设了前者才编译出闸（插件端装的是一份清单，不设）。
   桌面端在 `build/installer.nsh` 里直接把 **electron-builder 的 `-D APP_64_UNPACKED_SIZE`**
   接过来——那是打包时对 win-unpacked 整个目录实测的解包体积（KB），**不许手抄常量**，
   包体每次发版都在长；这个 define 是命令行 `-D` 传的，在生成脚本第一行就存在，和
   `$launchLink`/`StdUtils` 那批「晚于 include 才出现」的东西不是一回事。余量 512MB
   （ARM64 壳 260MB + 解压临时占用 + 不把盘塞到 0）。取不到可用空间时**一律放行**——
   闸设得过严会把装得下的用户挡在门外，比不设闸更糟。反向用例在 CI 里实跑：
   `ui-harness.nsi` 收 `-DREQUIRED_KB`，smoke 工作流多编一个所需空间约 858GB 的
   `harness-nospace.exe`，用 `installer-smoke.ps1 -ExpectBlocked` 断言「弹了提示框 +
   进程没退 + 窗口还是 760 宽的大卡片（开装了会缩成 360×132 的角落进度卡）」。
6.5.4. **NSIS 地雷：`Quit` 在 nsDialogs 回调里不生效**（dev-board#354，CI 实锤）：
   `nsDialogs::Show` 跑的是它自己的消息循环——`while (g_dialog.hwDialog) { GetMessage(...); ... }`，
   **不看 `GetMessage` 的返回值**，只看对话框句柄还在不在。而 NSIS 的 `Quit` 编译成
   `g_quit_flag++` + `PostQuitMessage(0)`，那条 `WM_QUIT` 被这个循环取走后直接丢弃，
   循环照转，安装器关不掉。所以**自定义页的任何 `${NSD_OnClick}` 回调里都不要用 `Quit`**，
   一律 `SendMessage $HWNDPARENT ${WM_COMMAND} <id> 0` 交回 NSIS 页面机
   （1 = 下一步，2 = 取消/退出），由页面机销毁对话框、Show 的循环才会退出。
   引擎里三处按钮都是这个写法。诊断配方（当时靠它一轮 CI 定案，值得复用）：
   同一行相邻热区点一下看 `IsIconic`，证明**点击落到了热区上**；再从外部 `PostMessage`
   一发 `WM_COMMAND`/`IDCANCEL`，证明**退出通道本身是通的**——两条对照一起把结论
   钉死在「关窗动作写错了」而不是「点击没命中」。用例：`installer-smoke.ps1 -CloseOnly`
   （smoke 工作流的「Drive zh harness close button」步骤），是这条路径唯一的覆盖。
6.5.5. **NSIS 地雷：`MUI_PAGE_CUSTOMFUNCTION_SHOW` 会被「路过的页」在编译期抢走**
   （dev-board#356，实机翻车、CI 全绿）：MUI2 的 `Pages.nsh` 里
   `MUI_PAGE_FUNCTION_CUSTOM` 展开成 `Call <fn>` **紧跟一句 `!undef`**——这个 define
   是「谁先展开谁吃掉」的一次性货。一键 UI 原先把安装页的 SHOW 回调
   （`AwdInstFilesShow`，负责把主窗收成 360×132 角落进度卡）挂在 `AWD_UI_PAGE_WELCOME`
   宏里，赌「紧随其后的就是 `MUI_PAGE_INSTFILES`」。ui-harness 里确实如此，
   **桌面端真产物不是**：electron-builder 的 `assistedInstaller.nsh` 页序是
   `customWelcomePage → [licensePage] → PAGE_INSTALL_MODE → [MUI_PAGE_DIRECTORY]
   → customPageAfterChangeDir → MUI_PAGE_INSTFILES`，中间那张「安装模式」页
   （`perMachine=false` 才有）先把 SHOW 吃掉；更阴的是它自己又被我们的
   `customInstallMode`（`$isForceCurrentInstall=1`）在 PRE 里 `Abort` 跳过，
   那句 `Call` 连跑都不会跑。两头都不响 = 安装页塌回 NSIS 原生向导
   （进度条贴顶、原生「上一步」飘在窗口中间、装完停在「已完成」不走完成卡）。
   现在的写法：引擎导出 `AWD_UI_INSTFILES_HOOK`（只 define）与
   `AWD_UI_PAGE_INSTFILES`（钩子 + 页的原子宏）。**自己掌握页序的调用方
   （ui-harness、Office 插件安装器）一律用原子宏**；桌面端页序在 electron-builder
   手里，钩子挂 `customPageAfterChangeDir`——那是唯一紧贴 INSTFILES 之前的钩子，
   **升级 electron-builder 要回头核一眼这个页序还成不成立**。
   回归护栏：`ui-harness.nsi` 的 `-DEB_PAGE_ORDER` 复刻那张「运行期被 Abort 跳过、
   编译期照吃 MUI 定义」的页，smoke 工作流多编一个 `harness-eborder.exe` 实跑；
   同时 `installer-smoke.ps1` 在「点完立即安装」后**真做断言**了（此前只截图：
   窗口宽度必须缩到小卡片、原生「上一步」按钮 IDC 3 必须不可见）——
   老坑之所以能瞒过八个月，就是因为那一步只截图不断言。
   **教训**：`ui-harness` 只覆盖引擎，不覆盖「引擎怎么被真产物接线」；
   凡是与 electron-builder 模板契约有关的改动，用例必须复刻它的页序。
6.5.6. **无边框卡片的拖动：nsDialogs 页靠 STN_CLICKED，instfiles 页只能靠真标题带**
   （dev-board#366）。用户反馈「进度卡不能拖、点不了、像卡死」，两个症状一个根：
   `AwdGuiInit` 把 `WS_CAPTION` 剥掉做无边框，系统从此不给任何可拖的区域，而进度卡的
   位图上本来就一个可点的东西都没有（mini-install 美术只有品牌行、状态行、进度轨道），
   于是「点不了」=「拖不了」。**消息泵不是嫌疑人**：Section 跑在 NSIS 自己开的
   `install_thread` 上（`Source/exehead/Ui.c` 的 `WM_NOTIFY_START` → `CreateThread`），
   UI 线程照常泵消息，1.7GB 解压期间进度条也是这么动起来的；红一轮的日志里
   `SendMessageTimeout(WM_NULL)` 在安装期间 3 秒内有应答，把这条钉死了。
   两条路各自的约束：
   - **欢迎卡/完成卡是 nsDialogs 页**，脚本能跑。背景位图加 `SS_NOTIFY`，static 控件的
     `STN_CLICKED` 是在 `WM_LBUTTONDOWN` 里发的（与 BUTTON 抬起才发 `BN_CLICKED` 不同，
     Wine `static.c` 与 Windows 同款），回调里鼠标还按着，`ReleaseCapture` +
     `SendMessage $HWNDPARENT WM_NCLBUTTONDOWN HTCAPTION 0` 就把这一按交给系统的模态
     拖动循环，抬起才回来。**z 序地雷（第二轮 CI 实锤）**：Win32 子窗口创建时插在
     z 序**最底**（Wine `win32u/window.c`：`insert_after = WS_CHILD ? HWND_BOTTOM : HWND_TOP`，
     注释原话「yes, even if the CBT hook was called with HWND_TOP」），也就是后建的在
     **下面**——引擎里原先那句「创建序在位图之后 = z 序在其上」是反的，此前没露馅只因
     没 `SS_NOTIFY` 的 static 对命中测试是 `HTTRANSPARENT`，点击穿过位图落到下面的热区。
     一加 `SS_NOTIFY` 位图变 `HTCLIENT`，拖动通了、随后「自定义安装」「立即安装」全哑
     （run 33576325194）。所以位图的 `SetWindowPos(HWND_BOTTOM)` 必须放在**所有控件建完
     之后、`nsDialogs::Show` 之前**，建完位图立刻压底是无效的（那时它本来就在底）。
   - **进度卡（instfiles 页）脚本一行都不能跑**：同一套执行引擎、同一个栈，UI 线程若在
     Section 执行期间再进 NSIS 代码就是两条线程并发踩 `$0`-`$9`；nsDialogs 在这一页也没有
     落脚点。所以 `AwdInstFilesShow` 把 `WS_CAPTION` 加回来当拖动带（不带 `WS_SYSMENU`，
     无图标无按钮），Win11 用 `DwmSetWindowAttribute` 35/36/34 把标题带、文字、边框染成
     卡片色（看起来只是卡片顶上多一条空白），Win10 显示系统标题带；外框尺寸用
     `AdjustWindowRectEx` 实算别手抄；`SetWindowPos` 必须带 `SWP_FRAMECHANGED`。
     进完成卡 `AwdFinishCreate` 再剥掉，先 `ClientToScreen` 记下客户区原点再换样式，
     卡片内容不跳。
   - 「自定义安装」展开改 `SWP_NOMOVE`：原先用初始化时记的坐标重定位，卡片能拖之后
     那就成了「一点自定义安装就弹回屏幕中央」。
   **否决过的路**：System 插件的回调是同线程协程（只在 `System::Call` 里等着的那次调用
   能收到），做不了 WndProc 子类化；往 RWX 内存写一段 x86 WndProc 能跑但等于在未签名
   安装器里放 shellcode；自编插件 DLL 要三条 workflow 各加编译步骤。
   回归护栏：`installer-smoke.ps1` 的 `DragAssert` 对三张卡各拖一次（真实鼠标
   `mouse_event` 按下、分步绝对移动、抬起，断言窗口矩形位移 ≥ 指针位移一半、进程活着）、
   `AssertResponsive` 在安装期间发 `WM_NULL`、展开自定义安装后断言左上角没动。
   三轮 CI 同一份测试脚本（f9af58b0 之后 `installer-smoke.ps1` 一字未动）：红
   https://github.com/zeweihan/aiworkdeck/actions/runs/33575900306（三张卡 `moved (0,0)`）、
   半红 https://github.com/zeweihan/aiworkdeck/actions/runs/33576325194（欢迎卡拖动
   `moved (100,40)` 但热区被位图挡住、进不了进度卡——就是上面的 z 序地雷）、
   绿 https://github.com/zeweihan/aiworkdeck/actions/runs/33576754273 。

6.5.7. **透明热区必须带 `WS_EX_TRANSPARENT`**（dev-board#706，回归点 PR#705/d0930497）：
   `_AwdHotspot` 建的 SS_NOTIFY 空 STATIC 只管命中、不画东西，而 6.5.6 那句把背景位图
   压到 z 序最底之后，位图的 `WS_CLIPSIBLINGS` 会把所有热区矩形从它的绘制区裁掉，
   热区自己是 NULL 刷什么都不擦 → 真机上「立即安装」/条款链接/自定义安装开关/窗口按钮/
   完成卡的「立即体验」与 ✕ 全是纯白方块（位图在热区之上时白块被盖住，所以压底才露馅）。
   `WS_EX_TRANSPARENT` 让热区不参与下方兄弟的 WS_CLIPSIBLINGS 裁剪、且延后到它们画完再画，
   位图就会把热区矩形也画上；对非 layered 子窗口不改变命中测试（nsDialogs 自己的
   `NSD_CreateLabel` 用的就是这个 exstyle）。护栏：`installer-smoke.ps1` 的 `AssertPainted`
   在 `01-welcome`/`05-done` 上逐热区验像素（绿块判白占比 < 10%、白底文字判非白像素数），
   PR#705 的 run 33576754273 截图拿来复算全红、上一次 run 33480261799 全绿。
   插件端没有「自定义安装」开关（不定义 `AWD_UI_DIR_CHOICE`，且窗口高度与桌面端一样是
   760x500，分不出来），smoke 工作流给 addin 那一步传 `-NoDirChoice` 跳过那一格。

### Windows 插件构建与 NSIS 首装门（dev-board#1354/#1355）

`vite.business-plugins.config.js` 必须统一 root、传入模块 ID 和生成的导入目标路径分隔符；Windows 路径不能直接与 POSIX 前缀比较。Desktop Build 的前端步骤明确用 Bash，`build:h5` 后校验非空 `dist/build/h5/index.html`，避免 PowerShell 将前一步失败掩盖为后续编辑器构建成功。随包插件的 Vue scope/chunk hash 受构建绝对路径影响，跨平台校验以源码、结构和运行行为为准。

`desktop/scripts/patch-nsis-known-folder.js` 在 postinstall 精确回移 electron-builder PR#9769，修复 24.13.3 首装路径查询后的固定长度越界读取；未知模板结构必须失败，不能跳过。来源见 `desktop/scripts/UPSTREAM.md`。打包后 Windows 跑 `test-nsis-known-folder.ps1`：旧读法在保护页负例中应以 0xC0000005 退出，实际修复块和真实 KnownFolder 查询应成功。随后仍执行真实安装→重装→卸载关联测试；失败保留安装器一天，并记录 SHA256 与 Windows Application 崩溃事件。首轮失败未取得 fault module/dump，不把相同退出码当成已证明同一根因。
6.5.8. **软件开着时装、卸载，以及 Windows 关机注销**（dev-board#3130）：后端被直接杀掉时本机 H2 库可能留下坏索引，
   所以两处都先请它正常关库。① `build/installer.nsh` 的 `customCheckAppRunning`：先弹 electron-builder 原有的
   「正在运行」提示（静默安装不弹），再用不带 `/F` 的 `taskkill` 发 `WM_CLOSE`，外壳按平常退出，对已装的旧版也有效；
   最多等 60 秒多一点，之后才落到 electron-builder 自带的 `_CHECK_APP_RUNNING`（它直接结束安装目录下所有进程）。
   定义了这个宏，模板就不再自带 `getProcessInfo.nsh` 与 `Var pid`，两行由 `installer.nsh` 补上；**升级 electron-builder
   要回头核 `allowOnlyOneInstallerInstance.nsh`**。② 关机注销不走 `before-quit`：`main.js` 监听主窗口的 `session-end`，
   由 `services/session-end.js` 堵住主线程最多 4.5 秒，等后端进程真正退出；处理函数一返回系统就会结束外壳，
   所以这里不能改成 promise。CI 用 `scripts/test-backend-clean-stop.ps1` 对真安装包各走一遍（注销是发消息模拟的）。
