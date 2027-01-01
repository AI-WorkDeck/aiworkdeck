# 看板库快照：让旧备份从今晚起就带上它

推广看板（`promotion-board`，只有北京有）的数据是一个正在用的 SQLite 库，现在没有任何备份。
新备份启用之前，每晚 02:50 用 root 做一份一致的快照，放进旧备份本来就会打包的目录，03:30 随旧备份进桶。

**状态：合成数据测过，没有装到服务器。没有写过它的人复核、派单的人放行之后，才上机。**

| 文件 | 装到 |
|---|---|
| `awd-sqlite-snapshot.py` | `/opt/aiworkdeck/ops/` |
| `../awd-inc-backup-alert.py` | `/opt/aiworkdeck/ops/`，快照失败时发邮件和短信，和新备份共用 |
| `awd-sqlite-snapshot.service`、`.timer`，`awd-sqlite-snapshot-alert.service` | `/etc/systemd/system/` |

- **不能直接拷文件。** 库是 WAL 模式，最近的改动可能还在 `-wal` 里，单拷 `board.db` 会缺内容。脚本只读打开原库，用 SQLite 自己的在线备份，看板不用停。
- **不能让看板服务自己做。** 它只准写自己的目录，所以用单独的定时任务。
- **只留 1 份。** 旧备份每晚带走一份，桶里已有约 25 天。本机多留一份，删掉的内容就多活一天，会碰到 28 天的上限。
- **不会碰官网账本的快照。** 文件名是 `promotion-board-<UTC 时间>Z.db`，放在单独的目录；脚本拒绝 `awd` 开头的名称，只清理自己起的文件名。
- 做到一半被强行停掉，会留下半份 `.promotion-board.part`，下一晚清掉；当晚的旧备份会带上它，但它不是快照的文件名，不会被当成好快照。
- 新快照做好、查过（完整性、表的个数）才换下旧的。出错时旧的留着，退出码 1，发告警。

## 安装

用 root。先核对两份脚本和三个单元文件的校验值与复核过的提交一致。下面大写的先换成这台机的真实路径。

1. 看一下库在不在，记下权限和属主：`stat -c '%a %U:%G %s %n' DATABASE`。
2. 装文件。`awd-inc-backup-alert.py` 已经在的，先核对是不是同一份，是就不用再装。

   ```bash
   install -d -m 755 /opt/aiworkdeck/ops
   install -m 755 awd-sqlite-snapshot.py awd-inc-backup-alert.py /opt/aiworkdeck/ops/
   install -m 644 awd-sqlite-snapshot.service awd-sqlite-snapshot.timer awd-sqlite-snapshot-alert.service /etc/systemd/system/
   ```

3. 建快照目录和设置。目录要在旧备份打包的范围内，不能叫 `.cache`，也不能放进官网的 `backups`。

   ```bash
   install -d -m 700 -o root -g root FOLDER
   install -d -m 755 /etc/aiworkdeck
   printf 'SNAPSHOT_DATABASE=%s\nSNAPSHOT_FOLDER=%s\n' DATABASE FOLDER | install -m 600 /dev/stdin /etc/aiworkdeck/sqlite-snapshot.env
   ```

4. 跑一次，看结果，再启用定时。

   ```bash
   systemctl daemon-reload
   systemctl start awd-sqlite-snapshot && journalctl -u awd-sqlite-snapshot -n 5 -o cat     # 应有一行 OK … bytes, … tables
   ls -l FOLDER                                                                            # 只有 1 个文件，600 root
   stat -c '%a %U:%G %n' DATABASE*                                                          # 权限属主与第 1 步相同；旁边的 -wal、-shm 也归看板的账号
   systemctl is-active promotion-board && systemctl enable --now awd-sqlite-snapshot.timer
   ```

   `-wal`、`-shm` 归了 root，看板就写不进去：立即 `chown` 成看板的账号，停用定时，报给派单的人。CI 用真的 root 测过不会发生。
5. 告警：`awd-inc-backup-alert.py` 的前提见 `../README.md`「失败告警」，先核对 `site-probe.py` 的校验值，再由收件人确认收到一次测试。

## 第二天核对

1. `journalctl -u awd-sqlite-snapshot --since 02:45 -o cat` 有 `OK`，时间在 02:50。
2. `/var/log/awd-offsite-backup.log` 当晚 `OK`。`cloud-files` 的条目数每天都会变，不能用来判断，以第 3 步看到快照文件为准。
3. 用只读身份取回当天的 `cloud-files.tar.gz`，`tar -tzf` 里有 `promotion-board-…Z.db`；解到空目录，`python3 -Ic 'import sqlite3,sys; print(sqlite3.connect(sys.argv[1]).execute("pragma integrity_check").fetchall())' 文件` 得到 `[('ok',)]`。

## 把库恢复回去

快照文件从本机的快照目录、旧备份的 `cloud-files.tar.gz`，或新备份的 `db/promotion-board.db.gz`（先 `gunzip`）取。用 root：

```bash
DB=DATABASE; SNAP=快照文件; KEEP=/root/board-before-restore; umask 077
python3 -Ic 'import sqlite3,sys; print(sqlite3.connect(sys.argv[1]).execute("pragma integrity_check").fetchall())' "$SNAP"   # 要是 [('ok',)]
systemctl stop promotion-board
mkdir "$KEEP" && mv "$DB"* "$KEEP"/          # 连 -wal、-shm 一起移走。旧的 -wal 留在旁边，会被当成新库的
install -m 644 -o promotionboard -g promotionboard "$SNAP" "$DB"
systemctl start promotion-board && systemctl is-active promotion-board
```

打开看板看一眼内容。快照之后的改动不在里面，要从 `$KEEP` 里另找。确认没问题，再由放行的人决定何时删 `$KEEP`。

## 停用

```bash
systemctl disable --now awd-sqlite-snapshot.timer
rm /etc/systemd/system/awd-sqlite-snapshot.service /etc/systemd/system/awd-sqlite-snapshot.timer \
   /etc/systemd/system/awd-sqlite-snapshot-alert.service /etc/aiworkdeck/sqlite-snapshot.env
systemctl daemon-reload
```

快照目录里的那份要不要删，由放行的人定。**停了定时又留着文件，旧备份会每晚照样带走这份旧的。**

## 现在看不出来的

- 定时器根本没启动时没有告警，只有运行失败才有。
- 看板的快照旧了，旧备份不会报错，它不查这个目录。新备份会查：没有 26 小时以内的快照，当晚就算失败。

## 新备份启用以后

快照任务继续每晚跑，新备份不直接读库。在 `/etc/aiworkdeck/inc-backup.env` 写 `SQLITE_MORE_SNAPSHOTS="promotion-board=FOLDER"`，内容进 `db/promotion-board.db.gz`；
同时在配置的 `exclude` 里排除快照目录，不然同一份内容每晚传两遍。

## 测试

`python3 -I awd-sqlite-snapshot_test.py`。CI 另用 root 跑：真的装上单元文件运行一次，再让一个普通账号继续写库；故意弄坏一次，看告警出来。
