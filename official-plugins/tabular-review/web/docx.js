// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 最小 docx 写出器：横向 A4、一张带边框的表（表头每页重复）＋出处附录。只写纯文本 run（不拼字段代码），
// ZIP 不压缩（stored）。无第三方依赖，sandbox iframe 与 Node 测试共用。
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_TR_DOCX = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  const CRC = (() => {
    const t = new Uint32Array(256);
    for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; t[n] = c >>> 0; }
    return t;
  })();
  function crc32(b) { let c = 0xffffffff; for (let i = 0; i < b.length; i++) c = CRC[(c ^ b[i]) & 0xff] ^ (c >>> 8); return (c ^ 0xffffffff) >>> 0; }
  const utf8 = (s) => new TextEncoder().encode(s);

  function zip(entries) {
    const parts = []; const central = []; let offset = 0;
    const DATE = ((2026 - 1980) << 9) | (1 << 5) | 1;
    entries.forEach(({ name, data }) => {
      const nb = utf8(name); const crc = crc32(data);
      const lh = new DataView(new ArrayBuffer(30));
      lh.setUint32(0, 0x04034b50, true); lh.setUint16(4, 20, true); lh.setUint16(6, 0x0800, true);
      lh.setUint16(12, DATE, true); lh.setUint32(14, crc, true); lh.setUint32(18, data.length, true); lh.setUint32(22, data.length, true);
      lh.setUint16(26, nb.length, true);
      parts.push(new Uint8Array(lh.buffer), nb, data);
      const cd = new DataView(new ArrayBuffer(46));
      cd.setUint32(0, 0x02014b50, true); cd.setUint16(4, 20, true); cd.setUint16(6, 20, true); cd.setUint16(8, 0x0800, true);
      cd.setUint16(14, DATE, true); cd.setUint32(16, crc, true); cd.setUint32(20, data.length, true); cd.setUint32(24, data.length, true);
      cd.setUint16(28, nb.length, true); cd.setUint32(42, offset, true);
      central.push(new Uint8Array(cd.buffer), nb);
      offset += 30 + nb.length + data.length;
    });
    const size = central.reduce((n, p) => n + p.length, 0);
    const end = new DataView(new ArrayBuffer(22));
    end.setUint32(0, 0x06054b50, true); end.setUint16(8, entries.length, true); end.setUint16(10, entries.length, true);
    end.setUint32(12, size, true); end.setUint32(16, offset, true);
    const all = parts.concat(central, [new Uint8Array(end.buffer)]);
    const out = new Uint8Array(all.reduce((n, p) => n + p.length, 0));
    let pos = 0; all.forEach((p) => { out.set(p, pos); pos += p.length; });
    return out;
  }

  function xmlText(v) {
    return String(v == null ? '' : v)
      .replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\ufffe\uffff]/g, '')
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  }
  /** 一段文字：换行拆成 <w:br/>，只有纯文本 run */
  function run(text, o) {
    const rpr = (o && (o.bold || o.color || o.size || o.strike))
      ? '<w:rPr>' + (o.bold ? '<w:b/>' : '') + (o.strike ? '<w:strike/>' : '') + (o.color ? '<w:color w:val="' + o.color + '"/>' : '') + (o.size ? '<w:sz w:val="' + o.size + '"/><w:szCs w:val="' + o.size + '"/>' : '') + '</w:rPr>'
      : '';
    return String(text == null ? '' : text).split('\n').map((line, i) =>
      '<w:r>' + rpr + (i ? '<w:br/>' : '') + '<w:t xml:space="preserve">' + xmlText(line) + '</w:t></w:r>').join('');
  }
  const para = (runs, o) => '<w:p><w:pPr><w:spacing w:before="0" w:after="' + ((o && o.after) || 0) + '"/>' + ((o && o.keep) ? '<w:keepNext/>' : '') + '</w:pPr>' + runs + '</w:p>';

  const BORDER = '<w:tblBorders>' + ['top', 'left', 'bottom', 'right', 'insideH', 'insideV'].map((s) => '<w:' + s + ' w:val="single" w:sz="4" w:space="0" w:color="B3C3BB"/>').join('') + '</w:tblBorders>';

  /**
   * doc: { title, subtitle?, head: [string], widths?: [number 相对宽], rows: [[{ main, sub?, tag? }]], appendixTitle?, appendix?: [{ heading, text, struck? }] }
   */
  function buildDocx(doc) {
    const W = 15398; // 横向 A4 内容宽（twips）
    const rel = doc.widths && doc.widths.length === doc.head.length ? doc.widths : doc.head.map(() => 1);
    const sum = rel.reduce((a, b) => a + b, 0);
    const widths = rel.map((w) => Math.floor((w / sum) * W));
    const grid = '<w:tblGrid>' + widths.map((w) => '<w:gridCol w:w="' + w + '"/>').join('') + '</w:tblGrid>';
    const cell = (inner, w, shade) => '<w:tc><w:tcPr><w:tcW w:w="' + w + '" w:type="dxa"/>' + (shade ? '<w:shd w:val="clear" w:color="auto" w:fill="E8EFEA"/>' : '') + '</w:tcPr>' + inner + '</w:tc>';
    const headRow = '<w:tr><w:trPr><w:tblHeader/><w:cantSplit/></w:trPr>' + doc.head.map((h, i) => cell(para(run(h, { bold: true, size: 18 })), widths[i], true)).join('') + '</w:tr>';
    const body = doc.rows.map((r) => '<w:tr><w:trPr><w:cantSplit/></w:trPr>' + r.map((c, i) => {
      const v = c || {};
      let inner = para(run(v.main || '', { bold: i > 0, size: 18 }) + (v.tag ? run(' [' + v.tag + ']', { color: '8A6320', size: 16 }) : ''));
      if (v.sub) inner += para(run(v.sub, { color: '465250', size: 16 }));
      return cell(inner, widths[i]);
    }).join('') + '</w:tr>').join('');
    const table = '<w:tbl><w:tblPr><w:tblW w:w="' + W + '" w:type="dxa"/><w:tblLayout w:type="fixed"/>' + BORDER +
      '<w:tblCellMar><w:top w:w="60" w:type="dxa"/><w:left w:w="80" w:type="dxa"/><w:bottom w:w="60" w:type="dxa"/><w:right w:w="80" w:type="dxa"/></w:tblCellMar></w:tblPr>' +
      grid + headRow + body + '</w:tbl>';
    let appendix = '';
    if (doc.appendix && doc.appendix.length) {
      appendix += para('', { after: 120 }) + para(run(doc.appendixTitle || '', { bold: true, size: 24 }), { after: 120, keep: true });
      doc.appendix.forEach((a) => {
        appendix += para(run(a.heading, { bold: true, size: 18 }), { keep: true });
        appendix += para(run(a.text, { size: 18, strike: !!a.struck, color: a.struck ? '5C6763' : null }), { after: 120 });
      });
    }
    const xml = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n' +
      '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>' +
      para(run(doc.title || '', { bold: true, size: 28 }), { after: 80 }) +
      (doc.subtitle ? para(run(doc.subtitle, { color: '5C6763', size: 18 }), { after: 160 }) : '') +
      table + appendix +
      '<w:sectPr><w:pgSz w:w="16838" w:h="11906" w:orient="landscape"/><w:pgMar w:top="720" w:right="720" w:bottom="720" w:left="720" w:header="400" w:footer="400" w:gutter="0"/></w:sectPr>' +
      '</w:body></w:document>';
    const files = [
      ['[Content_Types].xml', '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">' +
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>' +
        '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'],
      ['_rels/.rels', '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">' +
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'],
      ['word/document.xml', xml]
    ];
    return zip(files.map(([name, s]) => ({ name, data: utf8(s) })));
  }

  return { buildDocx, crc32, xmlText };
});
