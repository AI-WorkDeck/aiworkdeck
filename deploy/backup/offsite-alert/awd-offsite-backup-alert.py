#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""异地备份失败告警：复用 site-probe.py 的邮件 / 短信通道（systemd OnFailure 调用）。"""
import importlib.util, json, os, socket, sys, time

spec = importlib.util.spec_from_file_location("site_probe", "/usr/local/sbin/site-probe.py")
sp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sp)
conf = json.load(open(sp.CONF))
host = socket.gethostname()
subject = "[备份失败] %s 异地备份未完成 %s" % (host, time.strftime("%m-%d %H:%M"))
text = "awd-offsite-backup.service 在 %s 上失败，当天的 OSS 异地备份不完整。\n" \
       "排查：journalctl -u awd-offsite-backup；手动重跑：systemctl start awd-offsite-backup\n" % host
if "--test" in sys.argv:  # 只发一封测试邮件，不发短信
    print("mail:", sp.send_mail(conf, "[备份告警测试] %s 异地备份告警链路验证" % host, "这是测试，备份本身正常。真实失败时会收到同一通道的邮件和短信。"))
    sys.exit(0)
print("mail:", sp.send_mail(conf, subject, text))
if not os.environ.get("AWD_ALERT_NO_SMS"):
    # 短信模板是「站点${name}于${time}探测失败」，name 借来放任务名
    print("sms:", sp.send_sms(conf, "异地备份", ""))
