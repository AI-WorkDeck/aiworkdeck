# 插件云后端部署（addin.aiworkdeck.com）

官方托管的后端实例：Office 插件经 awdk_ 桥接连接。**浏览器 Web 客户端（h5 + LOWA 编辑器）
已于 2026-08-19 退役**（维护者拍板：裸露登录页令人困惑）——根路径 index.html 现在是一个
跳转 aiworkdeck.com 的静态页（原件备份为 `index.html.h5-retired-20260819`），
**更新部署时不要再铺 build:h5 / build:zetaoffice 产物**；`web/` 下的 assets/static/zetaoffice
是退役残留，留在原地无害，不要顺手清理（清理与否待单独拍板）。
部署形态与决策记录（2026-08-07，维护者拍板）：

| 决策项 | 结论 |
|---|---|
| 机器/域名 | 北京 ECS（地址见私有手册 EXTERNAL_SERVICES.md）/ addin.aiworkdeck.com（certbot 独立签，不进新加坡续期主控） |
| 数据库 | 既有 PostgreSQL 14 新建独立库 aiworkdeck_cloud + 源码编译 pgvector |
| 部署范围 | 后端 + 插件任务窗格静态页；h5 前端与 LOWA 编辑器 2026-08-19 起不再部署；不带 Python 附属服务（pptx/mineru/kokoro 云端不可用） |
| 进程管理 | systemd（aiworkdeck-cloud.service），专用系统账号 aiworkdeck |
| 会话存储 | 已改 DB 落库（UserSession，7 天滑动过期），重启不掉线 |

红线：与官网（PM2 :3000）、globalventure（:3001）、宝塔、MySQL 共机，
**既有站点与配置一个字都不动**，nginx 只新增 server 块。

## 服务器布局

```
/opt/aiworkdeck/cloud/
  backend.jar          <- mvn package 产物（本地构建，服务器不编译）
  env                  <- EnvironmentFile（0600），见 env.example
  data/                <- storage.local.root-path（文档文件）
  data/template.docx   <- 新建文档模板（repo docs/template.docx）
  home/                <- 服务账号 HOME（~/.aiworkdeck 状态文件落这里）
  acme/                <- certbot webroot
  web/                 <- index.html 为跳官网的静态重定向页（h5 已退役，见上）
  web/office-addin/    <- Office 插件任务窗格（office-addin 构建产物，见 office-addin.md）
  （/feedback-console/ 不在 web/ 下：维护者反馈控制台由 backend.jar 的
   classpath:/static/ 直接托管，nginx 有一条 location 反代给后端——
   更新它 = 正常更新后端 jar，见 nginx-addin.conf.example）
  web/zetaoffice/      <- 退役残留（原 h5 的 LOWA 引擎载荷），留置不清理
```

## 首次部署步骤（2026-08-07 实录见 PR 描述）

1. 本地构建（worktree 内，JDK 21）：
   ```bash
   cd backend && JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -B -DskipTests package
   #（历史步骤，2026-08-19 起不再执行：build:h5 / build:zetaoffice / fetch-lowa-assets）
   ```
2. 服务器准备（root）：
   - `useradd -r -m -d /opt/aiworkdeck/cloud/home aiworkdeck`
   - `apt-get install openjdk-21-jre-headless`
   - PostgreSQL：建库 aiworkdeck_cloud + 同名账号；pgvector 源码编译
     （`apt-get install postgresql-server-dev-14 build-essential git` →
     `git clone --branch v0.7.4 https://github.com/pgvector/pgvector` → `make && make install`，
     国内网络克隆失败时用 ghproxy 镜像）→ 库内 `CREATE EXTENSION vector;`
3. 上传产物到 /opt/aiworkdeck/cloud/（scp；目录属主 aiworkdeck）。
4. `cp env.example /opt/aiworkdeck/cloud/env` 填真实值，`chmod 600`。
   AWD_PLATFORM_KEY_SECRET 用 `openssl rand -base64 32` 现场生成。
5. nginx：http 块加 limit_req_zone（见 nginx-addin.conf.example 尾注），
   vhost 目录新增 addin.aiworkdeck.com.conf，`nginx -t && nginx -s reload`。
6. 证书：DNS A 记录 addin -> 北京 ECS（地址见私有手册 EXTERNAL_SERVICES.md）生效后
   `certbot certonly --webroot -w /opt/aiworkdeck/cloud/acme -d addin.aiworkdeck.com`。
   本域续期完全在北京机本地闭环（与 www/@ 的新加坡续期主控无关）。
7. `cp aiworkdeck-cloud.service /etc/systemd/system/` →
   `systemctl daemon-reload && systemctl enable --now aiworkdeck-cloud`。
8. 首启日志里取随机 admin 初始口令（`journalctl -u aiworkdeck-cloud | grep 初始口令`），
   登录 admin 页立即改密；在系统管理里将 AI 供应商设为平台通道。

## 验收清单（上线时全部实测过）

- 删掉 env 里的 AWD_PLATFORM_KEY_SECRET 重启一次，服务必须**拒绝启动**
  （PlatformAiKeyCipher 强不变式），恢复后再启。
- 公网 `POST /api/auth/awdk-login`（真实 awdk_）换 awdt_，再 `GET /api/projects/my` 通。
- 公网 `POST /api/auth/account-login/send-code`（真实手机号）收到短信；
  `POST /api/auth/account-login`（`{phone, code}`）换 awdt_ 通，错码回 code=1 且**不带 4010**。
  这两条与 awdk-login 共用 `security.awdk-login-enabled`，没有单独的开关。
- 转发用户地址（可选）：配了 `AWD_RELAY_SIG_SECRET` 后，用户在插件或手机上要验证码、登录、重设密码时，
  本服务器把用户地址签名后报给官网，官网按用户计次。
  - 配之前：用户地址由此报给官网，面向用户的隐私说明要先写明并生效，之后才在任何一台服务器上配这个变量。
  - 官网那边的变量名是 `AWD_RELAY_SECRET`，名字不同，**两边填同一个值**，至少 32 个字符（短了两边都按没配处理）。
    两边都按原样使用，首尾不要带空格或换行。官网还要把本服务器的出口地址写进来源名单 `AWD_RELAY_SOURCE_IPS`。
  - 确认生效：发一次验证码，看官网发码记录里 `relayed` 是否为 1。认了的请求官网不记日志。
  - 没生效看官网日志 `[relay] ignored: <原因>`（不含地址和签名）：`source` 本服务器的地址不在名单里（每分钟最多一条）；
    `signature_format` 签名头缺失或格式不对；`address_format` 地址格式不对；`timestamp` 两台机器的时钟差超过 60 秒；
    `signature` 签名不对，多半是两边密钥不一致；`replay` 签名用过。一条都没有且 `relayed` 不是 1：
    官网没配密钥或名单，或者本服务器没带（密钥没配或太短、取到的是内网或本机地址）。
  - 北京、新加坡云端均从同机 nginx 取用户地址：每个反代位置须用 `proxy_set_header X-Real-IP $remote_addr` 覆盖写入。
    cloud/case 的 RemoteIpValve 固定读 `X-Real-IP`、只信回环代理；`X-Forwarded-For` 不参与用户地址判定。
    nginx 前面若再加 CDN 或负载均衡，要先让 nginx 还原真实来源，否则报给官网的是 CDN 的地址。
- `GET /api/platform-ai/key/status` 回本账号额度（未分配额度=业务错误，不是 500）。
- `POST /api/auth/register` 被注册闸拒绝。
- 非 admin 的 awdt_ 访问 `/api/account/status` 被 MachineAccountGuard 挡下。
- Office 插件真机：设置页用手机号+验证码登录（默认地址已内置），发消息收到流式回复；
  「高级设置」里的 awdk_ Key 与设备令牌两条兜底路径也各走一遍。

## 日常运维

- 日志：`journalctl -u aiworkdeck-cloud -f`
- 内存：unit 模板是 `-Xmx3072m` + `MemoryMax=4096M`（2026-11 起；此前 1536m / 2560M）。
  依据是首次容量压测（2 核 8G，官网 + 云后端 + 案件库 + PostgreSQL 同机，模型为模拟服务）：
  旧值在 75 人同时活跃起反复出现 4–5 秒的全量回收停顿；3072m 下同样 200 人，
  最长 GC 停顿 4.9 秒 → 0.6 秒，AI 对话失败率 6.06% → 0.11%，项目列表 p95 3.7 秒 → 0.27 秒。
  `MemoryMax` 不能跟着堆只加一点：进程常驻内存实测比堆多约 0.85G（3072m 堆时峰值 3.9G），
  所以是 4096M。同机可用内存最低值相应从约 3.1G 降到约 1.5G。
  **已在跑的机器不会自动变**：改 `/etc/systemd/system/aiworkdeck-cloud.service` 后
  `systemctl daemon-reload && systemctl restart aiworkdeck-cloud`；改之前先 `free -m`
  确认同机其他进程（官网、案件库 2048M、数据库）之外还有余量。
- **部署含手机助理中转的版本（dev-board#2588）之前，两台云主机（北京 addin.aiworkdeck.com、新加坡
  addin.workdeck.ai）的 nginx 必须先加两段 location**：`/api/mobile/assignments/relay/` 与
  `/api/mobile/assistants`，内容照抄 `nginx-addin.conf.example`，要点是 `proxy_request_buffering off`
  与 `client_max_body_size 9m`（比后端 8 MB 的上限大一档，超限由后端回 413，手机立刻收到失败）。不加的话，超过 16KB 的对话会被 nginx 写进 `client_body_temp`，
  违反隐私政策「不存磁盘」。加完 `nginx -t && nginx -s reload`，再用
  `nginx -T | grep -c 'proxy_request_buffering off'` 核对（至少 2），然后才上 jar。
- **打开远程工作台（`mobile.relay.workbench-enabled`，dev-board#1918）之前**，两台云主机的 nginx 再加一段
  `/api/mobile/workbench/`，内容同上，照抄 `nginx-addin.conf.example`；上面的计数变为至少 3，
  `nginx -T | grep -c 'proxy_buffering off'` 也至少 3。电脑回来的对话走 `/api/mobile/assignments/relay/`，发给浏览器走这一段，
  少一段都会写进 nginx 的临时目录。顺序：nginx → 后端（开关关着）→ 打开开关。
- 内容安全检查记录与系统复核单的保存天数：`AWD_SAFETY_RECORD_RETENTION_DAYS`（即 `safety-records.retention-days`），默认 184，低于 180 按 180。各部署取值：
  - 国内站（云端与案件库）：部署带这项配置的版本时**显式写 180**；国内站新的隐私文字生效当天去掉这一行并重启，回到默认 184。
  - 国际站：写 180，长期保留，不改 184。
  - 自行部署：按所在法域的要求设置。

  重启后核对启动日志「内容安全检查记录与系统复核单保存 N 天」。
  系统复核单自结案起算、没结案的不删；满 30 天没结案每天 09:00（服务器时间）记一条 WARN，
  `journalctl -u aiworkdeck-cloud | grep 没有结案` 可查。
- 工具调用记录：`AWD_TOOL_CALL_RECORDS_ENABLED=false` 时本服务器不写 `user_activity_log` 的 `ai_tool` 行，默认照常写。
  各站按当前公布的隐私文字决定是否写入，取值见内部部署记录；改完重启，核对启动日志「工具调用记录：写入 / 不写入」。
  已写入的行不受影响，照常 180 天清理；内容安全检查记录与应用日志也不受影响。
- 手机个人助理回答的 AI 标识：`AWD_ASSISTANT_AIGC_LABEL_ENABLED=true`（即 `mobile.assistant.aigc-label-enabled`），默认关。
  **只写在官方国内云端**（北京 `addin.aiworkdeck.com`）的 `/opt/aiworkdeck/cloud/env`；国际站、案件库、预发和自行部署都不设。改完重启，核对两处：
  1. 启动日志是「手机助理回答的 AI 标识：写入，服务提供者 …」，名称与品牌的 `sites.cn.legal.aigcProducer` 一致。显示「不写入」时括号里有原因；
  2. 用测试账户在手机上问一句，`GET /api/mobile/assistant/conversations/{id}` 里这条回答有 `aigc`，其中 `ProduceID` 与 `mobile_assistant_turn.aigc_produce_id` 相同。

  关掉后新回答不再带标识，已有的保留。
- 手机项目摘要的内容审核：`AWD_ASSISTANT_SUMMARY_CHECK_ENABLED`（即 `mobile.assistant.summary-check-enabled`），默认关。
  **现行规则会误拦正常刑案摘要，用测试集校准之前任何服务器都不要打开**。核对启动日志「手机项目摘要的内容审核：打开 / 关闭」。
- 只认最新一版个人助理说明：`AWD_ASSISTANT_LATEST_CONSENT_ONLY`（即 `mobile.assistant.latest-consent-only`），默认关，新旧两版的同意都有效。
  打开后，同意旧版的人在手机上重新确认之前不能提问，电脑也不再为其生成摘要；已有摘要和对话不删，等待送到电脑的对话暂停、不作废（30 天过期照旧），助理随时可以停用。关掉并重启即恢复。
  核对启动日志「手机助理说明的版本：都认 … / 只认 …」。**什么时候打开由看板卡 dev-board#3088 定，不要提前打开。**
- **核对「官网已注销、后端还留着」的账号（只读）**：`GET /api/admin/closed-accounts`，北京、新加坡、案件库三处用法相同，要管理员会话。
  在服务器上走回环，不经公网：
  ```bash
  read -rs SID   # 管理员登录后的 sessionId，不进命令历史
  curl -s -H "X-Session-Id: $SID" http://127.0.0.1:9696/api/admin/closed-accounts   # 案件库端口 9797
  ```
  返回 `{"checked":核对过的账户关联数,"accounts":[{"userId":12,"lastActiveAt":"2026-12-20T09:30:00","rows":{"app_users":1,"account_binding":1,…}}]}`，只有账号编号与各表行数。
  `lastActiveAt` 是最近一次登录、使用或活动记录的时间（服务器时间），只有时间。为空或偏旧不等于没人在用：会话闲置 7 天会被清掉，活动记录也随注销通知删了。
  **列出来的账号可能仍有人在用**：自 dev-board#2701 起，后端读到官网注销通知会按 App 内注销同一套删除（含账号行与账户绑定），这种账号不会再出现在报告里；
  通知到达前绑定已被余额请求自愈清掉的账号也照删（凭 `dropped_account_binding`），同样不会出现在报告里。
  报告里剩下的是这一版之前注销的存量，或通知没收到的账号。它们的账号行还在，本人还能用手机验证码重新登录 App。`lastActiveAt` 在注销之后的，先别清。
  **服务器停机超过 5 天，恢复后要跑一次这份报告**：官网只保留注销通知 7 天，过期的通知后端收不到。
  判断依据是逐条拿 `account_binding` 的官网账户 id 问官网（内部记账口 `balance`），官网明确答「查无此账户」才列出；
  有一条问不清就不出报告。它不删任何东西，也没有对应的删除接口；要不要清理由人工看过再定。
  对官网不是完全只读：每个关联各问一次，官网会顺带刷新部分账户的积分快照；账号多时会慢。
  看不到的两类：关联行已经不在的账号（官网注销后，本人又在手机上读过一次余额，关联行就会被清掉）；不带 `user_id` 列的表里的数据（如项目里的文件内容）。
- **补上漏掉的注销：先数，再开（dev-board#2970）**。`ACCOUNT_CLOSED_LIST_ENABLED=true` 打开后，后端每小时读官网「已注销账户清单」，漏掉的注销按 App 内注销同一套删除。
  默认关。**第一次会把历史上注销过的账户全过一遍，删掉的账号找不回来**，打开前在每台服务器上先数一次：
  ```bash
  curl -s -H "X-Session-Id: $SID" http://127.0.0.1:9696/api/admin/closed-accounts/website-list   # 案件库端口 9797
  ```
  它只读，不改数据，也不需要先打开开关。返回 `{"listed":清单上的账户数,"accounts":会被注销的账号数,"linksOnly":只解除旧关联的人数,"projects":这些账号名下的项目数,"firmProjects":其中属于律所的,"hiddenWorkspaces":其中系统自建的个人工作区}`。
  `projects` 是会失去负责人的项目数，不是会被删的数：之后按 `ACCOUNT_DELETION_EXECUTION_ENABLED` 与归属规则处理。官网清单读不全就不给数字。数字与预期不符，先不要开。
- **取回桌面端删掉的云端备份（dev-board#3025）**：桌面端逐个文件删除的备份在云端保留 30 天，期间用户看不到、不占空间、不计费。
  只在用户本人要求时做。要管理员会话，在服务器上走回环；国内站、国际站、案件库用法相同（案件库端口 9797）。
  1. 找到账号编号 `userId`：在官网管理后台「用户」里找到这个人（手机号、邮箱打码显示，逐个点开看完整的）和官网账户 id，再按它查 `account_binding` 的 `user_id`；
     没有绑定官网账户的，看 `GET /api/admin/users`（编号、用户名、邮箱，没有手机号）。
  2. 看还有多少可以取回（只有份数、字节数和最早清除时间，没有文件名）：
     ```bash
     read -rs SID   # 管理员登录后的 sessionId，不进命令历史
     curl -s -H "X-Session-Id: $SID" "http://127.0.0.1:9696/api/admin/deleted-backups?userId=12"
     ```
     `removedFrom` 是这一组里最早要清除的时间（服务器时间）。空列表就是没有可取回的。
  3. 取回。`deviceId`、`projectKey` 用上一步返回的值，只取这一个项目；两项都不写就是该账号的全部：
     ```bash
     curl -s -H "X-Session-Id: $SID" -H 'Content-Type: application/json' \
       -d '{"userId":12,"deviceId":"…","projectKey":"…"}' http://127.0.0.1:9696/api/admin/deleted-backups/restore
     ```
     返回 `restoredFiles`、`restoredBytes`、`renamedFiles`（因同一位置已有文件而改名的份数，见下）、`missingFiles`（字节已不在存储里、取不回的份数）、`keepUntil`。
     `restoredFiles` 与上一步的份数对不上就停下来查，不要重复执行。
  4. 请用户退出桌面端，等手机上该电脑显示离线（电脑在线时手机只读电脑上的文件，不列云端备份），再在手机上打开这个项目，把文件逐个打开并保存出来；
     放回电脑上的项目文件夹后重新打开桌面端，会照常备份，不会留两份。

  取回后：文件重新计入占用；`keepUntil`（30 天）之前桌面端再发来的删除不生效，之后恢复正常，所以请用户在这之前把文件取走。
  取不回的情况：超过 30 天；用户关闭过云端备份、删除了整个项目或注销了账户；手机读取仍要求云存储可用（订阅或按量有效、已同意备份）。
  日志 `journalctl -u aiworkdeck-cloud | grep 'deleted cloud backups restored'` 有记录，不含文件名。
  取回的文件重新出现在手机上，同一个文件再上传时照常更新。桌面端发来的删除在 `keepUntil` 之前不生效，之后才和其他备份一样保留 30 天再删；关闭备份、删除整个项目、注销账户随时照常清除。
  **取回后同一位置又来了另一个文件**：新文件传成功的同时，取回的那份回到保留状态（手机上看不到、不计占用），从那一刻起再留 30 天；新文件没传成功，取回的那份照旧可见。
  **这时再次取回**：不覆盖新文件。取回的那份在文件名后加编号，如 `合同.pdf` 旁边多出 `合同 (2).pdf`，两份都能打开、都计占用；同一位置有几份可取回时，最近删的用原名。请告诉用户带编号的是旧的那份。
- **第一次换到带「保留 30 天」的版本（dev-board#3025）**：国内云端、国际云端、案件库各做一遍，三个库都有这张表。
  1. **备份**数据库，等 `pg_dump` 跑完再往下做：它运行期间一直占着表，加列会等不到锁。
  2. **加列，在换包之前单独做，旧版照常运行**（库名：云端 `aiworkdeck_cloud`，案件库 `aiworkdeck_case`）：
     ```bash
     sudo -u postgres psql -v ON_ERROR_STOP=1 aiworkdeck_cloud <<'SQL'
     SET lock_timeout = '2s';
     ALTER TABLE mobile_file_backup
       ADD COLUMN IF NOT EXISTS purge_after timestamp(6),
       ADD COLUMN IF NOT EXISTS keep_until timestamp(6);
     SQL
     ```
     报 `canceling statement due to lock timeout` 就是有人占着表：什么都没改，等 10 秒再跑一次，**不要去掉 2 秒上限**
     （等锁期间，手机和电脑读备份都会跟着卡住）。连续 5 次不成就停下，看是谁占着：
     ```bash
     sudo -u postgres psql aiworkdeck_cloud -c "select pid,state,xact_start,left(query,80) from pg_stat_activity where xact_start < now()-interval '2 seconds' order by xact_start"
     ```
  3. **核对两列**，应为两行，都是 `timestamp without time zone | 6 | YES`：
     ```bash
     sudo -u postgres psql aiworkdeck_cloud -Atc "select column_name,data_type,datetime_precision,is_nullable from information_schema.columns where table_name='mobile_file_backup' and column_name in ('purge_after','keep_until') order by 1"
     ```
     加列后，旧版每个数据库连接第一次存新备份可能失败一次，日志是 `cached plan must not change result type`；
     之后自己恢复，电脑下一轮会重传。不用重启旧版。
  4. **换包**：`systemctl stop`（不要只杀进程，`Restart=always` 5 秒后会拉起来），确认已退出，再覆盖 jar、启动：
     ```bash
     systemctl stop aiworkdeck-cloud
     systemctl show -p ActiveState -p MainPID -p ExecMainStatus aiworkdeck-cloud   # MainPID 必须是 0
     ss -ltnp | grep ':9696 '                                    # 必须没有输出
     install -m 644 <新包> /opt/aiworkdeck/cloud/backend.jar
     systemctl start aiworkdeck-cloud
     curl -fsS http://127.0.0.1:9696/api/health/ready            # 起来前会失败，每 5 秒重试
     ```
     停下后显示 `failed` 且 `ExecMainStatus=143` 是正常退出（Java 收到停止信号就回 143），跑一次 `systemctl reset-failed aiworkdeck-cloud` 再继续；
     是别的数字就先看日志。再跑一次第 3 步，类型不变。
     **这一次不要用带自动退回的换包脚本**（`awd-deploy-jar.py`、`swap-host.py`）：核对不过时它们会自己启动旧版，正好触发第 5 步说的清除。
  5. **退回**：新版启动过以后，**停服务，不启动旧版，向前修**。旧版每 60 秒清理一次待删备份，间隔写死在代码里，没有配置能停或拉长；
     它不认识这两列，一启动就会把保留中的备份全部清掉，取不回来。只加了列、还没启动过新版时，继续用旧版没有问题，两列留着不删。
- 更新后端（第一次换到带「保留 30 天」的版本见上一条）：本地重新 package → scp 覆盖 backend.jar → `systemctl restart aiworkdeck-cloud`
- **只为「登录失效时少重试」退回旧版**：这一项不动数据库、不加配置，把换包前留下的那份 `backend.jar` 放回去、重启服务即可，
  计数和记录都在内存里，重启就清空；桌面端不认识回话里新加的 `kind`、`retryAfterSeconds` 也照常工作，不用跟着退。
  换包前先确认手上留着正在跑的那一份，并看它早于哪些「启动过新版就不能退」的版本（见上面「保留 30 天」一条）：早于它们的不能直接退，只能向前修。
  退回后核对：`journalctl -u aiworkdeck-cloud` 里不再出现 `awdk-login refused`，桌面端手机同步连得上。案件库（case）同一个包，同样操作。

  **package 必须带 `-Djavacpp.platform=linux-x86_64`**：
  ```bash
  cd backend && JAVA_HOME=$(/usr/libexec/java_home -v 21) \
    mvn -B -DskipTests -Djavacpp.platform=linux-x86_64 package
  ```
  `javacv-platform` 不加这个属性会把**所有**平台的 natives 都打进去
  （windows / macosx / ios / ppc64le…），产物从 424 MB 涨到 1.04 GB。
  多出来的 600 MB 在 Linux 上一行都用不到，纯粹白传白占盘。
  产物大小可以当校验：和线上那份差不多（±1 MB）才对。

## 运维监控：就绪探针、回环指标、告警

三层，各管一段，不重复：

| 层 | 在哪 | 发现什么 |
|---|---|---|
| 跨机拨测 `site-probe.timer`（已有，2026-09-08 起，脚本在服务器 `/usr/local/sbin/site-probe.py`，不在本仓） | 北京 ⇄ 新加坡互探，每 2 分钟 | 整机/nginx/证书/进程挂了 |
| 公网就绪探针 `GET /api/health/ready` | 后端主端口，经既有 `location /api/` | 进程活着但数据库连不上、存储盘低于 2GB、正在关停 |
| 本机巡检 `awd-health-check.timer`（`deploy/ops/`） | 每分钟读回环管理端口 + 本机磁盘 | 5xx 比例、堆、连接池排队、磁盘余量、明细健康 |

两条告警都走同一个通道：阿里云通知模板 `SMS_512065498`（「站点${name}于${time}探测失败」）
+ Resend 邮件（可选）。

**就绪探针**：只回 `{"status":"UP"}` 或 503 `{"status":"DOWN"}`，不带组件名、路径、版本；
判据 = actuator `readiness` 组（readinessState、db、diskSpace@`storage.local.root-path`，
阈值 `AWD_HEALTH_DISK_MIN` 默认 2GB）。外部依赖（官网、网关、OSS）**刻意不算**——它们有
自己的拨测，放进来只会把别人的故障报成本实例 DOWN。

**回环指标**：cloud/case/prod 三个 profile 经 `spring.profiles.group` 自动带上
`application-ops.yml`，开一个**只绑 127.0.0.1** 的独立管理端口，默认 `"1" + server.port`
（addin 19696、case 19797，同机不撞；`AWD_MANAGEMENT_PORT` 可覆盖）。上面只有两个端点：
`/actuator/health`（带明细）与 `/actuator/prometheus`。主端口上不存在 `/actuator/**`。
**不要**把管理端口加进 nginx 或安全组；看指标就 ssh 上去 `curl -s 127.0.0.1:19696/actuator/prometheus`。
关键序列：`http_server_requests_seconds_count/sum{status,uri}`、`jvm_memory_used_bytes{area="heap"}`、
`jvm_threads_live_threads`、`hikaricp_connections_{active,pending,max}`、
`awd_sse_connections{stream="chat|desktop"}`、`awd_agent_runs_active`。
桌面版不带这些：管理端口关闭、指标不采（application.yml 默认值）。

**本机巡检**（零依赖 Python 3，`deploy/ops/awd-health-check.py`）：

| 检查 | 默认阈值 | 连续几轮才报 |
|---|---|---|
| `<实例>-health` | `/actuator/health` 非 UP 或不可达 | 2 |
| `<实例>-5xx` | 两轮之间 5xx ≥5 条且 ≥5%（不计 /actuator） | 2 |
| `<实例>-heap` | 堆占用 ≥90% `-Xmx` | 3 |
| `<实例>-dbpool` | Hikari 有线程在排队取连接 | 3 |
| `<标签>-disk` | 可用 <10% 或 <5GB | 2 |
| `<站点>-ai`（可选，`AWD_HC_AI_SITES`） | 官网 AI 网关 15 分钟内被拒 ≥3 条且 0 条成功 | 1（窗口自带去抖） |
| `AI 网关检查设置`（同上，启用后才有） | `AWD_HC_AI_SITES` 写错格式 | 2 |
| `zdr-<模型>` | `AWD_HC_ZDR_MODELS` 里的模型在 OpenRouter 上没有 ZDR 供应商，或清单拉取失败（默认不启用；每 24 小时查一次，故障时每天提醒一次） | 1 |
| `AWD_HC_HEARTBEATS` 里写的名称 | 别的机器上的每日任务超过 26 小时没往 OSS 报到，或读不到（默认不启用；用于备份的站外核对，见 `deploy/backup/offsite-verify/README.md`） | 30 |
| `报到检查设置`（同上，启用后才有） | `AWD_HC_HEARTBEATS` 或 `AWD_HC_HEARTBEAT_HOURS` 写错格式 | 30 |

报一次后保持安静直到恢复（恢复只发邮件，短信模板只有「失败」一种），持续故障每 6 小时再提醒。
`--dry-run` 只打印不发、不写状态；`--test` 发一条测试告警。阈值见 `deploy/ops/health-check.env.example`。

**官网 AI 网关**（dev-board#1783：11-17 国内站对所有 AI 请求回 503 `reconciliation_required`，页面照常、无人报警）：
被拒请求在写 `platform_ai_request` 之前就返回，库里没有痕迹，所以读的是 nginx 访问日志——不改官网代码，
按请求路径与状态码：2xx 成功，5xx/429 算平台侧拒绝，其余（402 额度不足、401、499 客户端断开）不计。
报过之后见到 1 条成功即恢复；没人再用时要 180 分钟内无被拒才算恢复，避免「被拒→用户走开→又来」来回报。
流式回复中途出错 nginx 仍记 200，这条检查看不到（那种不是「全拒」）。日志按天切，窗口跨零点会顺带读当天切出的
未压缩文件。国际站对话由桌面端直连 OpenRouter，官网只经手取 key（`/api/account/ai-key`），所以新加坡把它也计入。
北京的日志是 `0600 www`，动态用户读不到，需 drop-in 让巡检以 `www` 身份跑（仍是只读文件系统 + 自己的状态目录）：
```bash
mkdir -p /etc/systemd/system/awd-health-check.service.d
printf '[Service]\nUser=www\n' > /etc/systemd/system/awd-health-check.service.d/ai-log.conf
systemctl daemon-reload
```
离线自测：`python3 -I deploy/ops/awd-health-check_test.py`。已经装着旧版的机器换新版，照 `deploy/ops/health-check-upgrade.md`。

安装（每台跑后端的机器各一次，root）：
```bash
install -m 0755 deploy/ops/awd-health-check.py /usr/local/sbin/
install -m 0644 deploy/ops/awd-health-check.{service,timer} /etc/systemd/system/
install -m 0600 deploy/ops/health-check.env.example /etc/aiworkdeck/health-check.env  # 再填手机号/目标
# 先看一眼判定。设置要由系统加载，直接运行程序读不到
systemd-run --quiet --pipe --wait --collect -p EnvironmentFile=-/opt/aiworkdeck/cloud/env \
  -p EnvironmentFile=/etc/aiworkdeck/health-check.env /usr/bin/python3 /usr/local/sbin/awd-health-check.py --dry-run
systemctl daemon-reload && systemctl enable --now awd-health-check.timer
systemctl start awd-health-check && journalctl -u awd-health-check -n 30
```
再在两台机的 `/etc/aiworkdeck/site-probe.json` 里给对方加一条就绪探针 URL
（`https://addin.aiworkdeck.com/api/health/ready`、`https://case.aiworkdeck.com/api/health/ready`、
`https://addin.workdeck.ai/api/health/ready`），让既有拨测在 503 时也报警——字段照该文件里已有条目抄。

## 手机影像云中转的 OSS 存储（dev-board#236）

- blob 不再落 ECS 本地盘，走平台私有桶：北京 `awd-mobile-relay`（cn-beijing），
  国际站 `awd-mobile-relay-intl`（ap-southeast-1，国际站账号）。`mobile-relay/` 前缀生命周期 35 天
  过期 + 7 天清失败分片，`mobile-backup/` 持久备份不设自动过期。生命周期仅为中转兜底——主删除机制仍是桌面端 ACK 即删（代码 TTL 30 天次之）。
- RAM 子用户 `awd-mobile-relay`：仅该桶 Get/Put/Delete/List/HeadObject + GetBucketStat + GetBucketLifecycle，
  secret 位置见 EXTERNAL_SERVICES.md §1.1。
- 开关与凭证 = env 里的 `MOBILE_RELAY_OSS_*` 五项（见 env.example）；不配即回落本地盘
  （desktop/团队服务器形态）。enabled=true 而配置不全会拒绝启动，属刻意设计。
- 历史大文件分块可由桌面端直接从桶下载，省服务器出网流量（dev-board#2939，`MOBILE_RELAY_OSS_DIRECT_*`，默认关）。打开前依次做完：
  桶绑自定义域名并配 https 证书；该域名写进该站全部隐私文件和品牌的 `sites.<id>.hosts.fileDownloads`，随桌面版发出；
  在测试桶实测 V4 签名、响应头覆盖与子用户权限；影子计量对直连失败后改经服务器的同一块会记两次，先改掉。
  `MOBILE_RELAY_OSS_DIRECT_REGION` 只写地域本身（`cn-beijing`），带 `oss-` 前缀会拒绝启动。已发布的旧版桌面端不认识这个接口，照旧经服务器下载。
- 持久备份的第二份副本（dev-board#3176，`MOBILE_BACKUP_COPY_*`，默认全关，还没有哪台服务器打开）。放在另一个私有桶，键名和原件相同，只复制 `mobile-backup/`。
  打开的次序：先把凭据表导出到数据库以外（整库恢复后要重放，这一步还没做）→ 建桶和两个子用户 → 在测试桶走通 → 开 `MOBILE_BACKUP_COPY_ENABLED`（清除和对账）→ 看过一轮对账 → 再开 `MOBILE_BACKUP_COPY_COPY_ENABLED`（复制）。只开复制会拒绝启动。
  两个子用户权限分开：复制用的，原桶只读，副本桶只能写入和读取，不能删；清除用的，副本桶只能列出、读取、删除，碰不到原桶。和中转区那把也不能相同，同一把会拒绝启动。
  日志里 `dev-board#3176` 开头的 ERROR 要看：对账有数字不为 0、复制或删除失败、一轮删了 100 份以上。
  要停就先关复制，等副本清空再关清除；清除关掉以后，用户删除的文件副本会一直留着。
- 存量本地 blob 无需搬迁：storagePath 以 `/` 开头的旧行走双读兼容，最迟 30 天被
  ACK/TTL 消化。
  （会话已 DB 落库，重启不掉浏览器登录态）
- **国际站实例（addin.workdeck.ai，新加坡机）env 必须配 `AI_ACCOUNT_BASE_URL=https://www.workdeck.ai`**：
  `ai.account.base-url` 的代码默认值是国内站 `https://www.aiworkdeck.com`，application-cloud.yml 不覆盖。
  漏配的表现是国际站邮箱账号在插件里登录被回「当前站点不支持邮箱方式」（官网 `mail_not_supported_on_site`），
  2026-09-16 实测（dev-board#695）。北京实例保持默认。
- 更新插件任务窗格：office-addin `npm run build:deploy -- --url https://addin.aiworkdeck.com/office-addin`
  → 覆盖 web/office-addin/（**不要**动 web/ 根下的重定向 index.html，也不要再铺 h5）
- DB 备份：`sudo -u postgres pg_dump aiworkdeck_cloud | gzip > /root/backup/...`（建议进 cron）

## 插件跨文件读写（dev-board#717-720，spec `docs/superpowers/specs/2026-09-18-addin-cross-file-design.md`）

插件里的 AI 多了五个参考来源（打开着的文档 / 桌面端项目 / 云端项目 / 官方案件库 / 关联的
GitHub·Gitee 仓库）。**前三个不需要任何部署动作**（窗格登记簿与参考请求登记簿都是进程内存，
门铃流走既有的 `location /api/`）；要配的只有案件库与 git 令牌两项，见 env.example 尾部。

| 项 | 北京 addin | 新加坡 addin | case 实例 |
|---|---|---|---|
| `AWD_REF_INTERNAL_SECRET` | 配，**与 case 同值** | 不配 | 配，与北京 addin 同值 |
| `AWD_REF_CASE_BASE_URL` | `http://127.0.0.1:9797` | 不配 | 不配（它是被问的那一方） |
| `AWD_GIT_TOKEN_SECRET` | 配（独立新生成） | 配（独立新生成） | 不配（案件库不跑插件对话） |

- **国际站没有案件库**：两项不配 = `CaseRefClient.configured()` 为假，`CaseLibrarySource`
  整块缺席，**一次请求都不发**，模型的候选清单里干脆没有这个来源。
- **密钥不许复用**：`AWD_REF_INTERNAL_SECRET` 与 TRANSFER_BILLING_SECRET /
  MOBILE_BILLING_SECRET / COLLAB_DIRECTORY_SECRET 是四把；`AWD_GIT_TOKEN_SECRET` 与
  `AWD_PLATFORM_KEY_SECRET` 是两把。`AWD_GIT_TOKEN_SECRET` 换值 = 存量令牌密文全部解不开
  （用户要重新填一次令牌），迁移换机必须原样带走。
- **nginx：门铃流不用改。** `GET /api/mobile/desktop/stream` 落在既有的
  `location /api/` 上，那里已经是 `proxy_buffering off` + `proxy_read_timeout 3600s`，
  正是 SSE 要的两条；后端另外回 `X-Accel-Buffering: no` 双保险。
- **nginx：两侧各加一条 404 兜底**（见两份 `nginx-*.conf.example`，addin 侧与 case 侧
  都要有；`^~` 不可省，否则会被后面更短的 `location /api/` 抢走）：
  ```nginx
  location ^~ /api/internal/ { return 404; }
  ```
  `/api/internal/ref/{list,read}` 只许从回环进（addin 与 case 同机，走 127.0.0.1:9797 不经
  nginx）。case 侧应用层有四道闸（本实例不提供 / 密钥未配 / 密钥不符 / 来源不是回环，
  **四种都回裸 404**），nginx 这条是第五道，也让公网上的探测面与其余路径长得一模一样。
  addin 侧本来就不提供这对端点（`ref.internal.serve` 只在 case profile 打开，
  配了 `AWD_REF_INTERNAL_SECRET` 也不会把它打开——那把密钥在 addin 上只当出站头用），
  这条规则是给「万一哪天有人把 case profile 的 jar 挂到这台 nginx 后面」留的。
- **更新顺序**：case 实例先上（内部口先在，addin 问过去才有人应），再上 addin 实例，
  最后铺插件静态包（`npm run build:deploy -- --url …`，见上面「更新插件任务窗格」那条）。反过来只是这段时间里
  案件库来源暂时不可用，不会坏别的来源。
- **验收**（上线后各跑一次）：
  - `curl -s -o /dev/null -w '%{http_code}\n' https://case.aiworkdeck.com/api/internal/ref/list -X POST`
    → **404**（nginx 兜底；带不带 `X-Internal-Secret` 都一样）。
  - 在案件库那台上 `curl -X POST http://127.0.0.1:9797/api/internal/ref/list -H 'X-Internal-Secret: <值>'
    -H 'Content-Type: application/json' -d '{"externalAccountId":"<官网账号 id>"}'` → `{"code":0,...}`；
    故意写错密钥 → **404**（不是 401/403，刻意的）。
  - 插件里问一句「项目里有哪些文件可以参考」，`ref_list` 至少列出云端项目那一档；
    桌面端开着时 `desk:` 那一档也在（桌面端要跟着发版才有门铃流，旧版桌面端会被明确说成
    「还没有与云端建立常连（多半是版本较旧）」，不是「离线」）。
