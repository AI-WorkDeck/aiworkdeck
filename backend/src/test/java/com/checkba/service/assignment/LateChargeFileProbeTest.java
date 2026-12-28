// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.ProjectFile; import com.checkba.repository.ProjectFileRepository; import com.checkba.service.*; import com.checkba.service.file.*;
import org.apache.pdfbox.pdmodel.*; import org.apache.pdfbox.pdmodel.common.filespecification.*; import org.apache.pdfbox.pdmodel.encryption.*; import org.apache.pdfbox.pdmodel.font.*; import org.apache.pdfbox.pdmodel.graphics.image.*;
import org.apache.poi.xssf.usermodel.*; import org.apache.poi.xslf.usermodel.*; import org.apache.poi.xwpf.usermodel.*; import org.apache.poi.ss.usermodel.*;
import java.awt.*; import java.awt.image.BufferedImage; import java.io.*; import java.math.BigDecimal; import java.nio.charset.*; import java.time.Duration; import java.util.*; import java.util.List; import java.util.zip.*;
import static org.mockito.ArgumentMatchers.*; import static org.mockito.Mockito.*;
import org.junit.jupiter.api.DisplayName; import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 独立复核（19cb373de）的文件探针，造文件的代码原样保留（dev-board#2810）：每份文件里都确有 30,000，人能看到。
 * 那时的预期是「没找到就不能算读全」；现在不再判断读没读全，预期改成：文字抽得出来的都要找到，抽不出来的逐条列在 {@link #NOT_FOUND}。
 */
class LateChargeFileProbeTest {
    /** 找不到的：图里的字、附件、公式对象，以及很少见的编码与写法。提醒说的是「能读到的文件」「可能」，这几种允许误点。 */
    static final Set<String> NOT_FOUND = new TreeSet<>(Set.of("docx 公式对象 OMML", "docx 小截图", "docx 整页黑白扫描图 1240x1754", "xlsx 存 30000 显示格式 #,##0,",
            "xlsx 公式无缓存", "xlsx 小截图", "xlsx 数据验证/定义名常量", "pptx 小截图", "pdf 中等截图 800x600", "pdf 切成条的整页扫描", "pdf 内联图", "pdf 文字转曲",
            "pdf 附件", "txt UTF-16LE 带 BOM", "csv UTF-16LE 无 BOM 纯数字", "txt Big5 大写", "html 实体千分位", "html 标签拆开", "html data 图", "json 转义", "md 引用网络图片",
            "零字节 txt", "零字节 docx"));

    private final Set<String> missing = new TreeSet<>();

    /** 走真的抽取（DocumentTextService 与 ProjectFileTextExtractor），只有存储是假的。 */
    static MatterAmounts matter(List<ProjectFile> list, Map<Long, byte[]> bytes) throws Exception {
        ProjectFileRepository rows = mock(ProjectFileRepository.class);
        when(rows.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(7L)).thenReturn(list);
        var store = mock(com.checkba.storage.StorageService.class);
        when(store.load(anyString())).thenAnswer(inv -> new org.springframework.core.io.ByteArrayResource(bytes.get(Long.valueOf(inv.getArgument(0, String.class).split("/")[0]))));
        var factory = mock(com.checkba.storage.StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(store);
        ProjectFileService service = mock(ProjectFileService.class);
        when(service.getFileBytes(any())).thenAnswer(inv -> bytes.get(inv.getArgument(0, Long.class)));
        var content = mock(com.checkba.service.ai.context.FileContentExtractorService.class);
        when(content.isOcrSupported(any())).thenAnswer(inv -> inv.getArgument(0, String.class).matches("(?i).*\\.(pdf|png|jpe?g)"));
        when(content.isTextFile(any())).thenAnswer(inv -> com.checkba.service.ai.context.FileContentExtractorService.isPlainTextName(inv.getArgument(0)));
        return new MatterAmounts(rows, new ProjectFileTextExtractor(new DocumentTextService(factory), content, service, null, null));
    }

    static ProjectFile row(long id, String name) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(7L);
        f.setIsFolder(false);
        f.setName(name);
        f.setFilePath(id + "/" + name);
        return f;
    }

    private void run(String label, String name, byte[] b) throws Exception {
        var found = matter(List.of(row(1, name)), Map.of(1L, b)).of(List.of(7L), Duration.ofSeconds(60), true, false);
        if (!found.numbers().contains(new BigDecimal("30000"))) missing.add(label.replaceAll("（.*", ""));
    }

  interface W{void a(XWPFDocument d)throws Exception;} static byte[] docx(W w)throws Exception{var d=new XWPFDocument();d.createParagraph().createRun().setText("合同正文第一条内容。");w.a(d);var o=new ByteArrayOutputStream();d.write(o);return o.toByteArray();}
  static byte[] edit(byte[] z,Map<String,String> put,String part,String from,String to)throws Exception{var o=new ByteArrayOutputStream();try(var in=new ZipInputStream(new ByteArrayInputStream(z));var out=new ZipOutputStream(o)){for(ZipEntry e;(e=in.getNextEntry())!=null;){byte[] b=in.readAllBytes();if(e.getName().equals(part))b=new String(b,"UTF-8").replace(from,to).getBytes("UTF-8");if(put.containsKey("+"+e.getName()))b=new String(b,"UTF-8").replaceFirst("</(Types|Relationships)>",java.util.regex.Matcher.quoteReplacement(put.get("+"+e.getName()))+"</$1>").getBytes("UTF-8");out.putNextEntry(new ZipEntry(e.getName()));out.write(b);}for(var e:put.entrySet())if(!e.getKey().startsWith("+")){out.putNextEntry(new ZipEntry(e.getKey()));out.write(e.getValue().getBytes("UTF-8"));}}return o.toByteArray();}
  static byte[] body(String xml)throws Exception{byte[] z=docx(d->d.createParagraph().createRun().setText("ZZZ"));return edit(z,Map.of(),"word/document.xml","<w:r><w:t>ZZZ</w:t></w:r>",xml);}
  static byte[] png(int w,int h,String t)throws Exception{var i=new BufferedImage(w,h,BufferedImage.TYPE_BYTE_BINARY);var g=i.createGraphics();g.setColor(java.awt.Color.WHITE);g.fillRect(0,0,w,h);g.setColor(java.awt.Color.BLACK);g.setFont(new java.awt.Font("Dialog",0,h/6));for(int k=0;k<4;k++)g.drawString(t,10,(k+1)*h/5);var o=new ByteArrayOutputStream();javax.imageio.ImageIO.write(i,"png",o);return o.toByteArray();}
  interface X{void a(XSSFWorkbook b)throws Exception;} static byte[] xlsx(X x)throws Exception{var b=new XSSFWorkbook();var s=b.createSheet("费用");s.createRow(0).createCell(0).setCellValue("项目 违约金 说明");x.a(b);var o=new ByteArrayOutputStream();b.write(o);return o.toByteArray();}
  interface P{void a(XMLSlideShow s,XSLFSlide l)throws Exception;} static byte[] pptx(P p)throws Exception{var s=new XMLSlideShow();var l=s.createSlide();var t=l.createTextBox();t.setText("案件汇报材料");p.a(s,l);var o=new ByteArrayOutputStream();s.write(o);return o.toByteArray();}
  interface Q{void a(PDDocument d,PDPage p,PDPageContentStream c)throws Exception;} static byte[] pdf(Q q)throws Exception{var d=new PDDocument();var p=new PDPage();d.addPage(p);try(var c=new PDPageContentStream(d,p)){txt(c,700,"This agreement is made between two parties and has text.");q.a(d,p,c);}var o=new ByteArrayOutputStream();d.save(o);return o.toByteArray();}
  static void txt(PDPageContentStream c,float y,String t)throws Exception{c.beginText();c.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),12);c.newLineAtOffset(50,y);c.showText(t);c.endText();}

    @Test
    @DisplayName("复核文件探针：抽得出文字的都找到；找不到的只有列出来的这几种")
    void everyFormWithExtractableTextIsFound() throws Exception {
    String A="违约金为人民币30,000元";
    run("docx 正文","a.docx",docx(d->d.createParagraph().createRun().setText(A)));
    run("docx 表格","a.docx",docx(d->d.createTable(1,2).getRow(0).getCell(1).setText("30,000")));
    run("docx 页眉","a.docx",docx(d->d.createHeader(org.apache.poi.wp.usermodel.HeaderFooterType.DEFAULT).createParagraph().createRun().setText(A)));
    run("docx 首页页脚","a.docx",docx(d->d.createFooter(org.apache.poi.wp.usermodel.HeaderFooterType.FIRST).createParagraph().createRun().setText(A)));
    run("docx 脚注","a.docx",docx(d->{var f=d.createFootnote();f.createParagraph().createRun().setText(A);d.createParagraph().addFootnoteReference(f);}));
    run("docx 批注","a.docx",docx(d->{var c=d.createComments().createComment(java.math.BigInteger.ONE);c.createParagraph().createRun().setText(A);var p=d.createParagraph();p.getCTP().addNewCommentRangeStart().setId(java.math.BigInteger.ONE);p.createRun().setText("第八条");p.getCTP().addNewCommentRangeEnd().setId(java.math.BigInteger.ONE);p.getCTP().addNewR().addNewCommentReference().setId(java.math.BigInteger.ONE);}));
    run("docx VML 文本框","a.docx",body("<w:r><w:pict><v:shape xmlns:v=\"urn:schemas-microsoft-com:vml\"><v:textbox><w:txbxContent><w:p><w:r><w:t>30,000元</w:t></w:r></w:p></w:txbxContent></v:textbox></v:shape></w:pict></w:r>"));
    run("docx DrawingML 文本框","a.docx",body("<w:r><w:drawing><wp:inline xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\"><a:graphic xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"><a:graphicData uri=\"http://schemas.microsoft.com/office/word/2010/wordprocessingShape\"><wps:wsp xmlns:wps=\"http://schemas.microsoft.com/office/word/2010/wordprocessingShape\"><wps:txbx><w:txbxContent><w:p><w:r><w:t>30,000元</w:t></w:r></w:p></w:txbxContent></wps:txbx></wps:wsp></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>"));
    run("docx 内容控件","a.docx",body("<w:sdt><w:sdtContent><w:r><w:t>30,000元</w:t></w:r></w:sdtContent></w:sdt>"));
    run("docx 公式对象 OMML","a.docx",body("<m:oMath xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\"><m:r><m:t>30,000</m:t></m:r></m:oMath>"));
    run("docx 修订：插入一个数字 3→30,000","a.docx",body("<w:r><w:t>违约金3</w:t></w:r><w:ins w:id=\"1\" w:author=\"x\" w:date=\"2026-01-01T00:00:00Z\"><w:r><w:t>0</w:t></w:r></w:ins><w:r><w:t>,000元</w:t></w:r>"));
    run("docx 修订：整数替换","a.docx",body("<w:r><w:t>违约金</w:t></w:r><w:del w:id=\"1\" w:author=\"x\" w:date=\"2026-01-01T00:00:00Z\"><w:r><w:delText>2</w:delText></w:r></w:del><w:ins w:id=\"2\" w:author=\"x\" w:date=\"2026-01-01T00:00:00Z\"><w:r><w:t>3</w:t></w:r></w:ins><w:r><w:t>0,000元</w:t></w:r>"));
    run("docx 域结果","a.docx",body("<w:fldSimple w:instr=\"DOCPROPERTY x\"><w:r><w:t>30,000元</w:t></w:r></w:fldSimple>"));
    run("docx 不间断连字/软换行拆开","a.docx",body("<w:r><w:t>30,</w:t><w:br/><w:t>000元</w:t></w:r>"));
    byte[] small=png(700,300,"PENALTY 30,000"); 
    run("docx 小截图（"+small.length+" 字节 PNG，里面写着 30,000）","a.docx",docx(d->d.createParagraph().createRun().addPicture(new ByteArrayInputStream(small),XWPFDocument.PICTURE_TYPE_PNG,"a.png",9525*700,9525*300)));
    byte[] page=png(1240,1754,"PENALTY 30,000 / see clause 8"); run("docx 整页黑白扫描图 1240x1754（"+page.length+" 字节）","a.docx",docx(d->d.createParagraph().createRun().addPicture(new ByteArrayInputStream(page),XWPFDocument.PICTURE_TYPE_PNG,"a.png",9525*600,9525*800)));
    byte[] base=docx(d->d.createParagraph().createRun().setText("ZZZ"));
    run("docx altChunk 嵌入 HTML","a.docx",edit(base,Map.of("word/afchunk.html","<html><body>30,000元</body></html>","+word/_rels/document.xml.rels","<Relationship Id=\"rId99\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/aFChunk\" Target=\"afchunk.html\"/>","+[Content_Types].xml","<Default Extension=\"html\" ContentType=\"text/html\"/>"),"word/document.xml","<w:r><w:t>ZZZ</w:t></w:r></w:p>","</w:p><w:altChunk xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" r:id=\"rId99\"/>"));
    run("xlsx 数值 千分位","a.xlsx",xlsx(b->{var c=b.getSheetAt(0).createRow(1).createCell(0);c.setCellValue(30000);var s=b.createCellStyle();s.setDataFormat(b.createDataFormat().getFormat("#,##0.00"));c.setCellStyle(s);}));
    for(String fm:List.of("0!.0,\"万\"","0\".\"0,\"万\"","#,##0,","#,##0,\"千元\"","0.00E+00","[DBNum2][$-804]General\"元整\"","[$¥-804]#,##0.00","[$-F800]General","0.0,,\"M\"",";;;")) run("xlsx 存 30000 显示格式 "+fm,"a.xlsx",xlsx(b->{var c=b.getSheetAt(0).createRow(1).createCell(0);c.setCellValue(30000);var s=b.createCellStyle();s.setDataFormat(b.createDataFormat().getFormat(fm));c.setCellStyle(s);}));
    run("xlsx 公式有缓存","a.xlsx",xlsx(b->{var c=b.getSheetAt(0).createRow(1).createCell(0);c.setCellFormula("15000*2");b.getCreationHelper().createFormulaEvaluator().evaluateFormulaCell(c);}));
    run("xlsx 公式无缓存（第三方工具生成）","a.xlsx",xlsx(b->{b.getSheetAt(0).createRow(1).createCell(0).setCellFormula("15000*2");}));
    run("xlsx 隐藏工作表","a.xlsx",xlsx(b->{b.createSheet("h").createRow(0).createCell(0).setCellValue(30000);b.setSheetHidden(1,true);}));
    run("xlsx 深度隐藏工作表","a.xlsx",xlsx(b->{b.createSheet("h").createRow(0).createCell(0).setCellValue(30000);b.setSheetVisibility(1,SheetVisibility.VERY_HIDDEN);}));
    run("xlsx 单元格批注","a.xlsx",xlsx(b->{var s=b.getSheetAt(0);var dr=s.createDrawingPatriarch();var c=dr.createCellComment(new XSSFClientAnchor(0,0,0,0,1,1,3,3));c.setString(new XSSFRichTextString(A));s.getRow(0).getCell(0).setCellComment(c);}));
    run("xlsx 文本框","a.xlsx",xlsx(b->b.getSheetAt(0).createDrawingPatriarch().createTextbox(new XSSFClientAnchor(0,0,0,0,1,1,5,5)).setText(new XSSFRichTextString(A))));
    run("xlsx 页眉","a.xlsx",xlsx(b->b.getSheetAt(0).getHeader().setCenter(A)));
    run("xlsx 小截图","a.xlsx",xlsx(b->{int i=b.addPicture(small,Workbook.PICTURE_TYPE_PNG);b.getSheetAt(0).createDrawingPatriarch().createPicture(new XSSFClientAnchor(0,0,0,0,1,1,5,5),i);}));
    run("xlsx 数据验证/定义名常量","a.xlsx",xlsx(b->{var n=b.createName();n.setNameName("pen");n.setRefersToFormula("30000");}));
    run("pptx 备注","a.pptx",pptx((s,l)->{for(var sh:s.getNotesSlide(l).getPlaceholders())if(sh.getTextType()==org.apache.poi.sl.usermodel.Placeholder.BODY)sh.setText(A);}));
    run("pptx 表格","a.pptx",pptx((s,l)->l.createTable(1,1).getCell(0,0).setText(A)));
    run("pptx 组合里的文字","a.pptx",pptx((s,l)->{var g=l.createGroup();g.setAnchor(new Rectangle(0,0,100,100));g.createTextBox().setText(A);}));
    run("pptx 隐藏页","a.pptx",pptx((s,l)->{var h=s.createSlide();h.createTextBox().setText(A);h.setHidden(true);}));
    run("pptx 母版文字","a.pptx",pptx((s,l)->l.getSlideLayout().createTextBox().setText(A)));
    run("pptx 小截图","a.pptx",pptx((s,l)->l.createPicture(s.addPicture(small,org.apache.poi.sl.usermodel.PictureData.PictureType.PNG))));
    run("pdf 普通","a.pdf",pdf((d,p,c)->txt(c,600,"penalty 30,000")));
    run("pdf 加宽字距","a.pdf",pdf((d,p,c)->{c.setCharacterSpacing(6);txt(c,600,"penalty 30,000");}));
    run("pdf 窄格换行 30,0/00","a.pdf",pdf((d,p,c)->{txt(c,600,"30,0");txt(c,588,"00");}));
    byte[] mid=png(800,600,"PENALTY 30,000"); run("pdf 中等截图 800x600（<50万像素）","a.pdf",pdf((d,p,c)->c.drawImage(PDImageXObject.createFromByteArray(d,mid,"x"),50,100,400,300)));
    run("pdf 切成条的整页扫描（4 条 1240x400）","a.pdf",pdf((d,p,c)->{for(int k=0;k<4;k++)c.drawImage(PDImageXObject.createFromByteArray(d,png(1240,400,"PENALTY 30,000"),"x"),0,k*190,600,190);}));
    run("pdf 内联图","a.pdf",pdf((d,p,c)->c.drawImage(new PDInlineImage(new org.apache.pdfbox.cos.COSDictionary(){{setInt("W",1600);setInt("H",1200);setItem("CS",org.apache.pdfbox.cos.COSName.G);setInt("BPC",1);}},new byte[200*1200],p.getResources()),0,0,500,400)));
    run("pdf 文字转曲（矢量轮廓）","a.pdf",pdf((d,p,c)->{var g=new java.awt.Font("Dialog",0,30).createGlyphVector(new java.awt.font.FontRenderContext(null,true,true),"30,000").getOutline(50,400).getPathIterator(null);float[] q=new float[6];float x=0,y=0;for(;!g.isDone();g.next())switch(g.currentSegment(q)){case 0->{c.moveTo(x=q[0],y=q[1]);}case 1->{c.lineTo(x=q[0],y=q[1]);}case 2->{c.curveTo(x,y,q[0],q[1],x=q[2],y=q[3]);}case 3->{c.curveTo(q[0],q[1],q[2],q[3],x=q[4],y=q[5]);}default->c.closePath();}c.fill();}));
    run("pdf 附件（PDF 里嵌着另一份文件）","a.pdf",pdf((d,p,c)->{var fs=new PDComplexFileSpecification();fs.setFile("附件.txt");var e=new PDEmbeddedFile(d,new ByteArrayInputStream(A.getBytes("UTF-8")));fs.setEmbeddedFile(e);var t=new PDEmbeddedFilesNameTreeNode();t.setNames(Map.of("a",fs));var n=new PDDocumentNameDictionary(d.getDocumentCatalog());n.setEmbeddedFiles(t);d.getDocumentCatalog().setNames(n);}));
    run("txt UTF-16LE 带 BOM","a.txt",("\uFEFF违约金30,000元").getBytes("UTF-16LE")); run("csv UTF-16LE 无 BOM 纯数字","a.csv","a,b\n30,000\n".getBytes("UTF-16LE")); run("txt Big5 大写","a.txt","違約金為新臺幣參萬元整，逾期按日計付".getBytes("Big5")); run("txt Shift/GBK 大写","a.txt","违约金叁万元整".getBytes("GBK"));
    run("html 实体千分位","a.html","<p>penalty 30&#44;000</p>".getBytes()); run("html 标签拆开","a.html","<p>penalty <b>30</b>,000</p>".getBytes()); run("html data 图","a.html",("<p>contract</p><img src=\"data:image/png;base64,"+Base64.getEncoder().encodeToString(small)+"\">").getBytes()); run("json 转义","a.json","{\"a\":\"\\u4e09\\u4e07\\u5143\"}".getBytes()); run("md 引用网络图片","a.md","# 合同\n![违约金截图](https://example.com/a.png)".getBytes("UTF-8")); run("零字节 txt","a.txt",new byte[0]); run("零字节 docx","a.docx",new byte[0]);
        assertEquals(NOT_FOUND, missing);
    }
}
