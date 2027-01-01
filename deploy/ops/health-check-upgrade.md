# 健康检查换版：从 2026-11-14 的旧版换到新版（dev-board#2940）

两台线上的 `/usr/local/sbin/awd-health-check.py` 都是 2026-11-14 的版本（提交 `d92a70ccda`）。这里写怎样换成现在的版本、怎样核对、怎样换回去。
**每台单独做，先新加坡，看过一天再做北京。没有写过它的人复核、派单的人放行之后，才上机。**

只换这一个程序文件。两个 systemd 文件只差版权声明里的公司名，不用换；`health-check.env` 这次不改；状态文件不动。

## 换了以后有什么不同

| 新版多查什么 | 打开它的变量 | 不写这个变量 |
|---|---|---|
| 官网 AI 网关「有请求、全被拒」 | `AWD_HC_AI_SITES`（国际站另要 `AWD_HC_AI_PATHS`；北京另要让程序以 `www` 身份跑） | 不查 |
| AI PPT 默认生图模型还有没有零留存供应商，每天一次，会访问 openrouter.ai | `AWD_HC_ZDR_MODELS`，只有国际站需要 | 不查，不发请求 |
| 备份的站外核对有没有每天报到 | `AWD_HC_HEARTBEATS`、`AWD_HC_HEARTBEAT_KEY_ID`、`AWD_HC_HEARTBEAT_KEY_SECRET` | 不查，不发请求 |

- **这次一个变量都不加，查的内容就和现在一样。** 其余 `AWD_HC_AI_*`、`AWD_HC_ZDR_URL`、`AWD_HC_HEARTBEAT_HOURS` 都有默认值，写法见 `health-check.env.example`。
- 三项要打开时，一次只开一项，各自看过一天再开下一项。报到检查要等站外核对装好、报到文件已经有了再开，顺序见 `../backup/offsite-verify/README.md`。
- 开了报到检查、却没写钥匙：连续 30 轮（约半小时）读不到才告警。写错格式：由单独的「报到检查设置」报，其他检查照常。
- `AWD_HC_AI_SITES` 写错格式：由单独的「AI 网关检查设置」报，其他检查照常。
- **别的设置写错仍会让整个程序退出，当轮什么都不查，也没有告警**：`AWD_HC_TARGETS`、`AWD_HC_DISK_PATHS` 少了等号，`AWD_HC_AI_PATHS`、`AWD_HC_AI_FAIL_STATUS` 不是正确的正则，数字项不是数字。所以每次改设置后都要用第 3 步的命令试跑。
- `--test` 发的文字改成「巡检测试」「这是测试，服务器没有出错。」。短信的签名、模板和发送方式没有变。

2026-12-31 用合成数据测过（旧版先跑，再用同一个状态文件换新版）：健康时不多报；错误计数接得上，第一轮就能比较；旧版记了一次失败、新版再失败一次就告警；旧版已告警的不重复；恢复只通知一次；换回旧版也能读新版写的状态。没有在服务器上跑过。

## 上机前（在本机）

取合并后的提交，记下新文件的校验值：

```bash
git show 合并提交:deploy/ops/awd-health-check.py > awd-health-check.py.new && shasum -a 256 awd-health-check.py.new
```

## 换版

用 root。一步不对就停下，不往下做。避开发布和换密钥的时段。

1. 核对线上那份，并确认现在一切正常。

   ```bash
   OLD=1f0145899ae1eebd76acf4b117d91847fdd8f89a24ae5ca2a83c4b2afaf983c0
   NEW=上面记下的校验值
   F=/usr/local/sbin/awd-health-check.py
   echo "$OLD  $F" | sha256sum -c - && stat -c '%a %U:%G' "$F"       # 应为 755 root:root
   systemctl show awd-health-check -p Result -p ExecMainStatus         # 应为 success、0
   journalctl -u awd-health-check -n 20 -o cat                         # 记下有哪些检查项，应全是 OK
   systemctl cat awd-health-check                                     # 看有没有 /etc 下的附加设置，记下来
   ```

   再用 `awd-env-names` 看 `/etc/aiworkdeck/health-check.env` 的**变量名**（不看值）。有上表里的变量，说明换版会同时打开新检查，停下来报。

2. 留一份原文件。`-n` 不覆盖已有的。

   ```bash
   cp -pn "$F" /root/awd-health-check.py.before-2940
   echo "$OLD  /root/awd-health-check.py.before-2940" | sha256sum -c -
   ```

3. 把新文件传到 `/root/awd-health-check.py.new`，先试跑。它用真实的设置和状态，只打印，不发消息，不写状态。设置由系统加载，不会显示出来。

   ```bash
   echo "$NEW  /root/awd-health-check.py.new" | sha256sum -c - &&
   systemd-run --quiet --pipe --wait --collect -p EnvironmentFile=-/opt/aiworkdeck/cloud/env \
     -p EnvironmentFile=/etc/aiworkdeck/health-check.env /usr/bin/python3 /root/awd-health-check.py.new --dry-run; echo "退出码 $?"
   ```

   上面只带了默认的两个设置文件。**第 1 步的 `systemctl cat` 里还有附加设置的，照样补成参数，放在 `/usr/bin/python3` 前面**，不补就不是线上真实的情况：

   | 附加设置里写的 | 补上 |
   |---|---|
   | `EnvironmentFile=路径` | `-p EnvironmentFile=路径`，前后顺序照原样，后面的盖过前面的 |
   | `Environment=名=值` | `-p Environment=名=值`；值像密钥的不要写进命令，停下来报 |
   | `User=账号`、`Group=`、`SupplementaryGroups=` | 同名的 `-p`。这个账号读不了 `/root`，先 `install -m 755 /root/awd-health-check.py.new /usr/local/sbin/awd-health-check.py.new`，试跑改用这一份，试完删掉 |

   有别的附加设置（比如改了 `ExecStart`）就停下来报。

   检查项应和第 1 步记下的完全相同，全是 `OK`，退出码 0。多了、少了、有 `FAIL` 或报错，就停下，不换。

4. 换上。`mv` 是一次完成的，正在跑的那一轮不受影响。

   ```bash
   install -m 755 -o root -g root /root/awd-health-check.py.new "$F.tmp" && mv "$F.tmp" "$F" &&
   echo "$NEW  $F" | sha256sum -c - && stat -c '%a %U:%G' "$F"
   ```

   不用 `daemon-reload`，不用重启定时器。

## 核对

1. 等 3 分钟：`journalctl -u awd-health-check --since '-3min' -o cat`。至少两轮，检查项与换前相同，全是 `OK`，没有 `alert ->`，没有 `Traceback`。
2. `systemctl show awd-health-check -p Result -p ExecMainStatus` 仍是 `success`、`0`；`systemctl list-timers awd-health-check.timer` 有下一次。
3. 第二天：`journalctl -u awd-health-check --since yesterday -o cat | grep -cE 'Traceback|alert ->'`。不是 0，就逐条看是不是真的故障。

**程序一启动就退出时没有告警，只能靠上面这几步看出来。**

## 北京：真发一次测试告警

北京的现有日志里没有发过告警，不知道发不发得出去。**换版并核对之后，派单的人放行了才做**，先告诉收件人。

```bash
systemd-run --quiet --pipe --wait --collect -p EnvironmentFile=-/opt/aiworkdeck/cloud/env \
  -p EnvironmentFile=/etc/aiworkdeck/health-check.env /usr/bin/python3 /usr/local/sbin/awd-health-check.py --test
```

- 有附加设置的，和「换版」第 3 步一样补上参数。
- 应输出 `sms: ok; email: 200`。**退出码永远是 0，只能看这行字。** `not configured` 是没配，其他是服务商返回的错误，都算没发出去。
- 短信写「站点巡检测试于……探测失败」，邮件标题有「巡检测试」，正文写明是测试。`ok` 和 `200` 只表示服务商收下，要由收件人确认真的收到。
- 只发一次。不写状态，不影响后面的告警。

## 换回旧版

```bash
F=/usr/local/sbin/awd-health-check.py; B=/root/awd-health-check.py.before-2940
OLD=1f0145899ae1eebd76acf4b117d91847fdd8f89a24ae5ca2a83c4b2afaf983c0
echo "$OLD  $B" | sha256sum -c - && cp -p "$B" "$F.tmp" && mv "$F.tmp" "$F" && echo "$OLD  $F" | sha256sum -c -
```

状态文件不用动，旧版读得了新版写的。换版后加过的变量，旧版不认识，会忽略。再照「核对」看一遍。
