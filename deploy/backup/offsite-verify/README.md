# 备份的站外核对：每天跑，停了也有人知道

在服务器之外的一台 Mac 上，每天北京时间 08:30 核对两站备份（dev-board#2940）。
**当前状态：只备好，没有安装；用到的正式身份还没有建。** 建身份和安装都要先得到派单的人同意。

| 出了什么事 | 谁发现 | 怎么告诉人 |
|---|---|---|
| 备份过旧、内容缺失或被换、过期规则不对 | 本机的核对任务 | 发消息，有告警就每天发；恢复后发一次 |
| 当天核对跑不完 | 本机的核对任务，每 15 分钟再试 | 第 3 次失败时发消息 |
| 本机关机、任务没跑、连续跑不完、消息发不出去 | 本站服务器的 `awd-health-check.py`：桶里的报到文件超过 26 小时没更新 | 短信和邮件，沿用已有通道 |
| 本机其他每日任务没跑 | 本机的核对任务：看它们的记录文件有没有更新（`watch`） | 发消息，每天一次；恢复后发一次 |

一切正常时不发消息。核对跑完、消息也都发出去了，才往桶里写报到文件。
消息只写站点、告警几项、时间和看日志的命令，不写核对原文，因为原文里可能有文件名和库名。

| 文件 | 用途 |
|---|---|
| `awd-offsite-verify.py` | 每 15 分钟由 launchd 启动，核对、发消息、写报到文件 |
| `com.aiworkdeck.offsite-verify.plist` | launchd 任务，`__DIR__` 在安装时替换 |
| `settings.example.json` | 站点、发消息的命令、要看的其他任务 |
| `site-config.example.json` | 每站一份，比 `awd-inc-backup.py` 的配置多一项 `heartbeat` |

## 身份和钥匙

每站两个，各用各的，不和别的用途共用。策略原文见上一级 README「身份」。

| 身份 | 权限 | 钥匙放哪 |
|---|---|---|
| 站外核对 | 列举；读只限备份目录里的索引和完成标记；**写只限报到文件这一个键** | 核对机 `<目录>/<站点>/key.env`，600 |
| 看报到 | `oss:GetObject`，只限报到文件这一个键 | 本站服务器 `/etc/aiworkdeck/health-check.env`，600 |

- 报到文件放在备份目录之外（`SITE-verify/heartbeat`），放在里面、留空、以 `/` 开头或带 `..`，程序都会拒绝。
- 备份身份的 `oss:PutObject` 要限在备份目录（`SITE-inc/*`，斜杠不能漏），不然服务器被人控制后可以伪造报到。
- 桶开了版本控制，报到文件每天留下一个旧版本，几十字节，只有时间，一年不到 10 KB。不另加清理规则。
- 钥匙内容不写进工单、日志和对话。换钥匙时直接改 `key.env`，下次启动就用新的。

## 安装（在核对机上，用平时登录的账号，不用 root）

先确认：这台 Mac 不睡眠，断电后自动开机并自动登录。任务要登录之后才会跑。

1. 建目录。**必须在内置盘。** launchd 不能往 `/Volumes` 下写日志，日志打不开就不启动程序，退出码是 78。

   ```bash
   D="$HOME/.local/share/awd-offsite-verify"
   umask 077
   mkdir -p "$D"/{cn,intl}/state && chmod 700 "$D" "$D"/{cn,intl} "$D"/{cn,intl}/state
   install -m 700 deploy/backup/awd-inc-backup.py deploy/backup/offsite-verify/awd-offsite-verify.py "$D/"
   install -m 600 deploy/backup/offsite-verify/settings.example.json "$D/settings.json"
   for s in cn intl; do install -m 600 deploy/backup/offsite-verify/site-config.example.json "$D/$s/config.json"; done
   install -m 600 /dev/null "$D/launchd.log"     # launchd 自己建的是 644
   ```

2. 填 `settings.json` 和两份 `config.json`。`state_dir` 写绝对路径。天数和桶里正在用的过期规则一致。
   `notify` 是发消息的命令：标题是最后一个参数，正文走标准输入，发出去才返回 0。没有要看的任务，`watch` 写 `[]`。
3. 每站放 `key.env`，两行：`OSS_ACCESS_KEY_ID=…`、`OSS_ACCESS_KEY_SECRET=…`，权限 600，不加引号，等号两边不留空格。用编辑器写，不要写在命令行里。
4. 试发一条：`/usr/bin/python3 -I -X utf8 "$D/awd-offsite-verify.py" --test`，确认收到。
5. 装任务：

   ```bash
   D="$HOME/.local/share/awd-offsite-verify"
   P="$HOME/Library/LaunchAgents/com.aiworkdeck.offsite-verify.plist"
   mkdir -p "$HOME/Library/LaunchAgents"
   sed "s|__DIR__|$D|g" deploy/backup/offsite-verify/com.aiworkdeck.offsite-verify.plist > "$P" && plutil -lint "$P" &&
   launchctl bootstrap gui/$(id -u) "$P" && launchctl kickstart gui/$(id -u)/com.aiworkdeck.offsite-verify
   ```

6. **只认系统自己启动的结果。** 08:30 之后看：

   ```bash
   launchctl print gui/$(id -u)/com.aiworkdeck.offsite-verify | grep -E 'runs|last exit code'   # 退出码 0
   cat "$D/launchd.log"        # 每站一行 checked、一行 heartbeat written
   ```

7. 两站都报到过之后，再打开服务器那一头。每台只看本站的桶，在 `/etc/aiworkdeck/health-check.env` 里填
   `AWD_HC_HEARTBEATS`、`AWD_HC_HEARTBEAT_KEY_ID`、`AWD_HC_HEARTBEAT_KEY_SECRET`，写法见 `deploy/ops/health-check.env.example`。
   服务器上的 `awd-health-check.py` 要先换成带这一项的版本，并确认 `awd-health-check.timer` 在跑，装法见 `deploy/cloud/README.md`「运维监控」。
   再用 root 试跑。设置由系统加载，不显示内容；试跑不发告警，不改状态：

   ```bash
   systemd-run --quiet --pipe --wait --collect -p EnvironmentFile=-/opt/aiworkdeck/cloud/env \
     -p EnvironmentFile=/etc/aiworkdeck/health-check.env /usr/bin/python3 /usr/local/sbin/awd-health-check.py --dry-run
   ```

   看到 `OK   报到检查设置` 和 `OK   备份站外核对 last run …h ago` 才算接上。
   设置写错时，`报到检查设置` 报没通过，这台机的其他检查照常跑。
8. 验一次停跑告警：只停核对机的任务，等报到文件超过 26 小时，看短信和邮件到没到，再装回来。

## 停用和还原

**先关服务器那一头**（清空 `AWD_HC_HEARTBEATS`），再停本机，否则 26 小时后会告警。

```bash
launchctl bootout gui/$(id -u)/com.aiworkdeck.offsite-verify
rm "$HOME/Library/LaunchAgents/com.aiworkdeck.offsite-verify.plist"
```

- 临时停：到此为止，目录留着。重新装上只做第 5 步。
- 不再用：先在云端停用两个身份的钥匙，再删目录。`<站点>/state/` 记着每一块第一次见到时的样子，用来发现内容被换，**清空了就要重新记起，平时不要动**。
- 换程序版本：先把旧的两个 `.py` 另存，替换后看第 6 步；不对就换回去，不用重装任务。

## 日常

- 收到告警：在核对机上看 `<目录>/<站点>/verify.log`，超期清单在同目录 `overdue.tsv`。里面可能有名字，不要转发原文。
- 今天要重跑一次：删掉 `state.json` 里这一站的 `done`，等下一个 15 分钟。
- 服务器报「备份站外核对」：先看核对机开没开、登录没有，再看 `launchd.log`。`message not sent` 是消息通道不通，核对本身可能是好的。
- **服务器的健康检查自己停了没有人知道**：`awd-health-check.timer` 停用，或程序一启动就退出时，不会有告警，报到再旧也没人报。
  换过程序或设置之后，看 `systemctl list-timers awd-health-check.timer` 和 `systemctl status awd-health-check`。
- 两头同时停（核对机和本站服务器都坏了）没有告警。整台服务器停了由站外的网站监测发现，见 `deploy/cloud/README.md`。

测试：`python3 -I deploy/backup/offsite-verify/awd-offsite-verify_test.py`，服务器那一头是 `python3 -I deploy/ops/awd-health-check_test.py`。
