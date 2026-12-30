---
name: mobile-sync
description: 手机端同步领域。任务涉及手机端项目目录镜像、现场影像云中转（/api/mobile/*）、桌面侧 MobileRelayClientService、桥接认领手机号、aiworkdeck_mobile 仓的 iOS/小程序客户端时，先读本文档再动代码。
---

# 手机端同步（项目目录镜像 + 现场影像/录音云中转）

## 先读哪份参考文件（索引与各文件的红线）

本文件只留每个任务都用得上的内容：目录镜像与影像中转的关键文件、核心契约、地雷 1-9、「一个项目都读不到」的排查顺序、网络与锁的约束、验证命令。单个功能的说明在 `.claude/agents/ref/mobile-sync/` 下，**动手前先打开对应的那一份**（跨主题就开两三份，不必全读）。

- 别处写「见 mobile-sync.md 某一节 / 地雷 N / 红线 N」而这里没有时，用小节名、编号或卡号搜：`grep -rn "关键词" .claude/agents/ref/mobile-sync/`。编号沿用原号：地雷 1-9 在本文件（5 有两条），地雷 10-18（含 11b、11c、12b）→ `desktop-reference.md`；充值红线 1-10 → `billing.md`。
- **新功能的说明写进对应的参考文件**，不写进本文件；新增一条红线时，在下面那份文件的条目里用一句话点名。
- 参考文件不带 frontmatter（带 `name:` 会被当成 agent 加载）。本文件的大小由 `scripts/check-readme-links.mjs` 限制。
- 改 `MobileRelayClientService` 或新增长连接端点，先看 `desktop-reference.md` 的地雷 10、15、16、18；手机端能碰到的报错文案看地雷 17（一律 `LangText.of(zh, en)`）。

**账户、目录与文件**

- `account-login.md`：手机密码登录桥、历史身份继承。红线：客户端不得把受限 setupToken 当 sessionId。
- `cloud-catalog.md`：账户统一目录、云项目位置、持久云归档、临时项目转存。红线：插件归档不能当桌面原件的替代来源；配额不退回机器级账户；请求与导入必须带 `accountScope`，换账户立即拒绝旧面板操作。
- `cloud-backup.md`：手机预览、备份同意、文件备份、大文件历史对象、云空间已满、清除云端历史、按量计费下的暂停。红线：客户端文件名和本机权益不能当云端权限；PUT 同意必须显式传 `enabled`；首次启用前先核对真实桶的生命周期规则，换前缀不够；关闭同意立即禁读；电脑上找不到的文件不许删云端备份，只有 `deleteByHand` / `permDeleteByHand` 留下记录的才删；读同意只走 `readConsent`；桌面逐个文件的删除在云端保留 30 天，标待删只用 `hold()` / `purgeNow()`；上传失败不回退为 Git blob；60 秒轮询不许带 `retry=true`；新增准入点不直接用全局 `postpaidEnabled()`；恢复账户与开启备份是两步。
- `capture-and-moves.md`：现场采集整理、归档移动。红线：`organize` 必须由用户明确开启；生成名在首次落库前冻结，之后不 rename；移动不重写旧 `clientMediaId` 的目标，也不走收费的 PULL/PUSH；目标真实落盘且大小与 SHA256 一致后才移除源；任意非零 code 不等于可重新选目标；云端 AI 单独同意为 `ask` / `blocked` 时传 `organize=false`，采集件照常保存；「只用本机 AI」的案卷不收手机采集件，按电脑最后一次上报判断，拒收固定 HTTP 200 + `code:1`。
- `ai-blocked-files.md`：手机读桌面文件、云端备份清单、手机移动文件时，「不给 AI 看」的标记怎么跟着走。红线：桌面侧读文件给手机前先过 `canAiRead`；手机移动文件要经 `keepMark` 带上标记。
- `addin-mirror.md`：Office/WPS 插件归档的对话镜像与文档镜像。红线：字节先落、库后动；绝不落一份不比已落盘更新的快照。
- `receive-status.md`：桌面底栏收件进度、录音自动转写入口。红线：重启后的空列表不能说成云端没有待收件；`landAndAck` 早退不当成功；取件正文必须经 `wholeBody()` 核对长度，没收全不 ACK；核对项目用完整 deviceId 加项目 key，不按名称。
- `file-transfer.md`：跨设备文件传输（LIST / PULL / PUSH）与计费、iOS 项目文件读取。红线：计费未配置就拒绝，绝不免费放行；先报价、用户确认、持久化 `requestId`，再创建；失败、过期、取消一律退款；清单不完整必须提示；STAGED 不能取消；重收靠 `metaJson` 里的编号认，不靠文件名；放好后登记失败也不删；中转原件等事务提交成功后才删；`push` 先锁账户那一行再查重；`quote` 的 `currency` 问不到就不返回，不猜。

**桌面直连与助理**

- `desktop-reference.md`：门铃流、参考请求取件与回传、OPEN、退避与换账号，地雷 10-18。红线：长连接端点必须进 `LONG_LIVED_STREAM_PATHS`；OPEN 不经 shell，只放行文档类扩展名；路径只在文件树里走，不拼字符串；无论成败都要回传；取件不在读流的线程上跑；换账号必须重建门铃流；手建的 `MobileRelayClientService` 必须 `shutdown()`；日志不记正文和路径；参考读取不做 OCR、不经计费。
- `assistant-relay.md`：手机「待你决定」、助理中转、确认卡、状态表。红线：桌面离线时 `pendingCount=null`，绝不伪报 0；加新动作要加新的能力值；给手机的时间一律 UTC 且不带时区；确认卡只认服务端；云端不落库、不记内容；先看 `desktopOnline` 再当成功；会改东西的动作写之前要 `deadline.check()`，过期不执行；nginx 必须关请求缓冲。
- `remote-access.md`：远程工作台的允许名单、核对码、请求核对（`WB_*`）。红线：新动作只能加在 `RemoteDeviceService.execute`，不得绕开 `authenticate`；`body` 是签过的字符串，云端不得解析后重新生成；允许与撤销的接口不放进 `/api/mobile/**`；钥匙、核对码、名称不进日志。
- `remote-workbench-read.md`：远程看项目、对话列表和历史（`WB_PROJECTS` / `WB_CONVERSATIONS` / `WB_HISTORY`）。红线：只读，参数只放在签过的 `body` 里，不加 GET 接口；项目不存在与无权不区分；「只用本机 AI」的项目只列名称，查不清也不给内容；翻页看 `nextBefore`，不看条数。
- `remote-workbench-send.md`：远程发消息、回答提问、停止（`WB_SEND` / `WB_ANSWER` / `WB_STOP`）。红线：只从 `RemoteChatTurns` 收消息，不另开入口；拿着锁不联网，放开锁再拿回来要全部重查；对话和提问编号对不上就拒绝，不猜；停止不限次；打开总开关前先更新云端。
- `personal-assistant.md`：手机个人助理、日程镜像、APNs 提醒、对话转存、内容审核。红线：`truncated` 的快照不当完整历史；APNs key 必须与主体匹配，不声称严格一次送达；转存目标必须匹配并证明本人拥有；审计里不写正文；客户端不得自报来源 IP。

**计费**

- `billing.md`：统一余额、充值总开关、微信 / Apple / Google 内购桥接、失败分类、红线 1-10。红线：绝不复用机器级账户那套代码；accountId 不接受请求体传入；读余额永不建号；已绑给别人就拒绝，绝不改绑；`idempotencyKey` 由客户端传；上游故障不吞成余额 0；失败带 `kind`，客户端不匹配文案；只在 REJECTED 时回退，NOT_FOUND 不回退；空体 404 记 warn 并点名密钥；审核账号不许桥接或充值。

## 云端真实报错修复（dev-board#1898，2026-12-01）

- `replaceDirectory` 先取 `UserRepository.lockStorageOwner` 用户行锁再读/删/插目录行：桌面 `pushDirectory` 与 `syncMobileAssistant` 内的目录推送会重叠，旧实现「删后重插」交错时撞 `mobile_project_dir` 唯一键或抛 `ObjectOptimisticLockingFailureException`。回归 `MobileRelayDirectoryConcurrencyTest`（真线程、真事务）。
- 助理摘要模型超时与材料上限见 `ref/ai-chat/assistant-and-dates.md` 个人助理段；`GlobalExceptionHandler` 对客户端断开（`DisconnectedClientHelper` 判定）只记 DEBUG、不写响应体，回归 `GlobalExceptionHandlerClientDisconnectTest`。

手机端（独立仓 `1-3 aiworkdeck_mobile`：iOS Swift + 微信小程序）拍现场影像与录音，归档到
桌面端项目的「现场影像/YYYY-MM-DD/」（image/video）或「现场录音/YYYY-MM-DD/」（audio，
dev-board#228）。**旧设备镜像协议**以桌面项目为来源；2026-10-11 的账户统一目录见 ref/mobile-sync/cloud-catalog.md，云端统一项目/文件身份，字节仍分布存储。既有中转协议做两件事：
目录镜像（手机「选择项目」的数据源）与影像中转区（ACK 即删 + 30 天 TTL 兜底）。
权威 spec：`aiworkdeck_mobile/docs/specs/2026-08-20-project-sync-relay.md`（根因复盘见
dev-board#30）；更早的产品设计 `2026-08-17-mobile-clients-design.md`。

## 关键文件

- `service/mobile/MobileRelayStoreService.java` — 云端（server 侧）：目录按 (userId,
  deviceId) 整批替换、影像入库（幂等键 userId+clientMediaId）、ACK（置 deliveredAt +
  **立即删 blob**、行保留供 status）、每日 TTL 清理。blob 存取经
  `MobileRelayBlobStore` 接缝（dev-board#236）：本地实现落
  `{storage.local.root-path}/mobile-relay/{userId}/{clientMediaId}`（desktop/测试默认）；
  云后端配齐 `MOBILE_RELAY_OSS_*` 环境变量则走 OSS 私有桶（北京 `awd-mobile-relay`/
  国际站 `awd-mobile-relay-intl`，key = `mobile-relay/{userId}/{clientMediaId}`，
  桶生命周期 35 天兜底）。storagePath 存定位符（本地=绝对路径，OSS=object key），
  其「非空=占配额」的第二重身份不变；存量本地行按 `/` 前缀双读兼容。
  下载契约红线：`GET /inbox/{id}/content` 必须 2xx + `application/octet-stream` +
  裸字节，**不许 302 到签名 URL**——桌面端 `MobileRelayClientService` 不跟随重定向
  且硬校验 Content-Type。
- `controller/MobileRelayController.java` — `/api/mobile/*` 全组端点。鉴权一律
  `X-Session-Id`：手机端带登录会话，桌面端带 awdt_ 设备令牌（`AuthController.
  getUserIdFromSession` 两种都解析）。响应风格同 `/api/projects/my`（裸数组）。
- `service/mobile/MobileRelayClientService.java` — 桌面侧（local-mode 专属）：
  用本机 awdk_ 到云端换 awdt_（存 `~/.aiworkdeck/mobile-relay.json`，0600，含
  deviceId 与账户指纹）、每 10 分钟推项目目录（清单哈希不变则跳过）、每 60 秒
  轮询取件落盘 + ACK。
- `model/entity/MobileProjectDir.java` / `MobileMediaInbox.java` / `MobileDeviceState.java`
  （dev-board#250，设备心跳落点，每 (userId, deviceId) 一行记 lastSeenAt + nullable 的
  device_name——`PUT /projects` 的 touchDevice 顺带更新，目录行为 0 的设备在 listDevices
  里靠它出名字；表结构走 Hibernate `ddl-auto: update` 自动建，没有手写迁移）+ 对应
  repository。
- `service/UserService.claimPhoneFromWebsite` + `AwdkLoginService.login` 的认领调用 —
  桥接时把官网账户的手机号认领到桥接用户名下（占用者转移、已有异号不覆盖、永不抛出），
  使手机端 sms-login 的 `findOrCreateByPhone` 解析到同一账号。官网 `/api/account/me`
  的 `phone` 字段随官网 PR#87 上线。

## 核心契约

- 目录条目 = `{deviceId, key, name}`；`key` 是**那台桌面机本地库的项目 id**，跨机同号
  不同物，任何消费方必须连 deviceId 一起用。
- 影像幂等键 = (userId, clientMediaId)，clientMediaId 只收 UUID 形态（路径穿越围栏）。
- 删除由 ACK 触发，TTL（30 天，dev-board#226 从 7 天延长）只是兜底——两个机制不能混。
- `mediaType ∈ {image, video, audio}`（audio 自 dev-board#228）。桌面落盘根目录由它推导：
  audio → 「现场录音」，其余 → 「现场影像」；rootFolder 决定存储路径，也决定
  没有编号的早期登记去哪棵目录下找（`MobileRelayClientService.landReceived`）。
  **但 `mediaType` 只决定目录，绝不能当 `project_file.file_type` 落库**（dev-board#417，
  见地雷 9）：file_type 全仓语义是**文件扩展名**，落盘时一律走
  `MobileRelayClientService.fileTypeOf(landedName, mediaType)`（有扩展名取扩展名，
  没有才退回 mediaType）。
- **临时中转 200MiB、Pro 持久云存储 3GiB**（dev-board#1188，替代 #226 的旧临时池 3GB）：
  临时池合计媒体与文件传输的未投递 blob，ACK 即释放；持久池不随下载删除。
  写入在同一用户锁下检查配额，幂等重传不重复占用；不能沿用旧软限额的并发口径。拒绝走
  IllegalArgumentException → HTTP 200 + `{code:1,message:"云端空间已满…"}`，恰是两端
  客户端能透传到界面的形状（非 2xx 的 body 会被客户端丢弃，别改成 413）。
- `GET /api/mobile/media/usage` → `{usedBytes, quotaBytes}`（裸对象）；
  `/media/status` 未投递件带 `expiresAt`（createdAt+TTL，ISO 字符串）供手机端做到期提醒。
- 桌面落盘文件名 = 原名 + clientMediaId 前 8 位（`landedFileName`），只为便于辨认；位置被占时还会再带 ` (1)`。
  **重收靠登记行 metaJson 里的编号认，不靠文件名**（dev-board#2858）：影像 `mobileCaptureId` = 完整 clientMediaId
  加 `mobileCaptureSource` = `documentOrigin()`（手机给的编号只在同一云端账号内唯一，两项都相同才算收过），
  投送 `mobileTransferId` = `documentOrigin():命令 id`（命令 id 只在同一云端账号内唯一）。查找范围含回收站；
  编号相同就只补 ACK，不下载不写盘。早期登记没有编号（同一根目录下同名）或有影像编号没有来源：内容一致才算同一份并补齐；来源不同一律另存。
  认不准一律另存——ACK 后云端即删原件，误补等于丢掉新内容。
  `importCatalogFile`（取回云端目录或传输里的一份，落「云端文件/」）用同一套落盘（`placeAndRegister`），编号是
  `cloudFetchId` = `documentOrigin():transfer-<id>` 或 `:<fileUid>`，只认「云端文件」里在用的；传输的同名文件没有编号时，内容一致才算取回过。
  账户核对在移到位之前；失败只删自己放上去、没有登记行指着的那份（dev-board#2862）。
- 客户端换账号守卫：state 里的账户指纹与 `AccountService.accountFingerprintOrNull()`
  不一致即作废令牌重桥接（平台 AI key 在 PR#334 栽过同形状的坑）。
- **在线判定**（dev-board#250，`MobileRelayStoreService.ONLINE_WINDOW = 180s`）：桌面端
  `GET /inbox`（真心跳，60 秒轮询）与 `PUT /projects` 各调一次 `touchDevice`，180 秒内有
  心跳即在线。`GET /api/mobile/devices`（裸数组）给插件端账号级设备清单：目录行按
  deviceId 分组、deviceName 取组内第一个非空值、join 心跳表出 `online`，排序 online 优先。
  **有心跳但没有目录行的设备也出现**（projects 空数组，deviceName 取心跳行的 device_name、
  取不到给空串；插件端对空 optgroup 渲染一条 disabled 占位 option，i18n 键
  `remoteNoProjects`）——见地雷 8 的多实例顶目录形态。#251 跨设备文件传输的在线闸复用
  同一个 `isDeviceOnline`。

## 已知地雷

1. 目录整批替换在同一事务里 delete + insert 同键：`deleteByUserIdAndDeviceId` 后必须
   `flush()`，否则 Hibernate 动作队列把 INSERT 排在 DELETE 前撞唯一约束。
2. iOS v1（TestFlight 存量构建）用的还是 `/api/auth/sms-login` + `/api/projects/my` +
   `/api/projects/{id}/files/file` 旧链路——认领上线后登录能落到正确账号，但项目列表
   要等 iOS 切到 `/api/mobile/projects` 的新构建。
3. 项目在桌面端被删后，指向它的中转件**留置不 ACK**（云端 TTL 兜底），不要改成 ACK——
   那等于把用户拍的证据静默删掉。
4. 云端/团队服务器绝不能跑客户端：双闸 = `security.local-mode` + 账户 Key 在场。
5. **`landAndAck` 必须字节先落盘、元数据后落库**（2026-08-21 稳定性审计修复）：
   `ProjectFileService.createFile` 自带 `@Transactional`、本类没有事务包裹，一旦返回
   即已提交；旧实现先 `createFile`（建库 + `createFromTemplate` 物化模板文件）再
   `storage.save(...)` 写真实字节，`save` 抛 IOException（网络中断/磁盘满）时行已落库、
   ACK 没发，下一轮的幂等判据只按"同名文件已在数据库"判断、误判成已完成直接补 ACK——
   服务端随之删除中转区原件，现场影像永久丢失却显示"已送达"。现在影像与投送共用
   `landReceived`：先完整写进同目录的 `~$awd-receive-*.tmp`，再 `moveNew` 无覆盖地移到
   `availablePlace` 给的位置，最后 `registerFile` 带编号登记；位置上原有的文件（回收站里的、
   没登记的、另一份的）一个字节都不动，没登记但内容一致的直接登记它（dev-board#2858，护栏
   `MobileRelayLandingTest`）。移到位后登记失败，先核那个位置的 SHA-256 仍是刚收到的：有行指着它（含回收站）
   且能补上并读回编号才认下，没有任何行指着它才删，其余什么都不动、不发 ACK——不能只凭路径删或认。之后的 rememberCapture / 标签 / 转写都用返回的那一行，别再按名字找。
   新增任何"先建库拿到路径、再写字节"的
   两段式落地路径都要检查这条顺序。护栏 `MobileRelayClientHttpTest.
   pollInboxFailedSaveLeavesNoOrphanRowAndRedownloadsNextRound`。
6. **`storeMedia` 的先查后插之间没有锁**（同批修复）：`MobileRelayStoreService.storeMedia`
   查 `findByUserIdAndClientMediaId` 后直接 `save`，中间没有锁也没有 upsert；并发重传
   （弱网重试）落败的一方会撞 `(user_id, client_media_id)` 唯一约束抛
   `DataIntegrityViolationException`，这条异常在 mobile 包与 `GlobalExceptionHandler`
   都没有专项处理，落到通用处理器变成 `{"code":1,"message":"服务器内部错误"}`——与方法
   注释里"幂等：弱网重传都不产生重复件"正相反。修复照抄
   `ProjectProfileService.saveUserField` 的 `self`-代理 + `REQUIRES_NEW` 重试模式（同类
   互相调用不经 Spring 代理，`@Transactional` 会被静默绕过；撞约束把当前事务标记
   rollback-only，同事务内 catch 后补救一样会在方法出口抛
   `UnexpectedRollbackException`，必须落在全新事务里重试）：`storeMedia` 现在不带
   `@Transactional`，捕获 `DataIntegrityViolationException | UnexpectedRollbackException`
   后经 `self.storeMediaTx(...)` 重试一次，重试时一定能查到对方已提交的记录。
   手工 `new MobileRelayStoreService(...)` 的测试要记得 `service.self = service;`
   （`MobileRelayStoreServiceTest`/`MobileRelayStoreServiceConcurrentStoreTest` 已接）。
7. **目录条数超过 `MAX_DIR_ENTRIES`（1000）不再整批拒绝**（尽调模块 P3 稳定性余项 #5，
   dev-board#100，与 P0 修 `LocalProjectService.MAX_IMPORT_ENTRIES` 同一口径：截断到
   上限 + 明确报告，不静默丢）——旧实现 `replaceDirectory` 超限直接抛
   `IllegalArgumentException`，桌面端 `pushDirectory` 从不本地裁剪清单、每 10 分钟原样
   重推同一份超限清单，结果是**整批**推送失败、一条项目都进不了库，且失败只在桌面日志
   留一句 `log.warn`（律师看不到），此后永远同样失败、永远无声。现在
   `replaceDirectory` 返回 `DirectoryReplaceResult(storedCount, totalCount, truncated)`：
   超限时截断到前 `MAX_DIR_ENTRIES` 条（客户端按 `findByUserIdOrderByCreatedAtDesc` 传
   来的顺序，即保留最新的那些）正常入库，不再抛异常；`truncated=true` 时额外
   `log.warn` 一次（服务端侧）。控制器 `PUT /api/mobile/projects` 响应体新增
   `totalCount`/`truncated` 两个字段（`count` 语义也从"请求条数"改成"实际入库条数"，
   未截断时两者相等，不影响既有断言）。桌面端 `MobileRelayClientService.pushDirectory`
   读这两个字段：`truncated=true` 时改发一条点名总数与已同步数的 WARN（不再是普通的
   "已推送"INFO），数字全部取服务端口径（`totalCount`/`count`），不与本地 `arr.size()`
   混用——服务端收到并落库的条数才是"其实同步了多少"的真相。护栏
   `MobileRelayStoreServiceTest.directoryOverLimitIsTruncatedNotRejected`（服务端截断）、
   `MobileRelayClientHttpTest.pushDirectoryTruncationIsLoudlyWarned`（客户端 WARN 日志，
   Logback `ListAppender` 断言，写法同 `AuthControllerGetUsernameLoggingTest`）。
8. **多后端实例共享 relay 身份会互相顶目录**（2026-08-29 线上实测，userId=3 / 设备
   33766e71）：本机常态跑着 e2e/dev/优化者多个后端实例，凡不改 `user.home` 的实例都读写
   同一份 `~/.aiworkdeck/mobile-relay.json`——同一个 deviceId。测试实例本地库是空的，
   一次空清单 `PUT /projects` 就把真桌面端推过的目录整批顶成 0 行，设备随之从
   `listDevices` 消失（插件项目下拉只剩别的设备）。三重防线：
   （a）桌面端 `pushDirectory` 本地项目列表为空时不出站（log.info 跳过）；
   （b）服务端 `replaceDirectory` 收到空清单且该 (userId,deviceId) 现存目录行非空时跳过
   整批替换、保留现有行（语义权衡已裁决：真删光全部项目时目录短暂陈旧可接受，被测试
   实例清空不可接受；心跳照常 touch）；
   （c）`listDevices` 不再隐藏「有心跳但无目录行」的设备（projects 空数组 +
   心跳表 device_name）。deviceId 机器指纹轮换是另案，尚未做。护栏
   `MobileRelayStoreServiceTest.emptyDirectoryPushDoesNotWipeExistingRows` /
   `.touchDeviceStoresDeviceNameForHeartbeatOnlyDevices`、
   `MobileRelayClientHttpTest.pushDirectorySkipsWhenLocalProjectListEmpty`。
9. **`project_file.file_type` 是扩展名，不是 mediaType**（dev-board#417，2026-09-03 实测）：
   `landAndAck` 原来把 `mediaType`（image/video/audio）直接当 fileType 落库，而全仓
   （含 `ProjectFile` 的字段注释）对这一列只有一个语义——**文件扩展名**。后果不是报错，
   是**静默的"证据丢了"**：字节完好躺在项目目录里，用户在文件树里点开手机传来的 jpg
   只弹「无法打开文件：暂不支持打开此类型文件…文件类型：image」——前端
   `fileOpenTabs.isFileTypeSupported` 的白名单里是 jpg/png/mp4，没有 image/video/audio。
   同一个错还让 `FileTree.isAudioFile` 恒 false，资源管理器右键的「转写」
   （dev-board#228）在手机传来的录音上**永远不出现**，等于那张卡白做。
   现场取证：本机 H2 里 id=2248 的 `现场影像-20260902-191122-D160-d16044f3.jpg`
   file_type='image'，而 `file` 看字节是货真价实的 iPhone JPEG。
   同一个类里其余三条落地路径（`landDocumentAndAck`、传输 PUSH、
   `MobileTransferService.saveToProject`）本来就落扩展名，**只有 landAndAck 落错**——
   新增任何落盘路径都要照 `fileTypeOf(landedName, fallback)` 取值。
   **存量脏行只能靠启动期对账救**：影像早已 ACK、中转区 blob 早已删除，取件轮询再也
   不会碰它；本地目录项目的 `LocalProjectService` 重扫走 `createOrUpdateFile`，那个方法
   只更新 fileSize/updatedAt，**不改 fileType**，也救不回来。于是有
   `MediaFileTypeReconciler`（照 `OrphanPhoneSessionReconciler` 的成例做的
   `CommandLineRunner`，只在 local-mode 跑）：把 file_type ∈ {image,video,audio} 且名字
   带扩展名的文件行改回扩展名，幂等。护栏 `MobileRelayClientHttpTest.
   pollInboxStoresExtensionNotMediaTypeAsFileType` / `.pollInboxStoresAudioExtensionAsFileType`
   / `.pollInboxFallsBackToMediaTypeWhenNameHasNoExtension`、`MediaFileTypeReconcilerTest`、
   `ProjectFileRepositoryTreeSkeletonTest.findsFilesByFileTypeExcludingFoldersAndDeletedRows`
   （派生查询名真能被 Spring Data 解析，mock 证明不了这一点）。
   唯一还认 fileType="image" 的消费方是 `ContextAssemblerService.isVisionCandidate`，
   而它**只在文件名没有扩展名时**才看这一列——所以「有扩展名取扩展名、没有才退回
   mediaType」的兜底不能省。

## 排查「手机端一个项目都读不到」的顺序（dev-board#75 实测路径）

空数组是**合法响应**，没有报错也没有 4010，所以必须按下面的顺序把「哪一环是空的」逐段夹出来：

1. 桌面端有没有桥接：`~/.aiworkdeck/mobile-relay.json` 在不在（不在 = `active()` 没过闸，
   多半是没连账户，`enabled && local-mode && currentKeyOrNull() != null`）。
2. 云端目录镜像有没有：拿那个文件里的 `awdt_` 打
   `curl -H "X-Session-Id: awdt_…" https://addin.aiworkdeck.com/api/mobile/projects`。
   **有数组** = 桌面端推送这一段是好的，问题在手机侧账号。
3. 桥接账号是谁、有没有认领到手机号：同一个 `awdt_` 打 `/api/auth/me`，看 `phoneMasked`。
4. 手机端登录的是不是同一个账号——**这一步是历史坑的高发区**，见下。

## 已知地雷（续）

5. **手机号转移不动会话**：`claimPhoneFromWebsite` 把号码从旧账号 A 转到桥接账号 B 时，
   A 名下的登录会话**仍然有效**。手机 App 手里那张 A 的会话会继续用下去，而目录镜像挂在 B
   名下，A 名下空空如也 → 返回合法空数组 → 用户看到「一个项目都读不到」，
   **且反复重进也一样**（会话不到期就永远不会自愈）。
   现在转移时会调 `UserSessionService.revokeAllForUser(A)` 逼手机端重新登录，
   短信验证会把它落到归一后的 B 上。
   **已经踩了的存量用户**（转移发生在这个修复之前）修不回来，只能在手机端手动退出登录再登一次。
   回归用例 `PhoneClaimSessionRevocationTest`。

## 验证

- `mvn test -Dtest='MobileRelay*Test,AwdkLoginServiceTest,MediaFileTypeReconcilerTest'`（JDK 21）。
- 统一账户充值（JDK 21）：`JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn test -Dtest='MobileBillingServiceTest,MobileBillingRechargeDisabledTest,HttpMobileBillingClientTest,MobileApiContractTest'`。
  本机 `mvn` 默认走 Homebrew JDK 26，Byte Buddy 不支持，带 @MockBean 的 Spring 上下文会全部加载失败、看起来像代码坏了。
  `HttpMobileBillingClientTest` 用 JDK 自带 `HttpServer` 起本机桩服务回真状态码——空体 404 与
  带 body 的 404 的判据就在 HTTP 层，用 mock 绕过去等于没测。
- 云端冒烟：`curl https://addin.aiworkdeck.com/api/mobile/projects` 无凭据应 401。
- iOS 侧改动跑 `aiworkdeck_mobile` 仓的构建 + TestFlight 通道（fastlane）。
- 桌面端常连与参考读取（dev-board#718 #719，JDK 21）：
  `mvn test -Dtest='DesktopStreamServiceTest,ReferenceRequestStoreTest,MobileRefControllerTest,DesktopRefHandlerTest,MobileRelayClientRefTest,MobileRelayClientDoorbellTest,DoorbellStreamPoolReleaseTest,ProjectFileServicePathTest'`。
  `DoorbellStreamPoolReleaseTest` 真起几条 SSE 再看连接池——用 mock 绕过去等于没测那条 OSIV 地雷（见地雷 10）。
  `MobileRelayClientDoorbellTest` 对着真 HTTP 桩守地雷 15、16：先确认传输取件**确实还堵着**再看参考取件跑完了（否则是空断言），换账号那条看的是第二次建流带的**新令牌**而不只是连接次数。
- 云端冒烟：`curl -s -o /dev/null -w '%{http_code}\n' 'https://addin.aiworkdeck.com/api/mobile/desktop/stream?deviceId=x'` 无凭据应 **401**（裸 401，不是 4010 信封）。

### 隐藏缺陷修复（B3）带来的约束

- **网络读不进事务/锁**：`MobileRelayController.versionObjectPart` 先把请求体落临时文件再调 `MobileVersionObjectService.put`（事务 + 属主行锁）；`GitHttpController.receivePack` 先落临时文件再进 `repoLock`；`CloudSyncService.uploadToCloud` 在锁外先预传一遍版本对象（持锁段保留原调用补漏）。新增同类入口别在锁内读 socket / 走 WAN。
- **收件箱下载必须有读取期限**：`MobileRelayClientService` 里 `content.body()` 一律包 `DeadlineInputStream(…, inboxBodyDeadline)`（默认 30 分钟，整次下载总期限）。`ofInputStream` 拿到响应头后 `HttpRequest.timeout` 不再约束读取，不包的话卡住的下载永远占着 `inboxRunning`，整条手机同步冻结。
- **传输请求状态转换用条件更新**：`MobileTransferService.upload`（`stageIfPending`）与 `cancel`（`failIfPending`）靠 `where status='PENDING'` 互斥，输家不得再整行 save 覆盖；`push()` 扣费后读文件/暂存失败要 `refundChargeQuietly`（此时没有行，TTL 清扫兜不到）。
