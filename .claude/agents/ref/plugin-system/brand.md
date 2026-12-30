# plugin-system / 品牌

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 品牌（dev-board#2616）

- 令牌只在我们自己随包发的文字里替换，且只替换一次；用户与第三方写的 skill、插件原样使用。
  - 随包插件：安装（复制）时由 `PluginBundledInstaller.withNames` 换好，`PluginService` 载入时不再替换。
  - 内置 skill：`skill.yml` 写 `brand_tokens: true` 才替换（`SkillRegistry.parseSkillDir`）。值整个是令牌时必须加引号（`author: "[[brand]]"`）。
- **上架 zip 不能带令牌**：0.97 及更早的宿主不认识，会原样显示。`build.sh` 最后一步 `official-plugins/brand_zip.py` 把名称写进去，
  并加 `web/awd-brand.js`（`window.AWD_PACKAGED_BRAND`，面板里由 SDK 的 `awd.brandText()` 读取）。
- 插件 JAR 用 `HostBrand` 取产品名与数据目录：0.98 起宿主给系统属性 `awd.host.*`；更早的宿主没有，由 `brand_zip.py` 写进 JAR 的 `awd-host.properties`。不要写死 `.aiworkdeck`。
- zip 只含品牌提供的语言；`awd-account` 连接的主机取自品牌的 `firmPortals`，品牌没有就不出包。
- `sites.<id>.hosts.fileDownloads` 是桌面端可以凭短时签名地址直接下载的域名（只写主机名），没有这一项就全部经服务器下载。
  默认品牌里加域名前，先写进该站全部隐私文件，由 `brand/tools/tests/download-hosts.test.mjs` 守。契约见 `ref/mobile-sync/cloud-backup.md`。
- 品牌可以用 `features.exclude{Services,Packs,Plugins}` 多拿掉几样，判断都走 `BuildProfile`。
- 改了随包面板的内容要升 `manifest.json` 的版本号，已安装的副本只在版本更高时替换。

## 随包带的 SKILL.md

只读目录里的 `SKILL.md`（品牌目录 `skills/` 随包带的）**不算用户导入**：`importedFormat` 置空，
所以界面没有「卸载」、不能被导入覆盖，只能改生效方式；用户自己目录里的同 id 副本照常可卸载。
