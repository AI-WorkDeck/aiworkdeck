> **这是发布前的完整代码**，放在分支 `brand/into-master` 上，三个仓库同名。可以用它演练、准备换标和试着构建；**正式使用请等 `v0.100.0` 发布**，到时换到那个标签。
>
> ```bash
> git clone --branch brand/into-master https://github.com/AI-WorkDeck/aiworkdeck.git
> git clone --branch brand/into-master https://github.com/AI-WorkDeck/aiworkdeck-website.git
> git clone --branch brand/into-master https://github.com/AI-WorkDeck/aiworkdeck-mobile.git
> ```
>
> - **查过**：三个仓库的合并、后端编译，界面、桌面端、加载项、官网和手机端共用部分的单元测试，换标检查；后端测试、浏览器测试和文档引擎测试（[检查记录](https://github.com/AI-WorkDeck/aiworkdeck/pull/2655/checks)）；在一台干净的 Ubuntu 24.04 上完整安装并用模拟的短信和 AI 试用（[运行记录](https://github.com/AI-WorkDeck/aiworkdeck/actions/runs/51539763423)）。
> - **这一版还没有查**：换标后的服务器安装，在中国大陆的服务器上安装，以及 Windows、macOS、iOS、安卓的构建。前几天的版本都构建过，也换标安装过。
> - 从这里开始：[换标手册](docs/rebranding.zh-CN.md) · [完整自建手册](docs/self-hosting.zh-CN.md) · [自己的技能包](docs/own-skills.zh-CN.md)

<p align="center">
  <a href="https://www.aiworkdeck.com/zh">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/banner-zh-dark.webp">
      <img src=".github/assets/readme/banner-zh-light.webp" alt="AI WorkDeck：律师的 IDE。卸下纷扰，回归专业。" width="100%">
    </picture>
  </a>
</p>

<p align="center">
  程序员早就有了自己的 IDE：文件、编辑、检索、版本、AI，都在一个窗口里。<br>
  <strong>AI WorkDeck 把这套基础设施带给法律与专业文档工作</strong>——以案为单位，结论标着出处，AI 修改全部落为原生 Word 修订，并支持通过本机 MCP 由 Claude Code、Grok Build（原 Cursor）或 Codex 驱动。
</p>

<p align="center">
  <a href="https://www.aiworkdeck.com/zh/start"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-download-zh-dark.png"><img src=".github/assets/readme/btn-download-zh-light.png" alt="下载桌面版" height="44"></picture></a>&nbsp;
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/stargazers"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-star-zh-dark.png"><img src=".github/assets/readme/btn-star-zh-light.png" alt="在 GitHub 点 Star" height="44"></picture></a>&nbsp;
  <a href="https://www.aiworkdeck.com/web?lang=zh"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-try-zh-dark.png"><img src=".github/assets/readme/btn-try-zh-light.png" alt="浏览器在线试用" height="44"></picture></a>
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><img src="https://img.shields.io/github/v/release/AI-WorkDeck/aiworkdeck?cacheSeconds=3600" alt="最新版本"></a>
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml"><img src="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml/badge.svg" alt="持续集成状态"></a>
  <a href="legal/LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--or--later-blue" alt="AGPL-3.0-or-later"></a>
  <br>
  <sub>社区版免费 · Windows / macOS · <a href="#开始使用">本地演示：免账号、免模型密钥</a> · <a href="README.md">English</a> · <strong>简体中文</strong></sub>
</p>

<p align="center">
  <a href="https://www.bilibili.com/video/BV1vPCuzCEDk"><img src=".github/assets/readme/hero-mcp-redline-zh.webp" alt="全部是真实录屏，没有模拟界面：Claude Code 通过 MCP 对供货合同提出修改，AI WorkDeck 展示提案供审阅，点击接受后，同一份 .docx 在 Microsoft Word 中打开，可见署名 Claude Code · MCP 的修订。" width="100%"></a>
  <br><sub>真实录屏：Claude Code → AI WorkDeck → Microsoft Word。▶ <a href="https://www.bilibili.com/video/BV1vPCuzCEDk">45 秒演示</a> · <a href="https://www.aiworkdeck.com/api/video?id=promo-zh">2 分钟宣传片</a>。案件为虚构。</sub>
</p>

<a id="quickstart"></a>

## 快速上手：Claude Code → Word 修订

1. 安装[桌面版](https://www.aiworkdeck.com/zh/start)（macOS / Windows），打开放着 `.docx` 的案件文件夹，或者使用 [`demo/seed/en`](demo/seed/en) 里的虚构供货纠纷案卷。
2. 打开 **设置 → 外部工具连接（MCP）**，在 **对外 MCP 服务** 下点 **开启**，并立刻复制令牌（`awdm_...`）：它只显示这一次，出现在现成的配置块里。
3. 接入 Claude Code：

```bash
claude mcp add aiworkdeck -e AWD_MCP_TOKEN=awdm_... -e AWD_MCP_URL=http://127.0.0.1:5269/mcp -- npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2
```

在 Windows 上，Claude Code 可能需要在 `npx` 前加 `cmd /c`（`-- cmd /c npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2`）；也可以直接粘贴设置页里显示的 Claude Code 命令。

用 v0.95.0 实测（Windows 应用，Mac 上的 Claude Code）：约 12 秒收到第一条回答，含首次 `npx` 下载。接着粘贴一条提示词：

| 提示词 | 效果 |
|---|---|
| `List my AI WorkDeck projects and the Word files in each.` | 列出案件和其中的 Word 文件，不做任何修改。 |
| `Search my Supply Dispute project for "liquidated damages" and quote each hit with its file name.` | 在整个案卷里检索，逐条引用原文并标明文件。 |
| `Read 01-Supply-Agreement.docx and summarise the delivery and payment terms in five bullets.` | 读一份文件并归纳要点。 |
| `Read 04-Correspondence.docx and list every deadline or notice period it mentions, with the date and who has to act.` | 从往来函件中梳理期限、日期和责任方。 |
| `Compare clauses 3.2 and 8.2 of 01-Supply-Agreement.docx with 02-Amendment-No-1.docx and propose minimal tracked changes in AI WorkDeck, with a reason for each edit.` | 提出修订提案，在 AI WorkDeck 里等你接受或拒绝。 |
| `In 01-Supply-Agreement.docx, propose a tracked change that adds one sentence to Article 7 so that confidentiality survives termination for three years.` | 以修订形式插入一句条款。 |
| `Check 01-Supply-Agreement.docx for defined terms that are used inconsistently and propose tracked-change fixes, one reason per edit. If there are none, say so and change nothing.` | 核对定义术语；用法一致时不做任何修改。 |

以上提示词都在 0.95.0 上用 Claude Code 对英文示范案卷实际跑过。Agent 只提出修改；提案会在文件上显示角标，并在打开的文档顶部出现提示条；只有你点击 **接受并套用为修订** 后文件才会变化，Word 里随后显示署名 `Claude Code · MCP` 的修订。

每条提案都对应它提出时的文件版本。你接受其中一条后，同一文件上更早的提案会显示 **已过期**，只能拒绝；请让 Agent 重新提一条。

## 为什么是 IDE

**AI 对话框，是 AI 时代的命令行。** 一个大案子，几百份材料、好几个月、好几个人。律师和程序员一样靠文字干活，都要管一大堆文件、一稿又一稿的版本，处处引用、处处核对——也该有自己的基础设施。

| 对话框 | AI WorkDeck |
|---|---|
| 每次都要从头说起 | 案子在哪，上下文就在哪 |
| 材料一份份贴进去 | AI 直接读卷宗、改文书 |
| 答案再一段段复制回来 | 每一步都留下记录 |

只是临时问一句？切到对话模式就行。完整的思考见[产品判断 →](WHY.zh-CN.md)

## 它能做什么

<table>
  <tr>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-redline.webp" alt="合同中 AI 写入的修订，每处修改旁都有接受和拒绝按钮">
      <p><strong>AI 直接改文书。</strong>直接在真实的 Word 文件里落笔，每处改动都留修订痕迹，由你逐条接受或拒绝。</p>
    </td>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-evidence.webp" alt="点击报告中的依据引用，跳转到另一份文档中高亮的原文段落">
      <p><strong>结论标着出处。</strong>点一下引用就落到支撑结论的原文位置；锚点内容变化或丢失会被检测出来。</p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-field.webp" alt="手机在仓库现场拍下送货单，电脑上的案卷里按日期出现「现场影像」和「现场录音」">
      <p><strong>现场和办公室连成一片。</strong>在现场用手机拍照、录音，资料自己回到电脑上的案卷里，按日期归好。</p>
    </td>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-market.webp" alt="应用内插件广场：Skill、插件与 MCP 列表和详情页">
      <p><strong>和社区一起扩展。</strong>Skill、插件、MCP 一键安装；也可以上架自己的作品，付费作品成交后，作者按成交金额的 70% 获得 Credits（<a href="https://www.aiworkdeck.com/zh/legal/terms#marketplace">服务条款第六条</a>）。</p>
    </td>
  </tr>
</table>

<sub>截图均使用虚构演示案件。界面支持 20 种语言。</sub>

## MCP 连接如何工作

AI WorkDeck 内置仅监听本机回环（`http://127.0.0.1:5269/mcp`）的 [MCP](https://modelcontextprotocol.io) 服务器。你的 Agent 读取案卷并**提议** `.docx` 修改，自己从不直接写文件。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/mcp-flow-zh-dark.svg">
    <img src=".github/assets/readme/mcp-flow-zh-light.svg" alt="本机 MCP 文档修订执行架构：外部 Agent 通过 propose_revision 提交结构化提案，经唯一命中校验后由人工审阅并落为原生 Word 精确修订。" width="100%">
  </picture>
</p>

支持 HTTP 的客户端可以不用桥接器：`claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer awdm_..."`。Grok Build（原 Cursor）、Codex、Windsurf、Zed、Cline 与 Claude Desktop 的配置见 [MCP 服务器快速上手 →](docs/mcp-server.md)

## 视频教程

两分钟，讲清一件事——共 19 集，见[官网视频教程](https://www.aiworkdeck.com/zh/videos)。

<table>
  <tr>
    <td width="25%" valign="top"><a href="https://www.aiworkdeck.com/zh/videos"><img src=".github/assets/readme/tutorial-ep-start-02.webp" alt="教程：AI 对话框那么多，为什么还要一个工作台？"></a><br><sub>为什么还要一个工作台？</sub></td>
    <td width="25%" valign="top"><a href="https://www.aiworkdeck.com/zh/videos"><img src=".github/assets/readme/tutorial-ep-lit-04.webp" alt="教程：证据怎么挂到起诉状上？"></a><br><sub>证据怎么挂到起诉状上？</sub></td>
    <td width="25%" valign="top"><a href="https://www.aiworkdeck.com/zh/videos"><img src=".github/assets/readme/tutorial-ep-lit-09.webp" alt="教程：起诉状想给 AI 改，当事人信息怎么先藏起来？"></a><br><sub>当事人信息怎么先藏起来？</sub></td>
    <td width="25%" valign="top"><a href="https://www.aiworkdeck.com/zh/videos"><img src=".github/assets/readme/tutorial-ep-team-01.webp" alt="教程：团队里谁忙谁闲，能一眼看出来吗？"></a><br><sub>团队里谁忙谁闲？</sub></td>
  </tr>
</table>

<a id="快速开始"></a>

## 开始使用

**本地一键演示（无需模型 Key、无需手动登录）。**准备 Docker（运行中）、JDK 21、Node.js（建议 22+）和 Chrome / Edge（中国大陆推荐按[快速体验](docs/getting-started.md#中国大陆推荐北京-oss-固定版本源码包--默认预构建后端)先从北京 OSS 下载固定版本源码包并校验 SHA256，默认开启预构建后端，无需设环境变量；其他地区可从 GitHub 克隆并配 Maven 3 现场构建），解压或克隆后运行：

```bash
./scripts/quickstart.sh
```

脚本生成独立演示账号，在专用浏览器配置中自动登录并打开四份虚构案件材料；预构建后端校验失败或提交号不符时绝不启动下载包，自动退回本地构建（排错可用 `AWD_NO_PREBUILT=1` 关闭预构建）。原匿名 Docker 演示已停用，现有数据卷保留；新版认证入口计划于 0.95.1 提供。详见[快速体验](docs/getting-started.md)。

- <strong>直接用：</strong>[下载桌面版](https://www.aiworkdeck.com/zh/start)（[GitHub 安装包](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest)）· [浏览器在线试用](https://www.aiworkdeck.com/web?lang=zh) · [官网](https://www.aiworkdeck.com/zh)。
- <strong>从源码运行：</strong>[开发入门](docs/getting-started.md) · [技术架构](docs/architecture.md)。贡献者环境使用 JDK 21、Maven、Node/npm 和 PostgreSQL；可选服务另有依赖。
- <strong>自己部署整套系统、换成自己的品牌：</strong>见[下面一节](#own-brand)。
- <strong>工程深度文章：</strong>[把 LibreOffice WASM 塞进 Electron，让 AI 写出精确 Word 修订的工程实战](docs/engineering/libreoffice-wasm-and-reviewable-redlines.zh-CN.md)。
- <strong>核对数据流向：</strong>桌面编辑默认使用本地存储；云端模型、平台服务、托管加载项和同步各有数据路径，私有部署需要结合配置逐项验证。详见[隐私与服务数据说明](legal/PRIVACY.md)。

<a id="own-brand"></a>

### 换成自己的品牌，自己部署

名称、标志、颜色、公司、域名、公钥、法律文本和自己的 AI 技能，都放在一个**品牌文件夹**里，放在仓库外面。代码不用改，以后照常合并新版本。从 `v0.100.0` 起支持；例子在 [`brand/fixtures/`](brand/fixtures/)。

```bash
node brand/tools/new-brand.mjs ~/my-brand --id mybrand --domain example.com --name-zh 产品名 --name-en Name --company-zh 公司全称 --company-en "Company Ltd"
node brand/tools/validate.mjs --draft ~/my-brand      # 还差什么、去哪里拿
node brand/tools/validate.mjs --release ~/my-brand    # 构建前必须通过
AWD_BRAND_DIR=~/my-brand desktop/scripts/build-app.sh 0.100.0-mybrand.1    # 桌面端
```

服务器用 [`deploy/self-host/awd-host.sh`](deploy/self-host/awd-host.sh) 安装，品牌文件夹的位置写在 `host.env` 的 `BRAND_DIR`。官网和手机端在 [aiworkdeck-website](https://github.com/AI-WorkDeck/aiworkdeck-website) 和 [aiworkdeck-mobile](https://github.com/AI-WorkDeck/aiworkdeck-mobile)，用同一个品牌文件夹。

先读这三份，里面是看代码猜不到的事：[换标手册](docs/rebranding.zh-CN.md) · [完整自建手册](docs/self-hosting.zh-CN.md) · [自己的技能包](docs/own-skills.zh-CN.md)。

<a id="今天已经可以检查什么"></a>

## 一起建设

本仓库包含桌面应用、工作台、智能体后端、文档编辑器集成和插件运行时。各项基础能力都可以对照代码查看：

| 基础能力 | 查看实现 |
|---|---|
| 直接操作文档的智能体：在内嵌 LibreOffice WASM 编辑器中精确修订、保留痕迹并可从检查点恢复 | [工程深度文章](docs/engineering/libreoffice-wasm-and-reviewable-redlines.zh-CN.md) · [编辑原语](docs/AI_EDITOR_PRIMITIVES.md) · [编辑器桥接](frontend/src/zetaoffice/) |
| 本机 MCP 文档修订执行（`propose_revision`）与零依赖 stdio 桥接器 | [MCP 快速上手](docs/mcp-server.md) · [stdio 桥接器](tools/mcp-stdio-bridge/) |
| 能检测锚点变化的依据关联；可扩展的证据提供方接口 | [依据关联契约](docs/EVIDENCE_CONTRACT.md) · [提供方示例](examples/hello-evidence-plugin/) |
| 基于 Git 的历史、三方文档合并、段落级来源归属 | [版本引擎](backend/src/main/java/com/checkba/version/) |
| 网页面板、Java 工具、声明式模板与可复用 Skill | [插件指南](docs/plugin-guide.md) · [SDK](sdk/plugin-sdk/) · [Skill 规范](docs/SKILL_SPEC.md) · [开放技能库（MIT）](https://github.com/AI-WorkDeck/aiworkdeck-skills) · [示例](examples/) |
| 内置工作流与进入现有工作的入口 | [Skills](backend/skills/) · [诉讼可视化](litviz/) · [桌面端](desktop/) · [Office/WPS 加载项](office-addin/) |

<strong>开发插件。</strong>从[最小网页插件](examples/hello-web-plugin/)（普通 HTML 和 JavaScript，无需构建）或[声明式插件](examples/hello-declarative-plugin/)开始，也可以跟着[外部开发者完整指南](docs/plugin-developer-journey.md)让 Agent 帮你写。网页插件运行在沙箱 iframe 中，通过检查权限的桥接接口调用宿主；Java 插件在后端进程中运行，需要信任其代码。初期开发者申请不收费；基本资料审核不等于实名或机构资质认证，每个插件版本另行审核、签名。[插件指南](docs/plugin-guide.md)说明了这些边界和发布流程。

<a id="参与贡献"></a>

<strong>参与贡献。</strong>一个小而可复现的问题尤其有价值：某份文档丢失了格式，某条依据无法重新定位，某次修改保存后重开不一致，或者某个安装步骤不够清楚。请使用合成或适当脱敏的材料；较大的改动先在 [Issue](https://github.com/AI-WorkDeck/aiworkdeck/issues) 中讨论范围。提交前阅读[贡献指南](.github/CONTRIBUTING.md)。代码贡献需一次性签署 [CLA](legal/CLA.md)：贡献者保留著作权，并授权项目管理方按开源与商业许可两种方式分发。重要 API 改动走 [RFC 流程](GOVERNANCE.md#rfc-process)；[治理规则](GOVERNANCE.md)、[现任维护者](MAINTAINERS.md)与[贡献者名录](https://www.aiworkdeck.com/zh/contributors)公开列明；代码贡献合并或作品发布后，贡献者姓名会展示在名录中。插件与 Skill 作者可以通过广场发布作品（[中国站](https://www.aiworkdeck.com/zh/plugins) · [国际站](https://www.workdeck.ai/en/plugins)），按[广场条款](legal/MARKETPLACE-TERMS.md)执行。

<a id="下一步"></a>

<strong>下一步</strong>——参与方向，不是带有确定日期的发版承诺：复杂排版、长文档、修订与撤销的可靠文档操作；修改后仍能定位的依据；更短的开发起步路径（本地演示、私有部署说明、更多插件样例）；把范围明确的专业流程做成 Skill。欢迎带着具体场景来 [Discussions](https://github.com/AI-WorkDeck/aiworkdeck/discussions)。

## 关于项目

AI WorkDeck 是一项源于一线法律工作、在工作之余开展的开源探索，得到团队支持，并在同事的实践反馈中逐步完善。发起人韩泽伟是一名执业律师，曾在金杜律师事务所工作并支持所内法律科技团队的项目，现为 Beijing Redsunny Law 合伙人，也是《大模型时代的法律科技》的合著者。联系：[hi@aiworkdeck.com](mailto:hi@aiworkdeck.com)。

## 许可与项目管理

项目管理方为<strong>北京公富信息技术有限公司</strong>（<strong>BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED</strong>），统一运营国内及国际业务。商业许可覆盖管理方拥有权利的代码，第三方组件仍遵循各自条款。详见 [AGPL-3.0-or-later](legal/LICENSE)、[商业许可](legal/COMMERCIAL-LICENSE.md)、[第三方组件](legal/THIRD-PARTY-COMPONENTS.md)与[商标说明](legal/TRADEMARKS.md)。

治理角色对应技术权限，经济安排另按[广场条款](legal/MARKETPLACE-TERMS.md)执行。

如有 AGPL 之外的授权需求，请联系 [hi@aiworkdeck.com](mailto:hi@aiworkdeck.com)，具体权利义务以[商业许可](legal/COMMERCIAL-LICENSE.md)为准。
