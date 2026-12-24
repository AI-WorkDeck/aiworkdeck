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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.web.ServerProperties;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * cloud / case 的真实链路：nginx 把客户端自带的 X-Forwarded-For 与真实来源拼在一起，
 * Tomcat 的 RemoteIpValve（forward-headers-strategy: native）先改写对端地址，再到 {@link ClientIp}。
 */
class ClientIpBehindProxyTest {

    @Test
    @DisplayName("客户端自己填的 X-Forwarded-For 排在前面也不会被当成来源地址")
    void forgedForwardedForIsIgnored(@TempDir Path dir) throws Exception {
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(dir.toString());
        tomcat.setPort(0);
        Context context = tomcat.addContext("", dir.toString());
        RemoteIpValve valve = new RemoteIpValve();
        valve.setInternalProxies(new ServerProperties().getTomcat().getRemoteip().getInternalProxies());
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
            for (String user : new String[]{"203.0.113.9", "2001:db8:1:2::9"}) {
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .header("X-Forwarded-For", "198.51.100.66, " + user)
                        .header("X-Real-IP", user)
                        .build();
                assertEquals(user, HttpClient.newHttpClient()
                        .send(request, HttpResponse.BodyHandlers.ofString()).body());
            }
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }
}
