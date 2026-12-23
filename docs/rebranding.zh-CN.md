<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 换标手册

把整套产品换成自己的名称、标志、颜色、公司、域名和密钥，并且以后还能直接拉取上游的新版本。

做法只有一条：**你的一切都放在一个「品牌文件夹」里，三个代码仓一个字都不改。** 构建时告诉程序文件夹在哪里，产出就是你的品牌。

例子里的公司「青禾法律科技」是虚构的。

## 目前能用到哪一步

| 部分 | 状态 |
|---|---|
| 建品牌文件夹、检查、生成密钥 | 可用 |
| 服务器：官网、后端、Office / WPS 加载项、客户门户 | v0.98.0 之后的正式版可用 |
| 桌面端：macOS、Windows | 同上 |
| 手机端：iOS、安卓、小程序 | 同上 |
| 鸿蒙 | 同上，但还没有用别的品牌构建过 |

用虚构品牌「青禾案头」在测试版上完整走过一遍，没有用任何证书。这几件事**没有测过**：签名和公证、上架应用商店、私有的品牌仓库、
真实的短信和域名、已装的软件收到下一次更新。

## 第一步：准备

- 一台 Mac 或 Linux 电脑，装好 git 和 Node.js 22。
- 把三个仓库 fork 到自己的 GitHub 组织：`aiworkdeck`、`aiworkdeck-website`、`aiworkdeck-mobile`。不要改里面已有的任何文件。
- 再建一个**私有**仓库放品牌文件夹，例如 `brand-qinghe`。以后你只改这一个仓库。

```bash
git clone https://github.com/AI-WorkDeck/aiworkdeck.git
cd aiworkdeck
```

## 第二步：建品牌文件夹

```bash
node brand/tools/new-brand.mjs ~/brand-qinghe \
  --id qinghe \
  --domain qinghe-law.example \
  --name-zh 青禾案头 \
  --name-en "Qinghe Desk" \
  --company-zh 青禾法律科技有限公司 \
  --company-en "Qinghe Legal Technology Ltd"
```

| 参数 | 怎么定 |
|---|---|
| `--id` | 英文小写代号。**定了就不要改**：它决定电脑上的数据文件夹和安装包标识，改了等于换了一个软件 |
| `--domain` | 主域名，不带 `www.` |
| `--name-zh`、`--name-en` | 产品名 |
| `--company-zh`、`--company-en` | 营业执照上的公司全称，以及对外使用的英文全称 |

会得到两个文件夹：

- `~/brand-qinghe`：品牌文件夹，放进你的私有仓库。
- `~/brand-qinghe-private`：两把私钥。**离线保存，不要放进任何代码仓。** `update.key` 给桌面端更新签名，`registry.key` 给插件市场签名。
  丢了 `update.key`，已经装出去的软件就再也收不到更新。

代号和域名能推出来的几十个值已经填好。还要你填的，程序都写成了 `TODO`，并注明去哪里拿。

## 第三步：填写

随时可以看还差什么：

```bash
node brand/tools/validate.mjs --draft ~/brand-qinghe
```

每行 `TODO` 是一个没填的值，`FAIL` 是填错的值。填完一个就再看一遍，直到没有 `TODO`。

### 必须自己填的

都在 `brand.json` 里：

| 值 | 是什么 | 从哪里来 | 例 |
|---|---|---|---|
| `company.registrationNo` | 统一社会信用代码 | 营业执照 | 18 位代码 |
| `company.registeredAddress` | 注册地址，中英文 | 营业执照；英文自己译 | `测试市青禾路1号` |
| `sites.cn.filing.icp` | 网站备案号 | 云服务商的备案系统 | `京ICP备00000000号-1` |
| `sites.cn.legal.forum` | 发生争议时在哪里解决 | 律师定 | `北京仲裁委员会` |
| `messaging.sms.signName` | 短信签名 | 短信服务控制台，要先审核通过 | `青禾科技` |
| `messaging.sms.templateCode` | 验证码短信模板编号 | 同上 | `SMS_000000000` |
| `ids.ios.teamId` | 苹果开发者 Team ID | 苹果开发者网站「会员资格」 | 10 位字母数字 |
| `ids.miniprogram.appId` | 小程序 AppID | 微信公众平台「开发设置」 | `wx` 开头 |

不做 iOS 或小程序的话，把 `ids.ios` 或 `ids.miniprogram` 整段删掉。

`copy.json` 里：

| 值 | 是什么 |
|---|---|
| `edition` | 产品名旁边的几个字，如「专业版」 |
| `tagline` | 登录页的大字口号。`accent` 是最后要变色的几个字，必须和口号的结尾完全一样，标点也算 |
| `lead` | 口号下面的一两句说明 |
| `valueStatement` | 登录页底部的一句话 |

### 必须自己做的文件

| 文件 | 要求 |
|---|---|
| `logo/mark.png` | 标志图形，正方形，透明底，1024 像素 |
| `logo/lockup.png` | 标志加名称，横排，透明底 |
| `logo/app-icon-desktop.png` | 桌面图标，1024×1024，带底色 |
| `logo/app-icon-mobile.png` | 手机图标，1024×1024，**不能有透明** |
| `logo/android-foreground.png` | 安卓图标前景，432×432，图形放在中间三分之二以内 |
| `logo/app-icon-office.png` | Office 里的小图标，正方形，缩到 16 像素仍能看清 |
| `legal/cn/zh-CN/terms.md`、`privacy.md` | 你自己的服务条款和隐私政策。文件里有格式示范；换成正文后，删掉第一行 `TODO` |

建文件夹时放进去的图片只是占位图。没换掉，检查会一直提示。

法律文本和邮件模板里可以写 `[[brand]]`、`[[company]]`、`[[support.email]]`，构建时会换成你的名称。邮件模板可以不做；做的话，网页里的 `<title>` 就是邮件标题，不能空。

### 已经填好、通常不用改的

| 值 | 填的是什么 | 什么时候改 |
|---|---|---|
| `company.registrationLabel` | 「统一社会信用代码」这几个字 | 公司不在中国内地 |
| `sites.cn.web`、`sites.cn.hosts` | `www`、`addin`、`case` 三个子域名 | 子域名想换别的名字。必须和服务器上的一致 |
| `contact.supportEmail`、`contactEmail` | `support@你的域名` | 客服邮箱不是这个 |
| `ids.dataDirName`、`ids.ports`、`ids.desktop`、`ids.office.addinId` | 由代号算出，保证能和上游的软件装在同一台电脑上 | **发布过一次之后不要再改** |
| `ids.ios.bundleId`、`ids.android` | 域名倒写加代号 | 你已经在应用商店注册了别的标识 |
| `ids.documentAiAuthor` | AI 在 Word 修订里的作者名 | 想换个写法。会留在用户发出去的文件里 |
| `update`、`trust` | 更新地址和两把公钥 | 不要改 |
| `features` | 只开中英文，关掉试用码、捐赠、开源展示、上游的宣传内容 | 需要某项功能 |

### 可选

| 值 | 不填会怎样 |
|---|---|
| `palette.json` 里的颜色 | 用占位配色。改颜色时要满足对比度要求，检查会算给你看 |
| `theme.json` 里的字体和圆角 | 用系统字体 |
| `assets.art`（安装界面、分享图） | 用你的名称和颜色自动画 |
| `sites.cn.filing.appIcp`、`publicSecurity` | 页面上不显示 |
| `source` | 不显示源代码链接 |
| `store/`（应用商店的文字） | 上架时手工填。要填就把一个商店的文字填全，只填一半检查不通过 |
| `sites.intl` | 没有国际站，界面里也不出现 |

全部键的说明在 `brand/schema/brand-schema.json`。

## 第四步：检查品牌文件夹

开发时用 `--draft`。正式构建前必须通过这一条：

```bash
node brand/tools/validate.mjs --release ~/brand-qinghe
```

最后一行应是 `valid (release)`。

检查会拦住这些事：缺文件、图片尺寸不对、文字对比度不够、用了上游的域名或标识、把私钥放进了文件夹。

## 第五步：构建

每次构建都用环境变量 `AWD_BRAND_DIR` 指出品牌文件夹，写**绝对路径**。不设就会构建出上游的品牌。

### 官网、后端、Office 加载项

按[完整自建手册](self-hosting.zh-CN.md)安装服务器，只多做三件事，都在 `init` 之后、`build` 之前：

1. 把品牌文件夹放到服务器上，例如 `/etc/aiworkdeck/brand`。
2. 把 `registry.key` 放到 `/etc/aiworkdeck/registry.key`，覆盖自动生成的那把，权限设为 600。
3. 在 `/etc/aiworkdeck/host.env` 里写 `BRAND_DIR=/etc/aiworkdeck/brand`。

域名会自动从品牌文件夹读取，不用再填。密钥和文件夹对不上时，脚本会停下来说明。

### 桌面端

> 尚未完成：下面的 GitHub 流程还没有成功跑过一次，跑通后会去掉这句话。

**在 GitHub 上构建**，不需要自己准备 Mac 和 Windows 电脑。先在 `aiworkdeck` 的 fork 里打开 Actions，再下载 fork，建一个自己的分支：

```bash
git clone https://github.com/你的组织/aiworkdeck.git && cd aiworkdeck
git remote add upstream https://github.com/AI-WorkDeck/aiworkdeck.git
git fetch upstream --tags
git switch -c my-brand v0.98.0
```

`v0.98.0` 换成你要用的正式版。分支要从正式版开始，不要从最新的提交开始。

fork 里有两个分支：`master` 永远和上游一样；`my-brand` 是你选的正式版，再加下面这一个文件。上游没有同名文件，更新时不会冲突。

新建 `.github/workflows/my-desktop.yml`：

```yaml
name: My desktop app
on:
  workflow_dispatch:
    inputs:
      version: { description: '0.98.0-qinghe.1', required: true }
jobs:
  desktop:
    uses: ./.github/workflows/brand-desktop.yml
    with:
      brand_repo: 你的组织/brand-qinghe   # 品牌文件夹不在仓库最上层时，再加一行 brand_path
      version: ${{ inputs.version }}      # 上游版本-代号.序号
    secrets: inherit
```

提交并推送：

```bash
git add .github/workflows/my-desktop.yml && git commit -m "Build workflow of my brand"
git push -u origin my-brand
```

在 fork 的设置里把 `my-brand` 设为默认分支。GitHub 只给默认分支上的流程显示「Run workflow」按钮。

**关掉用不到的流程**。打开 Actions 后，上游自己用的流程也会在你的 fork 里启用，其中有定时运行的，也有用来发布的。
用 [gh 命令行工具](https://cli.github.com)登录后，只留下桌面端这两个：

```bash
R=你的组织/aiworkdeck
gh workflow list -R $R --limit 100 --json id,path -q '.[] | select(.path | test("/(my-desktop|brand-desktop).yml$") | not) | .id' |
  while read id; do gh workflow disable $id -R $R; done
```

以后每次合并上游的新版本，再运行一次：新增的流程默认是启用的。

然后在 Actions 页面运行它，大约半小时。macOS 和 Windows 的安装包在这次运行的「Artifacts」里下载，不会自动发布到任何地方。

提示「not acquired by Runner」说明 GitHub 暂时没有空闲的电脑，等一会儿点「Re-run failed jobs」就行。

下面的密钥都是可选的，在 fork 的「Settings → Secrets and variables → Actions」里添加。运行结束后的摘要会写明哪些没有签名。

| 密钥 | 用途 |
|---|---|
| `BRAND_REPO_TOKEN` | 品牌仓库是私有的时候，用来读取它。**这种情况还没有实际测过** |
| `CSC_LINK`、`CSC_KEY_PASSWORD` | macOS 签名：Developer ID Application 证书（.p12 转成 base64）和密码 |
| `APPLE_API_KEY_B64`、`APPLE_API_KEY_ID`、`APPLE_API_ISSUER` | macOS 公证：App Store Connect API 密钥（.p8 转成 base64） |
| `WIN_CSC_LINK`、`WIN_CSC_KEY_PASSWORD` | Windows 签名：证书（.pfx 转成 base64）和密码 |
| `AZURE_SIGNING_TENANT_ID`、`AZURE_SIGNING_CLIENT_ID`、`AZURE_SIGNING_CLIENT_SECRET`、`AZURE_SIGNING_ENDPOINT`、`AZURE_SIGNING_ACCOUNT`、`AZURE_SIGNING_PROFILE` | Windows 改用 Azure Artifact Signing，代替 .pfx |

**在自己的电脑上构建**：

```bash
AWD_BRAND_DIR=~/brand-qinghe desktop/scripts/build-app.sh 0.98.0-qinghe.1
```

只能构建当前系统的版本：Apple 芯片的 Mac 出 macOS 版，Windows x64（在 Git Bash 里运行）出 Windows 版。
要先装好 Node.js 22.12 以上、JDK 21 和 Maven。结果在 `desktop/release/qinghe/`。

**没有签名会怎样**：安装包能构建出来，但只适合自己测试，不要发给客户。

- macOS：从网上下载后打不开，系统提示无法验证开发者，或说软件已损坏。用户要到「系统设置 → 隐私与安全性」里手动放行，有些公司的电脑不允许这样做。
- Windows：会弹出蓝色的 SmartScreen 警告，写着「未知发布者」，要点「更多信息 → 仍要运行」。公司电脑和杀毒软件可能直接拦下。
- 只签名、没有公证的 macOS 安装包同样会被拦。

**发布给用户**：把安装包和更新文件放到服务器的 `/opt/aiworkdeck/static/update/desktop/`，官网的下载按钮和已安装的软件都从这里取。
要放哪些文件、怎么检查，见官网仓库 [docs/self-hosting.md](https://github.com/AI-WorkDeck/aiworkdeck-website/blob/master/docs/self-hosting.md)
的「Desktop installers and updates」一节。放好后把 `host.env` 里的 `DOWNLOADS_READY` 改成 `1`，再运行 `install`。

### 手机端

**在 GitHub 上构建**。和桌面端不同，这个文件放在**品牌仓库**里，手机仓库的 fork 一个文件都不用加。

1. 在品牌仓库里打开 Actions。
2. `aiworkdeck-mobile` 的 fork 要设为公开；或者和品牌仓库在同一个组织里，并在 fork 的 Actions 设置里允许组织内其他仓库使用。
   这个 fork 自己不用打开 Actions，构建都在品牌仓库里运行。
3. 在品牌仓库里新建 `.github/workflows/phone-apps.yml`：

```yaml
name: phone-apps
on:
  workflow_dispatch:
    inputs:
      version: { description: "版本号，例如 1.2.0", required: true }
permissions:
  contents: read
jobs:
  build:
    uses: 你的组织/aiworkdeck-mobile/.github/workflows/brand-build.yml@main
    with:
      brand_repo: ${{ github.repository }}
      brand_ref: ${{ github.sha }}
      brand_path: .
      version: ${{ inputs.version }}
```

4. 提交后，在 Actions 页面运行它。安卓和小程序几分钟，iOS 将近一小时。完成后可以下载三份东西：`android`、`ios`、`miniprogram`。

这样构建出来的包没有签名，只能证明品牌没有问题，不能上架。它也不会替你上传到任何应用商店。
签名要用的密钥和写法，见手机仓库 [docs/BRAND.md](https://github.com/AI-WorkDeck/aiworkdeck-mobile/blob/main/docs/BRAND.md) 第 4 节。

**在自己的电脑上构建**，先选品牌：

```bash
git clone https://github.com/你的组织/aiworkdeck-mobile.git && cd aiworkdeck-mobile
export AWD_BRAND_DIR=~/brand-qinghe
npm ci
npm run brand:check
```

| 端 | 命令 | 你要自己准备 |
|---|---|---|
| 安卓 | `cd android && ./gradlew :app:assembleCnRelease` | JDK 21、Android SDK；自己的签名密钥。**密钥丢了就再也不能更新已上架的应用** |
| 小程序 | `npm run brand:gen`，再用微信开发者工具打开仓库文件夹 | 认证过的小程序账号，上传密钥 |
| iOS | `cd ios && xcodegen generate`，再用 Xcode 打开 | 一台 Mac、苹果公司开发者账号 |
| 鸿蒙 | 见手机仓库 `harmony/README.md` | 华为开发者账号、DevEco Studio |

手机应用的版本号由你自己定，和桌面端无关。`ids.ios`、`ids.android`、`ids.miniprogram` 里没有写的端不会构建。

## 第六步：检查有没有残留上游的名字

对每一份构建产物都运行：

```bash
node brand/tools/check-output.mjs --brand ~/brand-qinghe 构建产物的文件夹
```

最后一行应是 `0 value(s) of the default brand`。它会查文字、图片、压缩包里的内容，但查不出画在图片里的字，所以还要自己打开软件看一遍：
登录页、关于窗口、设置页、安装界面、邮件、Word 修订里的作者名。

再确认你没有改动上游的文件，下面这条应该什么都不输出：

```bash
git status --porcelain
```

## 版本号

用「上游版本-代号.序号」，例如 `0.98.0-qinghe.1`。

- 上游版本不变、只改了自己的内容：序号加一，`0.98.0-qinghe.2`。已安装的软件会当作小更新收到。
- 上游版本变了：序号从 1 开始，`0.99.0-qinghe.1`。
- 改了图标、名称、更新地址这类和安装包有关的内容，小更新带不过去，要等上游版本变了再发，或让用户重新安装。

## 拉取上游的新版本

在 `aiworkdeck` 的 fork 里，每次上游发布正式版（`v` 开头的标签）时运行，把 `v0.98.0` 换成要用的版本：

```bash
git fetch upstream --tags
git switch master && git merge --ff-only upstream/master && git push origin master
git switch my-brand && git merge v0.98.0 && git push origin my-brand
```

`--ff-only` 被拒绝，说明有人在 fork 的 `master` 上提交过东西，把那次提交移到 `my-brand`。

然后：

1. 看 `brand/CHANGELOG.md`，有没有要新填的值。
2. 重新运行 `validate.mjs --release`。
3. 先在测试服务器上升级，再升级正式服务器（见自建手册「升级与回退」）。
4. 重新构建桌面端和手机端，再做一次残留检查。

如果合并时提示冲突，说明有人改过上游的文件。把改动移进品牌文件夹，或做成插件。

