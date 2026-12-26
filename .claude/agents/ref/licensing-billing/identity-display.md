# licensing-billing / 身份展示：展示名与头像

从 `.claude/agents/licensing-billing.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 身份展示：展示名与头像以官网为唯一权威源（2026-09-10，dev-board#564-#567）

设计 `docs/superpowers/specs/2026-09-10-identity-display-source-design.md`。治的是这个病：
手机号注册的官网账户自动生成用户名 `u`+随机串、展示名打码手机号，而桌面端 `account.json` 与案件库
`awd_` 用户在连接/桥接那一刻抄一份展示名之后**永不刷新**，头像各存各的。

**唯一权威源是官网**，本机与案件库都只读、随官网刷新；用户名退成内部标识（**不改名**、任何界面不当名字显示）。

桌面侧（local-mode）四个端点，一律转发官网 + 把结果同步回本机 `User` 行：

| 方法 | 本机路径 | 出站 | 回什么 |
|---|---|---|---|
| GET | `/api/account/profile` | `GET /api/account/me` | `{accountId, displayName, avatarUrl, displayNameIsDefault}`，**不回 username** |
| PUT | `/api/account/profile` | `PATCH /api/account/profile` | 官网回包 `{displayName, bio}` 原样透传 |
| POST | `/api/account/avatar` | `POST /api/account/avatar`（multipart `file`） | `{avatarUpdatedAt, avatarUrl}` |
| DELETE | `/api/account/avatar` | `DELETE /api/account/avatar` | `{avatarUpdatedAt:null, avatarUrl:null}` |

要点：

- **本机 PUT / 出站 PATCH** 是刻意偏差，与团队那组同源（uni.request 的 method 枚举里没有 PATCH）。
- `avatarUrl` 由桌面端按 `accountId` + `avatarUpdatedAt` 拼成 `{base}/api/avatar/{accountId}?v=...`，
  **没传过头像（`avatarUpdatedAt` 为 null）就回 null**——硬拼一个必然 404 的地址只会让界面白等一次网络请求。
  `accountId` 连接时落进 `account.json`，老盘没有这一项时补拉一次 `/me` 回填。
- **地雷（dev-board#603）：官网 `GET /api/avatar/{accountId}` 的响应带
  `Cross-Origin-Resource-Policy: same-site`，而桌面主窗口是 `loadFile` 出来的 `file://` 页面，
  与 `www.aiworkdeck.com` 永远不可能同站** —— Chromium 在网络层就把图拦掉
  （`net::ERR_BLOCKED_BY_RESPONSE.NotSameSite`），渲染层是一次静默失败：`<image>` 什么都不画，
  首字母分支又因为 `avatarUrl` 是真值而不渲染，屏幕上只剩一颗 `--awd-accent` 纯色圆。
  `webPreferences.webSecurity:false` **关不掉这一条**（实测 Chrome 带 `--disable-web-security` 照样拦）。
  桌面侧的解法在 `desktop/main/main.js` 的 `attachAvatarCorpRelaxation()`：按路径
  `*://*/api/avatar/*` 挂 `onHeadersReceived`，只把 CORP 改写成 `cross-origin`，
  且必须赶在第一次 `load` 之前挂。**正解在官网侧**（这个端点本来就是匿名公开的，应当发
  `cross-origin`）；官网改好之后桌面这段可以撤。护栏 `frontend/tests/identity/avatar-refresh.test.mjs`。
- **写完头像要 seed 那份 60 秒 `profileCache`，不是作废**（`AccountService.seedAvatarVersion`，dev-board#603）：
  `profileIdentity()` 的 `avatarUpdatedAt` 来自这份缓存，而 `AccountIdentitySync.refresh()`
  恒以 `touchAvatar=true` 回写本机 `User` 行——缓存里还是上传前那份的话，接下来任何一次
  `/api/account/status|profile` 都会把刚写好的头像回滚（首传即回滚成 null）。
  只作废不够：下一次要重新问官网 `/me`，刚 POST 完那一瞬间读侧未必跟上，拿回旧版本号照样回滚；
  新版本号这一刻就在手里，直接写进缓存。**不要给 `AccountIdentitySync.refresh()` 加时间戳比较**——
  那是引入第二份真相。
- **上传拼不出 `avatarUrl` 一律按失败抛 MALFORMED**：回一个「成功但 `avatarUrl` 为 null」会让
  `AccountController` 反手 `applyAvatarUrl(null)` 清空本机行，而 `api.js` 只看 `code` 照弹「上传成功」。
- 界面跟上靠 `uni.$emit('awd:identity-updated')`：发的一端是 `PersonalSettingsPanel`
  （改名/传/删三处）与 `AdminPane.triggerAvatarUpload`，收的一端是 `AdminPane` 与
  `project-overview`（顶栏头像 + 参与人堆叠）。`project-overview` 是 `navigateTo` 反复进入的多实例页，
  `uni.$on` 必须在 `beforeUnmount` 里按引用 `uni.$off`。
- **同步唯一出口是 `service/account/AccountIdentitySync`**（`refresh` / `refreshQuietly` /
  `applyDisplayName` / `applyAvatarUrl`），落点四处：连接账户时、每次 `GET /api/account/status`
  （应用启动会拉）、`GET /api/account/profile`、三个写动作之后。
  两条红线：**未连接 / 官网不可达时不动本机行也不报错**；**非 local-mode 整条短路**
  （团队案件库与插件云上账户是机器级状态，按它改某一个租户的 `User` 行是张冠李戴，同 `TeamUsageUploadService` 第二道闸）。
- `LocalIdentityService` 那条「真实账号 displayName 不动」的纪律**改写为**：不被本机改名，
  但随官网这个权威源刷新（见「关键文件地图」与地雷 4）。
- 既有 `POST /api/users/avatar`（本机上传落本机表）**保留给自建服务器**，local-mode 下前端不再调它。
- `GET /api/account/status` 的回包多一个 `accountId`（就是公开头像地址里的那个 id，不是凭据）。
- 案件库侧（server，profile `case`）四处一并改：`AwdkLoginService.resolveUser` 每次桥接刷新展示名、
  `CollaboratorAdmission` 名录回查时刷新、`ProjectMemberController.getMembers` 的头像改走
  `ProjectMemberService.avatarUrlFor`、`VersionController.userName` 改用展示名（见 version-control.md）。
  `UserService.refreshDisplayNameFromWebsite` 是这三处共用的唯一写入点：**非空且不同才写，username 一个字不动**。
- 官网侧的 `displayNameIsDefault` 只用于引导「填写你的姓名」，桌面端不据它做任何拦截。
