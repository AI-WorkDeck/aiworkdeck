# eng-infra / 签名与公证

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 发版链路（节选）

4.1. **macOS 签名与公证的主体 = 境内 Team `8WKHZVR2W8`（北京京微资易），2026-09-05 起（dev-board#447）**。
   两条链路各自的凭据：**签名**仍是 `CSC_LINK`（Developer ID Application 的 .p12 base64）+
   `CSC_KEY_PASSWORD`，`desktop/scripts/sign-mac-natives.sh` 那一步与 electron-builder 各自
   从它导一次；**公证改走 ASC API Key**，三个 secret `APPLE_API_KEY_B64`（.p8 的 base64）/
   `APPLE_API_KEY_ID` / `APPLE_API_ISSUER`——旧的 `APPLE_ID` / `APPLE_APP_SPECIFIC_PASSWORD` /
   `APPLE_TEAM_ID` 已从 workflow 摘除。三个地雷：
   ① electron-builder 认的 `APPLE_API_KEY` 是 **.p8 的文件路径**不是内容，所以 secret 只能存
   base64、在 run 步骤里解码到 `$RUNNER_TEMP/AuthKey.p8` 再 `export`（`env:` 块拼不出 `$RUNNER_TEMP`）；
   ② 它对这三个变量是「全有或全无」——见到任意一个非空就要求三个都在，否则
   `InvalidConfigurationError`，三个全空才静默跳过公证，**fork PR 靠的就是全空这条路**，
   所以解码那段必须包在 `[ -n "$APPLE_API_KEY_B64" ]` 里，`else` 分支还要 `unset` 另两个；
   ③ 它先看 `APPLE_ID`/`APPLE_APP_SPECIFIC_PASSWORD`（option 1）再看 API Key（option 2），
   两套同时给会走旧路——别为了「保险」把旧 env 留着。
   `notarytool history/log` 同样改 `--key/--key-id/--issuer`，**API Key 认证不接 `--team-id`**
   （团队由 issuer 唯一确定），此前那条「APPLE_TEAM_ID secret 会让 history API 报 403」的注释
   只对 Apple ID 认证成立。团队号全仓只剩 `desktop/package.json` 的 `mac.notarize.teamId` 一处。
   当时换主体对存量 mac 用户无影响：旧桌面壳没有全量自动更新（`build.publish` 为空、不带
   electron-updater；后续完整更新机制见下），也不用钥匙串/safeStorage，签名主体变了不会让旧版失效或掉数据。
   **`office-addin/installer/build-installers.mjs` 不共用这套**：它在维护者 Mac 上取钥匙串里
   **第一条** `Developer ID Application` 身份，两个主体的证书都装着时选到哪张不确定（见「已知地雷」）。
4.2. **最终 macOS 打包复用前置签名钥匙串（dev-board#523）**：`Sign bundled backend natives` 已导入证书到 `$RUNNER_TEMP/awd-sign.keychain-db`；最终打包显式解锁它，设置 `CSC_KEYCHAIN` 并 `unset CSC_LINK`。electron-builder 24.13.3 新建随机口令钥匙串后，`importCerts` 却把 P12 口令传给 `set-key-partition-list -k`，可报 `SecKeychainUnlock`；不要把这个错误误判成证书口令失效而轮换 secrets。`CSC_LINK` 未清会优先走旧导入链，`CSC_KEYCHAIN` 不生效。无凭据的 fork 路径不设置钥匙串；ASC 公证流程不变。失败诊断里的 notary history 可能是旧版记录，须核上传时间，不能当本轮已公证的证据。
4.2.1. **启动随包 Python 必须关掉字节码（dev-board#3153）**：随包 Python 往 `Contents/Resources/python` 里写 `.pyc`，签名就坏，macOS 可能提示「已损坏」。启动它的地方一律带 `PYTHONDONTWRITEBYTECODE=1`；用了 `-I`（或 `-E`）还要加 `-B`，因为它们无视这个变量。用随包 Python 建的 venv 共用底座标准库，跑 venv 的 Python 也要带。后端清空子进程变量再按白名单放行的地方（`UserMcpStdioClient`）要放行这个变量。`desktop/tests/python-no-bytecode.test.js` 扫全仓：写到随包 Python 路径的文件没带就红；只提到、不启动的，在该测试的 `STARTS_NOTHING` 里写明原因。
4.3. **Windows 代码签名 = Azure Artifact Signing（原 Trusted Signing），dev-board#1011**：账户 `zsmglus`（East US，端点 `https://eus.codesigning.azure.net/`，资源组 `rg-artifact-signing`），证书档案 `aiworkdeck-public`（Public Trust，美国公司主体）。
   **只在 tag `v*` 与 workflow_dispatch 时签**；普通 PR（公开仓库，PR 分支代码不该拿到公开信任签名）与 fork PR（拿不到 secrets）一律跳过、产物未签名、步骤不红。判据在 `Detect Windows signing credentials` 步骤：满足条件才把 `AZURE_SIGNING_ENDPOINT/ACCOUNT/PROFILE` 写进 `GITHUB_ENV`，钩子看不到这三个变量就打印跳过。
   认证走 GitHub OIDC（顶层 `permissions` 多一条 `id-token: write`），`azure/login@v2` 用三个 secret `AZURE_SIGNING_CLIENT_ID` / `AZURE_SIGNING_TENANT_ID` / `AZURE_SIGNING_SUBSCRIPTION_ID`，不存 client secret；2026-10-10 主仓转移至 `AI-WorkDeck/aiworkdeck` 后，GitHub API 确认 `use_default=true`、`use_immutable_subject=true`；Entra 应用注册 `aiworkdeck-ci-windows-signing` 新增联合凭据 `github-aiworkdeck-org-windows-signing`，subject 为 `repo:AI-WorkDeck@340410259/aiworkdeck@1138989235:environment:windows-signing`、audience 为 `api://AzureADTokenExchange`，所以 build job 挂 `environment: windows-signing`（GitHub 环境无保护规则），tag / 分支都走这一条，不必按 ref 建凭据。旧联合凭据 `github-aiworkdeck-env-windows-signing` 暂保留；配置已核对，迁移后的实际签名与发版尚未验证。服务主体角色：Certificate Profile Signer（档案范围）+ Reader（资源组，供 azure/login 看到订阅）。
   electron-builder 24.13.3 没有 `win.azureSignOptions`，走 `build.win.sign` → `desktop/scripts/sign-win.js`（`signingHashAlgorithms: ["sha256"]`，只签一轮）：每个文件起一次 `pwsh` 调 ArtifactSigning 模块（CI 里 `Install-Module -RequiredVersion 0.1.20` 写死；旧名 TrustedSigning 0.5.8 已停更、参数相同）的 `Invoke-ArtifactSigning`，SHA256 + RFC3161 时间戳 `http://timestamp.acs.microsoft.com`，只留 AzureCliCredential、其余凭据全排除（微软 FAQ：否则 400/超时）；签完 `Get-AuthenticodeSignature` 回读必须 Valid 且有时间戳，失败重试两次后抛错让构建红。钩子**串行**执行（模块每次调用都改写 `%LOCALAPPDATA%` 里同一份 metadata.json）。OIDC 主体使用上文含组织与仓库 ID 的格式（build job 挂 `environment: windows-signing`；换环境名或删环境须同步修改 Azure 联合凭据，否则签名认证失败）。已带有效签名的第三方 exe（Temurin 的 java.exe 等）跳过、保留原厂签名。
   覆盖面：win-unpacked 的应用 exe 与 extraResources 里的 exe、卸载器、安装器由 NSIS 目标逐个调钩子；**ARM64 壳**是 `electron-builder --dir --arm64` 那一步里就签好的，installer.nsh 用 `File /r` 原样塞进安装器，之后不会再过签名，所以那一步也必须在签名环境变量生效之后跑。打包后 `Verify Windows signatures` 对安装器、x64 应用 exe、ARM64 壳 exe 跑 `signtool verify /pa /v` 并要求输出含时间戳；卸载器编在安装器里取不出来，只靠钩子自身的回读。DLL 不签（`signDlls` 未开）。
   签名不会让 SmartScreen 立刻消失：信誉随下载量累积在签名主体上，首批用户仍可能见到提示，这是预期，不要加任何绕过。native pack（`pptx/mineru/kokoro/asr-runtime` 等）里的 exe 不经此流程、仍未签名。

## 已知地雷（节选）

- **`office-addin/installer/build-installers.mjs` 挑签名身份靠「第一条 Developer ID Application」**
  （`security find-identity -v -p codesigning` 的输出顺序，不是按主体筛的）。维护者 Mac 上
  同时装着香港 `X9B97KVA84` 与境内 `8WKHZVR2W8` 两张 Developer ID Application 之后，
  插件安装器签到哪个主体名下就不确定了。出插件 dmg 前先 `security find-identity -v -p codesigning`
  核一眼落在第一条的是谁；要钉死主体得给脚本加显式身份参数（尚未做）。
