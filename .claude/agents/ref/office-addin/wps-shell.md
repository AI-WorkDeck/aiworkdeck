# office-addin / WPS 加载项：壳、分发与通用规则

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 已知地雷（节选）

- **WPS 宿主判定用 `Application` 的标志性集合**（Presentations/Workbooks/Documents），
  与 `wps/js/ribbon.js` 的 `AwdHostTag()` 同源、也是官方 wpsjs 2.2.3 模板任务窗格的用法。
  `wps.WpsApplication()/EtApplication()/WppApplication()` **不是官方模板里的宿主判据**
  （三套脚手架各服务一个宿主，从不需要判），降为**自校验兜底**：返回的对象必须带该宿主的标志性集合才认。

## WPS 加载项（2026-08-28，dev-board#244）

同一套任务窗格 Vue 源码构建出的第二个宿主家族：WPS 文字/表格/演示（Windows/Linux 版 WPS；Mac 6.13+据WPS官方技术支持支持JS加载项，需本地配置注册，在线部署与具体API兼容性须按版本实测；本轮Mac尚未完成验收，见 `docs/dev-notes/verification/2026-10-28-ppt-addin-parity.md`）。后端零改动——officeHost 仍是 word/excel/powerpoint 三值、clientCapability 仍是 'office'、office_command 契约与回传路径完全一致。

### 关键文件

- `taskpane/lib/hostBridge.js` — **Vue 层唯一宿主入口**：按运行环境分发到 Office 面（wordDoc/officeExecutor）或 WPS 面（wpsDoc/wpsExecutor）。chatSession/ChatView 只许 import 这里，不许直连两个家族的实现文件。detectHost/readDocumentMeta 走「officeDetectHost 优先 + 全局对象兜底」的判定顺序（office.js 半初始化窗口期 + 既有测试钉着，别改成 hostFamily 一刀切）。
- `taskpane/lib/wpsDoc.js` — WPS 三宿主文档读取（契约同 wordDoc.js）。表格读取必须 Value2 批量（跨进程桥约 0.2ms/调用，逐格会拖死任务窗格）。
- `taskpane/lib/wpsExecutor.js` + `wpsWordHandlers.js` / `wpsEtHandlers.js` / `wpsWppHandlers.js` — office_command 的 WPS 执行器（分发器 + 三张宿主 HANDLERS 表）。**命令名与参数/返回值契约以 officeExecutor.js 为准绳**；宿主守卫按前缀（excel_*/ppt_*/其余归 word）。
- `taskpane-wps.html` — WPS 构建入口（不含 office.js；window.wps 由宿主注入）。与 taskpane.html 同出一个 dist（vite 双入口），build.target 压 es2018 给参差的 CEF 内核留余量。
- `wps/` — ribbon 薄壳（vanilla JS，不进 Vite）：manifest.xml + ribbon.xml（都三宿主共用）+ index.html/main.js/js/*（在线模式 WPS 启动拉 url/index.html）+ `vendor/publish-template.html`（官方 wpsjs@2.2.3 publish.html 原样 vendor，构建脚本只做 PUBLISH_REPLACE_STRING/SERVERID_REPLEASE_STRING 两处替换 + 标题品牌化 + 追加 BRAND_STYLE 覆盖样式（对齐官网 DESIGN.md，选择器钉在模板既有类名上，dev-board#246），**机制代码不许手改**——「验证中/正常/无效」状态色是机制 JS 写 inline 的，样式层刻意不碰）。
- `scripts/build-wps.mjs` — `npm run build:wps` 出 dist-wps/（wps/ 壳含 manifest.xml + wps/ui/=dist 拷贝 + install.html + jsplugins.xml）。默认部署地址 https://addin.aiworkdeck.com/wps-addin。

### 分发契约

- **在线模式**：加载项 url = `<baseUrl>/wps/`（必须以 / 结尾）。WPS **每次启动宿主都成对拉 `url/manifest.xml` 与 `url/ribbon.xml`**，两者都得裸可达（别过 SPA 回退/鉴权）；`index.html` 要等用户点按钮才拉。`manifest.xml` 照 wpsjs 脚手架模板（`<JsPlugin><ApiVersion>/<Name>/<Description>`，`<Name>` 与 `ADDON_NAME` 同源），三宿主共用一份——2026-08-29 之前构建脚本从没产出过它，线上一直 404。发版 = 覆盖静态目录，用户无需重装。壳文件（manifest.xml/ribbon.xml/index.html/main.js/js/*）必须 no-cache，ui/assets/* 带 hash 长缓存。
- **个人版安装唯一通路**：install.html 经本机 WPS 常驻服务 127.0.0.1:58890 `/deployaddons/runParams` 写用户 `%APPDATA%\kingsoft\wps\jsaddons\publish.xml`（个人版 12.1.0.16910 起 oem.ini/jsplugins.xml 被禁）。企业版私有部署仍走 jsplugins.xml + oem.ini `JSPluginsServer`。
- 三宿主 = publish.xml 里三条记录（type=wps/et/wpp，同一 url、同名 aiworkdeck）。
- **每个宿主首次加载各弹一次「是否信任」，而且点完还得重启那个宿主**（2026-08-29 三宿主实测）：安装页一次写三条记录，但授信是**按宿主**发生的；不点「允许」那个宿主不出「AI WorkDeck」选项卡，**点了「允许」当次会话也照样不出**——加载项要到该宿主下次启动才真正加载。用户会以为「表格/演示的插件没装上」或者「点了允许也没用」。给用户的话术必须带上重启这一步。
- **任务窗格 id 的 PluginStorage 键按宿主分**（`wps/js/ribbon.js` 的 `AwdPaneKey()` 与 `wpsDoc.taskPaneKey()` 后缀同源 wps/et/wpp，改一边就得改另一边）。理由：三宿主共用一份 PluginStorage，而窗格 id 是各宿主进程内从 1 开始自增的——共用一个键的话，文字里存下的 `id=1` 会被表格拿去 `GetTaskPane(1)`，那是表格自己的 1 号窗格（很可能是别家加载项的），于是点我们的按钮开/关了别人的窗格。ribbon 侧判宿主用 `Application.Presentations/Workbooks/Documents`（三者恰好各有一个非空），**不能用 `Application.Name`**——见 ref/office-addin/wps-word.md 里「`Application.Name` **判不了宿主**」那条。
- **「选项卡不见了 / 图标空白 / 点了没反应」= 该宿主的授信没落地，不是代码问题**（dev-board#270，2026-08-29 三宿主真机定案）。
  - **机器可读的判据在 `%APPDATA%\kingsoft\wps\jsaddons\authaddin.json`**：每个宿主一条 `{enable, isload}`。**`isload:false` 就是这个病**——实测演示宿主 `enable:true, isload:false` 时，每次启动都重弹授信框、选项卡始终不出现；三个宿主都 `isload:true` 时一切正常。`publish.xml` 只说注册了什么，说明不了加载与否，别拿它当判据。
  - 服务器访问日志的对应形态：坏的时候 WPS 每次启动宿主仍会成对拉到 `manifest.xml` + `ribbon.xml`（UA 为空、HTTP/1.1、200，**所以网络是通的**），但**不拉 `index.html`/`main.js`/`js/*`**——JS 入口没加载，三个回调一个都没执行。
  - **恢复办法（就是给用户的话术）**：到安装页把该宿主那条**先「卸载」再「安装」，然后重启这个宿主**。两步缺一不可——单独重启不管用，装完不重启也不管用（**授信框弹出的那一次会话不会加载加载项**，实测三个宿主都这样：点完允许当次仍无选项卡，重启才有）。
  - 已逐个排除的假根因，别再走一遍：`publish.xml` 的 `enable="enable_dev"`（表格那条至今仍是 `enable_dev` 且工作正常，WPS 自己写的就是这个值；反倒是被手工改成 `enable` 的演示那条一直 `isload:false`）、`jsaddinblockhost.ini`、PluginStorage 共用键、COM 启动方式、整机重启、虚拟机网络不通。

### 已知地雷（WPS 面）

- **不许依赖 wps.Enum**：枚举表在旧宿主上不存在（官方模板都是手工 WPS_Enum 兜底）。三张 HANDLERS 表一律用本地数值常量（VBA 同值）。
- JSAPI 三折算规则（表格面最易踩）：集合 `.Item()` 函数调用；带参属性按函数调（`Address(false,false)`/`Cells.Item(r,c)`）；**赋值走 Value2**（Value 在 JSAPI 是只读方法）。
- 颜色是 BGR 打包数值（低字节红），与 #RRGGBB 互转必须过转换函数；表格列宽单位是字符宽不是磅（1 字符≈5.69 磅）。
- WPS 批注/修订只有 1-based 序号无 GUID；表格批注是老式单条（reply 降级文本追加、resolve 不支持）；文字 `insert_image` 本版不支持（无 base64 直插路）。
- **`Selection.Text` 赋值后选区扩展覆盖新文本**（VBA/WPS 语义，与 Word 面 `getSelection().insertText` 光标落在插入之后相反）：无锚点 insert_text 连续两次时第二次会把第一次整段替换（修订态下第一段变红色删除线，2026-08-29 真机实锤）。修法是赋值后立刻 `sel.Collapse(0)`（wdCollapseEnd）折叠到插入内容末尾，让连续插入成为追加（wpsWordHandlers.js，单测钉住）。
- 文字面比 Office.js 强的三处（别照抄 Office 版降级）：行距最小值原生支持（wdLineSpaceAtLeast）、NameFarEast/NameAscii 无门槛、中文编号 wdListNumberStyleSimpChinNum* 原生支持；PPT AddSlide(Index, CustomLayout) 原生带插入位置。
- `sse.js` 双通道：流式 fetch 探测不过（或 resp.body 缺失）整条降级 XHR onprogress。**XHR abort 是同步收尾**——close() 里必须先记 wasReading 再 abort，否则 onClose 双触发（已修，sse.test.js 钉住）。
- 官方模板 index.html 的角色：本地模式下 WPS 自动生成 index.html、开发者不许自建；**在线模式相反**，WPS 从服务器拉 url/index.html，我们必须提供。两句话都对，别拿一句去改另一边。
- **停靠任务窗格冻住 ribbon 是真机实锤**（2026-08-28 复测，bbs 93291 平台 bug，官方未修、社区全部规避手段无效）：窗格打开期间整条 ribbon 拒收鼠标，而关窗格按钮在 ribbon 上=死锁。解法：App.vue 头部有 WPS 家族专属「收起面板」按钮（hostBridge.hidePanel → wpsDoc.hideWpsTaskPane，经 PluginStorage 的**按宿主分键** `awd_taskpane_id_{wps,et,wpp}` 取窗格句柄自藏），收起即解锁、重开走 ribbon「AI 助手」。**别把这颗按钮当冗余删掉**。
- office 会话的产出去向规则在 ContextAssemblerService（中英两处）：起草/生成类请求默认写进当前打开的文档，不许新建项目文件保存（2026-08-28 真机复测教训：模型曾把「写简报」落成建空项目文件）。宿主措辞已中性化（「Microsoft Word 或 WPS 文字」等六处），别改回单提微软。
- 真机已验：install.html 一键安装、任务窗格 window.wps、登录、SSE 流式全通（2026-08-28，WPS 365/Win）。仍欠：Replies.Add/透视表/子串挂链三个类推 API。
- `npm test`（含 wps*Handlers 单测与 sse XHR 通道用例）+ `npm run build` + `npm run build:wps`。
- 真机清单见 office-addin/README.md「WPS 加载项」章（Windows 虚拟机装个人版 WPS）。
