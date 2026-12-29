# 服务器增量备份

设计与依据见 dev-board#2940。脚本只用 Python 标准库，要求 Python 3.6 以上。
**当前状态：只用合成数据和本地假 OSS 测过，还没有在真实 OSS 桶上跑过，也没有装到任何服务器。**

| 文件 | 用途 |
|---|---|
| `awd-inc-backup.py` | 备份、恢复、核对、查规则、量过期延迟 |
| `awd-inc-backup-db.sh` | 导出 PostgreSQL 和官网 SQLite 快照，由备份脚本先调用 |
| `awd-inc-backup.service`、`.timer` | 每晚北京 04:30 |
| `config.example.json` | 配置样例。真实目录和桶名不进仓库 |
| `fake_oss.py`、`awd-inc-backup_test.py` | 测试 |

## 不能改的几条

- **分片阈值 100 MiB、分片 64 MiB 写死。** 分片上传的 ETag 随切法变。改了之后，同一内容续期会得到另一个 ETag，站外核对会当成「内容被换过」。
- **上传完成后必须比对整文件 CRC64**，对不上就不记状态、不写 `DONE`。OSS 没返回 CRC64 也算失败。
- **正式桶只接受 20/4/5 和 19/4/4**（过期 / 再留 / 续期天数）。其他天数只有名字含 `test` 的桶能用。
- **`rules_file` 必须是从桶里读回来的规则，不是打算设的规则。** 过期、旧版本、7 天清未完成分片、清失效删除标记，四条都要启用并盖住新目录，缺一条就一个字节也不上传。
- **先导数据库，后扫文件；Git 仓库先读引用，后读对象；引用里先读 `refs/`，后读 `packed-refs`。**
- **读三次都在变的文件，算备份失败**，文件名记在 `state_dir` 的 `unsettled-file.txt`，日志里不写。确实一直在写、写坏一点也无妨的（如日志），在该来源的 `allow_unstable` 里写明路径，写法同 `exclude`；放行的个数记进 `DONE`，`verify` 每天告警。超过 100 MiB 的不放行。
- **正在用的 SQLite 库（连同 `-wal`、`-shm`）必须写进 `exclude`，另走快照。** 主文件和 `-wal` 分开读，各自读得稳，合起来也可能是坏的，脚本查不出来。
- **`verify` 出的超期清单只给本脚本写的对象标 `yes`。** 目录里有不认识的对象，或快照文件被改写过，整份清单都标 `NO`。
- **脚本不删桶里任何东西。** 没人用的内容不再续期，自己到期。
- `manifest.json` 有文件名，不出本站。站外只读 `blobs.idx` 和 `DONE`。

## 用法

密钥只从环境变量取：`OSS_ACCESS_KEY_ID`、`OSS_ACCESS_KEY_SECRET`，临时凭据另加 `OSS_SECURITY_TOKEN`。

```bash
T="python3 -I awd-inc-backup.py"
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
`verify` 每天都出一条结果，**哪天没收到，就是核对自己停了**。

`exclude` 从 `base` 起逐级匹配，只排除写明的那个位置，不会误伤用户在别处的同名文件。

## 三个身份

| 身份 | 权限 | 放在哪 |
|---|---|---|
| 备份 | 只有 `oss:PutObject` | 服务器 |
| 站外核对 | `oss:ListObjects`、`oss:ListObjectVersions`、`oss:GetBucketLifecycle`；`oss:GetObject` 只限 `*/blobs.idx`、`*/DONE` | 核对用的机器 |
| 同站恢复 | `oss:ListObjects`、`oss:ListObjectVersions`、`oss:GetObject`、`oss:GetObjectVersion` | 不存放，每次签发，限时 |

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

还要在真桶上核的：返回的 XML 能不能照样解析（含翻页）；续期重传后 ETag 是否不变；合并分片的响应里有没有 CRC64；三个身份该拒的是否真的被拒。

## 测试

```bash
python3 -I deploy/backup/awd-inc-backup_test.py
```

超过 5 GB 的文件要加 `AWD_BACKUP_TEST_LARGE=1`，数据库导出要加 `AWD_BACKUP_TEST_PG=1`，CI 两样都跑。
