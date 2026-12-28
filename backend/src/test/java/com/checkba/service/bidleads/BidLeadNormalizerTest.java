// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BidLeadNormalizerTest {

    @Test
    void normalizesQccStructuredSearchEnvelopeInto15FieldLeadRecordsWithNoCursor() {
        String payload = """
                {
                  "查询摘要": {
                    "命中总数": 15314,
                    "结果说明": "共检索到 15314 条标讯，已返回前 20 条，如需更多请收窄筛选条件后重试。"
                  },
                  "标讯列表": [
                    {
                      "标讯ID": "f79ace25be82ae30f5ddc354ffb16a67",
                      "标题": "广州市番禺区信访局采购2027年法律咨询服务招标预告",
                      "信息类型": "招标公告",
                      "公告子状态": "预告",
                      "招采方式": "",
                      "招采类型": "服务",
                      "省市区": "广东省-广州市-番禺区",
                      "招采单位": [{"企业ID": "eid1.dynamic88charhandle", "企业名称": "广州市番禺区信访局"}],
                      "代理单位": [],
                      "标讯行业分类": ["服务采购"],
                      "预算金额（元）": "120000",
                      "发布时间": "2026-12-28 19:41:55",
                      "投标截止时间": "",
                      "相关产品": ["其他法律服务"]
                    }
                  ]
                }
                """;

        BidLeadSearchResult result = BidLeadNormalizer.normalizeSearch(payload, "platform-gateway:qichacha");

        assertFalse(result.rawFallback());
        assertEquals(15314, result.total());
        assertNull(result.nextCursor(), "live QCC search_tenders has no cursor");
        assertTrue(result.summary().contains("15314"));
        assertEquals("platform-gateway:qichacha", result.provider());
        assertEquals(1, result.leads().size());

        LeadRecord lead = result.leads().get(0);
        assertEquals("f79ace25be82ae30f5ddc354ffb16a67", lead.leadId());
        assertEquals("广州市番禺区信访局采购2027年法律咨询服务招标预告", lead.title());
        assertEquals("广州市番禺区信访局", lead.buyer());
        assertEquals("", lead.agency());
        assertEquals("广东省-广州市-番禺区", lead.region());
        assertEquals("服务采购", lead.industry());
        assertEquals("120000", lead.budget());
        assertEquals("2026-12-28 19:41:55", lead.publishDate());
        assertEquals("", lead.deadline());
        assertEquals("招标公告 · 预告", lead.announcementType());
        assertEquals("其他法律服务", lead.summary());
        assertEquals("", lead.fullText());
        assertEquals("", lead.sourceUrl());
        assertEquals(List.of(), lead.attachments());
        assertEquals("platform-gateway:qichacha", lead.sourceProvider());
    }

    @Test
    void normalizesLiveSixSectionNestedDetailPayloadAndTimelinePriority() {
        // Exact sanitized 6-section shape verified live in Phase 0B (TENDER-GATEWAY-SPEC.md §4.3)
        String liveSixSection = """
                {
                  "基本信息": {
                    "标讯ID": "f79ace25be82ae30f5ddc354ffb16a67",
                    "标题": "广州市番禺区信访局采购2027年法律咨询服务招标预告",
                    "信息类型": "招标公告",
                    "公告子状态": "预告",
                    "招采方式": "公开招标",
                    "招采类型": "服务",
                    "行业分类": ["服务采购"],
                    "省市区": "广东省-广州市-番禺区",
                    "项目编号": "440113-2026-07380",
                    "发布时间": "2026-12-28 19:41:55"
                  },
                  "金额信息": {
                    "预算金额（元）": "120000",
                    "中标金额（元）": ""
                  },
                  "时间节点": {
                    "标书获取截止时间": "2027-01-05 17:00:00",
                    "报名截止时间": "2027-01-06 17:00:00",
                    "投标截止时间": "",
                    "开标时间": "2027-01-12 09:30:00",
                    "合同开始时间": "",
                    "合同截止时间": ""
                  },
                  "参与单位": {
                    "招采单位": [{"企业ID": "eid1.ephemeral-handle-must-not-be-cached", "企业名称": "广州市番禺区信访局"}],
                    "代理单位": [{"企业ID": "eid1.agency-handle", "企业名称": "广东某招标代理有限公司"}],
                    "中标单位": []
                  },
                  "联系人": [{"姓名": "张*", "电话": "13800138000"}],
                  "正文": {
                    "正文内容": "一、采购人：广州市番禺区信访局 二、采购计划编号：440113-2026-07380 三、采购预算金额（元）：120000.00",
                    "正文类型": "text"
                  }
                }
                """;

        LeadRecord detail = BidLeadNormalizer.normalizeDetail(liveSixSection, "f79ace25be82ae30f5ddc354ffb16a67", "platform-gateway:qichacha");
        assertEquals("f79ace25be82ae30f5ddc354ffb16a67", detail.leadId());
        assertEquals("广州市番禺区信访局采购2027年法律咨询服务招标预告", detail.title());
        assertEquals("广州市番禺区信访局", detail.buyer());
        assertEquals("广东某招标代理有限公司", detail.agency());
        assertEquals("广东省-广州市-番禺区", detail.region());
        assertEquals("服务采购", detail.industry());
        assertEquals("120000", detail.budget());
        assertEquals("2026-12-28 19:41:55", detail.publishDate());
        assertEquals("2027-01-12 09:30:00", detail.deadline(), "must fall back to 开标时间 when 投标截止时间 is blank");
        assertEquals("招标公告 · 预告 · 公开招标", detail.announcementType());
        assertTrue(detail.fullText().contains("440113-2026-07380"));
        assertFalse(detail.fullText().startsWith("{"), "must extract 正文.正文内容, not dump raw JSON");
        assertFalse(detail.fullText().contains("13800138000"), "contact phone must not be mixed into fullText");
        assertFalse(detail.buyer().contains("eid1."), "dynamic 企业ID must never leak into buyer");
        assertEquals("", detail.sourceUrl());
        assertEquals(List.of(), detail.attachments());
        assertEquals("platform-gateway:qichacha", detail.sourceProvider());
    }

    @Test
    void normalizesLegacyFlatDetailAndSanitizesUnsafeUrls() {
        String payload = """
                {
                  "data": {
                    "标讯ID": "lead-99",
                    "标题": "专项法律尽职调查招标公告",
                    "采购人": "某市城投集团",
                    "代理机构": "某咨询公司",
                    "地区": "江苏省苏州市",
                    "行业": "服务采购",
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

        LeadRecord detail = BidLeadNormalizer.normalizeDetail(payload, "lead-99", "platform-gateway:qichacha");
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
        LeadRecord httpDetail = BidLeadNormalizer.normalizeDetail(httpOnly, "id-http-only", "platform-gateway:qichacha");
        assertEquals("", httpDetail.sourceUrl(), "http:// in fallback prose must be rejected");

        String mixed = """
                # 某市法务采购公告
                旧地址：http://insecure.ccgp.gov.cn/notice/111
                安全地址：https://www.ccgp.gov.cn/notice/222
                """;
        LeadRecord mixedDetail = BidLeadNormalizer.normalizeDetail(mixed, "id-mixed", "platform-gateway:qichacha");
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

        BidLeadSearchResult search = BidLeadNormalizer.normalizeSearch(markdown, "platform-gateway:qichacha");
        assertTrue(search.rawFallback());
        assertEquals(1, search.leads().size());
        assertEquals("武汉市智慧城市常年法律顾问公开招标", search.leads().get(0).title());
        assertTrue(search.leads().get(0).fullText().contains("国企服务业绩"));
        assertEquals("platform-gateway:qichacha", search.leads().get(0).sourceProvider());

        LeadRecord detail = BidLeadNormalizer.normalizeDetail(markdown, "id-raw-1", "platform-gateway:qichacha");
        assertEquals("id-raw-1", detail.leadId());
        assertEquals("武汉市智慧城市常年法律顾问公开招标", detail.title());
        assertEquals("https://www.ccgp.gov.cn/notice/888", detail.sourceUrl());
        assertTrue(detail.fullText().contains("预算：60万元"));
    }

    @Test
    void deadlineUsesFourBiddingStagesOnlyAndNeverTreatsContractDatesAsBidDeadline() {
        String bidCutoffWins = """
                {
                  "基本信息": { "标讯ID": "t-1", "标题": "测试1" },
                  "时间节点": {
                    "标书获取截止时间": "2027-01-01",
                    "报名截止时间": "2027-01-02",
                    "开标时间": "2027-01-03",
                    "投标截止时间": "2027-01-04",
                    "合同开始时间": "2027-02-01",
                    "合同截止时间": "2028-02-01"
                  },
                  "正文": { "正文内容": "正文", "正文类型": "text" }
                }
                """;
        assertEquals("2027-01-04", BidLeadNormalizer.normalizeDetail(bidCutoffWins, "t-1", "platform-gateway:qichacha").deadline());

        String registrationFallback = """
                {
                  "基本信息": { "标讯ID": "t-2", "标题": "测试2" },
                  "时间节点": {
                    "标书获取截止时间": "2027-01-01",
                    "报名截止时间": "2027-01-02",
                    "开标时间": "",
                    "投标截止时间": ""
                  },
                  "正文": { "正文内容": "正文", "正文类型": "text" }
                }
                """;
        assertEquals("2027-01-02", BidLeadNormalizer.normalizeDetail(registrationFallback, "t-2", "platform-gateway:qichacha").deadline());

        String docFetchFallback = """
                {
                  "基本信息": { "标讯ID": "t-3", "标题": "测试3" },
                  "时间节点": {
                    "标书获取截止时间": "2027-01-01",
                    "报名截止时间": "",
                    "开标时间": "",
                    "投标截止时间": ""
                  },
                  "正文": { "正文内容": "正文", "正文类型": "text" }
                }
                """;
        assertEquals("2027-01-01", BidLeadNormalizer.normalizeDetail(docFetchFallback, "t-3", "platform-gateway:qichacha").deadline());

        // Minor-1 ruling: when ONLY contract execution dates are present, deadline MUST remain empty.
        String contractDatesOnly = """
                {
                  "基本信息": { "标讯ID": "t-4", "标题": "合同验收公告" },
                  "时间节点": {
                    "标书获取截止时间": "",
                    "报名截止时间": "",
                    "开标时间": "",
                    "投标截止时间": "",
                    "合同开始时间": "2027-03-01",
                    "合同截止时间": "2028-03-01"
                  },
                  "正文": { "正文内容": "合同公告正文", "正文类型": "text" }
                }
                """;
        assertEquals("", BidLeadNormalizer.normalizeDetail(contractDatesOnly, "t-4", "platform-gateway:qichacha").deadline(),
                "合同开始时间 / 合同截止时间 must NEVER be treated as bid submission deadline");
    }
}
