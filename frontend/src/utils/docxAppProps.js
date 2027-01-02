// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

/**
 * 给编辑器导出的 OOXML 字节打产品标识（可溯源性设计规范附录 B4）。
 *
 * 为什么在宿主侧做 zip 定点补丁，而不是让引擎写：真机探针实测（2026-09-09，
 * 引擎 24.2.8-zhcn-r4）——
 *   · `xModel.getDocumentProperties()` 上根本没有 setGenerator/getGenerator 方法
 *     （zetajs 把 XDocumentProperties 的 Generator 暴露成属性）；
 *   · 属性写法 `dp.Generator = '<产品名> 0.36.0'` **写得进也读得回**，但导出件的
 *     `docProps/app.xml` 里 `<Application>` 纹丝不动，仍是
 *     `ZetaOffice/24.2.8.0.beta1$Emscripten_x86 LibreOffice_project/<buildid>`；
 *   · `UserDefinedProperties.addProperty('Application', ...)` 只会多出一个
 *     `docProps/custom.xml`，标准的 `<Application>` 字段照旧不受影响。
 * 也就是说 oox 导出器把 Application 硬写成 `utl::DocInfoHelper::GetGeneratorString()`，
 * UNO API 够不着。要写只能在拿到字节之后改。
 *
 * 为什么是 async：引擎导出的每个条目都是 DEFLATE（真机实测 method=8、flag=0x0808，
 * 即带 data descriptor + UTF-8 名），要改 app.xml 的文字就得先解压。解压走浏览器/Node
 * 自带的 `DecompressionStream('deflate-raw')`（Chrome 103+ / Node 20+），是异步流 API；
 * 不引 jszip 之类的库——那会把整包重新压一遍，大文档在保存路径上不可接受。
 * 改写的条目先用 STORED（不压缩）写回，同一次存盘里可能要改好几遍；原来压缩着的由 packParts 在最后压一次。
 *
 * 红线：**保存链路是数据安全红线**。这个函数宁可不打标，也绝不许弄坏用户的文件——
 * 任何一步不如预期（不是 zip、找不到 EOCD、ZIP64、没有 app.xml、解析抛异常、
 * 自检不过）一律原样返回输入字节。除 `docProps/app.xml` 外的每一个条目，其本地头
 * 与数据都逐字节原样拷贝（不重新压缩），只重写中央目录里的偏移量。
 */

const LOCAL_SIG = 0x04034b50
const CENTRAL_SIG = 0x02014b50
const EOCD_SIG = 0x06054b50
const ZIP64_LOCATOR_SIG = 0x07064b50
const APP_XML = 'docProps/app.xml'
const U32_MAX = 0xffffffff

// ---------------------------------------------------------------- CRC-32
let CRC_TABLE = null
function crcTable() {
  if (CRC_TABLE) return CRC_TABLE
  const t = new Int32Array(256)
  for (let i = 0; i < 256; i++) {
    let c = i
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1
    t[i] = c
  }
  CRC_TABLE = t
  return t
}
function crc32(u8) {
  const t = crcTable()
  let c = -1
  for (let i = 0; i < u8.length; i++) c = t[(c ^ u8[i]) & 0xff] ^ (c >>> 8)
  return (c ^ -1) >>> 0
}

// ---------------------------------------------------------------- 读写小工具
const u16 = (b, o) => b[o] | (b[o + 1] << 8)
const u32 = (b, o) => ((b[o] | (b[o + 1] << 8) | (b[o + 2] << 16)) + b[o + 3] * 0x1000000) >>> 0
function putU16(b, o, v) { b[o] = v & 0xff; b[o + 1] = (v >>> 8) & 0xff }
function putU32(b, o, v) {
  b[o] = v & 0xff; b[o + 1] = (v >>> 8) & 0xff
  b[o + 2] = (v >>> 16) & 0xff; b[o + 3] = (v >>> 24) & 0xff
}

/** EOCD 起点；找不到返回 -1。zip 注释最长 65535，所以只回扫 65557 字节。 */
function findEocd(b) {
  const min = Math.max(0, b.length - 65557)
  for (let i = b.length - 22; i >= min; i--) {
    if (u32(b, i) === EOCD_SIG) return i
  }
  return -1
}

/**
 * 解析中央目录。任何不支持的形态（ZIP64、多卷、条目数超 16 位）返回 null。
 * 返回 { entries, cdOffset, cdSize, eocdAt, comment }，entries 按中央目录原序。
 */
function readCentral(b) {
  const eocdAt = findEocd(b)
  if (eocdAt < 0) return null
  if (u16(b, eocdAt + 4) !== 0 || u16(b, eocdAt + 6) !== 0) return null // 多卷
  const total = u16(b, eocdAt + 10)
  if (u16(b, eocdAt + 8) !== total) return null
  if (total === 0 || total === 0xffff) return null // 0xffff 只可能是 ZIP64
  const cdSize = u32(b, eocdAt + 12)
  const cdOffset = u32(b, eocdAt + 16)
  if (cdSize === U32_MAX || cdOffset === U32_MAX) return null
  if (cdOffset + cdSize > b.length) return null
  // ZIP64 end-of-central-directory locator 紧挨在 EOCD 之前
  if (eocdAt >= 20 && u32(b, eocdAt - 20) === ZIP64_LOCATOR_SIG) return null

  const entries = []
  const seen = new Set()
  let p = cdOffset
  const dec = new TextDecoder('utf-8')
  for (let i = 0; i < total; i++) {
    if (p + 46 > cdOffset + cdSize) return null
    if (u32(b, p) !== CENTRAL_SIG) return null
    const nameLen = u16(b, p + 28)
    const extraLen = u16(b, p + 30)
    const commentLen = u16(b, p + 32)
    const headLen = 46 + nameLen + extraLen + commentLen
    if (p + headLen > cdOffset + cdSize) return null
    const compSize = u32(b, p + 20)
    const uncompSize = u32(b, p + 24)
    const localOffset = u32(b, p + 42)
    if (compSize === U32_MAX || uncompSize === U32_MAX || localOffset === U32_MAX) return null
    if (localOffset >= cdOffset) return null
    const name = dec.decode(b.subarray(p + 46, p + 46 + nameLen))
    // 重名条目：下面的偏移表按名字建键，重名会让两条中央目录指到同一个新偏移。
    // OOXML 不允许重名，引擎也不会产出，遇到就整体放弃打标。
    if (seen.has(name)) return null
    seen.add(name)
    entries.push({
      name,
      method: u16(b, p + 10),
      compSize,
      localOffset,
      centralAt: p,
      centralLen: headLen,
    })
    p += headLen
  }
  if (p !== cdOffset + cdSize) return null
  const comment = b.subarray(eocdAt + 22, eocdAt + 22 + u16(b, eocdAt + 20))
  if (eocdAt + 22 + comment.length !== b.length) return null
  return { entries, cdOffset, cdSize, eocdAt, comment }
}

/**
 * 每个条目在文件里占的区间 [start, end)：按本地头偏移排序，下一条的起点即本条的终点，
 * 最后一条到中央目录起点为止。这样连 data descriptor、对齐填充都原样带过去，
 * 不需要去猜本地头里那些可能与中央目录不一致的长度字段。
 */
function regionsOf(entries, cdOffset, b) {
  const sorted = entries.slice().sort((x, y) => x.localOffset - y.localOffset)
  for (let i = 0; i < sorted.length; i++) {
    const start = sorted[i].localOffset
    const end = i + 1 < sorted.length ? sorted[i + 1].localOffset : cdOffset
    if (end <= start) return null
    if (u32(b, start) !== LOCAL_SIG) return null
    sorted[i].start = start
    sorted[i].end = end
  }
  return sorted
}

// ---------------------------------------------------------------- app.xml 改写
function xmlEscape(s) {
  return String(s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

/** 只换 <Application> 的文字；文件里没有这个元素就返回 null（此时整体放弃打标）。 */
function rewriteAppXml(text, application) {
  const re = /<Application>[\s\S]*?<\/Application>/
  if (!re.test(text)) return null
  return text.replace(re, '<Application>' + xmlEscape(application) + '</Application>')
}

/**
 * A docx saved while the editor hides tracked changes in its layout (the user's Final view, dev-board#2237) carries
 * `<w:revisionView w:insDel="0" .../>`: Word would open it with every revision hidden. Takes that element out.
 * Same contract as stampApplication: anything unexpected returns the input bytes themselves.
 */
export async function showRevisionsInWord(bytes) {
  return packParts(await rewriteEntry(bytes, 'word/settings.xml', (text) => {
    const out = text.replace(/<w:revisionView\b[^>]*\/>/g, '')
    return out === text ? null : out
  }))
}

// The engine links docProps/core.xml with a relationship type of its own; Word then finds no title, author or subject,
// and shows a content control bound to one of them empty. Seen in docx only (engine r17); xlsx and pptx come out right.
const WRONG_CORE_LINK = 'http://schemas.openxmlformats.org/officedocument/2006/relationships/metadata/core-properties'
const CORE_LINK = 'http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties'

/** An export with the standard link to its document properties; docProps/core.xml itself is not touched. Same contract as stampApplication. */
export async function repairCoreLink(raw) {
  const bytes = raw instanceof ArrayBuffer ? new Uint8Array(raw) : raw
  const out = await rewriteEntry(bytes, '_rels/.rels', text => {
    const fixed = text.replace(/(\sType\s*=\s*)(["'])([^"']*)\2/g, (all, head, quote, type) =>
      type.toLowerCase() === WRONG_CORE_LINK ? head + quote + CORE_LINK + quote : all)
    return fixed === text ? null : fixed
  })
  return out === bytes ? raw : out
}

// ---------------------------------------------------------------- 主函数
/**
 * 把 OOXML（docx/xlsx/pptx）字节里的 docProps/app.xml 的 `<Application>` 换成
 * `application`，其余条目逐字节原样保留。
 *
 * @param {Uint8Array} bytes 原始 zip 字节
 * @param {string} application 形如 `<产品名> 0.36.0`
 * @returns {Promise<Uint8Array>} 打过标的新字节；任何一步不满足就是**原样的入参**
 */
export async function stampApplication(bytes, application) {
  if (typeof application !== 'string' || !application.trim()) return bytes
  return packParts(await rewriteEntry(bytes, APP_XML, (text) => rewriteAppXml(text, application)))
}

// 产出的字节 -> 其中原来压缩着、改写后暂时没压缩的条目名，packParts 用。
const unpacked = new WeakMap()

/** 换掉一个条目的文字（rewrite 返回 null = 放弃），其余条目逐字节原样保留；任何一步不满足就返回原样的入参。 */
export async function rewriteEntry(bytes, entryName, rewrite) {
  try {
    if (!(bytes instanceof Uint8Array) || bytes.length < 22) return bytes
    if (bytes[0] !== 0x50 || bytes[1] !== 0x4b) return bytes // 'PK'

    const cd = readCentral(bytes)
    if (!cd) return bytes
    const target = cd.entries.find((e) => e.name === entryName)
    if (!target) return bytes

    const regions = regionsOf(cd.entries, cd.cdOffset, bytes)
    if (!regions) return bytes

    const appText = await readEntryText(bytes, target)
    if (appText == null) return bytes
    const newText = rewrite(appText)
    if (newText == null) return bytes
    const newData = new TextEncoder().encode(newText)
    const out = withEntry(bytes, cd, regions, entryName, { method: 0, crc: crc32(newData), size: newData.length, data: newData })
    const back = out && readCentral(out).entries.find((e) => e.name === entryName)
    if (!back || (await readEntryText(out, back)) !== newText) return bytes
    const names = new Set(unpacked.get(bytes))
    if (target.method === 8) names.add(entryName)
    if (names.size) unpacked.set(out, names)
    return out
  } catch (e) {
    return bytes
  }
}

/**
 * The parts rewriteEntry left uncompressed, compressed again as they were: a contract with a rewritten document.xml is
 * up to 20 times as large without (dev-board#2775). Called once, when a save is otherwise finished. What cannot be
 * compressed, or does not come out right, stays as it is.
 */
export async function packParts(bytes) {
  for (const name of unpacked.get(bytes) || []) {
    try {
      const cd = readCentral(bytes), regions = regionsOf(cd.entries, cd.cdOffset, bytes)
      const entry = cd.entries.find((e) => e.name === name), plain = rawDataOf(bytes, entry)
      const data = await throughStream(plain, new CompressionStream('deflate-raw'))
      if (data.length >= plain.length) continue
      const back = await throughStream(data, new DecompressionStream('deflate-raw'))
      if (back.length !== plain.length || !sameBytes(back, 0, plain, 0, plain.length)) continue
      bytes = withEntry(bytes, cd, regions, name, { method: 8, crc: u32(bytes, entry.centralAt + 16), size: plain.length, data }) || bytes
    } catch (e) { /* stays uncompressed */ }
  }
  return bytes
}

/** An executor whose saved files, and the copies that come with a refused save, have their parts compressed. */
export function withPackedParts({ executeCommand, dispose }) {
  let closed = false
  return {
    dispose(...args) { closed = true; return dispose(...args) },
    executeCommand(action, params, callOpts) {
      const sent = executeCommand(action, params, callOpts)
      if (action !== 'export_document') return sent
      return Promise.resolve(sent).then(async result => {
        const key = result?.bytes ? 'bytes' : 'copy', given = result?.[key]
        if (!unpacked.has(given)) return result
        const bytes = await packParts(given)
        if (closed) return executeCommand(action)
        return { ...result, [key]: bytes, ...(key === 'bytes' && result.size != null && { size: bytes.length }) }
      })
    },
  }
}

/** 换掉一个条目的数据（其余条目逐字节原样），返回自检过的新文件；任何一条对不上返回 null。 */
function withEntry(bytes, cd, regions, entryName, { method, crc, size, data }) {
  const nameBytes = new TextEncoder().encode(entryName)

  // ---- 拼新文件：本地条目按原文件顺序，entryName 换成自造的条目
  const parts = []
  let offset = 0
  const newOffsets = new Map()
  for (const e of regions) {
    newOffsets.set(e.name, offset)
    if (e.name === entryName) {
      const lh = new Uint8Array(30 + nameBytes.length)
      putU32(lh, 0, LOCAL_SIG)
      putU16(lh, 4, 20)          // version needed
      putU16(lh, 6, 0)           // flags：清掉 data descriptor / UTF-8 位（名字是纯 ASCII）
      putU16(lh, 8, method)
      putU16(lh, 10, u16(bytes, e.localOffset + 10)) // mod time 沿用原值
      putU16(lh, 12, u16(bytes, e.localOffset + 12)) // mod date 沿用原值
      putU32(lh, 14, crc)
      putU32(lh, 18, data.length)
      putU32(lh, 22, size)
      putU16(lh, 26, nameBytes.length)
      putU16(lh, 28, 0)          // extra len
      lh.set(nameBytes, 30)
      parts.push(lh, data)
      offset += lh.length + data.length
    } else {
      const region = bytes.subarray(e.start, e.end)
      parts.push(region)
      offset += region.length
    }
  }

  // ---- 中央目录：原序、原字节，只改偏移；换掉的那条重建
  const newCdOffset = offset
  for (const e of cd.entries) {
    const newOff = newOffsets.get(e.name)
    if (newOff === undefined) return null
    if (e.name === entryName) {
      const ch = new Uint8Array(46 + nameBytes.length)
      const src = e.centralAt
      putU32(ch, 0, CENTRAL_SIG)
      putU16(ch, 4, u16(bytes, src + 4))   // version made by
      putU16(ch, 6, 20)                    // version needed
      putU16(ch, 8, 0)                     // flags
      putU16(ch, 10, method)
      putU16(ch, 12, u16(bytes, src + 12)) // mod time
      putU16(ch, 14, u16(bytes, src + 14)) // mod date
      putU32(ch, 16, crc)
      putU32(ch, 20, data.length)
      putU32(ch, 24, size)
      putU16(ch, 28, nameBytes.length)
      putU16(ch, 30, 0)                    // extra len
      putU16(ch, 32, 0)                    // comment len
      putU16(ch, 34, 0)                    // disk start
      putU16(ch, 36, u16(bytes, src + 36)) // internal attrs
      putU32(ch, 38, u32(bytes, src + 38)) // external attrs
      putU32(ch, 42, newOff)
      ch.set(nameBytes, 46)
      parts.push(ch)
      offset += ch.length
    } else {
      const ch = new Uint8Array(bytes.subarray(e.centralAt, e.centralAt + e.centralLen))
      putU32(ch, 42, newOff)
      parts.push(ch)
      offset += ch.length
    }
  }
  const newCdSize = offset - newCdOffset

  const eocd = new Uint8Array(22 + cd.comment.length)
  putU32(eocd, 0, EOCD_SIG)
  putU16(eocd, 8, cd.entries.length)
  putU16(eocd, 10, cd.entries.length)
  putU32(eocd, 12, newCdSize)
  putU32(eocd, 16, newCdOffset)
  putU16(eocd, 20, cd.comment.length)
  eocd.set(cd.comment, 22)
  parts.push(eocd)
  offset += eocd.length
  if (offset > U32_MAX) return null

  const out = new Uint8Array(offset)
  let at = 0
  for (const part of parts) { out.set(part, at); at += part.length }

  // ---- 自检：把自己的产物再解析一遍，任何一条对不上就退回原件
  const verify = readCentral(out)
  if (!verify) return null
  if (verify.entries.length !== cd.entries.length) return null
  if (verify.entries.map((e) => e.name).join('\n') !== cd.entries.map((e) => e.name).join('\n')) return null
  if (!regionsOf(verify.entries, verify.cdOffset, out)) return null
  const back = verify.entries.find((e) => e.name === entryName)
  if (!back || back.method !== method) return null
  // 未改动的条目：数据区必须与原件逐字节相等
  for (const e of cd.entries) {
    if (e.name === entryName) continue
    const b2 = verify.entries.find((x) => x.name === e.name)
    const src = regions.find((x) => x.name === e.name)
    if (!b2 || !src) return null
    const len = src.end - src.start
    if (!sameBytes(bytes, src.start, out, b2.localOffset, len)) return null
  }
  return out
}

/** One more part, stored, behind the others, which stay byte for byte where they are. The input itself when that cannot be done. */
export async function addEntry(bytes, entryName, text) {
  const cd = readCentral(bytes)
  if (!cd || cd.entries.length >= 0xfffe || cd.entries.some(e => e.name === entryName)) return bytes
  const data = new TextEncoder().encode(text), name = new TextEncoder().encode(entryName), first = cd.entries[0].centralAt
  const local = new Uint8Array(30 + name.length), central = new Uint8Array(46 + name.length)
  putU32(local, 0, LOCAL_SIG)
  putU16(local, 4, 20)
  putU32(local, 10, u32(bytes, first + 12)) // time and date of the first part
  putU32(local, 14, crc32(data))
  putU32(local, 18, data.length)
  putU32(local, 22, data.length)
  putU16(local, 26, name.length)
  local.set(name, 30)
  putU32(central, 0, CENTRAL_SIG)
  putU16(central, 4, 20)
  central.set(local.subarray(4, 30), 6)
  putU32(central, 42, cd.cdOffset)
  central.set(name, 46)
  const tail = new Uint8Array(bytes.subarray(cd.eocdAt)), cdOffset = cd.cdOffset + local.length + data.length
  putU16(tail, 8, cd.entries.length + 1)
  putU16(tail, 10, cd.entries.length + 1)
  putU32(tail, 12, cd.cdSize + central.length)
  putU32(tail, 16, cdOffset)
  const out = new Uint8Array(bytes.length + local.length + data.length + central.length)
  if (out.length > U32_MAX) return bytes
  let at = 0
  for (const part of [bytes.subarray(0, cd.cdOffset), local, data, bytes.subarray(cd.cdOffset, cd.cdOffset + cd.cdSize), central, tail]) { out.set(part, at); at += part.length }
  return await readZipEntryText(out, entryName) === text ? out : bytes
}

/** 在包末尾加一个条目（名字须是纯 ASCII），其余字节不动；包读不懂或已有同名条目就抛错。 */
export function addZipPart(bytes, name, text) {
  const cd = readCentral(bytes)
  if (!cd || cd.entries.some((e) => e.name === name)) throw Error('Not added: ' + name)
  const label = new TextEncoder().encode(name), data = new TextEncoder().encode(text)
  // 本地头与中央目录共有的一段：version needed … extra len，方法 STORED
  const common = new Uint8Array(26)
  putU16(common, 0, 20)
  putU16(common, 8, 0x21) // 1980-01-01
  putU32(common, 10, crc32(data))
  putU32(common, 14, data.length)
  putU32(common, 18, data.length)
  putU16(common, 22, label.length)
  const local = new Uint8Array(30 + label.length), central = new Uint8Array(46 + label.length)
  putU32(local, 0, LOCAL_SIG)
  local.set(common, 4)
  local.set(label, 30)
  putU32(central, 0, CENTRAL_SIG)
  putU16(central, 4, 20)
  central.set(common, 6)
  putU32(central, 42, cd.cdOffset)
  central.set(label, 46)
  const eocd = bytes.slice(cd.eocdAt), added = local.length + data.length
  putU16(eocd, 8, cd.entries.length + 1)
  putU16(eocd, 10, cd.entries.length + 1)
  putU32(eocd, 12, cd.cdSize + central.length)
  putU32(eocd, 16, cd.cdOffset + added)
  const out = new Uint8Array(bytes.length + added + central.length)
  let at = 0
  for (const part of [bytes.subarray(0, cd.cdOffset), local, data, bytes.subarray(cd.cdOffset, cd.cdOffset + cd.cdSize), central, eocd]) { out.set(part, at); at += part.length }
  return out
}

/** 条目的原始数据区（本地头之后、compSize 长）；越界返回 null。 */
function rawDataOf(b, entry) {
  const lo = entry.localOffset
  if (lo + 30 > b.length) return null
  if (u32(b, lo) !== LOCAL_SIG) return null
  const start = lo + 30 + u16(b, lo + 26) + u16(b, lo + 28)
  const end = start + entry.compSize
  if (end > b.length) return null
  return b.subarray(start, end)
}

/** 取条目的 UTF-8 文本；只支持 STORED(0) 与 DEFLATE(8)，其余（含加密）返回 null。 */
async function readEntryText(b, entry) {
  const raw = rawDataOf(b, entry)
  if (!raw) return null
  if (entry.method === 0) return new TextDecoder('utf-8').decode(raw)
  if (entry.method !== 8) return null
  if (typeof DecompressionStream !== 'function') return null
  try {
    return new TextDecoder('utf-8').decode(await throughStream(raw, new DecompressionStream('deflate-raw')))
  } catch (e) {
    return null
  }
}

const throughStream = async (data, through) => new Uint8Array(await new Response(new Blob([data]).stream().pipeThrough(through)).arrayBuffer())

function sameBytes(a, aOff, b, bOff, len) {
  if (aOff + len > a.length || bOff + len > b.length) return false
  for (let i = 0; i < len; i++) if (a[aOff + i] !== b[bOff + i]) return false
  return true
}

/**
 * One part of an OOXML package as text (#2657 savedInputCheck): the text; MISSING_PART when the package is readable and
 * has no such part; null when the bytes cannot be read as a package (or the part cannot be inflated).
 */
export const MISSING_PART = Symbol('missing part')
export async function readZipEntryText(bytes, entryName) {
  try {
    const b = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes)
    const cd = readCentral(b)
    if (!cd) return null
    const entry = cd.entries.find((e) => e.name === entryName)
    if (!entry) return MISSING_PART
    const text = await readEntryText(b, entry)
    return typeof text === 'string' ? text : null
  } catch (e) {
    return null
  }
}

/** The names of the parts of an OOXML package; null when the bytes cannot be read as one. */
export function zipPartNames(bytes) {
  try { return readCentral(bytes)?.entries.map(e => e.name) || null } catch (e) { return null }
}

/** rewriteEntry for other modules: one part replaced, every other entry byte for byte the same. */
export const rewriteZipPart = rewriteEntry
