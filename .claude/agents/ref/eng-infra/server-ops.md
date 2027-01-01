# eng-infra / 服务器健康指标、限频与引擎上架

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 部署与其它（节选）

- **服务器健康与指标（`application-ops.yml` + `deploy/ops/`，说明在 deploy/cloud/README.md「运维监控」）**：
  cloud/case/prod 经 `application.yml` 的 `spring.profiles.group` 自动带 `ops` profile；新增服务器 profile 要同样加进 group。
  `application.yml` 默认 Actuator 全关（`management.server.port=-1`、端点全禁、`metrics/observations.enable.all=false`），
  桌面版靠这组默认值保持零暴露、不采指标——`DesktopContextSmokeTest` 断言 `-1`。ops 开**只绑 127.0.0.1 的独立管理端口**
  （默认 `"1"+server.port`：19696/19797，同机两实例不撞），只暴露 health + prometheus；公网只有
  `OpsReadinessController` 的 `GET /api/health/ready`（readiness 组 = readinessState+db+diskSpace，回 UP/DOWN 不带明细；
  无 ops 时 404）。**地雷**：① 本应用对未映射路径回 HTTP 200 `{"code":1}`（GlobalExceptionHandler，管理端口子上下文也继承），
  所以「端点不存在」不能用 404 判，测试比对与未知路径同响应；② `@SpringBootTest` 默认把指标导出换成空实现，
  测 prometheus 要 `@AutoConfigureObservability`；③ actuator 的 `additional-path` 只认单段路径，不能挂 `/api/...`，
  所以公网探针是自写控制器；④ 业务 gauge（`OpsMetrics`）在抓取时才经 ObjectProvider 取 bean，别改成构造注入
  `AgentOrchestrator`（构造器一动要同步 EvalHarness）。⑤ micrometer 跟 Boot 3.5.16 BOM 为 1.15.12（CVE-2026-40984 的修复版；Boot 3.2 的 1.12.4 受影响，
  所以本功能排在 Boot 升级之后合并），不要在 pom 里单独钉回旧版。
  回归：`mvn test -Dtest=OpsHealthMetricsTest,DesktopContextSmokeTest`；巡检脚本 `python3 -I deploy/ops/awd-health-check_test.py`。
  pom 加了依赖 → 只能随大版本（`patch-gate`）。
- **`deploy/publish-lowa-engine.sh` — 换 LOWA 引擎必须走它，别手工传**（issue #310）。发完、改版本指针之前，还要在 GitHub 建 `lowa-engine-<版本>` 副本，步骤见 `desktop/lowa-build/README.md`「换引擎版本的顺序」（dev-board#2971）。
  `check-build <目录>` 只在本地验产物；`publish <目录> <版本号>` 发到两台机；`verify <版本号>` 切指针前必跑。
  它把三件必须同时做对的事绑在一起：按形态判定该压不该压、**两台机都同步**（新加坡是本地镜像直出、
  不回源北京，而 CI 从境外解析走新加坡——只传北京会让境内 curl 全 200 而 CI 报 404）、
  以及内容级终验。校验不走「自己算的哈希对自己」这种闭环：wasm 断言解压后是 `\0asm`，
  data 断言解压后字节数等于 metadata 里的 `remote_package_size`（emscripten 自带真值，
  下游 fetch-lowa-assets.js 对 data 只查「长度 ≥1024」，兜不住双重压缩）。
  落盘先落 web root 之外的暂存区、校验通过再 rename 换入，旧版本自动备份到 `/root/lowa-engine-backup/`。
- **server 模式按用户限频与单次上传上限（S2，2026-11-12）**：`service/UserRateLimiter`（令牌桶，桶容量 =
  每分钟额度，按额度/60 每秒回填；按 (类别, userId) 分桶；`security.local-mode=true` 整体旁路，所以桌面/dev 零变化）。
  配置 `security.rate-limit.*`（application.yml，`<=0` 关闭该项）：`chat-per-minute: 30`（`POST /api/agent/chat`
  含插话、`/api/agent/ppt/generate`）、`upload-per-minute: 300`（`/api/files/{id}/upload` 只计 offset 缺省/0 的「上传开头」，
  录音等分片续传不计；浏览器拖入文件夹逐个串行上传、编辑器 3 秒防抖自动保存都走这条）、`ocr-per-minute: 20`
  （`/api/ocr/recognize` + `/api/projects/{p}/files/{f}/ocr`）、`browser-proxy-per-minute: 120`（`/api/browser/proxy`，
  按票据里的 userId；只有导航走代理，子资源靠 `<base>` 直连原站）。超限 → **真 HTTP 429** + `Retry-After` +
  `{code:4290, reason:"RATE_LIMITED", message, retryAfterSeconds}`（`RateLimitedException` → `GlobalExceptionHandler`；
  上传与代理在控制器内直接回，代理回纯文本给 iframe）。文案不得含「登录/未授权/请先」。前端：`request()` 对非 200
  直接用 body.message；`useAgentStream` 与 `ChatInterface.uploadFileContent` 的 429 → `common.tooManyRequests`；
  Office 加载项 `postChat` 429 → `apiChatRateLimited`。资源管理器批量 OCR 遇 429 按 `retryAfterSeconds` 等待重试（`explorerOcrHost.test.mjs`）。**进程内计数**：重启归零、多实例各算各的——多实例时以 nginx
  `limit_req` 为准（与 `AuthAbuseGuard` 同一立场）。控制器里都是 `@Autowired(required=false)` 字段注入并判空，手工装配的测试不用改。
  **单次上传上限 `storage.max-upload-size`**：默认 `${storage.project-size-limit:20GB}`（桌面不变），multipart 的
  `max-file-size/max-request-size` 引用它；裸 octet-stream（浏览器/桌面/Office 的主上传路径，Spring multipart 管不到）
  由 `FileController.uploadFile` 按 Content-Length 拦，413 `UPLOAD_TOO_LARGE`。cloud / prod = 200MB（对齐
  `deploy/cloud/nginx-addin.conf.example`、`deploy/web/nginx.conf.example` 的 `client_max_body_size 200m`），case = 2GB
  （对齐 `deploy/case/nginx-case*.conf.example` 里 `/api/` 的 2g；整段案卷历史走 `/git/` 的 4g，不受此限）。
  改任一侧要两处同改；接线由 `ProjectStorageResolverTest.profilesWireTheSizeLimit` 钉住。
  回归：`UserRateLimiterTest`、`FileControllerUploadLimitsTest`、`AiAgentControllerTest`、`BrowserProxyControllerTest`、
  `FileOcrControllerTest`、前端 `tests/project-home/server-rate-limit-429.test.mjs`、加载项 `postChatRateLimit.test.js`。
- **服务器增量备份（`deploy/backup/`，说明在同目录 README.md，dev-board#2940）**：取代每晚整份打包的备份；代码已写，在两站的 OSS 测试桶上备份、恢复过，**未上线**。
  同一内容按 SHA-256 只传一次，每晚另写一份文件清单；桶里不靠脚本删，没人用的内容不再续期、按规则到期。
  - 分片阈值 100 MiB、分片 64 MiB 写死：分片上传的 ETag 随切法变，改了会让站外核对误报「内容被换过」。
  - 上传完成必须比对整文件 CRC64；正式桶只接受 20/4/5、19/4/4 两组天数；桶里读回的四条规则缺一条就不上传。
  - 往桶里写过期规则要带 `x-oss-allow-same-action-overlap: true`，OSS 就不再拦写错的重叠规则；每次写之前先过 `check-rule-overlap.py`，不通过不写。
  - 先导数据库、后扫文件；Git 仓库先读引用（`refs/` 在前、`packed-refs` 在后）、后读对象。顺序反了，恢复出来会缺文件、缺分支或缺对象，缺分支 `git fsck` 查不出来。
  - 读三次都在变的文件算备份失败，只有 `allow_unstable` 写明的放行并每天告警；正在用的 SQLite 库必须排除，另走快照。
  - 数据库只导 `PG_DATABASES` 点名的，不写就失败，不许改回整机全导：同机有其他项目的库。角色也只导这些库用到的，写进 `pg-roles.sql`，不带口令，不许用 `pg_dumpall`。应用登录账号必须写进 `PG_ROLES`；服务器上新增我们自己的库，要同时加进 `PG_DATABASES`，否则不会备份。
    恢复顺序：建角色 → 设口令 → `pg_restore -C` → 用应用账号连、对行数，步骤在 README。
  - 每晚北京 04:05，错开旧备份、本机打包和 credits/expire，理由在 README「开始时间」。改时间要连测试里的假时钟一起改。
  - 其他正在用的 SQLite 库用 `sqlite-snapshot/`（02:50，root，在线快照，只留 1 份）做快照，新备份靠 `SQLITE_MORE_SNAPSHOTS` 带走。快照名不许 `awd` 开头，免得和官网账本快照互相清理。**只备好，未安装。**
  - 官网账本快照本机留 14 **份**，不是 14 天，发布前手动做的也算；份数是隐私政策保留期的一部分，不许调大。
  - 备份失败由 `awd-inc-backup-alert.service` 发邮件和短信，正文不放任何日志内容（日志里有同机其他项目的库名）；发送结果写进告警自己的日志，没发出去服务就显示失败。
  - 站外核对 `offsite-verify/` 每天北京 08:30 在服务器之外的 Mac 上跑，跑完且消息都发出去了才往桶里写报到文件；服务器的 `awd-health-check.py`（`AWD_HC_HEARTBEATS`，默认关）看它超过 26 小时没更新就告警；新设置写错只让「报到检查设置」报没通过。备份身份的写权限必须限在备份目录，否则能伪造报到。**只备好，未安装。** 目录必须在内置盘：launchd 不能往 `/Volumes` 写日志，写不了就不启动，退出码 78。
  - OSS 返回的 XML 带默认命名空间，一律走 `parse_xml`，不直接用 `ET.fromstring`。
  - 仓库公开：真实桶名、目录、IP 不写进配置样例和说明。
  - 线上的 `awd-health-check.py` 还是 2026-11-14 的旧版，换版照 `deploy/ops/health-check-upgrade.md`，每台单独做。
  - 改动后跑 `python3 -I deploy/backup/awd-inc-backup_test.py`、`sqlite-snapshot/awd-sqlite-snapshot_test.py`、`offsite-verify/awd-offsite-verify_test.py`、`deploy/ops/awd-health-check_test.py`；CI 是 `server-backup.yml`，另跑 PostgreSQL、超过 5 GB 的文件和 Python 3.6。
