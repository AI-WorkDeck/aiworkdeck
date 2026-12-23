<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 完整自建手册

在一台自己的服务器上装好整套系统：官网与账户、插件市场、网页版编辑器、云后端（Office / WPS 加载项和手机中转）、
案件库、客户门户、数据库、备份和监控。全部工作由一个脚本完成：`deploy/self-host/awd-host.sh`。

第一次请按「一、演练」做一遍。演练不需要域名、证书，也不需要短信和 AI 账号，大约一小时，大部分时间在等构建。
演练通过后，再按「二、正式上线」换成真的。

手册里的版本 `v0.100.0` 是第一个带有本脚本的正式版。装更新的版本时，把它换成[发布页](https://github.com/AI-WorkDeck/aiworkdeck/releases)上最新的标签。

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
git clone --branch v0.100.0 https://github.com/AI-WorkDeck/aiworkdeck.git /root/aiworkdeck
cd /root/aiworkdeck/deploy/self-host
```

装哪个版本就由这里的标签决定，别处不用再填。git 会提示「detached HEAD」，这是正常的。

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
因为网络中断而失败时，再运行一次同样的命令，已经下载的会保留。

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

下面写的是演练用的域名 `example.test`。用了品牌文件夹时，换成品牌里的域名。

在自己电脑的 hosts 文件里加一行（换成服务器的 IP）：

```text
服务器IP  www.example.test addin.example.test case.example.test app.example.test
```

把服务器上的 `/etc/aiworkdeck/tls/ca.crt` 复制到自己电脑，导入为受信任的根证书。演练结束后请从电脑上删掉它。

第一次登录：

1. 打开 `https://www.example.test/zh/account`，点「还没有密码？设置密码」。
2. 填任意 11 位手机号（1 开头），点「获取验证码」。
3. 在服务器上运行 `./awd-host.sh sms-code`，把看到的验证码填进网页，点「验证并继续」。
4. 填两遍新密码（至少 8 个字符），点「保存密码」。以后用手机号和这个密码登录。

再看这几个地址：

| 地址 | 应该看到 |
|---|---|
| `https://www.example.test/web/` | 网页版编辑器，里面有示例合同。向 AI 提问会得到一句固定的模拟回答 |
| `https://case.example.test/client/` | 客户门户的登录页。直接打开 `case.example.test` 显示 404，是正常的 |
| `https://app.example.test/` | 浏览器版工作台。只有把 `ENABLE_APP` 设为 `1` 才有。用户名 `admin`，口令用下面的 `admin` 命令查看 |

后台口令用这条命令查看。初始管理员口令只在第一次启动的日志里出现，请马上登录改掉：

```bash
./awd-host.sh admin
```

## 二、正式上线

有几件事要等审批，短信和备案常常要一两周甚至更久，请先办。

**1. 定好谁负责什么**

| 事情 | 需要谁 |
|---|---|
| 域名解析、网站备案 | 管域名和云账号的人 |
| 证书的购买和续期 | 同上 |
| 短信签名和模板 | 有营业执照的人。要提交企业资质，审核后还要等运营商报备 |
| AI、短信、验证码的费用 | 公司的阿里云账号 |
| 收费标准、要不要送新用户额度 | 公司负责人 |
| 第二份备份放在哪里 | 管服务器的人 |

**2. 域名**，都解析到这台服务器：

| 配置项 | 用途 | 例 |
|---|---|---|
| `WWW_HOST` | 官网、账户、插件市场、网页版编辑器 | `www.你的域名` |
| `CLOUD_HOST` | Office / WPS 加载项、手机中转 | `addin.你的域名` |
| `CASE_HOST` | 案件库、客户门户 | `case.你的域名` |
| `APP_HOST` | 浏览器版工作台，`ENABLE_APP=1` 时才需要 | `app.你的域名` |

**备案**：服务器在中国大陆时，域名要先通过云服务商做 ICP 备案，没有备案号会被云服务商拦截。网站开通后，再到
[全国互联网安全管理服务平台](https://beian.mps.gov.cn)办公安联网备案。具体要求和时限以当地主管部门为准。
两个号码写进品牌文件夹的 `sites.cn.filing.icp` 和 `publicSecurity`，会显示在页脚。

**3. 证书**：一张覆盖上面全部域名的证书，或一张泛域名证书（`*.你的域名`）。要 PEM 格式；在云服务商那里下载时选「Nginx」。

```bash
install -m 644 证书链文件.pem /etc/aiworkdeck/tls/site.pem
install -m 600 私钥文件.key /etc/aiworkdeck/tls/site.key
```

然后在 `host.env` 里写 `TLS_CERT=/etc/aiworkdeck/tls/site.pem` 和 `TLS_KEY=/etc/aiworkdeck/tls/site.key`。
文件不对、过期、不是一对或缺少域名，`install` 会停下来说明。

续期：用新文件覆盖旧文件，再运行 `./awd-host.sh install`。`check` 会在到期前 14 天开始报「失败」。

**4. 开通外部服务**

| 服务 | 必需？ | 不开会怎样 |
|---|---|---|
| 阿里云短信 | 必需 | 新用户无法注册 |
| 阿里云百炼 | 要用 AI 时必需 | AI 对话不可用，其他功能正常 |
| 阿里云验证码 2.0 | 强烈建议 | 有人能用程序不停请求验证码，短信费由你付。系统自带次数限制，但只是最后一道 |
| 阿里云 OSS | 可选 | 手机照片存在本机磁盘 |

- **短信**：依次申请企业资质、签名、验证码模板。模板里的变量必须叫 `code`，例如「您的验证码是${code}，5 分钟内有效」。
  另建一个 RAM 用户，只给 `AliyunDysmsFullAccess` 权限，用它的 AccessKey。
- **百炼**：地域选北京。业务空间编号在控制台的「业务空间管理」里，API Key 要在同一个空间里建。
  空间里必须开通 `qwen3.8-max`（默认模型）和 `qwen3.8-flash`（内部使用）；还能开哪些，`host.env` 里有列表。
- **验证码 2.0**：在控制台「场景管理」里建场景，得到场景 ID；「概览」页的实例信息里有身份标。另建一个 RAM 用户，给
  `AliyunYundunAFSFullAccess` 权限。四个值写进 `/etc/aiworkdeck/website-extra.env`：

```text
NEXT_PUBLIC_AWD_ALIYUN_CAPTCHA_SCENE_ID=场景ID
NEXT_PUBLIC_AWD_ALIYUN_CAPTCHA_PREFIX=身份标
AWD_ALIYUN_CAPTCHA_ACCESS_KEY_ID=
AWD_ALIYUN_CAPTCHA_ACCESS_KEY_SECRET=
```

**5. 修改 `/etc/aiworkdeck/host.env`**：填域名、证书、短信和百炼的几项，把 `REHEARSAL` 改成 `0`。每一项的说明见「八、全部设置」。

**6. 清空演练数据**。演练账号的密码是公开的，不清空不能上线，脚本会拦住：

```bash
./awd-host.sh start-over
```

它会先问一次，旧数据只改名、不删除。正式启用之后再运行它，它会拒绝。

**7. 重新构建和安装**（域名会写进页面，所以要重新构建）

```bash
./awd-host.sh build
./awd-host.sh install
./awd-host.sh seed
./awd-host.sh check
```

**8. 改掉管理员口令**：`./awd-host.sh admin` 会显示初始口令，登录后马上改。

**9. 给试用的账号一点 AI 额度**。新用户默认没有额度，因为送出去的额度由你的百炼账单付。
打开 `https://<WWW_HOST>/zh/admin` 的「兑换码」，生成一张，在账户页兑换。
想给每个新用户都送，把 `SIGNUP_GRANT_CENTS` 改成金额（单位是分），再运行 `install`。

**10. 用真手机号走一遍**：收短信、注册、向 AI 提问、在 Word 里装加载项并登录。脚本查不了这几件事。

### 把加载项装进 Word、Excel、PowerPoint

安装文件是 `https://<CLOUD_HOST>/office-addin/manifest.xml`，先下载到电脑上。

| 谁装 | 怎么装 |
|---|---|
| 公司统一装（Microsoft 365 商业版） | 管理员打开 Microsoft 365 管理中心 →「设置 → 集成应用 → 上传自定义应用」，选 Office 加载项，上传这个文件，选要给哪些人。员工那里可能要过几小时才出现 |
| 自己装，Mac | 把文件放进 `~/Library/Containers/com.microsoft.Word/Data/Documents/wef/`（没有就新建），重开 Word，在「开始 → 加载项」里选它。Excel、PowerPoint 把路径里的 `Word` 换成 `Excel`、`Powerpoint` |
| 自己装，Windows | 建一个共享文件夹，放进这个文件；Word「文件 → 选项 → 信任中心 → 信任中心设置 → 受信任的加载项目录」里加上它的网络路径，勾选「在菜单中显示」，重开 Word，在「加载项 → 共享文件夹」里选它 |

WPS（Windows、Linux）：用浏览器打开 `https://<CLOUD_HOST>/wps-addin/install.html`，点「安装」。Mac 版 WPS 不支持加载项。

以后升级服务器时，加载项会一起更新，不用重装。

## 三、备份与恢复

每天 03:00 自动备份到 `/var/backups/aiworkdeck`，保留 14 份。**同一块硬盘上的备份防不了硬盘损坏**：
请在 `host.env` 里填 `BACKUP_COPY_TO`，每次备份后会自动再复制一份过去，可以是另一块盘的目录，也可以是另一台机器：

```text
BACKUP_COPY_TO=root@另一台机器的IP:/backup/aiworkdeck
```

写另一台机器时，先让这台服务器的 root 能用 SSH 密钥免密码登录那台机器。第二份不会自动删旧的，请自己定期清理。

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

**换一台服务器**：先把最近一份备份的文件夹复制到新机器，例如 `/root/20261223-030000`。按「一、演练」的第 1、2 步克隆同一个版本并运行 `init`，然后：

```bash
tar -xzf /root/20261223-030000/config.tar.gz -C /etc/aiworkdeck
./awd-host.sh build
./awd-host.sh restore /root/20261223-030000
./awd-host.sh check
```

第一条命令取回旧机器的设置、密钥、证书和品牌文件夹（都要放在 `/etc/aiworkdeck` 里）。
最后把域名解析改到新机器。

建议每季度做一次恢复演练。没有恢复过的备份不算备份。

## 四、升级与回退

只装正式版标签（`v` 开头），不要跟着 master 分支走。先在测试机上升级一遍。

```bash
cd /root/aiworkdeck/deploy/self-host
./awd-host.sh upgrade v0.100.1
```

`v0.100.1` 换成要装的新版本。这条命令会先换到新版本的脚本，再依次备份、构建、安装、检查。构建期间网站照常服务，换版本时中断约 1 分钟。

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
| `dysmsapi.aliyuncs.com`、`<业务空间编号>.cn-beijing.maas.aliyuncs.com` | 官网 | 短信、AI（你自己的账号） |
| `captcha.cn-shanghai.aliyuncs.com`等 | 官网和用户的浏览器 | 人机验证，配置了才有 |
| `api.github.com` | 官网 | 公开仓的星标数和贡献者 |
| `www.chinamoney.com.cn`、`api.frankfurter.dev` | 官网 | 汇率，用于计算 AI 用量 |
| `appsforoffice.microsoft.com`（微软） | 用户的 Word | 微软要求加载项从这里加载 office.js |

构建时还会访问上面「网络」一栏列的站点，以及存放编辑器引擎的地址（见官网仓 `web-workbench/asset-manifest.json`）。

## 七、常见问题

| 现象 | 原因和办法 |
|---|---|
| 提示「不在正式版标签上」 | 克隆时没有写 `--branch`。照提示里的命令换过去 |
| 官网构建一直失败，提示 `internal/font/google` | 连不上 Google Fonts，见「准备」 |
| `check` 里某个服务失败 | `journalctl -u aiworkdeck-<名字> -n 50` 看最后的报错 |
| 官网能打开，注册时提示发送失败 | 短信没配好。`journalctl -u aiworkdeck-website | grep sms` 能看到短信平台返回的原因 |
| 提示「80 或 443 端口被别的程序占用」 | 停掉提示里的程序。它只占用另一个 IP 的话，在 `host.env` 的 `LISTEN_IPS` 里写这台服务器自己的 IP |
| AI 提示不可用 | 百炼的密钥、业务空间编号不对，或 `AI_MODELS` 里的模型没有开通 |
| 下载按钮显示「安装包尚未发布」 | 正常。发布了自己的桌面安装包后，把 `DOWNLOADS_READY` 改成 `1` 再 `install` |

## 八、全部设置

都在 `/etc/aiworkdeck/host.env`。改完运行 `./awd-host.sh install`；标 ★ 的要先运行 `build`。

| 设置 | 默认 | 说明 |
|---|---|---|
| `WWW_HOST`、`CLOUD_HOST`、`CASE_HOST`、`APP_HOST` ★ | `example.test` 的子域名 | 四个域名。填了 `BRAND_DIR` 时不用填，自动从品牌文件夹读取；工作台用 `app.` 加主域名 |
| `BRAND_DIR` ★ | 空 | 品牌文件夹的绝对路径。空 = 不换品牌 |
| `ENABLE_APP` ★ | `0` | `1` = 安装浏览器版工作台，多占约 3 GB 内存 |
| `WEBSITE_REF` ★ | `auto` | 官网的提交号。`auto` = 所装版本发布时的那一份 |
| `REHEARSAL` | `1` | `1` = 短信和 AI 用模拟服务。上线改成 `0` |
| `TLS_CERT`、`TLS_KEY` | 空 | 证书链和私钥的绝对路径。空 = 测试证书 |
| `LISTEN_IPS` | 空 | 只在 443 端口被别的程序占用时才填 |
| `DOWNLOADS_READY` | `0` | 发布了自己的桌面安装包后改成 `1`，官网的下载按钮才可用 |
| `SMS_ACCESS_KEY_ID`、`SMS_ACCESS_KEY_SECRET` | 空 | 发短信的 RAM 用户 |
| `SMS_SIGN_NAME`、`SMS_TEMPLATE_CODE` | 空 | 短信签名、验证码模板编号 |
| `ALERT_SMS_TEMPLATE_CODE`、`ALERT_PHONES` | 空 | 告警短信的模板和手机号。模板里的变量是 `name` 和 `time` |
| `DASHSCOPE_API_KEY`、`BAILIAN_WORKSPACE_ID` | 空 | 百炼的 API Key 和业务空间编号 |
| `AI_MODELS` | `qwen3.8-max qwen3.8-flash` | 已开通的模型，空格分隔。不能只写 `qwen3.8-flash`，它不出现在菜单里 |
| `RELAY_OSS_ENDPOINT`、`RELAY_OSS_BUCKET`、`RELAY_OSS_AK_ID`、`RELAY_OSS_AK_SECRET` | 空 | 手机照片放阿里云 OSS。空 = 放本机 |
| `SIGNUP_GRANT_CENTS` | `0` | 送给每个新用户的 AI 额度，单位是分 |
| `BACKUP_DIR`、`BACKUP_KEEP` | `/var/backups/aiworkdeck`、`14` | 备份目录和保留份数 |
| `BACKUP_COPY_TO` | 空 | 第二份备份放哪里 |

另外两个文件写额外的环境变量，一行一个：`website-extra.env` 给官网，`backend-extra.env` 给三个后端。常用的有：

| 变量（写进 `website-extra.env`） | 用途 |
|---|---|
| `NEXT_PUBLIC_AWD_ALIYUN_CAPTCHA_SCENE_ID`、`NEXT_PUBLIC_AWD_ALIYUN_CAPTCHA_PREFIX` ★ | 人机验证的场景 ID 和身份标 |
| `AWD_ALIYUN_CAPTCHA_ACCESS_KEY_ID`、`AWD_ALIYUN_CAPTCHA_ACCESS_KEY_SECRET` | 人机验证的 RAM 用户 |
| `WXPAY_APPID`、`WXPAY_MCHID`、`WXPAY_SERIAL_NO`、`WXPAY_APIV3_KEY`、`WXPAY_PRIVATE_KEY_PATH`、`WXPAY_PUBLIC_KEY_ID`、`WXPAY_PUBLIC_KEY_PATH` | 微信支付，值都在微信支付商户平台。换了品牌的话，还要在品牌文件夹里写价格，见换标手册 |

官网的全部变量、不填会怎样、去哪里拿，见官网仓库 [docs/self-hosting.md](https://github.com/AI-WorkDeck/aiworkdeck-website/blob/master/docs/self-hosting.md) 的「Settings」表（英文）。

## 九、东西放在哪里

| 位置 | 内容 |
|---|---|
| `/etc/aiworkdeck/host.env` | 主要配置，见「八、全部设置」 |
| `/etc/aiworkdeck/secrets.env`、`registry.key` | 自动生成的密钥。**丢了，已保存的加密数据就解不开**；备份里有一份 |
| `/opt/aiworkdeck/website/app/data` | 账户、订单、插件市场 |
| `/opt/aiworkdeck/cloud/data` | 云后端的文件 |
| `/data/aiworkdeck-case` | 案件库：全部案卷和历史版本 |
| PostgreSQL 的 `aiworkdeck_cloud`、`aiworkdeck_case`、`aiworkdeck_app` 库 | 各后端的数据 |

服务只监听本机端口：官网 3000、云后端 9696、案件库 9797、工作台 9898。对外都经过 nginx。

`/etc/aiworkdeck` 里的 `site.yml`、`hosts`，各服务的 `env`，以及 nginx 和 systemd 的文件，每次 `install` 都会重新生成，不要手改。

## 十、已知限制

- 只测试过单台服务器。多台、负载均衡、云数据库都没有测试。
- 手机中转只支持本机磁盘或阿里云 OSS，不支持 S3 协议的存储。
- 真实的短信、验证码、支付、AI、OCR、语音转写没有在自建环境里测试过，演练用的是模拟服务。
- 把第二份备份复制到另一台机器（SSH）、换一台服务器恢复、在 Word 里实际安装加载项，也还没有测试过。
- 桌面端的组件包（PPT、解析、语音、诉讼图）需要另外构建和签名，见 [NATIVE_PACK_DISTRIBUTION.md](NATIVE_PACK_DISTRIBUTION.md)，本脚本不处理。
- 表格审阅的批量改写在 PostgreSQL 上暂时不能用：v0.97.2 有一张表建不出来。
