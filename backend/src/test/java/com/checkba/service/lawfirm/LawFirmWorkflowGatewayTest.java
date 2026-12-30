// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.lawfirm;

import com.checkba.model.entity.CloudConnection;
import com.checkba.service.account.AccountService;
import com.checkba.version.OfficialCloudService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LawFirmWorkflowGatewayTest {
    @Test void recoveryActionsForwardObservedVersionsAndOldCloudOverviewStaysReadable() throws Exception {
        var cloud=mock(OfficialCloudService.class);var account=mock(AccountService.class);var service=mock(LawFirmWorkflowService.class);
        var mapper=new ObjectMapper();var requests=new java.util.ArrayList<Map<?,?>>();
        var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/lawfirm/workflow",exchange->{
            requests.add(mapper.readValue(exchange.getRequestBody(),Map.class));
            byte[] response="{\"code\":0,\"data\":{\"records\":[]}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);exchange.close();
        });server.start();
        try {
            var connection=new CloudConnection();connection.setAccountFingerprint("synthetic-a");connection.setServerUrl("http://127.0.0.1:"+server.getAddress().getPort());connection.setDeviceToken("synthetic-token");
            when(cloud.connectOfficial(1L)).thenReturn(connection);when(account.accountFingerprintOrNull()).thenReturn("synthetic-a");
            var gateway=new LawFirmWorkflowGateway(true,cloud,account,service,mapper);
            var overview=gateway.execute(1L,"workflowOverview",Map.of());
            assertFalse(overview.containsKey("capabilities"),"an old server cannot acquire capabilities from its new relay");
            String id=java.util.UUID.randomUUID().toString();
            var reassignment=Map.<String,Object>of("committeeId",2,"records",java.util.List.of(Map.of("recordId",id,"expectedVersion",3)));
            gateway.execute(1L,"workflowReassign",reassignment);
            var withdrawal=Map.<String,Object>of("recordId",id,"expectedVersion",4);
            gateway.execute(1L,"workflowWithdraw",withdrawal);
            assertEquals(reassignment,requests.get(1).get("params"));assertEquals(withdrawal,requests.get(2).get("params"));
            verifyNoInteractions(service);
        } finally {server.stop(0);}
    }

    @Test void officialRelayUsesFixedPathAndRejectsAccountSwitchOrMissingCloudApiWithoutLocalFallback() throws Exception {
        var cloud=mock(OfficialCloudService.class);var account=mock(AccountService.class);var service=mock(LawFirmWorkflowService.class);
        var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        AtomicReference<String> identity=new AtomicReference<>("synthetic-a"),path=new AtomicReference<>(),token=new AtomicReference<>();
        AtomicInteger responseCode=new AtomicInteger(200);AtomicBoolean switchAccount=new AtomicBoolean(false);
        server.createContext("/",exchange->{
            path.set(exchange.getRequestURI().getPath());token.set(exchange.getRequestHeaders().getFirst("X-Session-Id"));exchange.getRequestBody().readAllBytes();
            if(switchAccount.get())identity.set("synthetic-b");
            byte[] body="{\"code\":0,\"data\":{\"records\":[]}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(responseCode.get(),body.length);exchange.getResponseBody().write(body);exchange.close();
        });server.start();
        try {
            var connection=new CloudConnection();connection.setAccountFingerprint("synthetic-a");connection.setServerUrl("http://127.0.0.1:"+server.getAddress().getPort());connection.setDeviceToken("synthetic-token");
            when(cloud.connectOfficial(1L)).thenReturn(connection);when(account.accountFingerprintOrNull()).thenAnswer(i->identity.get());
            var gateway=new LawFirmWorkflowGateway(true,cloud,account,service,new ObjectMapper());
            assertNotNull(gateway.execute(1L,"workflowOverview",Map.of()).get("records"));
            assertEquals("/api/lawfirm/workflow",path.get());assertEquals("synthetic-token",token.get());
            switchAccount.set(true);
            assertThrows(IllegalArgumentException.class,()->gateway.execute(1L,"workflowOverview",Map.of()));
            switchAccount.set(false);identity.set("synthetic-a");responseCode.set(404);
            assertTrue(assertThrows(IllegalArgumentException.class,()->gateway.execute(1L,"workflowOverview",Map.of())).getMessage().contains("尚未升级"));
            verifyNoInteractions(service);
        } finally {server.stop(0);}
    }
    /** B4：本站没有官方案件库 → 一句「本站暂未提供律所云端」（IllegalArgumentException，界面照常显示），不是服务器内部错误、不回落本机。 */
    @Test void aSiteWithoutACaseServerSaysSoInsteadOfAnInternalError() {
        var cloud=mock(OfficialCloudService.class);var account=mock(AccountService.class);var service=mock(LawFirmWorkflowService.class);
        when(account.accountFingerprintOrNull()).thenReturn("synthetic-a");
        when(cloud.connectOfficial(1L)).thenThrow(new OfficialCloudService.NotProvided());
        var gateway=new LawFirmWorkflowGateway(true,cloud,account,service,new ObjectMapper());
        IllegalArgumentException e=assertThrows(IllegalArgumentException.class,()->gateway.execute(1L,"workflowOverview",Map.of()));
        assertEquals("本站暂未提供律所云端",e.getMessage());
        verifyNoInteractions(service);
    }
    @Test void disconnectedLocalAccountNeverUsesLocalWorkflowService() {
        var cloud=mock(OfficialCloudService.class);var account=mock(AccountService.class);var service=mock(LawFirmWorkflowService.class);
        var gateway=new LawFirmWorkflowGateway(true,cloud,account,service,new ObjectMapper());
        assertThrows(IllegalArgumentException.class,()->gateway.execute(1L,"workflowOverview",Map.of()));
        verifyNoInteractions(cloud,service);
    }

    /** 律所云端：同一连接与凭据，路径固定 /api/lawfirm/cloud；只放行服务端登记过的动作，大小上限按功能；不回落本机。 */
    @Test void firmCloudUsesSameConnectionFixedPathAllowlistAndPerFeatureLimits() throws Exception {
        var cloud=mock(OfficialCloudService.class);var account=mock(AccountService.class);var service=mock(LawFirmWorkflowService.class);
        var firmCloud=mock(LawFirmCloudService.class);var feature=mock(LawFirmCloudFeature.class);
        when(firmCloud.featureOf("time.mine")).thenReturn("time");when(firmCloud.featureOf("cloud.settings.get")).thenReturn("cloud");
        when(firmCloud.registry()).thenReturn(Map.of("time",feature));
        when(feature.maxRequestBytes()).thenReturn(1024);when(feature.maxResponseBytes()).thenReturn(4096);
        var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        AtomicReference<String> path=new AtomicReference<>(),token=new AtomicReference<>();AtomicInteger code=new AtomicInteger(200);
        server.createContext("/",exchange->{
            path.set(exchange.getRequestURI().getPath());token.set(exchange.getRequestHeaders().getFirst("X-Session-Id"));exchange.getRequestBody().readAllBytes();
            byte[] body="{\"code\":0,\"data\":{\"ok\":true}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code.get(),body.length);exchange.getResponseBody().write(body);exchange.close();
        });server.start();
        try {
            var connection=new CloudConnection();connection.setAccountFingerprint("synthetic-a");connection.setServerUrl("http://127.0.0.1:"+server.getAddress().getPort());connection.setDeviceToken("synthetic-token");
            when(cloud.connectOfficial(1L)).thenReturn(connection);when(account.accountFingerprintOrNull()).thenReturn("synthetic-a");
            var gateway=new LawFirmWorkflowGateway(true,cloud,account,service,new ObjectMapper());gateway.setFirmCloud(firmCloud);
            assertTrue(gateway.isCloudAction("time.mine"));assertFalse(gateway.isCloudAction("billing.x"));
            when(firmCloud.pluginMayCall("lawfirm-management","time.mine")).thenReturn(true);
            assertEquals(true,gateway.executeCloudForPlugin("lawfirm-management",1L,"time.mine",Map.of()).get("ok"));
            path.set(null);
            assertThrows(IllegalArgumentException.class,()->gateway.executeCloudForPlugin("pitch-materials",1L,"time.mine",Map.of()),
                    "a plugin cannot call another feature's actions");
            assertNull(path.get(),"a disallowed plugin call never leaves the machine");
            assertEquals(true,gateway.executeCloud(1L,"time.mine",Map.of()).get("ok"));
            assertEquals("/api/lawfirm/cloud",path.get());assertEquals("synthetic-token",token.get());
            assertEquals(true,gateway.executeCloud(1L,"cloud.settings.get",Map.of()).get("ok"));
            LawFirmCloudCaller caller=gateway;
            assertEquals(true,caller.call(1L,"time.mine",Map.of()).get("ok"),"host services call the cloud through the same gateway");
            path.set(null);
            assertThrows(IllegalArgumentException.class,()->gateway.executeCloud(1L,"time.mine",Map.of("blob","x".repeat(2000))));
            assertThrows(IllegalArgumentException.class,()->gateway.executeCloud(1L,"workflowOverview",Map.of()),"conflict actions do not ride the cloud path");
            assertNull(path.get(),"oversized or unknown requests never leave the machine");
            code.set(404);
            assertTrue(assertThrows(IllegalArgumentException.class,()->gateway.executeCloud(1L,"time.mine",Map.of())).getMessage().contains("尚未升级"));
            verify(firmCloud,never()).execute(any(),any(),any());verifyNoInteractions(service);
        } finally {server.stop(0);}
    }

    /** The cloud's error text reaches the user verbatim, so the relay must tell the cloud the user's language. */
    @Test void cloudRelaySendsTheUsersLanguage() throws Exception {
        var cloud=mock(OfficialCloudService.class);var account=mock(AccountService.class);var service=mock(LawFirmWorkflowService.class);
        var firmCloud=mock(LawFirmCloudService.class);
        when(firmCloud.featureOf("pitch.context")).thenReturn("cloud");when(firmCloud.pluginMayCall("pitch-materials","pitch.context")).thenReturn(true);
        var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        AtomicReference<String> language=new AtomicReference<>();
        server.createContext("/",exchange->{
            language.set(exchange.getRequestHeaders().getFirst("X-App-Language"));exchange.getRequestBody().readAllBytes();
            byte[] body="{\"code\":0,\"data\":{\"ok\":true}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();
        });server.start();
        try {
            var connection=new CloudConnection();connection.setAccountFingerprint("synthetic-a");connection.setServerUrl("http://127.0.0.1:"+server.getAddress().getPort());connection.setDeviceToken("synthetic-token");
            when(cloud.connectOfficial(1L)).thenReturn(connection);when(account.accountFingerprintOrNull()).thenReturn("synthetic-a");
            var gateway=new LawFirmWorkflowGateway(true,cloud,account,service,new ObjectMapper());gateway.setFirmCloud(firmCloud);
            com.checkba.service.AppLanguageScope.run("en-US",()->gateway.executeCloudForPlugin("pitch-materials",1L,"pitch.context",Map.of()));
            assertEquals("en-US",language.get());
            com.checkba.service.AppLanguageScope.run("zh-CN",()->gateway.execute(1L,"workflowOverview",Map.of()));
            assertEquals("zh-CN",language.get(),"the conflict relay carries the language too");
        } finally {server.stop(0);}
    }
}
