# 服务器增量备份

设计与依据见 dev-board#2940。脚本只用 Python 标准库，要求 Python 3.6 以上。
**当前状态：用合成数据在两站的 OSS 测试桶上备份、恢复过，还没有装到任何服务器，也没有写过正式桶。**

| 文件 | 用途 |
|---|---|
| `awd-inc-backup.py` | 备份、恢复、核对、查规则、量过期延迟 |
| `awd-inc-backup-db.sh` | 导出 PostgreSQL，带上官网和其他 SQLite 库的最新快照，由备份脚本先调用 |
| `check-rule-overlap.py` | 往桶里写过期规则之前，查规则有没有写重叠 |
| `awd-inc-backup.service`、`.timer` | 每晚北京 04:05，见「开始时间」 |
| `awd-inc-backup-alert.py`、`.service` | 备份失败时发邮件和短信，由备份服务的 `OnFailure` 触发。看板库快照失败也用它 |
| `sqlite-snapshot/` | 给一个正在用的 SQLite 库每晚做一份快照。北京的看板库用，新备份启用前先让旧备份带上它 |
| `offsite-verify/` | 站外每天的核对：定时任务、告警，和发现它自己停了的办法 |
| `offsite-alert/` | 旧备份的告警改后的文件，附写入和还原步骤 |
| `offsite-roles/` | 旧备份脚本改后的两份：角色只导我们自己的，不带口令。附写入、核对、还原步骤 |
| `config.example.json` | 配置样例。真实目录和桶名不进仓库 |
| `fake_oss.py`、`awd-inc-backup_test.py`、`check-rule-overlap_test.py`、`awd-inc-backup-alert_test.py` | 测试 |

## 不能改的几条

- **分片阈值 100 MiB、分片 64 MiB 写死。** 分片上传的 ETag 随切法变。改了之后，同一内容续期会得到另一个 ETag，站外核对会当成「内容被换过」。
- **上传正文按小块发，不要改回整块。** Python 把超时算在一次 `sendall` 的全部数据上：100 MiB 一次发出，线路低于约 0.9 MB/s 就会在 120 秒时断开，重试也一样，整次备份失败。
- **上传完成后必须比对整文件 CRC64**，对不上就不记状态、不写 `DONE`。OSS 没返回 CRC64 也算失败。
- **正式桶只接受 20/4/5 和 19/4/4**（过期 / 再留 / 续期天数）。其他天数只有名字含 `test` 的桶能用。
- **`rules_file` 必须是从桶里读回来的规则，不是打算设的规则。** 过期、旧版本、7 天清未完成分片、清失效删除标记，四条都要启用并盖住新目录，缺一条就一个字节也不上传。
- **`PG_DATABASES` 写明要导出的数据库，不写就失败。** 同一台服务器上可能有其他项目的数据库，不能整机全导。名字只能用字母、数字、`_`、`-`，用空格隔开；写错、写重、写了本机没有的库，都算失败。
- **服务器上新增了我们自己的数据库，要同时加进 `PG_DATABASES`，否则不会备份，备份也不会报错。** 日志里有「导几个、本机共几个」，可以对一下。
- **`PG_ROLES` 写明我们的服务登录数据库用的账号，不写就失败。** 只靠对所有人开放的权限访问的账号，数据库里没有记录，脚本自己找不出来。写了的一定进角色清单，本机没有这个账号就失败。写 `postgres` 可以，但它每台服务器都有，不进清单。
- **两台服务器现在的值**（2026-12-31 上机核过角色、角色组、授权和表空间）：

  | | `PG_DATABASES` | `PG_ROLES` |
  |---|---|---|
  | 新加坡 | `aiworkdeck_cloud` | `aiworkdeck_cloud` |
  | 北京 | `aiworkdeck_cloud aiworkdeck_case` | `aiworkdeck_cloud aiworkdeck_case` |

  服务实际用哪个账号登录，没有直接核到，只有旁证：连着这些库的只有同名角色。
- **我们的角色属于清单外的角色组，或被授了 `postgres`，备份会失败并写明是哪个。** 是我们的角色组，就加进 `PG_ROLES`；是其他项目的，或是 `postgres`，先查清为什么授，不要绕过。
- **不许改回 `pg_dumpall --globals-only`。** 它会带上同机其他项目的角色名和密码哈希。`pg-roles.sql` 只写点名的库用到的角色和必要属性，**没有口令**。
- **每次往桶里写过期规则，先跑 `python3 -I check-rule-overlap.py 规则.xml`，不通过就不写。** 它只放行现有规则文件用到的写法：一条规则一个 `Prefix`、`Status` 是 `Enabled`，`Expiration` 里只写 `Days` 或 `ExpiredObjectDeleteMarker` 其中一项。`Filter`、`Not`、`Tag`、`Date` 和不认识的标签一律不通过。 「清失效删除标记」和「按天过期」在 OSS 里都算过期动作，不能写进同一条规则，前缀重叠时默认拒收（`Overlap for same action type Expiration`），所以要带请求头 `x-oss-allow-same-action-overlap: true`。带了它，写错的重叠规则 OSS 也照收，只能靠这一步拦。规则整份一次替换，写完读回核对。
- **先导数据库，后扫文件；Git 仓库先读引用，后读对象；引用里先读 `refs/`，后读 `packed-refs`。**
- **读三次都在变的文件，算备份失败**，文件名记在 `state_dir` 的 `unsettled-file.txt`，日志里不写。确实一直在写、写坏一点也无妨的（如日志），在该来源的 `allow_unstable` 里写明路径，写法同 `exclude`；放行的个数记进 `DONE`，`verify` 每天告警。超过 100 MiB 的不放行。
- **正在用的 SQLite 库（连同 `-wal`、`-shm`）必须写进 `exclude`，另走快照。** 主文件和 `-wal` 分开读，各自读得稳，合起来也可能是坏的，脚本查不出来。官网的 `data/` 下有两个：`awd.db` 有每晚快照；`appstore-sandbox.sqlite`（App Store 沙盒测试购买记录）没有快照，排除后就不在备份里。
- **其他正在用的 SQLite 库**，用 `sqlite-snapshot/` 每晚做快照，再写进 `SQLITE_MORE_SNAPSHOTS="名称=/快照目录"`，多个用空格隔开，内容进 `db/名称.db.gz`。写了却没有 26 小时以内的快照，当晚算失败。快照目录在受备目录里的，要同时写进 `exclude`。
- **官网快照取最新的一份，手动做的也算。** 本机留的是最近 14 **份**，不是 14 天：发布前手动做的也占名额，发布多的时候本机可能只回得到一两天前。14 份不要改大，它是隐私政策保留期的一部分。要回到更早的某一晚，从站外备份取。
- **`verify` 出的超期清单只给本脚本写的对象标 `yes`。** 目录里有不认识的对象，或快照文件被改写过，整份清单都标 `NO`。
- **告警里不放日志。** 日志里有数据库名，同机还有其他项目。邮件只写主机、服务名、时间、退出码和查看命令；短信模板只有名称和时间两处可填，写不下主机和退出码。
- **脚本不删桶里任何东西。** 没人用的内容不再续期，自己到期。
- `manifest.json` 有文件名，不出本站。站外只读 `blobs.idx` 和 `DONE`。

## 用法

密钥只从环境变量取：`OSS_ACCESS_KEY_ID`、`OSS_ACCESS_KEY_SECRET`，临时凭据另加 `OSS_SECURITY_TOKEN`。

```bash
T="python3 -I awd-inc-backup.py"
python3 -I check-rule-overlap.py 规则.xml && 写入命令   # 往桶里写过期规则，用 && 连起来，不通过就不会写
$T rules   --config C --xml 读回的规则.xml      # 往新目录写之前先过这一条
$T backup  --config C
$T restore --config C --list
$T restore --config C --snapshot 20270101T203000Z --out 空目录 --check --report 报告.json
$T restore --config C --path cloud/data/projects/12 --out 空目录    # 只取一部分
$T restore --config C --sample 200               # 每月抽查：下载核哈希，不留文件
$T verify  --config C --overdue-out 超期.tsv     # 在服务器之外跑，每天一次
```

退出码 0 表示正常。`restore` 只要缺一个文件就返回 1，并在报告里列全。
`state_dir` 必须只有自己能读写（700）。`work_dir` 放导出的数据库、清单和抽查的内容，不设就用 `state_dir`，不会落到系统的 `/tmp`；要留得下最大的一个文件。
配置里的 `notify` 是可选的发送命令，标题作为最后一个参数，正文走标准输入；不设就只打印。
`verify` 由站外的 Mac 每天跑，正常时不发消息；它自己停了由服务器告警，见 `offsite-verify/README.md`。

`exclude` 从 `base` 起逐级匹配，只排除写明的那个位置，不会误伤用户在别处的同名文件。

## 开始时间

每晚北京 04:05，两站相同：

- 晚于旧备份（北京 03:30、新加坡 03:50，各跑不到一分钟）、官网快照和本机打包，不抢磁盘和网络，也能带上当晚的官网快照。
- 北京 04:00 有赠送额度到期的任务，04:05 在它之后。新加坡的在 04:30，04:05 开始有 25 分钟的余量。
- 两台 05:30 都有遥测清理，前面有 85 分钟。平时每晚只传有变化的内容。
- 上面这些任务主要写数据库，备份读的是快照或 `pg_dump` 的一致数据，**撞上了也不会读坏**，错开只是为了不抢负载。

两台凌晨还有哪些任务（2027-01-01 只读查到的，北京时间；改了定时要改这里）：

| | 新加坡 | 北京 |
|---|---|---|
| 04:05 以前 | 02:20 更新 IP 库；03:30 官网快照；03:40 本机打包；03:50 旧备份 | 02:50 看板库快照；03:00 官网快照；03:10 本机打包；03:30 旧备份；04:00 额度到期 |
| 04:05 以后 | **04:17 审计归档，每天都有**；每月 1 日 04:17、04:23 更新 IP 段并重载 nginx；04:30 额度到期；05:30 遥测清理 | 05:30 遥测清理 |
| 每小时 | :27 对账；:37 从北京同步插件 | :17 对账和安装包镜像同步；:25 插件导出 |
| 系统自己的 | 00:00 日志轮转；06:22 前后系统更新 | 00:00 日志轮转；06:10 前后系统更新 |

- 新加坡的 04:17、04:30、:27、:37 和北京的 :17、:25 都落在 04:05 之后，备份跑得久就会同时跑。各任务用多久没有量过。
- 新加坡还有不归我们管的定时任务，没有盘点，几点跑、占多少资源不清楚。首晚看着跑时留意负载。

**首晚要传全部内容，用多久没有数据**，要看着跑；跑过 05:30 不用停，过了 08:00 则当天的过期清理已经开始，记下来报给派单的人。首晚避开新加坡每月 1 日，那天凌晨还要更新 IP 段。

## 几类特殊内容怎么处理

- **链接**：只记它指向哪里，不跟进去。指向目录之外的，外面的内容不在备份里。恢复时最后按原来的指向重建，不检查目标在不在。
- **Git 仓库**：目录里同时有 `HEAD`、`objects`、`refs` 的就按仓库读，先引用后对象；读的时候正好在整理，就从头再读，最多三次。不带锁文件和没写完的临时文件。`restore --check` 会对恢复出来的每个仓库跑 `git fsck --full`。
- **小的库文件**：正在写的 SQLite 必须走快照（见上）。没有人在写的，按普通文件备。浏览器组件自己建的 `.pki` 里是密钥库，不备，会重新生成。
- **可以重新生成的缓存**：`.cache`（浏览器组件和字体缓存，每份约 1 GB）和 `data/.ocr-cache` 不备。
- **程序包**：`backend.jar` 和它的旧版 `backend.jar.pre-*`、`backend.jar.new` 不备。恢复时按那台机器当时用的提交重新构建，步骤见 `.claude/agents/eng-infra.md` 的服务器发版一节。
- **服务器的 `env` 等配置不备**，里面是密钥，另行保管。

## 把数据库恢复到新服务器

`db/` 目录里：`pg-roles.sql` 是角色清单，`pg-库名.dump` 是数据，`pg-库名.rows` 是备份时各表的行数。用数据库超级用户执行：

0. 先给新机器的 PostgreSQL 装上 pgvector，版本不低于原服务器（原服务器上用 `select extversion from pg_extension where extname = 'vector'` 看）。我们三个库都用了 `vector` 扩展，备份里只有「启用它」这一句，没有扩展本身；没装，第 4 步会停在 `CREATE EXTENSION`。
   Ubuntu 22.04 自带的源里没有 pgvector，PostgreSQL 官方的 apt 源里有，包名是 `postgresql-主版本号-pgvector`。装好后 `select 1 from pg_available_extensions where name = 'vector'` 应返回一行。
1. `psql -X -v ON_ERROR_STOP=1 -d postgres -f pg-roles.sql`。先建角色，否则下一步会因为找不到所有者而失败。服务器上已经有这些角色的，跳过这一步。
2. 给要登录的角色设口令：`psql -d postgres` 里用 `\password 角色名`，名字里有大写、空格或横杠的要加双引号。口令从服务器自己的配置里取，备份里没有。整台机器丢失、原配置也不在时，新设一个口令，同时写进 PostgreSQL 和新机的服务配置，两处一致即可。
3. 打开 `pg-roles.sql` 看末尾，执行时不会提示：有 `also has its own settings` 的，按那里列的参数名用 `ALTER ROLE … SET` 补上，值不在备份里。只对某个库生效的设置不用补，下一步会带回来。
4. `pg_restore --exit-on-error -C -d postgres pg-库名.dump`。`-C` 连库一起建，库的所有者、授权和设置才会回来；目标库必须还不存在。
5. 用应用的账号连一次，各表行数和 `pg-库名.rows` 对上，再做下一节。

角色清单包括：`PG_ROLES` 写明的账号、库和对象的所有者、被授权的角色、在这些库里有单独设置的角色，以及它们的成员。

## 失败告警

`awd-inc-backup-alert.py` 不带参数时报增量备份，带上服务名时报那个服务，目前认得 `awd-inc-backup.service` 和 `awd-sqlite-snapshot.service`。装在 `/opt/aiworkdeck/ops/`，用服务器上已有的 `/usr/local/sbin/site-probe.py` 发送，收件人和密钥都沿用它的配置。
每个通道的结果写进告警自己的日志（`journalctl -u awd-inc-backup-alert`），`FAILED` 就是没发出去；有一个没发出去，告警服务就显示失败。一个通道出错不影响另一个。

只有返回值恰好是 `True` 才算发出去，返回文字、数字等别的一律算失败。2026-12-31 上机看过 `site-probe.py`（SHA-256 `0200dbbc035fb095a47670365abc056b7a03eeb4e46009fbb745c4623b08ba27`）：`send_mail`、`send_sms` 成功返回 `True`，缺配置、网络或服务商出错都返回 `False`。
**`True` 只表示服务商收下了，不表示送到了人。**

**启用的前提：** 服务器上的 `site-probe.py` 还是上面那一份。换过的，先看这两个函数的函数体（不看配置和密钥），确认成功时仍返回 `True`。再按下面跑一次 `--test`，由收件人确认收到。

把 `awd-inc-backup-alert.service` 装到 `/etc/systemd/system/`，`systemctl daemon-reload`。启用备份之前先跑一次 `python3 -I /opt/aiworkdeck/ops/awd-inc-backup-alert.py --test`，它真发一封测试邮件，不发短信。

服务器断电、定时器没启用时不会有这个告警，要靠站外每天的 `verify`。

## 恢复数据库之后：先补做注销，再开放（dev-board#2715）

旧备份不知道备份之后有人注销、有项目换了负责人。直接开放，已删的账号和内容就回来了。后端把每次注销和换负责人另记在数据库之外的登记文件里（`ACCOUNT_DELETION_LEDGER_FILE`）。数据库比登记文件旧时，后端拒绝启动，并写明缺哪些。

**登记文件怎么放**

- 单独放一个目录，后端账号可写，**不要放在会随备份一起恢复的目录里**（`data/`、`home/`、案件库的数据根）。旧文件盖掉新文件，就没有依据补做了。
- 目录要先建好。后端不自己建：目录不在，多半是磁盘没挂上，这时停止删除并记错误日志。
- 另存一份到服务器之外，和数据库备份分开保管。它只有编号、时间和状态，没有姓名和内容，文件路径只记哈希值，但仍是个人信息，只给需要的人看。
- 恢复时用**最新**的那份，不用和数据库同一批的那份。
- 文件不在、是空的、第一行不完整，或者是一份旧的（数据库里已经开始删的注销，它不知道），后端都会拒绝启动。换上最新的那份即可。正常断电不会触发：每分钟执行的清理动手之前一定先写进文件，其余落后的，启动后自动补齐。

**步骤**

1. 停后端、停数据库备份、停官网写入。留好当前的登记文件。
2. 用系统防火墙挡住后端账号的全部出网，只放行数据库和本站的对象存储地址，并实际试一次，确认外网不通。后端的隔离开关只拒绝请求、停定时任务，**挡不住启动时就会出网的代码**。
3. 数据库、`repos-daily`（Git 与记忆目录）、文件目录和官网库 `website.db` 用**同一批次**恢复。只恢复数据库，或各用各的批次，都会让已删的内容从另一处回来；登记文件里也没有「备份之后才搬走、还没删掉」的文件路径，混用批次就找不到它们。
4. 环境里设 `ACCOUNT_RESTORE_ISOLATED=true`，启动后端。它对所有请求回 503，每分钟补做一轮：先换负责人，再重做注销和清理，最后核对。
   以前执行过删除的服务器，`ACCOUNT_DELETION_EXECUTION_ENABLED` 也要开着，否则报告会提示。
   补做期间不问官网。删文件引起的用量变化只记在本机，恢复出网后再照常结算。
5. 看登记文件旁边的 `<登记文件>.replay.json`：
   - `complete: true`：全部补做并核对过，可以开放。
   - `waiting`：还在做，下一轮会再试。一直停在 `BLOCKED` 的，后面写着异常类名，常见原因是对象存储不通、权限不够或桶开了版本控制；原因不除就不会开放，出事前就 `BLOCKED` 的也一样，平时要及时处理。
   - `problems`：要人处理。常见的是编号已经属于别人（不会删，也不会开放）、还有行或文件没清掉。处理完等下一轮。
     写着 `when it was made is not known` 的，是账号的创建时间在数据库或登记文件里为空，不能确认是不是同一个人，所以不删。由人核实；确是同一个人的，把两边的创建时间补成一致（文件里是 `checkpoint.accountCreated`，写法与库里相同，不带时区），再等下一轮。
     留给人核的文件，在登记文件里只有路径的 SHA-256（`sha256:` 开头，按存储根或数据目录下的相对路径算）；数据库里还有记录的，仍显示原路径。
   - `ownerless`：新负责人不在这份备份里的项目。不挡开放，开放后无人能编辑，要由人指定负责人。
6. `complete` 为 `true` 后，停后端，去掉 `ACCOUNT_RESTORE_ISOLATED`，恢复出网，再启动。没补做完就去掉开关，后端会拒绝启动。**不要**靠删登记文件或清空它的配置来绕过。
7. 确认正常后，再恢复数据库备份和官网写入。

登记文件本身坏了：

- 末尾只有半行（写到一半断电，或副本没传完）。平时启动，现在的库里有这一条、会原样补写的，就截掉重写，并记一条警告。隔离恢复时，或库里没有这一条时，后端拒绝启动，文件一个字节都不动：账号先删、名单后写，这半行可能是某次注销唯一的记录。换上完整的副本；没有副本，就由人看这半行里的编号，核对那次注销或换负责人，处理好再把它补全或去掉。
- 其他读不懂的行会写明行号并停下，换上最近一份好的，或由人修好。

**补不回来的**

- 单独删除的案卷（不是因为注销）不在登记文件里，会随旧备份回来。
- 注销和换负责人都是先在数据库里提交，紧接着写登记文件；当时没写成的，每分钟再写一次。在写成之前服务器损坏，恢复旧备份后这一次就补不回来：注销的账号会回来，项目会回到原负责人名下。账号本身在写文件之前就已经删了。之后每分钟执行的清理（文件、项目、对象存储）不同，一定先写入文件再删。
- 备份之后新建、又没有注销的账号，恢复后就没有了，它的编号可能再发给别人。

## 备份清单：决定注销登记何时能删（dev-board#2715）

注销登记要留到覆盖这个人的最后一份备份到期，再过 30 日。后端从 `ACCOUNT_DELETION_BACKUP_LIST` 指的文件里读有哪些备份：

```json
{"listedAt": "2027-01-20T01:00:00Z", "complete": true,
 "backups": [{"name": "pg-20270119", "takenAt": "2027-01-18T20:30:00Z", "expiresAt": "2027-02-11T20:30:00Z"}]}
```

- 每一处备份都要列：每晚的数据库和目录、官网库、手动快照、临时迁移备份。漏一份，登记就可能删早。列不全时写 `"complete": false`。
- `expiresAt` 写实际彻底清除的时间，含对象存储的旧版本保留期。不会自己到期的不写 `expiresAt`，被它覆盖的登记就一直留着。
- 至少每 7 天更新一次；先写临时文件再改名。文件缺失、读不懂、不完整或过旧时，后端什么都不删。
- 本目录的脚本**还不会**生成这份清单。生成之前不要设这一项，登记会一直保留。

## 身份

都限到目录或单个文件。`SITE-inc` 是配置里的 `prefix`，`SITE-verify/heartbeat` 是报到文件，在备份目录之外。

| 身份 | 权限 | 放在哪 |
|---|---|---|
| 备份 | 只有 `oss:PutObject`，只限备份目录 | 服务器 |
| 站外核对 | 列举、读过期规则；读只限备份目录里的 `blobs.idx`、`DONE`；写只限报到文件 | 核对用的机器 |
| 看报到 | 只有 `oss:GetObject`，只限报到文件 | 服务器，和备份身份分开 |
| 同站恢复 | `oss:ListObjects`、`oss:ListObjectVersions` 给桶；`oss:GetObject`、`oss:GetObjectVersion` 只限 `BUCKET/SITE-inc/*` | 不存放，每次签发，限时 |

前三个的策略原文。`SITE-inc/*` 的斜杠不能漏，漏了会连带 `SITE-inc` 开头的别的目录；报到文件不带通配符。

备份：

```json
{"Version": "1", "Statement": [
  {"Effect": "Allow", "Action": "oss:PutObject", "Resource": "acs:oss:*:*:BUCKET/SITE-inc/*"}]}
```

站外核对：

```json
{"Version": "1", "Statement": [
  {"Effect": "Allow", "Action": ["oss:ListObjects", "oss:ListObjectVersions", "oss:GetBucketLifecycle"],
   "Resource": "acs:oss:*:*:BUCKET"},
  {"Effect": "Allow", "Action": "oss:GetObject",
   "Resource": ["acs:oss:*:*:BUCKET/SITE-inc/snapshots/*/blobs.idx", "acs:oss:*:*:BUCKET/SITE-inc/snapshots/*/DONE"]},
  {"Effect": "Allow", "Action": "oss:PutObject", "Resource": "acs:oss:*:*:BUCKET/SITE-verify/heartbeat"}]}
```

看报到：

```json
{"Version": "1", "Statement": [
  {"Effect": "Allow", "Action": "oss:GetObject", "Resource": "acs:oss:*:*:BUCKET/SITE-verify/heartbeat"}]}
```

备份身份能写报到文件的话，服务器被人控制后就能伪造报到。建好后先逐条试该拒的确实返回 403，再启用。

核对机的 `state_dir` 里记着每一块第一次见到时的大小和 ETag，用来发现「块和索引一起被换掉」。**别清空它。**

## 测试桶：量延迟、定天数

测试桶的配置把 `expire_days`、`keep_days` 设成桶里实际的天数（如 1 和 1）。

```bash
$T lag put     --config C    # 备份身份。至少 5 批，其中一批在北京 08:00–09:00
$T lag observe --config C    # 核对身份，每小时一次，直到全部清完
$T lag report  --config C
```

多出的天数 = 从上传到彻底清除的天数 −（过期 + 再留），取最坏的一批：不超过 3 天用 20/4/5；超过 3、不超过 4 天用 19/4/4；超过 4 天两组都不用，停下来报。
批次不够、有批次没清完、没有北京 08:00 后的一批、或续期的对照对象提前消失，`report` 都不给结论。

还要在真桶上核的：返回的 XML 能不能照样解析（含翻页）；续期重传后 ETag 是否不变；合并分片的响应里有没有 CRC64；各身份该拒的是否真的被拒。

## 测试

```bash
python3 -I deploy/backup/awd-inc-backup_test.py
python3 -I deploy/backup/check-rule-overlap_test.py
python3 -I deploy/backup/awd-inc-backup-alert_test.py
python3 -I deploy/backup/sqlite-snapshot/awd-sqlite-snapshot_test.py
python3 -I deploy/backup/offsite-verify/awd-offsite-verify_test.py
python3 -I deploy/backup/offsite-roles/awd-offsite-backup_test.py
```

超过 5 GB 的文件要加 `AWD_BACKUP_TEST_LARGE=1`，数据库导出要加 `AWD_BACKUP_TEST_PG=1`，CI 两样都跑。
CI 还用 `AWD_BACKUP_TEST_SYSTEMD=1` 在真的 systemd 下让备份和快照失败，看告警有没有发出。它会往 `/etc`、`/opt` 写文件，只在用完就扔的机器上跑。
