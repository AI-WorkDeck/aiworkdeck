<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 完整自建手册

在一台自己的服务器上装好整套系统：官网与账户、插件市场、网页版编辑器、云后端（Office / WPS 加载项和手机中转）、
案件库、客户门户、数据库、备份和监控。全部工作由一个脚本完成：`deploy/self-host/awd-host.sh`。

第一次请按「一、演练」做一遍。演练不需要域名、证书，也不需要短信和 AI 账号，大约一小时，大部分时间在等构建。
演练通过后，再按「二、正式上线」换成真的。

要换成自己的名称和标志，先看[换标手册](rebranding.zh-CN.md)。只想要最小的后端加网页，看 [self-hosting.md](self-hosting.md)。

## 准备

| 需要 | 说明 |
|---|---|
| 服务器 | Ubuntu 24.04，x86_64，4 核 16 GB 内存，200 GB 硬盘。只在这个系统上测试过 |
| 权限 | root 登录 |
| 网络 | 构建时要能访问 GitHub、npmjs.org、Maven 中央仓库、nodejs.org、jsDelivr 和 **Google Fonts**。运行时不需要 |
| 端口 | 对外只开 80 和 443 |

中国大陆的服务器通常连不上 Google Fonts，官网会构建失败。眼下的办法是给构建配代理，或者在境外服务器上安装。

## 一、演练

以 root 登录服务器，依次执行。每条命令都可以重复运行，中途断了就再运行一次。

**1. 下载脚本**

```bash
apt-get update && apt-get install -y git
git clone https://github.com/AI-WorkDeck/aiworkdeck.git /root/aiworkdeck
cd /root/aiworkdeck/deploy/self-host
```

**2. 装系统软件，生成密钥和配置文件**（约 5 分钟）

```bash
./awd-host.sh init
```

最后一行应是「完成。下一步：编辑 /etc/aiworkdeck/host.env，然后运行 build」。演练时配置文件不用改。

**3. 构建**（约 15–30 分钟）

```bash
./awd-host.sh build
```

最后一行应是「构建完成：」加版本号。官网那一步偶尔提示「第 1 次构建失败」，脚本会自动重试，最多 5 次。

**4. 安装并启动**（约 2 分钟）

```bash
./awd-host.sh install
```

最后一行应是「全部服务已就绪」。

**5. 放入初始技能和官方插件**

```bash
./awd-host.sh seed
```

每个插件一行「已上架」。

**6. 检查**

```bash
./awd-host.sh check
```

每行都应是「通过」，最后是「全部通过」。

**7. 自动试用一遍**

```bash
./awd-host.sh try
```

脚本会注册一个演练账号，走一遍登录、AI、手机中转、案件库和客户门户，最后是「全部通过」。
以后每次升级或恢复之后再运行它，会检查这个账号的数据是不是都还在。

**8. 自己打开看看**

在自己电脑的 hosts 文件里加一行（换成服务器的 IP）：

```text
服务器IP  www.example.test addin.example.test case.example.test app.example.test
```

把服务器上的 `/etc/aiworkdeck/tls/ca.crt` 复制到自己电脑，导入为受信任的根证书。演练结束后请从电脑上删掉它。

打开 `https://www.example.test/zh/account`，填任意 11 位手机号（1 开头），点获取验证码，然后在服务器上看验证码：

```bash
./awd-host.sh sms-code
```

登录后打开 `https://www.example.test/web/`，应该能看到示例合同并可以编辑；向 AI 提问会得到一句固定的模拟回答。

后台口令用这条命令查看。初始管理员口令只在第一次启动的日志里出现，请马上登录改掉：

```bash
./awd-host.sh admin
```

## 二、正式上线

**1. 准备四个域名**，都解析到这台服务器：

| 配置项 | 用途 | 例 |
|---|---|---|
| `WWW_HOST` | 官网、账户、插件市场、网页版编辑器 | `www.你的域名` |
| `CLOUD_HOST` | Office / WPS 加载项、手机中转 | `addin.你的域名` |
| `CASE_HOST` | 案件库、客户门户 | `case.你的域名` |
| `APP_HOST` | 浏览器版完整工作台（可选） | `app.你的域名` |

**2. 准备证书**：一张覆盖这四个域名的证书，或一张泛域名证书。把证书链和私钥放到服务器上。

**3. 开通外部服务**

| 服务 | 必需？ | 不开会怎样 |
|---|---|---|
| 阿里云短信（签名 + 验证码模板） | 必需 | 新用户无法注册 |
| 阿里云百炼 | 要用 AI 时必需 | AI 对话不可用，其他功能正常 |
| 阿里云 OSS | 可选 | 手机照片存在本机磁盘 |

**4. 修改 `/etc/aiworkdeck/host.env`**：填域名、`TLS_CERT` 和 `TLS_KEY`、短信和百炼的几项，把 `REHEARSAL` 改成 `0`。
文件里每一项都有说明。

微信支付、OCR、企查查等其他服务的变量写进 `/etc/aiworkdeck/website-extra.env`，变量名见官网仓 `DEPLOY.md` 第 7 节。

**5. 清空演练数据**。演练账号的密码是公开的，不清空不能上线，脚本会拦住：

```bash
./awd-host.sh start-over
```

**6. 重新构建和安装**（域名会写进页面，所以要重新构建）

```bash
./awd-host.sh build
./awd-host.sh install
./awd-host.sh seed
./awd-host.sh check
```

**7. 用真手机号走一遍**：收短信、注册、向 AI 提问、在 Word 里装加载项并登录。脚本查不了这几件事。

加载项的安装文件是 `https://<CLOUD_HOST>/office-addin/manifest.xml`，WPS 的安装页是 `https://<CLOUD_HOST>/wps-addin/install.html`。

证书续期后，用新文件覆盖旧文件，再运行 `systemctl reload nginx`。

## 三、备份与恢复

每天 03:00 自动备份到 `/var/backups/aiworkdeck`，保留 14 份。**同一块硬盘上的备份防不了硬盘损坏**：
请把 `BACKUP_DIR` 指到另一块盘，或每天再复制一份到别的机器。

备份里有全部用户数据和密钥，请按密码文件保管。

```bash
./awd-host.sh backup
ls /var/backups/aiworkdeck
```

恢复（换成要用的那份备份）：

```bash
./awd-host.sh restore /var/backups/aiworkdeck/20261223-030000
./awd-host.sh check
```

原来的数据不会被删除，只是改名为 `*.before-日期`。确认没问题后自己删。

**换一台服务器**：在新机器上做 `init`，把 `/etc/aiworkdeck/host.env` 换成旧的那份，运行 `build`，把备份目录复制过去，再运行 `restore`。
最后把域名解析改到新机器。

建议每季度做一次恢复演练。没有恢复过的备份不算备份。

## 四、升级与回退

只装正式版标签（`v` 开头），不要跟着 master 分支走。先在测试机上升级一遍。

```bash
cd /root/aiworkdeck && git pull
cd deploy/self-host
./awd-host.sh upgrade v0.97.2
```

这条命令会依次备份、构建、安装、检查。构建期间网站照常服务，换版本时中断约 1 分钟。

新版本有问题时，换回上一版的程序：

```bash
./awd-host.sh rollback
```

回退只换程序，不动数据。数据也要退回去的话，再用升级前的那份备份运行 `restore`。

## 五、日常维护

| 想做什么 | 命令 |
|---|---|
| 全面检查 | `./awd-host.sh check` |
| 看日志 | `journalctl -u aiworkdeck-website -n 100`，把 `website` 换成 `cloud`、`case`、`app` |
| 重启一个服务 | `systemctl restart aiworkdeck-cloud` |
| 看服务器在连哪些外部地址 | `./awd-host.sh outgoing 300` |

监控每分钟检查一次服务状态、内存和磁盘。填了 `ALERT_PHONES` 和 `ALERT_SMS_TEMPLATE_CODE` 才会发短信告警，否则只写日志。
它和业务在同一台机器上，整机宕机时发不出告警，请另外用云监控拨测 `https://<CLOUD_HOST>/api/health/ready`。

## 六、系统会连接哪些外部地址

`install` 会把所有默认地址改到你的域名，并让服务进程连不上上游的域名。运行时只剩这些：

| 地址 | 谁连 | 用途 |
|---|---|---|
| `dysmsapi.aliyuncs.com`、`dashscope.aliyuncs.com` | 官网 | 短信、AI（你自己的账号） |
| `api.github.com` | 官网 | 公开仓的星标数和贡献者 |
| `www.chinamoney.com.cn`、`api.frankfurter.dev` | 官网 | 汇率，用于计算 AI 用量 |
| `appsforoffice.microsoft.com`（微软） | 用户的 Word | 微软要求加载项从这里加载 office.js |

构建时还会访问上面「网络」一栏列的站点，以及存放编辑器引擎的地址（见官网仓 `web-workbench/asset-manifest.json`）。

## 七、常见问题

| 现象 | 原因和办法 |
|---|---|
| 官网构建一直失败，提示 `internal/font/google` | 连不上 Google Fonts，见「准备」 |
| `check` 里某个服务失败 | `journalctl -u aiworkdeck-<名字> -n 50` 看最后的报错 |
| 官网能打开，注册时提示发送失败 | 短信没配好。`journalctl -u aiworkdeck-website | grep sms` 能看到短信平台返回的原因 |
| 提示「80 或 443 端口被别的程序占用」 | 停掉提示里的程序。它只占用另一个 IP 的话，在 `host.env` 的 `LISTEN_IPS` 里写这台服务器自己的 IP |
| AI 提示不可用 | 百炼的密钥、业务空间编号不对，或 `AI_MODELS` 里的模型没有开通 |
| 下载按钮显示「安装包尚未发布」 | 正常。发布了自己的桌面安装包后，把 `DOWNLOADS_READY` 改成 `1` 再 `install` |

## 八、东西放在哪里

| 位置 | 内容 |
|---|---|
| `/etc/aiworkdeck/host.env` | 唯一需要手改的配置 |
| `/etc/aiworkdeck/secrets.env`、`registry.key` | 自动生成的密钥。**丢了，已保存的加密数据就解不开**；备份里有一份 |
| `/opt/aiworkdeck/website/app/data` | 账户、订单、插件市场 |
| `/opt/aiworkdeck/cloud/data` | 云后端的文件 |
| `/data/aiworkdeck-case` | 案件库：全部案卷和历史版本 |
| PostgreSQL 的 `aiworkdeck_cloud`、`aiworkdeck_case`、`aiworkdeck_app` 库 | 各后端的数据 |

服务只监听本机端口：官网 3000、云后端 9696、案件库 9797、工作台 9898。对外都经过 nginx。

`/etc/aiworkdeck` 里的 `site.yml`、`hosts`，各服务的 `env`，以及 nginx 和 systemd 的文件，每次 `install` 都会重新生成，不要手改。

## 九、已知限制

- 只测试过单台服务器。多台、负载均衡、云数据库都没有测试。
- 手机中转只支持本机磁盘或阿里云 OSS，不支持 S3 协议的存储。
- 真实的短信、支付、AI、OCR、语音转写没有在自建环境里测试过，演练用的是模拟服务。
- 桌面端的组件包（PPT、解析、语音、诉讼图）需要另外构建和签名，见 [NATIVE_PACK_DISTRIBUTION.md](NATIVE_PACK_DISTRIBUTION.md)，本脚本不处理。
- 表格审阅的批量改写在 PostgreSQL 上暂时不能用：v0.97.2 有一张表建不出来。
