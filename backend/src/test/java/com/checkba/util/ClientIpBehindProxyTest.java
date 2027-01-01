// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.valves.RemoteIpValve;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * cloud / case 的配置链路：同机 nginx 覆盖 X-Real-IP，Tomcat 只读取这个头，
 * 再到 {@link ClientIp}。只加载配置，不启动应用、数据库或任何外部服务。
 */
class ClientIpBehindProxyTest {

    @ParameterizedTest
    @ValueSource(strings = {"cloud", "case"})
    @DisplayName("两种服务器配置只信同机 nginx 的 X-Real-IP，IPv4 / IPv6 与内网来源一致")
    void onlyNginxAddressIsUsed(String profile, @TempDir Path dir) throws Exception {
        var sources = new YamlPropertySourceLoader().load(profile,
                new ClassPathResource("application-" + profile + ".yml"));
        var properties = new Binder(ConfigurationPropertySources.from(sources))
                .bind("server", Bindable.of(ServerProperties.class)).get();
        assertEquals("127.0.0.1", properties.getAddress().getHostAddress());
        assertEquals(ServerProperties.ForwardHeadersStrategy.NATIVE, properties.getForwardHeadersStrategy());
        var remoteIp = properties.getTomcat().getRemoteip();
        assertEquals("X-Real-IP", remoteIp.getRemoteIpHeader());
        assertTrue("127.0.0.1".matches(remoteIp.getInternalProxies()));
        assertTrue("::1".matches(remoteIp.getInternalProxies()));
        assertFalse("10.1.2.3".matches(remoteIp.getInternalProxies()));
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(dir.toString());
        tomcat.setPort(0);
        Context context = tomcat.addContext("", dir.toString());
        RemoteIpValve valve = new RemoteIpValve();
        valve.setInternalProxies(remoteIp.getInternalProxies());
        valve.setRemoteIpHeader(remoteIp.getRemoteIpHeader());
        context.getPipeline().addValve(valve);
        Tomcat.addServlet(context, "ip", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                response.getWriter().print(ClientIp.of(request));
            }
        });
        context.addServletMappingDecoded("/", "ip");
        try {
            tomcat.start();
            URI uri = URI.create("http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + "/");
            for (String user : new String[]{"203.0.113.9", "2001:db8:1:2::9", "10.1.2.3", "fd00::9"}) {
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .header("X-Forwarded-For", "198.51.100.66, " + user)
                        .header("X-Real-IP", user)
                        .build();
                assertEquals(user, HttpClient.newHttpClient()
                        .send(request, HttpResponse.BodyHandlers.ofString()).body());
            }
            // 未收到 nginx 的地址头时保持回环；不能用另一个头填补缺口。
            assertEquals("127.0.0.1", HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri)
                            .header("X-Forwarded-For", "203.0.113.9").build(),
                    HttpResponse.BodyHandlers.ofString()).body());
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }
}
