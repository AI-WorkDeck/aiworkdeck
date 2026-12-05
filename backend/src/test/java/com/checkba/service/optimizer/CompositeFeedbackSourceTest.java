// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.optimizer;

import com.checkba.model.entity.FeedbackAttachment;
import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.feedback.FeedbackService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * dev-board#1914：国际站反馈存进新加坡收件箱，优化者却只读一个远端。两个收件箱各带自己的 token，
 * 一个读一个回，id 在两边各自从 1 开始——分支名、通知标题、回执都不能串。
 */
class CompositeFeedbackSourceTest {

    /** 一个假收件箱：记录请求路径与 token，pending 回固定的一批。 */
    static final class Inbox {
        final HttpServer server;
        final List<String> requests = Collections.synchronizedList(new ArrayList<>());
        volatile String pendingJson = "{\"code\":0,\"data\":{\"items\":[]}}";
        volatile int pendingStatus = 200;
        final String base;

        Inbox() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/feedback/pending", ex -> {
                requests.add("GET " + ex.getRequestURI() + " token=" + ex.getRequestHeaders().getFirst("X-Optimizer-Token"));
                byte[] out = pendingJson.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(pendingStatus, out.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(out); }
            });
            server.createContext("/api/feedback/", ex -> {
                requests.add(ex.getRequestMethod() + " " + ex.getRequestURI() + " token=" + ex.getRequestHeaders().getFirst("X-Optimizer-Token"));
                ex.getRequestBody().readAllBytes();
                byte[] out = "{\"code\":0,\"data\":{}}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(out); }
            });
            server.start();
            base = "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void items(String json) { pendingJson = "{\"code\":0,\"data\":{\"items\":[" + json + "]}}"; }
    }

    Inbox cn, intl;

    @BeforeEach
    void setup() throws Exception {
        cn = new Inbox();
        intl = new Inbox();
        cn.items("{\"id\":12,\"kind\":\"BUG\",\"text\":\"国内站反馈\",\"attempts\":0,\"attachments\":[{\"id\":3,\"type\":\"IMAGE\",\"name\":\"a.png\",\"sizeBytes\":1}]}");
        intl.items("{\"id\":12,\"kind\":\"BUG\",\"text\":\"intl feedback\",\"attempts\":0,\"attachments\":[{\"id\":9,\"type\":\"IMAGE\",\"name\":\"b.png\",\"sizeBytes\":1}]}");
    }

    @AfterEach
    void tearDown() {
        cn.server.stop(0);
        intl.server.stop(0);
    }

    private CompositeFeedbackSource both() {
        return new CompositeFeedbackSource(List.of(
                new CompositeFeedbackSource.Inbox(null, new RemoteFeedbackSource(cn.base, "cn-token")),
                new CompositeFeedbackSource.Inbox("intl", new RemoteFeedbackSource(intl.base, "sg-token"))));
    }

    private static UserFeedback byText(List<UserFeedback> list, String text) {
        return list.stream().filter(f -> text.equals(f.getText())).findFirst().orElseThrow();
    }

    @Test
    void readsBothInboxesEachWithItsOwnToken() {
        List<UserFeedback> batch = both().pending(5, 3);
        assertEquals(2, batch.size());
        assertTrue(cn.requests.get(0).endsWith("token=cn-token"), cn.requests.toString());
        assertTrue(intl.requests.get(0).endsWith("token=sg-token"), intl.requests.toString());
    }

    @Test
    void sameIdFromTwoInboxesGetsDistinctRefsAndBranchKeys() {
        List<UserFeedback> batch = both().pending(5, 3);
        UserFeedback a = byText(batch, "国内站反馈"), b = byText(batch, "intl feedback");
        assertEquals("#12", FeedbackRef.label(a), "国内站保持原来的编号，已有分支与 Issue 不变");
        assertEquals("intl#12", FeedbackRef.label(b));
        assertEquals("12", FeedbackRef.key(a));
        assertEquals("intl-12", FeedbackRef.key(b));
    }

    @Test
    void resolutionsAttachmentsAndConsoleLinksGoBackToTheOwningInbox() {
        CompositeFeedbackSource source = both();
        List<UserFeedback> batch = source.pending(5, 3);
        UserFeedback a = byText(batch, "国内站反馈"), b = byText(batch, "intl feedback");

        b.setStatus(UserFeedback.STATUS_FAILED);
        source.save(b);
        assertTrue(intl.requests.stream().anyMatch(r -> r.startsWith("POST /api/feedback/12/resolution") && r.endsWith("token=sg-token")),
                intl.requests.toString());
        assertTrue(cn.requests.stream().noneMatch(r -> r.startsWith("POST")), "国际站的回执不能写进国内站：" + cn.requests);

        List<FeedbackAttachment> atts = source.attachmentsOf(b);
        assertEquals(9L, atts.get(0).getId());
        assertTrue(source.attachmentRef(b, atts.get(0)).startsWith(intl.base));
        assertTrue(source.attachmentRef(a, source.attachmentsOf(a).get(0)).startsWith(cn.base));
        assertTrue(source.consoleRef(b).startsWith(intl.base));
        assertTrue(source.describe().contains(cn.base) && source.describe().contains(intl.base));
    }

    /** dev-board#1914 审查：邮件末尾「去改哪张表」要指向这条所在的收件箱，不是国内站的库。 */
    @Test
    void mailFooterNamesTheInboxThatHoldsTheRow() {
        CompositeFeedbackSource source = both();
        List<UserFeedback> batch = source.pending(5, 3);
        UserFeedback intlRow = byText(batch, "intl feedback"), cnRow = byText(batch, "国内站反馈");
        OptimizerProperties props = new OptimizerProperties();
        OptimizerMailer mailer = new OptimizerMailer(props, org.mockito.Mockito.mock(com.checkba.service.mail.MailRouter.class));
        var triage = new FeedbackTriageService.TriageResult(FeedbackTriageService.VERDICT_UNCLEAR, 0.5, "标题", "复述", "low", "依据", "{}");
        String intlBody = mailer.body(intlRow, triage, source.attachmentsOf(intlRow), source, "");
        String footer = intlBody.substring(intlBody.lastIndexOf("--"));
        assertTrue(footer.contains("intl#12") && footer.contains(intl.base), footer);
        assertFalse(footer.contains(cn.base), footer);
        String cnBody = mailer.body(cnRow, triage, source.attachmentsOf(cnRow), source, "");
        assertTrue(cnBody.substring(cnBody.lastIndexOf("--")).contains(cn.base));
    }

    @Test
    void oneInboxDownStillServesTheOther() {
        intl.pendingStatus = 502;
        List<UserFeedback> batch = both().pending(5, 3);
        assertEquals(1, batch.size());
        assertEquals("国内站反馈", batch.get(0).getText());
    }

    @Test
    void bothInboxesDownFailsLoudly() {
        cn.pendingStatus = 502;
        intl.pendingStatus = 502;
        assertThrows(IllegalStateException.class, () -> both().pending(5, 3));
    }

    @Test
    void batchSizeIsSharedSoOneBacklogCannotStarveTheOther() {
        both().pending(5, 3);
        assertTrue(cn.requests.get(0).contains("limit=3"), cn.requests.toString());
        assertTrue(intl.requests.get(0).contains("limit=2"), intl.requests.toString());
    }

    // ---------- 配置 ----------

    private OptimizerFeedbackSource build(OptimizerProperties props) {
        return new OptimizerSourceConfig().optimizerFeedbackSource(props, mock(UserFeedbackRepository.class), mock(FeedbackService.class));
    }

    private OptimizerProperties remote(String base, String token) {
        OptimizerProperties props = new OptimizerProperties();
        props.setSource("remote");
        props.getRemote().setBaseUrl(base);
        props.getRemote().setToken(token);
        return props;
    }

    private static OptimizerProperties.Remote extra(String name, String base, String token) {
        OptimizerProperties.Remote r = new OptimizerProperties.Remote();
        r.setName(name);
        r.setBaseUrl(base);
        r.setToken(token);
        return r;
    }

    @Test
    void secondInboxFromConfigMakesACompositeSource() {
        OptimizerProperties props = remote(cn.base, "cn-token");
        props.getExtraRemotes().add(extra("intl", intl.base, "sg-token"));
        assertInstanceOf(CompositeFeedbackSource.class, build(props));
    }

    @Test
    void unconfiguredExtraInboxKeepsTheSingleSource() {
        OptimizerProperties props = remote(cn.base, "cn-token");
        props.getExtraRemotes().add(extra("intl", "", ""));
        assertInstanceOf(RemoteFeedbackSource.class, build(props));
    }

    @Test
    void halfConfiguredOrPlainHttpExtraInboxRefusesToStart() {
        OptimizerProperties noToken = remote(cn.base, "cn-token");
        noToken.getExtraRemotes().add(extra("intl", "https://addin.workdeck.ai", ""));
        assertThrows(IllegalStateException.class, () -> build(noToken));

        OptimizerProperties plain = remote(cn.base, "cn-token");
        plain.getExtraRemotes().add(extra("intl", "http://addin.workdeck.ai", "sg-token"));
        assertThrows(IllegalStateException.class, () -> build(plain));

        OptimizerProperties noName = remote(cn.base, "cn-token");
        noName.getExtraRemotes().add(extra("", intl.base, "sg-token"));
        assertThrows(IllegalStateException.class, () -> build(noName));
    }
}
