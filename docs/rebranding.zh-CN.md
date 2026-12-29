<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 换标手册

> **这是发布前的版本**，在分支 `brand/into-master` 上。可以演练和准备，正式使用请等 `v0.100.0`。查过什么、三个仓库的下载命令，见 [README](../README.zh-CN.md)。
>
> 正式版发布前，手册里的命令这样改：
>
> - fork 时不要勾选「只复制默认分支」，三个仓库都要带上 `brand/into-master`。
> - `git switch -c my-brand v0.100.0` 改成 `git switch -c my-brand upstream/brand/into-master`；手机端流程里的 `@main` 改成 `@brand/into-master`。
> - 试着构建时，版本号用 `0.99.0-代号.1`，这样以后的 `0.100.0-代号.1` 才会被当作更新。

把整套产品换成自己的名称、标志、颜色、公司、域名和密钥，并且以后还能直接拉取上游的新版本。

做法只有一条：**你的一切都放在一个「品牌文件夹」里，三个代码仓一个字都不改。** 构建时用环境变量 `AWD_BRAND_DIR`
指出这个文件夹的**绝对路径**；不设就会构建出上游的品牌。

本手册只写看代码猜不到的事：先后顺序、要申请的账号、密钥、哪些事不能反悔。每个键的含义在 `brand/schema/brand-schema.json`，
图片尺寸、价格写法在 [brand/README.md](../brand/README.md)，两个完整的例子在 `brand/fixtures/`。

`v0.100.0` 是第一个支持换标的正式版。用更新的版本时，换成[发布页](https://github.com/AI-WorkDeck/aiworkdeck/releases)上最新的标签。
例子里的公司「青禾法律科技」是虚构的。

## 测过什么，没测过什么

官网、后端、Office / WPS 加载项、客户门户、macOS、Windows、iOS、安卓、小程序都用虚构品牌完整构建过，没有用任何证书。

**没有测过**：签名和公证、上架应用商店、私有的品牌仓库、真实的短信和域名、已装的软件收到下一次更新、鸿蒙。

## 一、准备仓库

1. 把 `aiworkdeck`、`aiworkdeck-website`、`aiworkdeck-mobile` fork 到自己的组织。**先不要打开 Actions**，原因见第四步。
2. 建一个私有仓库放品牌文件夹，例如 `brand-qinghe`。以后只改这一个仓库。
3. 从正式版建自己的分支。`master` 永远和上游一样，`my-brand` 是正式版加你自己的一个流程文件：

```bash
git clone https://github.com/你的组织/aiworkdeck.git && cd aiworkdeck
git remote add upstream https://github.com/AI-WorkDeck/aiworkdeck.git
git fetch upstream --tags
git switch -c my-brand v0.100.0
```

## 二、建品牌文件夹

```bash
node brand/tools/new-brand.mjs ~/brand-qinghe \
  --id qinghe \
  --domain qinghe-law.example \
  --name-zh 青禾案头 \
  --name-en "Qinghe Desk" \
  --company-zh 青禾法律科技有限公司 \
  --company-en "Qinghe Legal Technology Ltd"
```

`--id` **定了就不要改**：它决定电脑上的数据文件夹和安装包标识，改了等于换了一个软件。

会得到两个文件夹：

- `~/brand-qinghe`：品牌文件夹，提交到私有仓库。
- `~/brand-qinghe-private`：两把私钥，**离线保存，不要放进任何代码仓**。`registry.key` 给插件市场签名，`update.key` 给桌面端更新签名。
  丢了 `update.key`，已经装出去的软件就再也收不到更新。

## 三、填写和检查

```bash
node brand/tools/validate.mjs --draft ~/brand-qinghe     # 还差什么、去哪里拿
node brand/tools/validate.mjs --release ~/brand-qinghe   # 正式构建前必须通过
```

第一条逐行列出没填的（`TODO`）和填错的（`FAIL`）。这几样要等别人，请先办：

| 要办的 | 谁办 | 填到哪里 |
|---|---|---|
| 网站备案号 | 管云账号的人 | `sites.cn.filing.icp` |
| 短信签名和验证码模板，要审核 | 有营业执照的人 | `messaging.sms` |
| 苹果开发者 Team ID、小程序 AppID | 开通这两个账号的人。不做就把 `ids.ios`、`ids.miniprogram` 整段删掉 | `ids` |
| 服务条款、隐私政策、争议解决地 | 律师 | `legal/cn/zh-CN/`、`sites.cn.legal.forum` |
| 标志和各端图标 | 设计师。文件夹里现有的只是占位图 | `logo/` |

**发布过一次就不要再改**：`id`、`ids.dataDirName`、`ids.ports`、`ids.desktop`、`ids.office.addinId`、`ids.ios.bundleId`、`ids.android`、
`update`、`trust`。这些值已经自动算好，能和上游的软件装在同一台电脑上。

**先关着的功能**，需要时再开：

- 收费：没有 `pricing.json` 就什么都不卖，也不显示价格。金额的单位是分，写好后 `validate.mjs` 会换算成元给你核对。收款还要在服务器上配微信支付。
- 内容出境提示：`sites.cn.legal.crossBorderConsent`。只要接了一个在境外运行的模型，就必须打开。由公司里负责数据合规的人决定。
- 桌面端的幻灯片、OCR、语音、诉讼可视化组件：要先自己构建和发布，再从 `features.excludeServices` 和 `excludePacks` 里删掉。
- 深色模式、论坛、会员等级等：`features` 里的同名开关。

自己的 AI 技能见[自己的技能包](own-skills.zh-CN.md)。

## 四、构建

### 服务器：官网、后端、Office / WPS 加载项、浏览器版工作台

按[完整自建手册](self-hosting.zh-CN.md)安装，在 `init` 之后、`build` 之前多做三件事：

1. 把品牌文件夹放到服务器的 `/etc/aiworkdeck/brand`。
2. 用自己的 `registry.key` 覆盖 `/etc/aiworkdeck/registry.key`，权限 600。
3. 在 `/etc/aiworkdeck/host.env` 里写 `BRAND_DIR=/etc/aiworkdeck/brand`。域名会自动从品牌文件夹读取。

### 桌面端

**在 GitHub 上构建。请按顺序做**：上游自己用的流程里有定时运行和用来发布的，Actions 一打开就可能被触发。

1. 在 `my-brand` 分支上新建 `.github/workflows/my-desktop.yml`，提交并推送：

```yaml
name: My desktop app
on:
  workflow_dispatch:
    inputs:
      version: { description: '0.100.0-qinghe.1', required: true }
jobs:
  desktop:
    uses: ./.github/workflows/brand-desktop.yml
    with:
      brand_repo: 你的组织/brand-qinghe   # 品牌文件夹不在仓库最上层时，再加一行 brand_path
      version: ${{ inputs.version }}
    secrets: inherit
```

2. 在 fork 的设置里把 `my-brand` 设为默认分支。只有默认分支上的流程才有「Run workflow」按钮。
3. 打开 Actions，**马上**关掉用不到的流程。以后每次合并新版本，也要再运行一次，因为新增的流程默认是启用的：

```bash
R=你的组织/aiworkdeck
gh workflow list -R $R --limit 100 --json id,path -q '.[] | select(.path | test("/(my-desktop|brand-desktop).yml$") | not) | .id' |
  while read id; do gh workflow disable $id -R $R; done
```

4. 运行「My desktop app」，约半小时。安装包在这次运行的 Artifacts 里，不会自动发布。macOS 的机器有时要排队几个小时。

签名和读取私有品牌仓库要用的密钥都是可选的，名称见 [brand/README.md](../brand/README.md)。**没有签名的安装包只适合自己测试**：
macOS 会拦下，Windows 会警告「未知发布者」。

也可以在自己的 Mac（Apple 芯片）或 Windows x64（Git Bash）上构建当前系统的版本，要有 Node.js 22.12 以上、JDK 21 和 Maven。
结果在 `desktop/release/qinghe/`：

```bash
AWD_BRAND_DIR=~/brand-qinghe desktop/scripts/build-app.sh 0.100.0-qinghe.1
```

**发布给用户**：更新和下载都来自你自己的服务器。两个系统要用同一个提交、同一个品牌文件夹、同一个版本号构建。

```bash
gh run download 运行编号 -R 你的组织/aiworkdeck -D results
AWD_BRAND_DIR=~/brand-qinghe UPDATE_SIGNING_KEY="$(cat ~/brand-qinghe-private/update.key)" \
  node desktop/scripts/make-update-feed.mjs results 0.100.0-qinghe.1 feed --first
# 清单最后传，免得用户拿到清单时文件还没传完
rsync -a --exclude 'manifest.json*' --exclude latest.json feed/ root@服务器:/opt/aiworkdeck/static/update/desktop/
rsync -a feed/ root@服务器:/opt/aiworkdeck/static/update/desktop/
```

- `--first` 只在第一次发布时写。只做一个系统时，加 `--platforms win-x64` 或 `--platforms mac-arm64`。
- 服务器上旧的文件不要删，还没更新的软件会用到。
- 第一次发布后，把 `host.env` 里的 `DOWNLOADS_READY` 改成 `1`，运行 `./awd-host.sh install`。

### 手机端

流程文件放在**品牌仓库**里，在那里打开 Actions；手机仓库的 fork 不加文件，也不用打开 Actions。
`aiworkdeck-mobile` 的 fork 要设为公开，或者和品牌仓库在同一个组织里并允许组织内使用。新建 `.github/workflows/phone-apps.yml`：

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

得到 `android`、`ios`、`miniprogram` 三份没有签名的构建结果，不会上传到任何应用商店。
签名、上架和在自己电脑上构建，见手机仓库的 [docs/BRAND.md](https://github.com/AI-WorkDeck/aiworkdeck-mobile/blob/main/docs/BRAND.md)。
**安卓的签名密钥丢了，就再也不能更新已上架的应用。**

## 五、检查有没有残留上游的名称

桌面端和手机端在构建时自动检查，有残留就不会成功。服务器运行 `./awd-host.sh check-brand`，最后一行应是「没有残留」。
下载回来的文件想再查一遍，或查单个产物：

```bash
node brand/tools/check-output.mjs --brand ~/brand-qinghe results   # 查 Windows 安装包要先装 7-Zip
```

程序查不出画在图片里的字。请自己看一遍登录页、关于窗口、设置页、安装界面、邮件，以及 Word 修订里的作者名。

换标以后还会连接哪些外部地址，见自建手册[第五节](self-hosting.zh-CN.md#五系统会连接哪些外部地址)。构建时仍会从上游的服务器下载文档编辑器的引擎。

## 六、版本号和升级

版本号用「上游版本-代号.序号」，每一段都按数字比大小：`0.100.0` 比 `0.99.0` 新。

- 只改了自己的内容：序号加一，`0.100.0-qinghe.2`。已安装的软件当作小更新收到。
- 上游版本变了：序号从 1 开始，`0.100.1-qinghe.1`。
- 改了图标、名称、更新地址、预装技能：小更新带不过去，要等版本号的前两段变大时再发，或让用户重新安装。

每次上游发布正式版：

```bash
git fetch upstream --tags
git switch master && git merge --ff-only upstream/master && git push origin master
git switch my-brand && git merge v0.100.1 && git push origin my-brand
```

然后看 `brand/CHANGELOG.md` 有没有要新填的值，重新运行 `validate.mjs --release`，先升级测试服务器，再升级正式服务器，最后重新构建桌面端和手机端。

合并时有冲突，说明有人改过上游的文件。`git diff --stat v0.100.0 my-brand` 只应列出你自己的流程文件；把其他改动移进品牌文件夹或做成插件。
