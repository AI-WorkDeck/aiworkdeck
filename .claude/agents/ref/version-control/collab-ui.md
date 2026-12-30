# version-control / 协作抽屉、邀请弹窗与同步条

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 关键文件地图（节选）

- `CloudSyncBar.vue` —— v2 新增，挂在 `WorkSessionBar` 下方，`enabled` 即渲染（不管有没有链接）。**PR-E 起收敛为「只读一行状态 + 一个开协作抽屉的链接」**，交稿/取回/放进案件库/加人/连案件库全部搬到页面级的 `components/collab/CollabDialog.vue`（同一件事只留一个动作入口，否则律师分不清侧栏那个「上传」和顶栏那个「交稿」是不是一回事）。未关联：`.cloud-unlinked` 文案 + **仅在 `hasConnection` 为真时**一个「放进案件库」链接（dev-board#440 起，为假时不再给「连接团队案件库」——那条路指向的连库表单已经撤掉，留着就是一个走不通的链接；`hasConnection = 已有连接 || 官方可用`，为假只会发生在国际站）；已关联：`.cloud-dot`（`-yellow` 待选择/离线、`-blue` 有新稿或有改动没交、`-green` 一致）+ 状态文案 +「打开协作」链接。props 收了 `conflict-pending` / `working` 两个新入参——状态口径必须与顶栏 chip 完全一致，见下方「协作状态口径」。唯一 emit 是 `open-collab`（带目标 tab 名），经 `VersionPanel` 透传到页面。`.cloud-bar`/`.cloud-dot` 仍是 app-e2e J11 的稳定断言锚点。
- `CollabDialog.vue`（`frontend/src/components/collab/`，页面级协作抽屉，PR-E 起是**唯一**动作入口）——
  dev-board#440 之后只剩**两个 tab**：「这份案卷」（放进案件库 / 交稿 / 取回最新稿 / 刷新状态）与
  「案件参与人」（查人卡片 → 确认加入 + 邀请话术）。原第三个 tab「团队案件库」（连库表单
  `form.serverUrl/username/password` + 已连库列表 +「退出这个案件库」）整块撤掉，`connections.length > 1`
  的案件库选择器、把 `cloud.serverUrl` 显示给律师的 `version.libraryUrlLabel` 一并撤掉。
  **`onShare` 的取库规则**：恰好一条连接时用那一条（自建部署经 API 连出来的那条，省一次重新桥接），
  0 条或多于 1 条都不传 `connectionId`、由后端连官方案件库——**绝不再拿 `list[0]`**（地雷 #31 的病根）。
  邀请话术只剩官方那一版（`inviteTextOfficial` / `...NoInviter`），带「填地址」的两个键已删。
  **取库规则本体已抽到 `frontend/src/utils/cloudShare.js`**（`pickShareConnectionId` / `shareProjectToLibrary`，
  share 函数由调用方注入以便 node --test），`CollabDialog.onShare` 与 `InviteMemberDialog` 的「放进团队案件库」
  按钮共用，别再各写一份。
  **多于一条连接被拒时不再是死胡同**（问题 126 真机复测，dev-board#1713）：两个弹窗就地渲染
  `frontend/src/components/collab/LibraryConnectionList.vue`，逐条列出服务器（主机名）、是否官方
  （与 `GET /api/cloud/official` 的 `serverUrl` 相等）、我的身份、`connectedAt`（`CloudController.connectionListItem`
  新带的 `createdAt`；没有「最近使用」字段），每条一个「断开」：`uni.showModal` 确认后调现有的
  `disconnectCloudConnection`（行逻辑与「没确认一次都不调」在 `cloudShare.describeLibraryConnections` /
  `disconnectLibraryConnection`）。断开 = 撤远端令牌 + 删本地连接与它的全部 `ProjectRemote`：本机文件不动，
  经它入库的案卷在本机回到 `linked:false`，案件库里的内容不动。不自动选、不自动断开、断开后不自动重放 share。
  **放进案件库被云端写权限门禁拒绝**（`CloudSyncService.accountCloudEpoch` / `CloudGitEpochClient` 抛
  `VersionException.cloudReconnectRequired`，`CloudController`/`VersionController` 的处理器回 `kind=CLOUD_RECONNECT_REQUIRED`）：
  两个弹窗用 `cloudShare.needsCloudReconnect(e)`（只认 kind，不匹配文案）就地显示后端原话 +「重新连接云端」按钮，
  点了才调 `reconnectOfficialCloud`（`POST /api/cloud/reconnect-official` → `OfficialCloudService.reconnectOfficial`）
  再重放一次 share，**不自动重连**（问题 126/127，dev-board#1713；教程第 11 集）。明确重连指纹不变也就地重桥：同一行
  连接、新令牌、旧令牌尽力撤（`revokeRemoteToken`），再 `CloudSyncService.refenceConnectionProjects` 把这条连接下
  每份已入库案卷的 `awdCloudScope` 写门禁换到新令牌（与 share/clone 同一条显式 `bindCloudEpoch` 路径，逐份尽力）。
  撤旧令牌与换门禁**只在账户指纹没变时**做：本机换了人再点，连接照旧换成新账户的令牌，上一个人的案卷门禁照拦。
  默认的 `connectOfficial`（IM/工作流/消息中心/缺 connectionId 的 share）照旧幂等不换令牌。重连过还被拒时换一句
  `version.reconnectDidNotHelp`，门禁那一块即使只剩一条连接也带 `LibraryConnectionList`（能断开）。已入库案卷的
  交稿/取回被拒同样就地显示；重连过还被拒（云端那份已不在/没权限）才给「重新绑定这份案卷」：确认后
  `POST /projects/{id}/unbind`（`CloudSyncService.unbindProject`，只删 `ProjectRemote`，本机文件与云端那份都不动；只许拆挂在自己连接上的绑定）
  再 share 一次（`cloudShare.rebindProjectToLibrary`，选不出连接时先拒、不拆绑定）。见地雷 #58。
  **从团队案件库移除**（dev-board#2143）：`POST /projects/{id}/remove-from-library`（`CloudSyncService.removeFromCaseLibrary`）
  先删案件库那份（服务器只让创建者删；访问码随之作废），成功才删 `ProjectRemote`；连不上或被拒时什么都不改。本机文件不动。
  前端两个删除入口（`ProjectListPane.handleDeleteProject`、`FolderCatalog.remove`）都走 `utils/caseLibraryDelete.js`：
  连着案件库且是负责人（或角色未知）时确认框多「同时从团队案件库移除」。默认值看案件库名单（lead 12-09）：只有客户→默认勾上；
  有同事→默认不勾并写明「N 位同事和客户将无法再访问」（一个人整理本机项目不能默认删掉同事在办的案卷）；名单读不到→不勾。
  勾上先移除；移除失败弹选项表（标题是原因）「重试 / 仅删除本机」，取消（含 Esc）什么都不删。
  案件库那份有客户问答助手时（dev-board#3020）确认框写明客户的提问和已发布的笔记会一起删；案件库那份留着而助手还开着时再问一次要不要先停用，见 client-agent.md。
  能移除案件库那份时另问那里有没有数据保护评估材料（`GET /projects/{id}/library-also-deleted`，写权限成员、只用本人的连接），有就写明，读不到（含老版本案件库）说「如果有」；协作弹窗的移除确认同样问。
  状态里的 `myRole` 是内存缓存，重启后为空，所以先 `check` 一次。
  协作弹窗「案件参与人」里负责人另有显式的「从团队案件库移除」。
  `refreshDisplayName` 改名重桥**不换令牌**（见下方「展示名跟官网走」）。
  两个弹窗在登录层开着时加 `.yield-to-login` 让路，见 ref/licensing-billing/login-in-place.md `accountLoginOpen`。
- `InviteMemberDialog.vue`（`frontend/src/components/`，成员堆栈「+」与项目列表卡片「+」打开的「把人加进这份案卷」）
  ——**dev-board#527（2026-09-09）起「所里同事」tab 按 `localMode x linked` 三轨**（判定在
  `utils/memberLookup.js` 的 `resolveTrack`）：`localMode=false`（自建多用户服务器）走本机轨
  `lookupProjectMember`/`addProjectMember`；桌面 local-mode 且案卷已入库走云端轨 `lookupCloudMember`/`addCloudMember`
  （与协作抽屉同一张表，不再有「两边各加一次」）；桌面 local-mode 且未入库**不给输入框**，只给「放进团队案件库」
  按钮——本机用户表里没有同事，在那里加谁都没有意义。local-mode 读 `GET /api/local-identity/status` 并模块级缓存，
  `cloud` prop 缺省时自己调 `getCloudStatus`（项目列表页不传）。**边输入边查**：500ms debounce，`isWorthLooking`
  只在像邮箱 / 归一后是 11 位手机号 / 其余长度 >= 2 时才发请求（敲到一半的手机号不查——查人限频按项目管理员计数，
  与加人共用），递增序号丢弃过期回包。人卡 / 已在案卷 / 「没有这个用户」+「去邀请」（邀请链接
  `${siteBaseUrl()}/{zh|en}/start`，云端轨再给整段加入说明）/ 红字错误行**一律就地显示，不走 toast**。
  dev-board#1497：只有同事一种邀请方式可用时不显示标签栏（包括轨道加载中、未入案件库状态）；同事与客户均可用时保留两项切换。
  单测 `frontend/tests/member-invite/`（`npm run test:member-invite`，已进 CI）。
- **admin 的「团队案件库」与「记忆同步」两个分区已撤（dev-board#440，2026-09-05）**，连同
  2026-08-18 那张 `.cloud-help-card` 空态说明卡（`admin.cloudNoServerTitle` 起五条文案）一起。
  那张卡当初是为了回答「这三个框到底填什么」而加的；现在的答案是**律师根本不该看见这三个框**——
  他用自己的 AI WorkDeck 账号就有官方案件库，自建部署由 `cloud.collab.base-url` 指过来。
  相关 i18n 键（`admin.cloud*` / `admin.memory*` / `admin.usernameLabel` / `passwordLabel` /
  `connectButton` / `disconnect` / `sync*` 一批，两语言各 56 个）已从 locale 删除。
- `CloudAcceptDialog.vue`（`frontend/src/components/`，注意不在 `version/` 目录下）—— v2 新增，入口在 `userprofile.vue`，PR-E 后按钮文案是「从团队案件库取一份案卷」。列出当前连接下可见的案卷（`.cloud-project-row`/`.cloud-project-name`），逐个「取到本机」（`acceptCloudProject`）；没有连接时**只说一句** `version.noLibraryAvailableShort`——dev-board#440 撤掉了「去连一个」跳 `admin.vue` 那条路（目的地已经没有连库表单了），也撤掉了 `connections.length > 1` 的连接选择器（PR-E 为地雷 #31 加的那个），恒用 `conns[0]`。#439 起没有连接但官方可用时会先 `connectOfficialCloud()` 当场连上，连接失败须显示实际不可用原因，两站都可派生官方连接。这个入口也是 `CollabDialog.inviteText` 邀请话术第 1 步指向的地方，改文案要同步改邀请话术。
