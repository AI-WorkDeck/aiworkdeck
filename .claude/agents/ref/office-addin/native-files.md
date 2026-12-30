# office-addin / 原生文件生命周期与身份边界

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 2026-10-28 Excel 原生验证补充（dev-board#1576）

Mac Excel 16.114.1 的隔离 QA 任务窗格已跑实际 `hostBridge.executeCommand` → Office.js。原生首轮暴露 pivot 回执读取未加载 `Worksheet.name`，第二轮暴露日期序列值直接作为 validation bound 导致 `InvalidArgument`；分别补 `sheet.load('name')` 后 sync、将日期/时间纯数值转为常量公式（保留日期字符串/已有公式，不做 epoch/locale 换算），两条专项回归通过。

08:11:22Z 基础套件完成并 `file_save`；主任务目视四图表后通过 Excel UI 关闭重开，08:13:03Z native readback 再次通过。独立审计读取回执及 `/tmp/excel-1576-product-evidence/office-native-reopened.xlsx`，确认四个图表部件、一个透视表、七类验证规则、D2:D5 公式与 8/16/22/15 缓存值持久化；关闭重开和图表目视本身是主任务观察，非审计者独立 UI 复现。详见 `docs/dev-notes/verification/2026-10-28-excel-addin-matrix.md`。

该证据只覆盖真实任务窗格基础命令与既有路径保存，不等于完整模型 AI 对话、项目文件新建/打开/PDF 上传或 WPS/Word/PPT 通过。高级套件 08:18:13Z 在 merge readback 断言失败，尚不计全套通过。

## 原生文件生命周期与身份边界（2026-10-28，dev-board#1576/#1577）

`fileOperations.js` 是四条原生命令的共用实现，`hostBridge.executeCommand` 负责传宿主、家族、
文档身份、当前项目与连接设置：`file_create`、`file_open`、`file_save`、`file_export_pdf`。
后端对应 `OfficeEditTools.office_file_*`，注册与可见性经 `ToolRegistry` /
`ClientCapabilityService`。不要把文件命令放进 Word 专属前缀分流。

- create 创建当前宿主的空白原生文件，不是项目文件。open 的模型入参只有项目 fileId；
  后端校验当前项目归属、docx/xlsx/pptx 格式、50 MB 有界读取及 ZIP 签名后传 base64。
  必须匹配当前宿主。Office 用 createDocument/createWorkbook/createPresentation 打开新副本；
  WPS 写随机临时文件、逐字节读回核对后 Open，成功保留临时文件供延迟读取，明确返回
  `openedAs:'copy'`、`temporary:true`、`requiresSaveAs:true`。都不回写原项目文件。
- save 保存原生文件。Office Word 已保存文档用基本 save（WordApi 1.1）；未保存文档必须 WordApi 1.5 并用 save('Prompt')。原生调用后报错保留失败并标记 outcomeUnknown，不等同取消或未落盘。Excel 用 save('Prompt')
  （ExcelApi 1.11）；Microsoft PowerPoint 没有本实现可用的保存API，工具隐藏且执行器拒绝。
  WPS三宿主支持Save，但ET/WPP无保存路径的新文件在写前拒绝，须用户先在宿主另存为。
  WPS核对Saved及FullName；临时副本保存仍返回temporary/requiresSaveAs，不冒充长期文件。
- PDF 使用 Office PdfFile 1.1 + 平台检查或 WPS ExportAsFixedFormat，经项目 create/upload
  完成后返回真实fileId。Office逐片读取前校验File.size并finally关闭File；WPS删除临时PDF。
  WPS二进制读取之后才校验50 MB，不得声称已经具备同等的预读内存限制。
  没有云端空间（`reason:NO_CLOUD_SPACE`）时提示 `projectSaveNoCloudSpace`；建记录时带 `uniqueName:true`（同名自动加序号），上传失败且回执有 `uniquePath:true` 才彻底删掉刚建的空记录（旧服务端没有这个标记就不删：可能与回收站里的同名文件共用存储），没删才保留 `partialResult`（含未完整上传的fileId）；hostBridge → chatSession data →
  OfficeBridgeService error-first JSON的partialResult全链保留，整体仍为失败。

WPS 的 `Application.FileSystem` / `Application.Env` 属于加载项 JS 根对象（`wps` 是官方别名），
不是 `wpsApp()` 返回的 WpsApplication/EtApplication/WppApplication 文档模型。
`wpsNativeServices.js` 独立解析根服务，hostBridge 注入 `nativeServices`；不能整体替换文档模型。
临时名优先用 `crypto.randomUUID`，HTTP 宿主缺该方法时用 `crypto.getRandomValues` 的128位随机数；
两者均不可用则拒绝，且 `FileSystem.Exists(path)` 必须严格为 false 才允许写入，不用弱随机数。
PDF 的原生字符串只接受0–255码元；非byte字符串上传前明确失败，不能以 `&255` 静默截断。
文件打开和图片写入均严格读回核对；当前 WPS 二进制字符串异常编码没有已验证的兼容转换。

2026-10-28 Windows WPS 文字核心命令已真实保存并关闭重开读回；高级测试曾因标题样式
未生效失败，代码修复后仍待原生复测。用户随后停止 Windows VM 验证，WPS `file_open`、
PDF、表格及演示高级链路均未验收；测试页 btoa 编码失败发生在调用产品 file_open 之前。
不得把自动化回归、根服务能力探针或 Office 通过记录扩展为 WPS 全面通过。详见审计文档。

本地命令串行执行，文件命令带会话缓存的 `expectedDocumentKey`。先向原会话POST回执，
待挂起回执结束才重绑。create/open成功必须锁住当前轮后续命令，**即使新文件开在另一窗口，
原窗格的URL没有改变**；不能只靠URL变化判定，否则后续编辑会落回源文档。
首次保存未保存文档可保留原会话；真正新副本不得套用首次保存分支。跨文档origin路径前后端
均拒绝全部 `file_*`，不能用跨窗格桥绕过文档与项目身份检查。
桥超时：create 120秒；open/save/export 180秒。超时不等于没有执行，不得盲目重放。

验证入口：`fileOperations.test.js`、`chatSessionFileRebind.test.js`、`crossDocWrite.test.js`；
后端 `OfficeEditToolsTest`、`ClientCapabilityServiceTest`、`OfficeBridgeServiceTest` /
`OfficeBridgeCrossPaneTest` / `OfficeBridgeTimeoutCoverageTest`。当前自动化测试不证明真机通过；
Office/WPS原生加载、真实取消、保存重开及PDF项目字节仍须单独验收。
完整差异和审计状态见 `docs/dev-notes/verification/2026-10-28-file-parity-audit.md`。
