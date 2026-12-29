# mobile-sync / 跨设备文件传输

从 `.claude/agents/mobile-sync.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 跨设备文件传输（dev-board#251，spec：docs/superpowers/specs/2026-08-28-cross-device-transfer.md）

- 文件：`MobileTransferService`/`MobileTransferController`（`/api/mobile/transfer/*`，鉴权同组）、
  `MobileTransferRequest`（unique(user_id, request_id)，requestId=UUID 围栏；**storagePath
  非空=占配额**，与 media 同第二重身份）、`TransferBillingClient` + Http 实现（POST 官网
  `/api/internal/transfer`，`X-Internal-Secret`；配置 `mobile.transfer.billing.base-url/secret`
  两个 env，未配=DISABLED 可读拒绝，绝不免费放行）。
- **电脑上的案卷删掉以后（dev-board#3063）**：`DELETE /api/mobile/projects` 先撤目录行，再叫 `endForDeletedProject`：没办完的置
  FAILED 并退款，这个案卷的行清空文件名、清单和 `remoteFileId`，扣退费的列留着核对。LIST/PULL/PUSH 建行都先锁账户、再核目录里
  还有这个案卷（`requireDeviceProject`），所以删掉以后不会有新的，也不会先扣费再发现没有案卷；测试夹具要先建目录行。
  清单应答（`submitFiles`）同样核目录：撤目录和结束传输是两个事务，中间收下清单会重建带文件名的 `MobileProjectManifest`，之后没人删。
  实体带 `@DynamicUpdate`，去掉会让先读到的旧行把清空的列写回来。
- 两条链路：**拉取**（LIST PENDING→DONE 出清单；PULL 建行即扣费 PENDING→B 上传 STAGED→A
  save-to-project 落云项目「跨设备文件/日期/名+requestId前8位」DELIVERED，字节先落盘后
  登记的顺序红线同 landAndAck，位置被占就加编号另存；放好后登记失败也不删，那份可能已被并发的另一次保存登记，重试时按内容认领；中转原件等事务提交成功后才删（dev-board#2864），没删成的行留着 `storagePath`，`cleanupExpired` 每轮再删；再调靠 `metaJson.mobilePullId` = requestId 认（dev-board#2862）；LIST/PULL 建行要求 B 在线 180 秒窗口）；**投送**
  （PUSH 建行即扣费+从云项目文件复制入 blob STAGED→B 落盘「跨设备文件/日期/名-t<id>」
  +ack DELIVERED，B 可离线；中转原件的位置由 requestId 决定，同一请求重复到达时两次写的是同一份，扣费和退款也共用一笔，所以 `push` 先锁账户那一行再查重，后到的等先到的办完直接拿到那一行（dev-board#2902），撞约束时不能删原件；重收靠 `metaJson.mobileTransferId` 认，跨天、改名、删进回收站都不另存）。FAILED/EXPIRED/cancel 一律退款（幂等键 xferrf-requestId，
  失败留 refundedAt 空由每小时 TTL 清扫重试）；TTL：LIST 10 分钟/PULL PENDING 24h/
  PULL STAGED 7 天/PUSH STAGED 30 天。单文件上限 200MB（nginx 同款）；**配额与手机中转
  共池 3GB**（storeMediaTx 与 transfer 两侧都算两表之和）。
- **要存进云项目的拉取，存不进就在扣费之前拒绝**：Office/WPS 窗格的报价和 PULL 都带 `saveProjectId`，后端先按
  save-to-project 同一套规则（账户已关联官网、项目是自己的、`requireProjectCapacity`）查一遍，拒绝时不扣费、不建行，
  原因在信封的 `reason`（`NO_CLOUD_SPACE` / `QUOTA_FULL`）。大小未知按 1 字节查。手机和桌面端直接取字节（content + ack），
  不占云空间，不带这个字段，免费账户照常可用。护栏 `MobilePullIntoProjectIntegrationTest`。
- **扣过费才发现存不进（旧窗格没带 `saveProjectId`，或查过以后空间刚好满了）**：`saveToProject` 遇到
  `NO_CLOUD_SPACE` / `QUOTA_FULL` 先撤回自己的事务，再把这一笔提交成 FAILED、删中转原件、立即退款；退款没成功的
  留 `refundedAt` 空，由每两分钟一次的 `retryRecentRefunds` 按同一个 `xferrf-requestId` 再退（一天以内的；更早的归每小时清扫；官网按流水号认，不会退两次）。顺序不能反：
  连 FAILED 都没能提交的（等账户锁超时等），在 STAGED 行的 `payloadJson` 记下拒绝原因（PULL 行别处不用这一列），由同一个任务结束并退款；
  没有这个记号的 STAGED 是正常等着保存的，不许碰。钱还没退成时一律答「还在处理」，不答「存不进」。
  先退后提交，中间停机就会白拿文件。存、ack、fail、过期都先锁账户那一行再读状态，所以不会一边存成功一边退款。
- **每个 requestId 各是一笔**，各自要么存成、要么退掉；不按文件合并，同一份文件换了编号再拉就是新的一笔。窗格没拿到答复时用
  同一个 requestId 重发，PULL 先锁账户再查重，存完以后再重发、两次同时到都返回原来那笔，不再扣。
- **同一笔同时存两次、都存不进**：后到的在账户锁外最多等 10 秒，等先到的退完再答复；等不到就答「还在处理」，余额没还原时不说已经结束。
- 桌面端 B 侧：`pollInbox()` 末尾 **finally** 里挂 `pollTransferCommands()`（该方法有多个
  early return，直接追加会漏跑）；GET /commands 404=旧服务器进程内静默钉死；hot=true 或
  处理过命令→独立 daemon 线程 5 秒短轮询 120 秒热窗口（常量包可见供测试缩短）。PUSH 落盘
  项目不存在要 POST /fail 触发退款——**与 media 地雷 3 的留置相反**，PUSH 有退款通道。
- 计费官网侧：`/api/internal/transfer`（quote/charge/refund，同机 127.0.0.1 直连 Next，env
  `AWD_TRANSFER_BILLING_SECRET` 未配恒 404 + nginx `^~ /api/internal/` return 404 兜底）；
  定价 `service_pricing` 行 transfer/relay=60 Credits/GB（迁移 24）；流水 kind 仍是
  `service_spend`（meta.service=transfer），**没有新增 ledger kind**。

### iOS 项目文件读取（dev-board#1127）

- `openapi/mobile-v1.yaml` 现收录手机端 `transfer/list`、`/{id}`、`quote`、`pull`、
  `/{id}/content`、`ack`、`cancel` 的真实契约。文件仍以桌面为权威源，LIST/PULL 要求在线；
  文件条目 `{id,name,path,size}` 不含文件夹，`path` 只作项目内展示，不是下载地址。
- LIST DONE 的 `transfer` 增加 `count`（实际返回条数）、`totalCount`（可 null）、
  `truncated`。桌面仅发送前 2000 条，但扫描已取得的文件树统计非目录总数，以 `totalCount`
  上报；不读文件字节。服务端用原有 `payloadJson` 保存 metadata，无新表/列；读取兼容旧数组。
  旧桌面恰报 2000 条或旧数组有 2000 条时，总数无法确定，回 `totalCount:null,truncated:true`。
  客户端必须显示不完整提示；这些字段缺失的旧服务器也不能在 2000 边界视为完整。
- `quote` 可带 `currency`（CNY / USD）：官网报价里有就用，没有就取同一账户余额回答里的，问不到或不认识就不返回，不猜（dev-board#2827）。
- PULL 创建即扣费：先 quote，再用户确认，再持久化 UUID `requestId` 后创建。幂等键是
  用户范围，不得在 LIST/PULL 或不同项目文件之间复用。传输错误只有 code/message，无专用 kind。
- STAGED `fileSize` 是实际上传长度，下载只接受 2xx + `application/octet-stream` + 裸字节，
  对账 Content-Length 与 STAGED fileSize，原子保存后才 ACK（立即删除云 blob）；目前无服务端 hash。
  下载失败留 STAGED 重试（7 天 TTL）。`cancel` 仅支持 LIST/PULL PENDING，不能取消 STAGED。
- 护栏：`MobileApiContractTest.transferEndpointsMatchSpec` 覆盖真实 LIST→DONE、报价、PULL→
  STAGED→字节下载→ACK/DELIVERED、取消/错误信封；`MobileTransferServiceTest` 验证新旧 metadata，
  `MobileRelayClientHttpTest.transferListReportsTotalBeyondUploadLimitWithoutReadingFileBytes` 验证桌面上报边界。
