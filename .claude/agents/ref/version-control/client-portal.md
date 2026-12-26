# version-control / 客户门户与尽调清单上云

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 客户门户与尽调清单上云（2026-09-29，dev-board#1050）

律师把案卷放进案件库之后，客户凭访问码在**案件库托管的网页**（`{server}/client/`）里看尽调清单、传材料。
桌面端后端只听回环，客户够不着；所以访问码、客户用户、尽调清单都必须落在案件库上。

### 关键文件

- `controller/CloudController.java` — `POST /api/cloud/projects/{id}/invite/client`（代理签码，回 `{accessCode, expiresAt, clientUserId, clientUrl}`）、`DELETE /api/cloud/projects/{id}/members/{remoteUserId}`（撤销客户码 / 移出同事共用）。都走 `requireWriteMember`。
- `version/CloudSyncService.java` — `proxyInviteClient` / `proxyRemoveMember` / `proxyDd`（原字节转发，`httpRaw` seam 非 200 不抛，403 原样带回）/ `hasRemoteBinding` / `clientPortalUrl`。
- `config/DdCloudProxyFilter.java` — local-mode 下 `/api/dd/*` 在已上云案卷上整体转发到 `{server}/api/dd/*`。
- `service/DdCloudMigrationService.java` — 首读清单列表时把本机未迁移的清单推上去；`DdRequest.cloudRequestId` 非空 = 已迁移。
- `controller/DdController.java` — CLIENT 白名单（`requireStaffBy*` + `ClientForbiddenException` → 真 HTTP 403）；`DdController`/`DdAiController` 的写路由由 `DdClientRouteClassificationTest` 按反射穷举：客户可调的只有其 `CLIENT_WRITE_ROUTES`（上传/提交/说明/申诉/留言/通知已读/核验自己的提交），其余客户调用必须在业务层之前 403，新增写路由不归类就红；`GET /api/dd/items/{itemId}/file`（清单项取件口，`?token=` 兜底）。
- `service/ClientInvitationService.java` — `issueClientCode`（`Issued{code, expiresAt, clientUserId}`）、30 天有效期、同码同称呼复用、local-mode 一律不签（`IssueViaLibraryException`）。
- `controller/AuthController.clientLogin` — 接 `AuthAbuseGuard`（维度 真实客户端 IP + `::client-code`，IP 取自 `util/ClientIp`：只在对端为回环时采信 nginx 写入的 `X-Real-IP`，永不看 X-Forwarded-For），同 IP 错 5 次只锁该 IP；另有全站 10 分钟 200 次失败上限（`checkClientCodeGlobalCeiling`）压分布式猜码。
- `controller/ProjectMemberController.getMembers` — 客户（`isClient`）一律拒绝：门户与客户工作区不读成员名单，名单含用户名/官网账户 id/带账户 id 的头像地址/其他客户。
- 前端：`pages/client-portal/client-portal.vue`、`utils/clientPortal.js`（门户构建的路由收口）、`utils/memberLookup.js` 的 `clientPortalLink`/`codeFromHash`/`expiryDate`、`InviteMemberDialog.vue`（云端轨签码 + 撤销）、`collab/CollabDialog.vue`（参与人「移出」）、`services/api.js` 的 `ddUrl`/`inviteCloudClient`/`removeCloudMember`。
- 部署：`deploy/case/nginx-case.conf.example`（`location ^~ /client/`、`/api/auth/client-login` 限频）、`deploy/case/README.md`「六之二」。

### 核心契约

- **客户门户入口（对外契约，#1027 桌面新首页据此接）**：门户地址是 `{案件库地址}/client/`，预填访问码用 **fragment**：`{案件库地址}/client/#code=<码>`。
  桌面新首页「凭访问码进入案卷」= 用系统浏览器打开这个地址（有码时带 `#code=`）。案件库地址 = `cloud.collab.base-url`；
  留空时按官方派生（大陆站 `https://case.aiworkdeck.com`，见 `OfficialCloudService`/`OfficialCloudEndpoint`），国际站派生 `https://case.workdeck.ai`，使用独立 case 实例与同路径客户门户。
  码**不许**放查询串：fragment 不随请求发给服务器、不进 nginx access log、不经 Referer 泄漏。门户页（`main.js` → `capturePortalCode`）
  在路由起来之前取走 `#code=` 并 `history.replaceState` 清掉（hash 路由会把它当成一个不存在的路由）。签码回执里的 `clientUrl` 只到 `/client/`，
  拼 `#code=` 是前端 `clientPortalLink` 的事。
- **签码必须经案件库**：local-mode 的本机后端 `ClientInvitationService` 一律拒绝签码——没上云回 `LibraryRequiredException`（「先放进案件库」），
  上云了回 `IssueViaLibraryException`（「经案件库签发」）；两者都是 HTTP 400。前端云端轨道（`TRACK.CLOUD`）调代理，本机轨（自建多用户服务器）仍打本机口。
- **撤销 = 在案件库上移出那个客户用户**（`clientUserId`，案件库那一侧的 id）。案件库 `ProjectMemberService.removeMember` 移出 CLIENT 时连带作废其名下的码
  （`findByProjectIdAndRelatedUserId`），所以具名码撤销即失效。通用码（不填客户称呼）的 `clientUserId` 是模板用户，移出它同样作废那张码。
- **访问码**：签发与重新签发都写 `expiresAt = now + 30 天`（重新签发即续期）；本列之前的老码按 `createdAt + 30 天` 推算。
  带 `displayName` 的登录按 `client_inv{invitationId}_{称呼摘要}` 复用同一个用户（不再每次新建），同一张码最多 20 个不同称呼；
  复用到的用户已不是成员（被律师移出过）→ 拒绝，不许自己加回来。门户前端只传码不传称呼，恒登录成 `relatedUserId`。
  `clientLogin` 的失败锁定只计「码无效 / 已作废 / 已过期」，人数上限等业务拒绝不消耗次数。
- **尽调清单以案件库为准**：DdRequest/DdItem/DdComment 只是库表行、不进 git。案卷有 project_remote 绑定时，本机 `/api/dd/*` 整体转发。
  路由判据要能定出项目 id：`/api/dd/projects/{id}` 路径自带，其余端点前端带 `?projectId=`（`api.js` 的 dd 系列末位参数 + `ddUrl`，
  `DdRequestEditor`/`DdFilesPanel` 都已带）。**清单/清单项 id 在本机与案件库是两个 id 空间**，带不出 projectId 的请求落本机 DdController，
  撞号会读写到本机另一份无关清单——新增 dd 调用点一律带 projectId。转发时剥掉 `projectId` 与 `token` 两个本机参数。
  附件查看走 `GET /api/dd/items/{itemId}/file`，**不许**再拿 `uploadedFileId` 去打 `/api/files/{id}/download`（同样是两个 id 空间）。
- **迁移**：判据是「本机有 `cloudRequestId` 为空的清单」而不是「案件库上还没有清单」（后者在同事先建过清单时会让本机清单永远留在本机）。
  迁移内容：清单名 → 条目（层级、标题、说明）→ 附件（走案件库上传口，上传人记成律师在案件库的账号）→ 审核状态；**留言不迁**（作者会变成律师本人）。
  一条清单中途失败就尽力删掉案件库上建了一半的那条、下次读列表重试；失败不挡这次读列表。本机行不删。
- **CLIENT 白名单（案件库侧，server 模式生效）**：只许 `GET /projects/{pid}`、`GET /requests/{id}`、`POST /items/{id}/upload`、
  `GET|POST /items/{id}/comments`、`GET /items/{id}/file`；其余 10 个写端点一律 HTTP 403 `{code:403}`（DdController 自己的 `@ExceptionHandler`，
  不走全站 200+code）。文件树（`ProjectFileController`）与 git（`GitAccessService`）对 CLIENT 本来就拒，保持。
- **律师审核（dev-board#1057）**：状态机权威在 `DdService.updateItemStatus(itemId, status, reason, userId)`。PENDING/UPLOADED 由上传决定
  （客户上传含驳回后重传一律回 UPLOADED）；律师只能对**有附件**的条目下结论：UPLOADED/REJECTED→APPROVED、UPLOADED/APPROVED→REJECTED（必须带理由）、
  APPROVED/REJECTED→UPLOADED（撤回结论）；其余（未上传、同状态、改回 PENDING、未知值、理由空或超 1000 字）抛 `DdService.IllegalTransitionException`，
  DdController 映射成**真 HTTP 400** `{code:400}`。已通过的条目**上传也回 400**（在写存储之前拦）。驳回理由不加字段，落成一条 `驳回：<理由>`（英文部署 `Rejected: `）
  前缀的留言，`GET /requests/{id}` 多回 `rejectReasons: {itemId: 理由}`（只含当前 REJECTED 的条目、取最近一条）。迁移只在附件迁上去之后才推
  APPROVED/REJECTED（驳回写一句「迁入案件库前已驳回（原理由未记录）」），否则整条清单会被 400 卡住反复重试。前端呈现口径在 `utils/ddReview.js`，
  `api.updateDdItemStatus(itemId, status, reason, projectId)`；护栏 `DdItemReviewStatusTest`、`tests/project-home/dd-review-status.test.mjs`。
  **案件库要随桌面端一起升级**：老案件库不认 reason、不回 rejectReasons，律师驳回时不会留下理由。
- **门户构建**：`npm run build:client-portal`（`VITE_CLIENT_PORTAL=1 uni build -p client-portal --base /client/`）。`package.json` 的
  `uni-app.scripts.client-portal` 打开条件编译 `CLIENT_PORTAL`，pages.json 只注册门户 / 项目列表 / 工作台三页，入口是门户页；
  `utils/clientPortal.js` 在 `main.js` 里把其余硬编码跳转（4010 回登录页、退出登录回启动页、日程……）改写回门户；门户不埋点。
  这只是入口收口，真闸在后端。

- **门户项目沟通（B4）**：门户工作区（只在门户构建、`portal-` 连接上）多一个「项目沟通」视图 `components/dd/ClientPortalChat.vue`，用门户会话直接调 `/api/im/action`（`ddClient.js` 的 `portalChat`），3 秒 `afterId` 轮询；服务端明确拒绝（200+错误码、401/403，如访问码失效）就停轮询、禁用输入，429/5xx/断网只提示不停。权限全在 `ImService`（见 ref/plugin-system/project-im.md「客户门户项目沟通」），前端不做闸。签码时律师选客户在项目沟通里能否看加入之前的消息（`InviteMemberDialog` 的单选，默认只看加入之后），存在 `project_invitation.im_share_history`。

### 已知地雷

- `DdCloudProxyFilter` **绝不能调 `request.getParameter`**：Tomcat 会顺手把 multipart 请求体解析掉，原字节转发就断了；查询串自己拆（`parseQuery`）。
- 转发的上传与取件要保留原 `Content-Type`（含 boundary）与 `Content-Disposition`；`httpRaw` 非 200 不抛，是为了让客户越权的 403 原样回到调用方。
- **律师侧的尽调清单入口只对云端轨道案卷恢复**（2026-08-19 起对律师隐藏，dev-board#1050 起云端轨道恢复）：`DD_FILES_PLUGIN` 仍不在
  `LEFT_SIDEBAR_PLUGINS` 数组里，`getPluginsForUser(role, { cloudTrack })` 在 `cloudTrack` 为真时把它追加到末尾；工作台的 `ddCloudTrack`
  computed 用 `resolveTrack({localMode, linked: collabLinked}) === TRACK.CLOUD`（与 `InviteMemberDialog.isCloudTrack` 同源），
  放进案件库后 `onCollabChanged` / `onInviteMemberSuccess` 重取 `collabCloud`，rail 即时出现；断开后正开着的面板回落 `files`。
  本机项目与自建服务器（localMode=false）维持隐藏。存量 `leftPaneKey='dd-files'` 仍经 `migrateLeftPaneKey` 回落 `files`（恢复时协作状态还没拉到）。
  护栏 `tests/project-home/dd-files-cloud-track.test.mjs`。

### 验证

- dev-board#1216/#1218：`ProjectRepoHistoryTest` 钉查询不改索引/对象、暂存后恢复原文与 rm --cached 后的工作区语义；`ChangeSignalNonBlockingTest` 钉仓库忙时保存信号立即返回、同项目合并最新署名、提交后异步派发/回滚不派发、异常重试与关闭版本取消迟到信号、状态查询忙时快速返回。现场根因是状态查询全量 add 大文件，上传事务随后持数据库连接等同一把仓库锁；try/catch 只能降级异常，不能解除无限等待。

```bash
cd backend && JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -q test -Dtest='ClientPortalRoundTripTest,DdControllerClientWhitelistTest,DdClientRouteClassificationTest,ProjectMemberClientRosterTest,ClientIpTest,DdItemReviewStatusTest,DdCloudProxyFilterTest,AuthClientLoginGuardTest,ClientInvitationServiceTest'
cd frontend && node --test tests/member-invite/*.test.mjs && npm run build:client-portal
```
`ClientPortalRoundTripTest` 起一个 local-mode=false 的内嵌案件库，桌面栈手工 new：放进案件库 → 本机旧清单首读迁上去（含 multipart 附件）→ 代理签码 →
客户凭码登录只见这一份 → 代理建清单 → 客户读、传、留言 → 客户删清单 403 → 律师经代理取到客户的文件 → 律师经代理审核（未上传通过 400、
驳回带理由 → 客户读到状态与理由 → 客户改状态 403 → 重传回待审核 → 通过后客户再传 400 → 撤回通过）→ 撤销后码失效、会话看不到案卷。
