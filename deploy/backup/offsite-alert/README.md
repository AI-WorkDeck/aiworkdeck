# 旧备份失败告警：去掉邮件里的日志

现在每天跑的旧备份（`awd-offsite-backup.service`）失败时，邮件会附上日志最后 30 行，里面有这台服务器上全部数据库的名字，包括同机的其他项目。
这里的 `awd-offsite-backup-alert.py` 只去掉这 30 行，其他文字、发送方式和短信都不变。

两台服务器逐台做，用 root。避开换密钥的时段，也避开旧备份运行的时间（先看 `systemctl list-timers awd-offsite-backup.timer`）。

## 写入

1. **先核对线上那份。** 不同就停下，不写，把两个校验值报给派单的人。

   ```bash
   echo '8e27a5ce1154b998936699bb5dcac3a0ff45510b0bdedcfe7fed0aa492ad1d3e  /usr/local/sbin/awd-offsite-backup-alert.py' | sha256sum -c -
   stat -c '%a %U:%G' /usr/local/sbin/awd-offsite-backup-alert.py      # 应为 755 root:root，不是就停下
   ```

2. 留一份原文件。`-n` 不覆盖已有的，核对通过才往下做。

   ```bash
   cp -pn /usr/local/sbin/awd-offsite-backup-alert.py /root/awd-offsite-backup-alert.py.before-2940
   echo '8e27a5ce1154b998936699bb5dcac3a0ff45510b0bdedcfe7fed0aa492ad1d3e  /root/awd-offsite-backup-alert.py.before-2940' | sha256sum -c -
   ```

3. 把新文件传到 `/root/awd-offsite-backup-alert.py.new`，核对后换上。

   ```bash
   echo 'a5b6b320b93ecb1fa5e36ecbf36d627be6b73a780610fd6910cd4b0315eea425  /root/awd-offsite-backup-alert.py.new' | sha256sum -c - &&
   install -m 755 -o root -g root /root/awd-offsite-backup-alert.py.new /usr/local/sbin/awd-offsite-backup-alert.py.tmp &&
   mv /usr/local/sbin/awd-offsite-backup-alert.py.tmp /usr/local/sbin/awd-offsite-backup-alert.py
   ```

4. 核对换上的文件，并确认这台的 Python 能读懂它。这一步不发任何东西。

   ```bash
   sha256sum /usr/local/sbin/awd-offsite-backup-alert.py
   python3 -I -c 'compile(open("/usr/local/sbin/awd-offsite-backup-alert.py", encoding="utf-8").read(), "alert", "exec"); print("ok")'
   ```

5. 可选：`/usr/local/sbin/awd-offsite-backup-alert.py --test` 会**真发一封**测试邮件，不发短信。派单的人同意才跑。

不用重启服务，也不用 `daemon-reload`：下次失败时直接用新文件。

## 还原

```bash
install -m 755 -o root -g root /root/awd-offsite-backup-alert.py.before-2940 /usr/local/sbin/awd-offsite-backup-alert.py.tmp &&
mv /usr/local/sbin/awd-offsite-backup-alert.py.tmp /usr/local/sbin/awd-offsite-backup-alert.py
echo '8e27a5ce1154b998936699bb5dcac3a0ff45510b0bdedcfe7fed0aa492ad1d3e  /usr/local/sbin/awd-offsite-backup-alert.py' | sha256sum -c -
```
