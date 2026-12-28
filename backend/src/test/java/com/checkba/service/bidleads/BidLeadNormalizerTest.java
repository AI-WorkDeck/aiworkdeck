// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BidLeadNormalizerTest {

    @Test
    void normalizesQccStructuredSearchEnvelopeInto15FieldLeadRecords() {
        String payload = """
                {
                  "查询摘要": {
                    "命中总数": "42",
                    "结果说明": "找到 42 条法律服务相关公开招标",
                    "nextCursor": "cur-page-2"
                  },
                  "标讯列表": [
                    {
                      "标讯ID": "5e7ee03eec1e144b8a535bc63d63bed6",
                      "标题": "某省国有资本运营公司2027年度常年法律顾问服务采购项目",
                      "信息类型": "招标公告",
                      "公告子状态": "招标",
                      "招采方式": "公开招标",
                      "省市区": "广东省广州市",
                      "招采单位": [{"企业ID": "c1", "企业名称": "广东某国有资本运营有限公司"}],
                      "代理单位": [{"企业ID": "a1", "企业名称": "广东某招标代理有限公司"}],
                      "标讯行业分类": ["法律服务", "商务服务"],
                      "预算金额（元）": "800000",
                      "发布时间": "2026-12-25",
                      "投标截止时间": "2027-01-15 09:30:00",
                      "相关产品": ["常年法律顾问", "合规审查"],
                      "来源链接": "https://ggzy.gd.gov.cn/notice/12345"
                    }
                  ]
                }
                """;

        BidLeadSearchResult result = BidLeadNormalizer.normalizeSearch(payload, "byo-mcp:qichacha-tender");

        assertFalse(result.rawFallback());
        assertEquals(42, result.total());
        assertEquals("cur-page-2", result.nextCursor());
        assertEquals("找到 42 条法律服务相关公开招标", result.summary());
        assertEquals("byo-mcp:qichacha-tender", result.provider());
        assertEquals(1, result.leads().size());

        LeadRecord lead = result.leads().get(0);
        assertEquals("5e7ee03eec1e144b8a535bc63d63bed6", lead.leadId());
        assertEquals("某省国有资本运营公司2027年度常年法律顾问服务采购项目", lead.title());
        assertEquals("广东某国有资本运营有限公司", lead.buyer());
        assertEquals("广东某招标代理有限公司", lead.agency());
        assertEquals("广东省广州市", lead.region());
        assertEquals("法律服务、商务服务", lead.industry());
        assertEquals("800000", lead.budget());
        assertEquals("2026-12-25", lead.publishDate());
        assertEquals("2027-01-15 09:30:00", lead.deadline());
        assertEquals("招标公告 · 招标 · 公开招标", lead.announcementType());
        assertEquals("常年法律顾问、合规审查", lead.summary());
        assertEquals("", lead.fullText());
        assertEquals("https://ggzy.gd.gov.cn/notice/12345", lead.sourceUrl());
        assertEquals(List.of(), lead.attachments());
        assertEquals("byo-mcp:qichacha-tender", lead.sourceProvider());
    }

    @Test
    void normalizesStructuredDetailAndSanitizesUnsafeUrls() {
        String payload = """
                {
                  "data": {
                    "标讯ID": "lead-99",
                    "标题": "专项法律尽职调查招标公告",
                    "采购人": "某市城投集团",
                    "代理机构": "某咨询公司",
                    "地区": "江苏省苏州市",
                    "行业": "法律服务",
                    "预算金额": "120万元",
                    "发布日期": "2026-12-26",
                    "投标截止时间": "2027-01-20",
                    "公告类型": "公开招标",
                    "正文": "一、项目概况：开展并购尽职调查。二、资格要求：具有律师事务所执业许可证。",
                    "原文链接": "http://insecure.gov.cn/notice/99",
                    "附件列表": [
                      {"name": "招标文件.pdf", "url": "https://example.gov.cn/files/rfp.pdf"},
                      {"name": "明文附件.pdf", "url": "http://example.gov.cn/files/http-only.pdf"},
                      {"name": "恶意链接", "url": "file:///etc/passwd"},
                      {"name": "脚本链接", "url": "javascript:alert(1)"},
                      {"name": "含凭据链接", "url": "https://user:pass@example.gov.cn/secret.pdf"}
                    ]
                  }
                }
                """;

        LeadRecord detail = BidLeadNormalizer.normalizeDetail(payload, "lead-99", "byo-mcp:qichacha-tender");
        assertEquals("lead-99", detail.leadId());
        assertEquals("某市城投集团", detail.buyer());
        assertEquals("某咨询公司", detail.agency());
        assertTrue(detail.fullText().contains("律师事务所执业许可证"));
        assertFalse(detail.summary().isEmpty());
        assertEquals("", detail.sourceUrl(), "http:// URL must be stripped under HTTPS-only contract");
        assertEquals(1, detail.attachments().size(), "http://, file://, javascript: and credentialed URLs must be stripped");
        assertEquals("招标文件.pdf", detail.attachments().get(0).name());
        assertEquals("https://example.gov.cn/files/rfp.pdf", detail.attachments().get(0).url());
    }

    @Test
    void proseFallbackRejectsHttpAndExtractsOnlyHttpsUrls() {
        String httpOnly = """
                # 某市法务采购公告
                原公告链接：http://insecure.ccgp.gov.cn/notice/111
                """;
        LeadRecord httpDetail = BidLeadNormalizer.normalizeDetail(httpOnly, "id-http-only", "byo-mcp:qichacha-tender");
        assertEquals("", httpDetail.sourceUrl(), "http:// in fallback prose must be rejected");

        String mixed = """
                # 某市法务采购公告
                旧地址：http://insecure.ccgp.gov.cn/notice/111
                安全地址：https://www.ccgp.gov.cn/notice/222
                """;
        LeadRecord mixedDetail = BidLeadNormalizer.normalizeDetail(mixed, "id-mixed", "byo-mcp:qichacha-tender");
        assertEquals("https://www.ccgp.gov.cn/notice/222", mixedDetail.sourceUrl());
    }

    @Test
    void fallsBackGracefullyForRawMarkdownAndPlainTextPayloads() {
        String markdown = """
                # 武汉市智慧城市常年法律顾问公开招标
                招标人：武汉某投资集团
                预算：60万元
                原公告链接：https://www.ccgp.gov.cn/notice/888
                资格要求：具备有效律所执业许可证及近三年国企服务业绩。
                """;

        BidLeadSearchResult search = BidLeadNormalizer.normalizeSearch(markdown, "byo-mcp:qichacha-tender");
        assertTrue(search.rawFallback());
        assertEquals(1, search.leads().size());
        assertEquals("武汉市智慧城市常年法律顾问公开招标", search.leads().get(0).title());
        assertTrue(search.leads().get(0).fullText().contains("国企服务业绩"));
        assertEquals("byo-mcp:qichacha-tender", search.leads().get(0).sourceProvider());

        LeadRecord detail = BidLeadNormalizer.normalizeDetail(markdown, "id-raw-1", "byo-mcp:qichacha-tender");
        assertEquals("id-raw-1", detail.leadId());
        assertEquals("武汉市智慧城市常年法律顾问公开招标", detail.title());
        assertEquals("https://www.ccgp.gov.cn/notice/888", detail.sourceUrl());
        assertTrue(detail.fullText().contains("预算：60万元"));
    }
}
