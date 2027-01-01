# 旧备份：角色只导我们自己的，不带口令

现在每晚跑的旧备份（`awd-offsite-backup.service`）用 `pg_dumpall --globals-only` 导角色，会把整台数据库服务器上的登录角色和口令哈希都写进 `pg-globals.sql.gz`，包括同机的其他项目。
这里两份脚本只改这一处：查询语句与新备份（`../awd-inc-backup-db.sh`）相同，只导我们的库用到的角色，不带口令。文件名、其他文件、上传方式都不变。

**旧备份是现在唯一在用的备份。没有写过这份改动的人复核、派单的人同意之前，不上服务器。**

| 服务器 | 新文件 | 线上原文件 SHA-256 | 新文件 SHA-256 |
|---|---|---|---|
| 新加坡 | `awd-offsite-backup-singapore.sh` | `122c9cbd06f208619dfb678e793c7a3d3db4b7326d0b6e12516e9cd5355e9d8f` | `7c585a29ae651c5c1e11645171b48d30c693bdfea73b832ed8edfca184e5e565` |
| 北京 | `awd-offsite-backup-beijing.sh` | `3013fe78b528d8ff5c137df5cbf38b0343de03e426fe52d9384b1d25393bf0ec` | `9de91fa774d0d88e96b789ac4a857106f47eefd10584f5fab407c4a7922115c3` |

## 北京要不要一起改

建议一起改，但先换新加坡，看过一晚、核对过再换北京。北京同机没有别的项目，不急；要改有两个理由：我们自己的口令哈希也不该进桶；以后北京装了别的项目，不会漏带出去。
北京那份仍然导全部非模板库，这一点没动。以后同机有了别的项目，它的库照样会被导出，要另外改成写明库名。

## 换了以后有什么不同

- **恢复后要另设口令。** 备份里没有口令，新机器建完角色后，用 `\password 角色名` 设成服务器自己配置里的那个，再启动服务。整台机器丢失、原配置也不在时，新设一个口令，同时写进 PostgreSQL 和新机的服务配置，两处一致即可。`readiness/ops/BACKUP.md`「数据库账号口令」一条写的是口令会随备份回来，换上之后要跟着改；换之前的旧备份仍照原文。
- **更容易停下。** 我们的角色被放进别的项目的角色组，或 `aiworkdeck_cloud`、`aiworkdeck_case` 角色被改名、删除，当晚整次备份失败并告警，什么都不上传。以前只有 `pg_dumpall` 自己出错才会停。
- 角色自己的参数设置只写参数名，不写值；表空间不再导出。2026-12-31 上机查过，两台都没有这两样。
- 已经在桶里的旧文件不受影响，里面的口令哈希要等它们到期才消失。

## 写入

用 root，一次一台。避开旧备份运行的时间（先看 `systemctl list-timers awd-offsite-backup.timer`）和换密钥的时段。

1. 按上表设好这台的两个校验值，核对线上那份。不同就停下，不写，把两个校验值报给派单的人。权限只记下来，后面照原样设。

   ```bash
   OLD=线上原文件的校验值
   NEW=新文件的校验值
   F=/usr/local/sbin/awd-offsite-backup.sh
   echo "$OLD  $F" | sha256sum -c - && stat -c '%a %U:%G' "$F"
   ```

2. 留一份原文件。`-n` 不覆盖已有的，核对通过才往下做。

   ```bash
   cp -pn "$F" /root/awd-offsite-backup.sh.before-2940
   echo "$OLD  /root/awd-offsite-backup.sh.before-2940" | sha256sum -c -
   ```

3. 把新文件传到 `/root/awd-offsite-backup.sh.new`，核对后先试跑导角色这一段。它只读数据库，不上传，不碰线上脚本。

   ```bash
   echo "$NEW  /root/awd-offsite-backup.sh.new" | sha256sum -c - &&
   D=$(mktemp -d /root/awd-2940.XXXXXX) &&
   { echo 'set -Eeuo pipefail; WORK=$1; log() { echo "$*"; }'
     sed -n '/^pg() {/p; /^dbs=/,/^# 角色到此为止$/p' /root/awd-offsite-backup.sh.new; } >"$D/roles.sh" &&
   bash "$D/roles.sh" "$D" && zcat "$D/pg-globals.sql.gz"
   ```

   新加坡应只有 1 行 `CREATE ROLE`（`aiworkdeck_cloud`），北京 2 行（另有 `aiworkdeck_case`），没有 `PASSWORD`。报错、多出或少了角色，就停下来报，不换。看完删掉试跑目录：`rm -r "$D"`。

4. 换上，权限和属主照原文件。

   ```bash
   cp /root/awd-offsite-backup.sh.new "$F.tmp" && chown --reference="$F" "$F.tmp" && chmod --reference="$F" "$F.tmp" &&
   mv "$F.tmp" "$F" && echo "$NEW  $F" | sha256sum -c - && stat -c '%a %U:%G' "$F" && bash -n "$F"
   ```

不用重启服务，也不用 `daemon-reload`，下一次定时运行就用新文件。

## 核对

第二天早上：

1. `tail -20 /var/log/awd-offsite-backup.log`，当晚应有 `OK objects=`，对象个数和前一晚相同，没有 `FAILED`。
2. 用只读身份取回当天的 `pg-globals.sql.gz`：`CREATE ROLE` 的行数同上，`grep -c PASSWORD` 为 0。
3. 照 `BACKUP.md` 恢复到临时库，跑一次 `restore-drill.sh`。它报的 `CREATE ROLE statements` 会比以前少，新加坡 1，北京 2。

## 还原

```bash
F=/usr/local/sbin/awd-offsite-backup.sh; B=/root/awd-offsite-backup.sh.before-2940
echo "线上原文件的校验值  $B" | sha256sum -c - && cp -p "$B" "$F.tmp" && mv "$F.tmp" "$F" &&
echo "线上原文件的校验值  $F" | sha256sum -c - && stat -c '%a %U:%G' "$F"
```

当晚失败的，还原后当天补跑一次：`systemctl start awd-offsite-backup.service`。

## 测试

`AWD_BACKUP_TEST_PG=1 python3 -I awd-offsite-backup_test.py`，要一个用完就扔的 PostgreSQL。它会：把我们的改动去掉，核对剩下的与线上原文件一字不差；用合成数据真跑两份脚本；删掉库和角色，照 `BACKUP.md` 恢复，比对每张表的内容、所有者、授权和序列，再用应用角色写入一行。
