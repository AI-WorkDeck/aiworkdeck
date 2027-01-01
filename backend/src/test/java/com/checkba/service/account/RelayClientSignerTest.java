// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.controller.AuthController;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.service.AuthAbuseGuard;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.UserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 云后端替用户向官网要验证码、登录、重设密码时的用户地址签名：格式、哪些请求带、地址从哪来、什么时候不带、日志里不出现。 */
class RelayClientSignerTest {

    private static final String SECRET = "example-secret-for-documentation-only-0001";
    private static final long SAMPLE_TIME = 1798761600000L;
    private static final String USER_IP = "203.0.113.9";
    private static final String FORGED_IP = "198.51.100.66";

    private static final String SMS = "/api/auth/sms-login/send-code";
    private static final String MAIL = "/api/auth/mail-login/send-code";
    private static final String RESET = "/api/auth/password/reset/send-code";
    private static final String CHALLENGE = "/api/auth/captcha-challenge";
    private static final String EXCHANGE = "/api/auth/exchange-key";
    private static final String PASSWORD_RESET = "/api/auth/password/reset";
    /** {@link #callAll} 发出的请求，按顺序；换 Key 三种凭据各一次。 */
    private static final List<String> ALL =
            List.of(SMS, MAIL, RESET, CHALLENGE, EXCHANGE, EXCHANGE, EXCHANGE, PASSWORD_RESET);

    private record Sent(String path, String body, Map<String, String> headers) {}

    /** 记录每次出站；不带附加头时走四参版本，与生产一致。 */
    private static class RecordingTransport implements AccountTransport {
        final List<Sent> sent = new ArrayList<>();
        int status = 200;
        int withHeaders;

        @Override
        public Reply send(String method, String url, String bearerKey, String jsonBody) {
            return record(url, jsonBody, Map.of());
        }

        @Override
        public Reply send(String method, String url, String bearerKey, String jsonBody, Map<String, String> headers) {
            withHeaders++;
            return record(url, jsonBody, headers);
        }

        private Reply record(String url, String body, Map<String, String> headers) {
            sent.add(new Sent(url.substring("https://www.aiworkdeck.com".length()), body, headers));
            return new Reply(status, "{}");
        }
    }

    private final RecordingTransport transport = new RecordingTransport();
    private final AtomicLong now = new AtomicLong(SAMPLE_TIME);

    private RelayClientSigner signer(String secret, boolean localMode) {
        return new RelayClientSigner(secret, localMode, now::get);
    }

    private static AwdkLoginService service(String baseUrl, AccountTransport transport, RelayClientSigner signer) {
        return new AwdkLoginService(true, baseUrl, transport, mock(AccountBindingRepository.class),
                mock(UserService.class), mock(DeviceTokenService.class),
                mock(com.checkba.service.ai.PlatformAiKeyService.class), signer);
    }

    private static AuthController controller(AwdkLoginService service) {
        return new AuthController(mock(UserService.class), null, null, null, new AuthAbuseGuard(false, "open"),
                service, null, null, null, mock(com.checkba.service.UserSessionService.class), false, null,
                mock(com.checkba.service.account.AccountDeletionService.class), null);
    }

    private AuthController controller(RelayClientSigner signer) {
        return controller(service("https://www.aiworkdeck.com", transport, signer));
    }

    /** 同机反代的形态：对端是回环，nginx 写入 X-Real-IP；X-Forwarded-For 里混着客户端自己填的值。 */
    private static MockHttpServletRequest proxied() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Real-IP", USER_IP);
        request.addHeader("X-Forwarded-For", FORGED_IP + ", " + USER_IP);
        return request;
    }

    /** 六个接口全走一遍；登录的账号两头带空格，实际发出的是去过空格的值。 */
    private static void callAll(AuthController controller, MockHttpServletRequest request) {
        controller.accountLoginSendCode(Map.of("phone", "13800138000"), request);
        controller.accountLoginSendCode(Map.of("email", "User+Tag@Example.com"), request);
        controller.accountPassword_reset_send_code(Map.of("phone", "", "email", " User+Tag@Example.com"), request);
        controller.accountLoginCaptchaChallenge(Map.of("phone", "13800138000", "purpose", "login"), request);
        controller.accountLogin(Map.of("account", " zhang-san ", "password", "synthetic-password"), request);
        controller.accountLogin(Map.of("phone", " 13800138000 ", "code", "123456"), request);
        controller.accountLogin(Map.of("email", " User+Tag@Example.com ", "code", "123456"), request);
        controller.accountPassword_reset(Map.of("phone", "", "email", " User+Tag@Example.com",
                "code", "123456", "password", "synthetic-password"), request);
    }

    @Test
    @DisplayName("格式文件的三组样例逐字对上")
    void documentedSamples() {
        assertEquals(Map.of("X-AWD-Relay-Client-IP", "203.0.113.9", "X-AWD-Relay-Sig",
                        "v1:1798761600000:53995806f135b3ba5423b202f17da0061bfe2b6b9b3572d9745cff951f8d3a86"),
                signer(SECRET, false).headers("203.0.113.9", SMS, Map.of("phone", "13800138000")));
        assertEquals(Map.of("X-AWD-Relay-Client-IP", "2001:db8:1:2::9", "X-AWD-Relay-Sig",
                        "v1:1798761600000:f694f43c4a384d7b5bba36b9271d5e234ca02bb03d7acad15c8ef06549027a77"),
                signer(SECRET, false).headers("2001:db8:1:2::9", MAIL, Map.of("email", " User+Tag@Example.com")));
        assertEquals(Map.of("X-AWD-Relay-Client-IP", "203.0.113.9", "X-AWD-Relay-Sig",
                        "v1:1798761600000:bc2dbb69a114e9f9dbba64259235a262ea3b65c1a3fbc0a63e85888da9ad22e8"),
                signer(SECRET, false).headers("203.0.113.9", EXCHANGE,
                        Map.of("account", "zhang-san", "password", "synthetic-password")));
    }

    @Test
    @DisplayName("六个接口都带，签名里的路径与账号就是实际发出的那份；伪造的 X-Forwarded-For 不影响地址")
    void allSixRoutesCarryTheTrustedAddress() throws Exception {
        callAll(controller(signer(SECRET, false)), proxied());

        assertEquals(ALL, transport.sent.stream().map(Sent::path).toList());
        assertEquals(ALL.size(), transport.withHeaders);
        for (Sent sent : transport.sent) {
            assertEquals(USER_IP, sent.headers().get("X-AWD-Relay-Client-IP"), sent.path());
            // 按官网的核对方式，用实际发出的请求体重算
            Map<?, ?> body = new ObjectMapper().readValue(sent.body(), Map.class);
            Object account = body.get("phone");
            if (account == null || account.equals("")) account = body.get("email");
            if (account == null || account.equals("")) account = body.get("account");
            long timestamp = Long.parseLong(sent.headers().get("X-AWD-Relay-Sig").split(":")[1]);
            assertEquals(new RelayClientSigner(SECRET, false, () -> timestamp)
                    .headers(USER_IP, sent.path(), Map.of("phone", account)), sent.headers());
        }
        assertEquals(ALL.size(), transport.sent.stream().map(s -> s.headers().get("X-AWD-Relay-Sig")).distinct().count());
        // 密码登录：发出去和签名的都是去过空格的账号；换个密码签名不变
        assertTrue(transport.sent.get(4).body().contains("\"account\":\"zhang-san\""), transport.sent.get(4).body());
        assertEquals(new RelayClientSigner(SECRET, false, () -> SAMPLE_TIME + 4)
                        .headers(USER_IP, EXCHANGE, Map.of("account", "zhang-san", "password", "another")),
                transport.sent.get(4).headers());
    }

    @Test
    @DisplayName("直接连进来的客户端自填 X-Real-IP / X-Forwarded-For 都不采信，用对端地址")
    void directClientCannotChooseItsAddress() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(USER_IP);
        request.addHeader("X-Real-IP", FORGED_IP);
        request.addHeader("X-Forwarded-For", FORGED_IP);

        callAll(controller(signer(SECRET, false)), request);

        assertEquals(ALL.size(), transport.sent.size());
        transport.sent.forEach(s -> assertEquals(USER_IP, s.headers().get("X-AWD-Relay-Client-IP")));
    }

    @Test
    @DisplayName("失败后再发一次：时间戳与签名都是新的")
    void everyAttemptIsSignedAgain() {
        AuthController controller = controller(signer(SECRET, false));
        transport.status = 503;
        callAll(controller, proxied());
        // 即使时钟尚未进入下一毫秒，重发也不能复用官网已消费的签名。
        callAll(controller, proxied());

        assertEquals(2 * ALL.size(), transport.sent.size());
        for (int i = 0; i < ALL.size(); i++) {
            String[] first = transport.sent.get(i).headers().get("X-AWD-Relay-Sig").split(":");
            String[] second = transport.sent.get(i + ALL.size()).headers().get("X-AWD-Relay-Sig").split(":");
            assertEquals(Long.toString(SAMPLE_TIME + i), first[1]);
            assertEquals(Long.toString(SAMPLE_TIME + ALL.size() + i), second[1]);
            assertNotEquals(first[2], second[2]);
        }
    }

    @Test
    @DisplayName("没配密钥、密钥太短、桌面本机模式：六个接口照常发出，不带这两个头")
    void switchedOff() {
        for (RelayClientSigner off : List.of(signer("", false), signer(null, false), signer("  ", false),
                signer("x".repeat(31), false), signer(SECRET, true))) {
            transport.sent.clear();
            callAll(controller(off), proxied());
            assertEquals(ALL.size(), transport.sent.size());
            assertEquals(0, transport.withHeaders, "关闭时仍走原来的四参出站路径");
            transport.sent.forEach(s -> assertEquals(Map.of(), s.headers(), s.path()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("没配密钥或本机模式：真实请求行、全部请求头和请求体都没有用户地址")
    void disabledRelayNeverSendsTheUserAddress(boolean localMode) throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(exchange.getRequestURI() + "\n" + exchange.getRequestHeaders().entrySet() + "\n" + body);
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("{}".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        try {
            server.start();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            callAll(controller(service(baseUrl, new HttpAccountTransport(),
                    signer(localMode ? SECRET : "", localMode))), proxied());
        } finally {
            server.stop(0);
        }

        assertEquals(ALL, received.stream().map(r -> r.split("\n")[0]).toList());
        for (String request : received) {
            assertFalse(request.toLowerCase(java.util.Locale.ROOT).contains("x-awd-relay"), request);
            assertFalse(request.contains(USER_IP), request);
            assertFalse(request.contains(FORGED_IP), request);
        }
    }

    @Test
    @DisplayName("首次设置密码不带用户地址")
    void passwordSetupStaysUnchanged() {
        controller(signer(SECRET, false)).accountPassword_setup(
                Map.of("setupToken", "t", "phone", "13800138000", "password", "12345678"), proxied());

        assertEquals(1, transport.sent.size());
        assertEquals("/api/auth/password/setup", transport.sent.get(0).path());
        assertEquals(Map.of(), transport.sent.get(0).headers());
    }

    @Test
    @DisplayName("地址不可用（空、本机、带端口 / 网段 / zone、不是地址）或没有账号：不带")
    void unusableAddressOrAccount() {
        RelayClientSigner signer = signer(SECRET, false);
        Map<String, Object> phone = Map.of("phone", "13800138000");
        for (String ip : new String[]{null, "", "127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1", "0.0.0.0",
                "203.0.113.9:443", "203.0.113.0/24", "[2001:db8::9]", "fe80::1%eth0", "203.0.113", "203.0.113.256",
                "1:2:3", ":::", ".:1", "localhost", "203.0.113.9\nx"}) {
            assertEquals(Map.of(), signer.headers(ip, SMS, phone), String.valueOf(ip));
        }
        assertEquals(Map.of(), signer.headers(USER_IP, CHALLENGE, Map.of("purpose", "login")));
        assertEquals(Map.of(), signer.headers(USER_IP, CHALLENGE, Map.of("phone", "", "email", "")));
        // account 只对换 Key 有意义
        assertEquals(Map.of(), signer.headers(USER_IP, PASSWORD_RESET, Map.of("account", "zhang-san")));
    }

    @Test
    @DisplayName("内网与本机地址（含 IPv4 映射的 IPv6 写法）不带；紧挨着这些网段的公网地址照常带")
    void internalAddressesAreNotRelayed() {
        RelayClientSigner signer = signer(SECRET, false);
        Map<String, Object> phone = Map.of("phone", "13800138000");
        for (String ip : List.of("10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.255", "192.168.1.1",
                "127.0.0.1", "127.255.255.254", "169.254.169.254", "100.64.0.1", "100.127.255.255",
                "::1", "fc00::1", "fdff:1::1", "fe80::1", "febf::1",
                "::ffff:10.0.0.1", "::ffff:172.16.0.1", "::ffff:192.168.1.1", "::ffff:127.0.0.1",
                "::ffff:169.254.1.1", "::ffff:100.64.0.1", "::ffff:a00:1", "0:0:0:0:0:ffff:c0a8:101")) {
            assertEquals(Map.of(), signer.headers(ip, SMS, phone), ip);
        }
        for (String ip : List.of("9.255.255.255", "11.0.0.1", "172.15.255.255", "172.32.0.1", "192.167.1.1",
                "169.253.1.1", "100.63.255.255", "100.128.0.1", "2001:db8::1", "240e::1", "::ffff:203.0.113.9")) {
            assertEquals(ip, signer.headers(ip, SMS, phone).get("X-AWD-Relay-Client-IP"), ip);
        }
    }

    @Test
    @DisplayName("密钥按原样参与签名，不去首尾空格")
    void secretIsUsedVerbatim() throws Exception {
        Map<String, Object> phone = Map.of("phone", "13800138000");
        String padded = " " + SECRET + " ";
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(padded.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = java.util.HexFormat.of().formatHex(mac.doFinal(
                ("awd-relay-v1\n" + SAMPLE_TIME + "\n" + USER_IP + "\n" + SMS + "\n13800138000")
                        .getBytes(StandardCharsets.UTF_8)));

        assertEquals("v1:" + SAMPLE_TIME + ":" + expected,
                signer(padded, false).headers(USER_IP, SMS, phone).get("X-AWD-Relay-Sig"));
        // 31 个字符加一个空格就是 32 个，与官网一样算配好了
        assertEquals(2, signer("x".repeat(31) + " ", false).headers(USER_IP, SMS, phone).size());
    }

    @Test
    @DisplayName("合并后原有的账户国家头与 AI 协议头仍发送，附加头各只有一份")
    void existingAccountHeadersArePreserved() throws Exception {
        List<Map<String, List<String>>> received = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/account/ai-key", exchange -> {
            received.add(Map.of(
                    "country", List.copyOf(exchange.getRequestHeaders().get("X-AWD-Person-Country")),
                    "protocol", List.copyOf(exchange.getRequestHeaders().get("X-AWD-AI-Protocol")),
                    "capabilities", List.copyOf(exchange.getRequestHeaders().get("X-AWD-AI-Capabilities"))));
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("{}".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        try {
            server.start();
            var reply = new HttpAccountTransport().send("POST",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/api/account/ai-key", null, "{}",
                    Map.of("X-AWD-Person-Country", "CN,US"));
            assertEquals(200, reply.status());
            assertEquals(List.of(Map.of("country", List.of("CN,US"), "protocol", List.of("2"),
                    "capabilities", List.of("intl-gateway"))), received);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("真实发送：两个头到达对端；成功、被拒、连不上三种情况的日志都没有密钥、签名和地址")
    void nothingSensitiveInLogs() throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Logger app = (Logger) LoggerFactory.getLogger("com.checkba");
        Level rootLevel = root.getLevel();
        Level appLevel = app.getLevel();
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.list = new CopyOnWriteArrayList<>();
        List<Map<String, String>> received = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            received.add(Map.of(
                    "ip", String.valueOf(exchange.getRequestHeaders().getFirst("X-AWD-Relay-Client-IP")),
                    "sig", String.valueOf(exchange.getRequestHeaders().getFirst("X-AWD-Relay-Sig")),
                    "ipCount", Integer.toString(exchange.getRequestHeaders().get("X-AWD-Relay-Client-IP").size()),
                    "sigCount", Integer.toString(exchange.getRequestHeaders().get("X-AWD-Relay-Sig").size())));
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":\"too_many_requests\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(received.size() > ALL.size() ? 429 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        logs.start();
        root.addAppender(logs);
        root.setLevel(Level.TRACE);
        app.setLevel(Level.TRACE);
        try {
            server.start();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            AuthController controller = controller(service(baseUrl, new HttpAccountTransport(), signer(SECRET, false)));
            callAll(controller, proxied());
            callAll(controller, proxied());
            server.stop(0);
            callAll(controller, proxied());
            signer("short-secret-value", false);
        } finally {
            server.stop(0);
            root.detachAppender(logs);
            root.setLevel(rootLevel);
            app.setLevel(appLevel);
        }

        assertEquals(2 * ALL.size(), received.size());
        received.forEach(r -> {
            assertEquals(USER_IP, r.get("ip"));
            assertEquals("1", r.get("ipCount"));
            assertEquals("1", r.get("sigCount"));
            assertTrue(r.get("sig").matches("v1:\\d{13}:[0-9a-f]{64}"), r.get("sig"));
        });
        String text = String.join("\n", logs.list.stream().map(e -> e.getFormattedMessage()
                + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy()))).toList());
        assertTrue(text.contains("账户请求失败"), "连不上那几次应当留下日志，否则这条断言是空的");
        assertTrue(text.contains("AWD_RELAY_SIG_SECRET"), "密钥太短应当有提示");
        for (String secret : List.of(SECRET, "synthetic-password", "short-secret-value", USER_IP, "v1:" + SAMPLE_TIME)) {
            assertFalse(text.contains(secret), "日志里出现了不该出现的内容");
        }
        received.forEach(r -> assertFalse(text.contains(r.get("sig").substring(17)), "日志里出现了签名"));
    }
}
