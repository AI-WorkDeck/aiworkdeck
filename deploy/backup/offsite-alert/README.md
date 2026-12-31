# 旧备份失败告警：去掉邮件里的日志

现在每天跑的旧备份（`awd-offsite-backup.service`）失败时，邮件会附上日志最后 30 行，里面有这台服务器上全部数据库的名字，包括同机的其他项目。
这里的 `awd-offsite-backup-alert.py` 只去掉这 30 行，其他文字、发送方式和短信都不变。

两台服务器逐台做，用 root。避开换密钥的时段，也避开旧备份运行的时间（先看 `systemctl list-timers awd-offsite-backup.timer`）。

## 写入

1. **先核对线上那份。** 不同就停下，不写，把两个校验值报给派单的人。

   ```bash
   echo '8e27a5ce1154b998936699bb5dcac3a0ff45510b0bdedcfe7fed0aa492ad1d3e  /usr/local/sbin/awd-offsite-backup-alert.py' | sha256sum -c -
   stat -c '%a %U:%G' /usr/local/sbin/awd-offsite-backup-alert.py      # 应为 750 root:root，不是就停下
   ```

2. 留一份原文件。`-n` 不覆盖已有的，核对通过才往下做。

   ```bash
   cp -pn /usr/local/sbin/awd-offsite-backup-alert.py /root/awd-offsite-backup-alert.py.before-2940
   echo '8e27a5ce1154b998936699bb5dcac3a0ff45510b0bdedcfe7fed0aa492ad1d3e  /root/awd-offsite-backup-alert.py.before-2940' | sha256sum -c -
   ```

3. 把新文件传到 `/root/awd-offsite-backup-alert.py.new`，核对后换上。

   ```bash
   echo 'a5b6b320b93ecb1fa5e36ecbf36d627be6b73a780610fd6910cd4b0315eea425  /root/awd-offsite-backup-alert.py.new' | sha256sum -c - &&
   install -m 750 -o root -g root /root/awd-offsite-backup-alert.py.new /usr/local/sbin/awd-offsite-backup-alert.py.tmp &&
   mv /usr/local/sbin/awd-offsite-backup-alert.py.tmp /usr/local/sbin/awd-offsite-backup-alert.py
   ```

4. 核对换上的文件，再试跑一遍。试跑**不发任何东西**：先把两个发送函数换成只打印的空函数，再跑完整个脚本，证明 `site-probe.py` 能加载、配置能读、正文能拼出来。它不打印配置。`-B` 不能省，否则会在 `/usr/local/sbin/` 下多建一个缓存目录。

   ```bash
   echo 'a5b6b320b93ecb1fa5e36ecbf36d627be6b73a780610fd6910cd4b0315eea425  /usr/local/sbin/awd-offsite-backup-alert.py' | sha256sum -c - &&
   python3 -I -B - <<'PY'
   import sys
   path = "/usr/local/sbin/awd-offsite-backup-alert.py"
   code = open(path, encoding="utf-8").read()
   load = "spec.loader.exec_module(sp)\n"
   assert code.count(load) == 1, "不是预期的脚本，没有试跑"
   def show(*parts):
       sys.stdout.buffer.write(("没有发送：" + " | ".join(parts) + "\n").encode("utf-8"))
       sys.stdout.flush()
       return True
   code = code.replace(load, load + "assert callable(sp.send_mail) and callable(sp.send_sms)\n"
                       "sp.send_mail = lambda conf, subject, text: show(subject, text)\n"
                       "sp.send_sms = lambda conf, name, detail: show(name, detail)\n")
   sys.argv = [path]
   exec(compile(code, path, "exec"), {"__name__": "__main__", "show": show})
   PY
   ```

   应看到两行「没有发送」：第一行是邮件的标题和正文，正文里没有日志；第二行是短信的名称。末尾的 `mail: True`、`sms: True` 是空函数返回的，不代表发出过。命令报错，或没有这两行，就照下面还原，并把报错发给派单的人。

5. 可选：`/usr/local/sbin/awd-offsite-backup-alert.py --test` 会**真发一封**测试邮件，不发短信。派单的人同意才跑。

不用重启服务，也不用 `daemon-reload`：下次失败时直接用新文件。

## 还原

先核对留下的原文件，对了才覆盖。

```bash
echo '8e27a5ce1154b998936699bb5dcac3a0ff45510b0bdedcfe7fed0aa492ad1d3e  /root/awd-offsite-backup-alert.py.before-2940' | sha256sum -c - &&
install -m 750 -o root -g root /root/awd-offsite-backup-alert.py.before-2940 /usr/local/sbin/awd-offsite-backup-alert.py.tmp &&
mv /usr/local/sbin/awd-offsite-backup-alert.py.tmp /usr/local/sbin/awd-offsite-backup-alert.py &&
echo '8e27a5ce1154b998936699bb5dcac3a0ff45510b0bdedcfe7fed0aa492ad1d3e  /usr/local/sbin/awd-offsite-backup-alert.py' | sha256sum -c -
```
