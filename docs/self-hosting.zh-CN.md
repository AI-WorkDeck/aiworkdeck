<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 完整自建手册

> `v0.100.0` 发布前，把克隆命令里的 `v0.100.0` 换成 `master`（官网会自动取同名的 `master` 分支，手机端仓库是 `main`）；这时只适合演练。

在一台自己的服务器上装好整套系统：官网与账户、插件市场、网页版编辑器、云后端（Office / WPS 加载项和手机中转）、
案件库、客户门户、数据库、备份和监控。全部工作由一个脚本完成：`deploy/self-host/awd-host.sh`，不带参数运行会列出所有命令。

先按「一、演练」做一遍：不需要域名、证书、短信和 AI 账号，大约一小时，大部分时间在等构建。通过后再按「二、正式上线」换成真的。

`v0.100.0` 是第一个带有本脚本的正式版。装更新的版本时，换成[发布页](https://github.com/AI-WorkDeck/aiworkdeck/releases)上最新的标签。
要换成自己的名称和标志，先看[换标手册](rebranding.zh-CN.md)。只想要最小的后端加网页，看 [self-hosting.md](self-hosting.md)。

## 准备

- 服务器：Ubuntu 24.04，x86_64，4 核 16 GB 内存，200 GB 硬盘，root 登录。只在这个系统上测试过。
- 对外只开 80 和 443 端口。
- 构建时要能访问 GitHub、npmjs.org、Maven 中央仓库、nodejs.org、jsDelivr，运行时不需要。

## 一、演练

以 root 登录服务器，依次执行。每条命令都可以重复运行，中途断了就再运行一次。装哪个版本就由克隆时的标签决定。

还没有正式版时，去掉 `--branch v0.100.0` 就能用 `master` 演练，脚本会提醒这不是正式版。**正式上线必须用正式版标签**，发布后运行
`./awd-host.sh upgrade v0.100.0` 换过去。

```bash
apt-get update && apt-get install -y git
git clone --branch v0.100.0 https://github.com/AI-WorkDeck/aiworkdeck.git /root/aiworkdeck
cd /root/aiworkdeck/deploy/self-host
./awd-host.sh init      # 约 5 分钟：系统软件、密钥、配置文件 /etc/aiworkdeck/host.env
./awd-host.sh build     # 约 15–30 分钟
./awd-host.sh install   # 约 2 分钟，最后一行应是「全部服务已就绪」
./awd-host.sh seed      # 初始技能和官方插件
./awd-host.sh check     # 每行都应是「通过」
./awd-host.sh try       # 自动走一遍注册、登录、AI、手机中转、案件库、客户门户
```

以后每次升级或恢复之后再运行 `try`，会检查演练账号的数据是不是都还在。

**自己打开看看**。演练用的域名是 `example.test`；用了品牌文件夹时，换成品牌里的域名。

1. 在自己电脑的 hosts 文件里，把 `www.example.test addin.example.test case.example.test app.example.test` 指到服务器的 IP。
2. 把服务器上的 `/etc/aiworkdeck/tls/ca.crt` 导入为受信任的根证书。演练结束后从电脑上删掉它。
3. 打开 `https://www.example.test/zh/account`，点「还没有密码？设置密码」，填任意 11 位手机号。验证码用 `./awd-host.sh sms-code` 查看。

其他地址：网页版编辑器 `www…/web/`，客户门户 `case…/client/`（直接打开 `case…` 显示 404 是正常的），浏览器版工作台 `app…`
（`ENABLE_APP=1` 时才有，用户名 `admin`）。后台口令和初始管理员口令用 `./awd-host.sh admin` 查看。

## 二、正式上线

**1. 先办要等审批的事**，短信和备案常常要一两周甚至更久：

| 事情 | 谁办 | 说明 |
|---|---|---|
| 域名解析 | 管域名的人 | `www`、`addin`、`case` 三个子域名，要浏览器版工作台再加 `app`，都解析到这台服务器 |
| 网站备案 | 管云账号的人 | 服务器在中国大陆时必须先做 ICP 备案，开通后再做公安联网备案。以当地主管部门的要求为准 |
| 证书 | 管域名的人 | 覆盖上面全部域名，PEM 格式；在云服务商那里下载时选「Nginx」 |
| 阿里云短信 | 有营业执照的人 | **必需**，没有它新用户无法注册。依次申请企业资质、签名、验证码模板；模板里的变量必须叫 `code` |
| 阿里云百炼，北京地域 | 公司的阿里云账号 | 要用 AI 时必需。API Key 要和业务空间编号在同一个空间里；空间里必须开通 `qwen3.8-max` 和 `qwen3.8-flash` |
| 阿里云验证码 2.0 | 同上 | 强烈建议。没有它，有人能用程序不停请求短信，费用由你付 |
| 第二份备份放哪里 | 管服务器的人 | 同一块硬盘上的备份防不了硬盘损坏 |

短信和验证码各用一个只有单项权限的 RAM 用户：`AliyunDysmsFullAccess`、`AliyunYundunAFSFullAccess`。

**2. 放好证书**。续期时覆盖这两个文件，再运行 `install`；`check` 会在到期前 14 天开始报「失败」。

```bash
install -m 644 证书链文件.pem /etc/aiworkdeck/tls/site.pem
install -m 600 私钥文件.key /etc/aiworkdeck/tls/site.key
```

**3. 填 `/etc/aiworkdeck/host.env`**，每一项的说明就写在文件里。至少填域名（用了 `BRAND_DIR` 就不用）、证书、短信、百炼和
`BACKUP_COPY_TO`，再把 `REHEARSAL` 改成 `0`。验证码和微信支付写进 `/etc/aiworkdeck/website-extra.env`：

```text
NEXT_PUBLIC_AWD_ALIYUN_CAPTCHA_SCENE_ID=场景ID
NEXT_PUBLIC_AWD_ALIYUN_CAPTCHA_PREFIX=身份标
AWD_ALIYUN_CAPTCHA_ACCESS_KEY_ID=
AWD_ALIYUN_CAPTCHA_ACCESS_KEY_SECRET=
```

微信支付是 `WXPAY_APPID`、`WXPAY_MCHID`、`WXPAY_SERIAL_NO`、`WXPAY_APIV3_KEY`、`WXPAY_PRIVATE_KEY_PATH`、`WXPAY_PUBLIC_KEY_ID`、
`WXPAY_PUBLIC_KEY_PATH`，值都在微信支付商户平台；还要在品牌文件夹里写价格。官网的全部变量见官网仓库
[docs/self-hosting.md](https://github.com/AI-WorkDeck/aiworkdeck-website/blob/master/docs/self-hosting.md) 的「Settings」表。

**4. 清空演练数据，重新构建**。演练账号的密码是公开的，不清空脚本不让上线。旧数据只改名，不删除：

```bash
./awd-host.sh start-over
./awd-host.sh build
./awd-host.sh install
./awd-host.sh seed
./awd-host.sh check
```

**5. 收尾**，脚本代替不了：

- 用 `./awd-host.sh admin` 查看初始管理员口令，登录后马上改掉。
- 新用户默认没有 AI 额度，因为额度由你的百炼账单付。在 `https://<WWW_HOST>/zh/admin` 的「兑换码」里生成一张给试用账号；
  想给每个新用户都送，改 `SIGNUP_GRANT_CENTS`。
- 用真手机号走一遍：收短信、注册、向 AI 提问、在 Word 里装加载项并登录。

以后改了 `host.env`，运行 `install`；文件里标着「需重新构建」的，先运行 `build`。

### 把加载项装进 Word、Excel、PowerPoint

安装文件是 `https://<CLOUD_HOST>/office-addin/manifest.xml`。升级服务器时加载项会一起更新，不用重装。

- **公司统一装**（Microsoft 365 商业版）：管理员在 Microsoft 365 管理中心「设置 → 集成应用 → 上传自定义应用」上传这个文件。可能过几小时才出现。
- **自己装，Mac**：放进 `~/Library/Containers/com.microsoft.Word/Data/Documents/wef/`（没有就新建），重开 Word，在「加载项」里选它。
  Excel、PowerPoint 把路径里的 `Word` 换成 `Excel`、`Powerpoint`。
- **自己装，Windows**：放进一个共享文件夹，在 Word「信任中心设置 → 受信任的加载项目录」里加上它的网络路径，勾选「在菜单中显示」，重开 Word。
- **WPS**（Windows、Linux）：用浏览器打开 `https://<CLOUD_HOST>/wps-addin/install.html`。Mac 版 WPS 不支持加载项。

## 三、备份与恢复

每天 03:00 自动备份到 `/var/backups/aiworkdeck`，保留 14 份，并复制一份到 `BACKUP_COPY_TO`：另一块盘的目录，或
`root@另一台机器:/backup/aiworkdeck`（先配好免密码的 SSH）。第二份不会自动删旧的。备份里有全部用户数据和密钥，请按密码文件保管。

```bash
./awd-host.sh backup
./awd-host.sh restore /var/backups/aiworkdeck/20261223-030000   # 换成要用的那份；原来的数据改名为 *.before-日期
./awd-host.sh check
```

**换一台服务器**：把一份备份复制到新机器，按「一、演练」克隆同一个版本并运行 `init`，然后运行下面几条，最后改域名解析。

```bash
tar -xzf /root/20261223-030000/config.tar.gz -C /etc/aiworkdeck   # 设置、密钥、证书、品牌文件夹
./awd-host.sh build
./awd-host.sh restore /root/20261223-030000
./awd-host.sh check
```

## 四、升级与回退

只装正式版标签（`v` 开头），不要跟着 master 分支走。先在测试机上升级一遍。

```bash
cd /root/aiworkdeck/deploy/self-host
./awd-host.sh upgrade v0.100.1   # 先备份，再构建、安装、检查；网站中断约 1 分钟
./awd-host.sh rollback           # 新版本有问题时换回上一版的程序，不动数据
```

数据也要退回去的话，再用升级前的那份备份运行 `restore`。

## 五、系统会连接哪些外部地址

`install` 会把所有默认地址改到你的域名，并让服务进程连不上上游的域名。运行时只剩这些，可以用 `./awd-host.sh outgoing 300` 核对：

| 地址 | 谁连 | 用途 |
|---|---|---|
| `dysmsapi.aliyuncs.com`、`<业务空间编号>.cn-beijing.maas.aliyuncs.com` | 官网 | 短信、AI（你自己的账号） |
| `captcha.cn-shanghai.aliyuncs.com` 等 | 官网和用户的浏览器 | 人机验证，配置了才有 |
| `api.github.com` | 官网 | 公开仓的星标数和贡献者 |
| `www.chinamoney.com.cn`、`api.frankfurter.dev` | 官网 | 汇率，用于计算 AI 用量 |
| `appsforoffice.microsoft.com` | 用户的 Word | 微软要求加载项从这里加载 office.js |

**构建时仍会从上游的服务器下载文档编辑器的引擎**，服务器和桌面端都是。想用自己保存的一份，见
[desktop/README.md](../desktop/README.md) 的「The editor engine」和官网仓的 `web-workbench/asset-manifest.json`。

## 六、出问题时

日志：`journalctl -u aiworkdeck-website -n 100`，把 `website` 换成 `cloud`、`case`、`app`。构建日志在 `/var/log/aiworkdeck/`。

| 现象 | 原因和办法 |
|---|---|
| 注册时提示发送失败 | 短信没配好，官网的日志里有短信平台返回的原因 |
| 提示 80 或 443 端口被占用 | 停掉提示里的程序；它只占用另一个 IP 的话，填 `LISTEN_IPS` |
| AI 提示不可用 | 百炼的密钥、业务空间编号不对，或 `AI_MODELS` 里的模型没有开通 |
| 下载按钮显示「安装包尚未发布」 | 正常。发布了自己的桌面安装包后，把 `DOWNLOADS_READY` 改成 `1` 再 `install` |

监控每分钟检查一次服务、内存和磁盘，填了 `ALERT_PHONES` 才发短信。它和业务在同一台机器上，整机宕机时发不出告警，请另外用云监控拨测
`https://<CLOUD_HOST>/api/health/ready`。

数据在 `/opt/aiworkdeck/website/app/data`（账户、订单、插件市场）、`/opt/aiworkdeck/cloud/data`、`/data/aiworkdeck-case`（案件库）和 PostgreSQL 里。
`/etc/aiworkdeck/secrets.env` 和 `registry.key` 是自动生成的密钥，**丢了，已保存的加密数据就解不开**。
其他配置文件每次 `install` 都会重新生成，不要手改。

## 七、已知限制

- 只测试过单台服务器。多台、负载均衡、云数据库都没有测试。
- 手机个人助理的回答默认不带 AI 标识（GB 45438-2025 附录 E）。你在国内向公众提供这项服务时，由你自己判断是否需要：品牌里填 `sites.cn.legal.aigcProducer`（你的公司），
  云后端设环境变量 `AWD_ASSISTANT_AIGC_LABEL_ENABLED=true`。安装脚本不会替你打开；不要用默认品牌打开，那样写的是我们的公司名。
- 桌面端用平台模型新建的 Word、PPT、Excel、PDF、PNG，也按 `sites.cn.legal.aigcProducer` 在文件属性里写隐藏标识，不需要服务器开关。用默认品牌只改服务器地址时不会写；
  填了你自己的公司名就会写。用户自带密钥或用本机模型生成的不写。
- 手机中转只支持本机磁盘或阿里云 OSS，不支持 S3 协议的存储。
- 没有在自建环境里测试过：真实的短信、验证码、支付、AI、OCR、语音转写，把第二份备份复制到另一台机器，换一台服务器，在 Word 里实际安装加载项。
- 桌面端的组件包（PPT、解析、语音、诉讼图）需要另外构建和签名，见 [NATIVE_PACK_DISTRIBUTION.md](NATIVE_PACK_DISTRIBUTION.md)。
- 表格审阅的批量改写在 PostgreSQL 上暂时不能用：有一张表建不出来。
