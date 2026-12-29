/*
 * Copyright (c) 2022-2023 Alibaba Group Holding Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package com.alibaba.higress.sdk.service.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.alibaba.higress.sdk.exception.BusinessException;
import com.alibaba.higress.sdk.exception.ResourceConflictException;
import com.alibaba.higress.sdk.model.WasmPluginInstance;
import com.alibaba.higress.sdk.model.ai.AiRoute;
import com.alibaba.higress.sdk.model.ai.AiUpstream;
import com.alibaba.higress.sdk.model.ai.AiRouteFallbackConfig;
import com.alibaba.higress.sdk.model.route.RoutePredicate;
import com.alibaba.higress.sdk.model.route.UpstreamService;
import com.alibaba.higress.sdk.service.RouteService;
import com.alibaba.higress.sdk.service.WasmPluginInstanceService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesClientService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesModelConverter;
import com.alibaba.higress.sdk.service.kubernetes.crd.istio.V1alpha3EnvoyFilter;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.MatchRule;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.V1alpha1WasmPlugin;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.models.V1ConfigMap;
import io.kubernetes.client.openapi.models.V1Ingress;
import io.kubernetes.client.openapi.models.V1ObjectMeta;

class AiRouteStatusTest {
    private KubernetesClientService kube;
    private KubernetesModelConverter converter;
    private RouteService routes;
    private WasmPluginInstanceService plugins;
    private LlmProviderService providers;
    private AiRouteServiceImpl service;
    private Map<String, V1ConfigMap> maps;
    private AtomicInteger version;

    @BeforeEach
    void setup() throws Exception {
        kube = mock(KubernetesClientService.class);
        converter = new KubernetesModelConverter(kube);
        routes = mock(RouteService.class);
        plugins = mock(WasmPluginInstanceService.class);
        providers = mock(LlmProviderService.class);
        V1alpha3EnvoyFilter filter = new V1alpha3EnvoyFilter();
        filter.setMetadata(new V1ObjectMeta().name("ai-route-model-a.internal"));
        when(kube.loadFromYaml(anyString(), eq(V1alpha3EnvoyFilter.class))).thenReturn(filter);
        when(plugins.createEmptyInstance(anyString())).thenAnswer(i -> new WasmPluginInstance());
        when(providers.buildUpstreamService(anyString()))
            .thenAnswer(i -> { UpstreamService u = new UpstreamService(); u.setName("provider.dns"); return u; });
        maps = new HashMap<>();
        version = new AtomicInteger(1);
        when(kube.readConfigMap(anyString())).thenAnswer(i -> maps.get(i.getArgument(0)));
        when(kube.createConfigMap(any())).thenAnswer(i -> {
            V1ConfigMap cm = i.getArgument(0);
            if (maps.containsKey(cm.getMetadata().getName())) { throw new ApiException(409, "exists"); }
            cm.getMetadata().setResourceVersion(String.valueOf(version.incrementAndGet()));
            maps.put(cm.getMetadata().getName(), cm);
            return cm;
        });
        when(kube.replaceConfigMap(any())).thenAnswer(i -> {
            V1ConfigMap cm = i.getArgument(0);
            V1ConfigMap old = maps.get(cm.getMetadata().getName());
            if (!old.getMetadata().getResourceVersion().equals(cm.getMetadata().getResourceVersion())) {
                throw new ApiException(409, "stale");
            }
            cm.getMetadata().setResourceVersion(String.valueOf(version.incrementAndGet()));
            maps.put(cm.getMetadata().getName(), cm);
            return cm;
        });
        doAnswer(i -> { maps.remove(i.getArgument(0)); return null; }).when(kube).deleteConfigMap(anyString());
        service = new AiRouteServiceImpl(converter, kube, routes, providers, plugins);
        AiRoute route = new AiRoute();
        route.setName("model-a"); route.setVersion("1");
        AiUpstream upstream = new AiUpstream(); upstream.setProvider("provider"); upstream.setWeight(100);
        route.setUpstreams(Collections.singletonList(upstream));
        maps.put("ai-route-model-a", converter.aiRoute2ConfigMap(route));
    }

    private V1ConfigMap enterprise(String name) {
        AiRoute route = service.query("model-a");
        route.setName(name);
        route.setPathPredicate(new RoutePredicate("PRE", "/v1-ent", false));
        route.setCustomLabels(Collections.singletonMap("wujie.ai/enterprise-model-route", "true"));
        V1ConfigMap map = converter.aiRoute2ConfigMap(route);
        maps.put(map.getMetadata().getName(), map);
        return map;
    }

    @Test
    void listUsesOneSnapshotAndDoesNotAssumePathMeansBound() throws Exception {
        V1ConfigMap bound = enterprise("enterprise-jwt-a");
        V1ConfigMap missing = enterprise("enterprise-jwt-b");
        when(kube.listConfigMap(any())).thenReturn(Arrays.asList(bound, missing, maps.get("ai-route-model-a")));
        EnterpriseRouteGuardTest.allow(kube, "ai-route-enterprise-jwt-a.internal");
        List<AiRoute> data = service.list(null).getData();
        assertEquals(AiRoute.EnterpriseAuthStatus.BOUND, data.get(0).getEnterpriseAuthStatus());
        assertEquals(AiRoute.EnterpriseAuthStatus.MISSING, data.get(1).getEnterpriseAuthStatus());
        assertNull(data.get(2).getEnterpriseAuthStatus());
        verify(kube).readWasmPlugin("ext-auth-1.0.0");
    }

    @Test
    void enterpriseAuthIsReadOnlyAndNeverStored() throws Exception {
        enterprise("enterprise-jwt-a");
        EnterpriseRouteGuardTest.allow(kube, "ai-route-enterprise-jwt-a.internal");
        AiRoute route = service.query("enterprise-jwt-a");
        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(route);
        assertEquals("BOUND", mapper.readTree(json).path("enterpriseAuthStatus").asText());
        assertNull(mapper.readValue(json, AiRoute.class).getEnterpriseAuthStatus());
        assertFalse(converter.aiRoute2ConfigMap(route).getData().toString().contains("enterpriseAuthStatus"));
    }

    @Test
    void externalAuthReadFailureDoesNotHideRoutesOrClaimMissingBinding() throws Exception {
        V1ConfigMap route = enterprise("enterprise-jwt-a");
        when(kube.listConfigMap(any())).thenReturn(Collections.singletonList(route));
        when(kube.readWasmPlugin("ext-auth-1.0.0")).thenThrow(new ApiException(403, "denied"));
        assertEquals(AiRoute.EnterpriseAuthStatus.UNKNOWN, service.list(null).getData().get(0).getEnterpriseAuthStatus());
        assertEquals(AiRoute.EnterpriseAuthStatus.UNKNOWN, service.query("enterprise-jwt-a").getEnterpriseAuthStatus());
    }

    @Test
    void unsafeDisabledAndAmbiguousRulesAreNeverDisplayedAsBound() throws Exception {
        enterprise("enterprise-jwt-a");
        EnterpriseRouteGuardTest.allow(kube, "ai-route-enterprise-jwt-a.internal");
        V1alpha1WasmPlugin auth = kube.readWasmPlugin("ext-auth-1.0.0");
        MatchRule rule = auth.getSpec().getMatchRules().get(0);
        rule.setConfigDisable(true);
        assertEquals(AiRoute.EnterpriseAuthStatus.INVALID, service.query("enterprise-jwt-a").getEnterpriseAuthStatus());
        rule.setConfigDisable(false);
        auth.getSpec().setMatchRules(Arrays.asList(rule, rule));
        assertEquals(AiRoute.EnterpriseAuthStatus.INVALID, service.query("enterprise-jwt-a").getEnterpriseAuthStatus());
        auth.getSpec().setMatchRules(Collections.singletonList(rule));
        rule.setConfig(new HashMap<>(rule.getConfig()));
        rule.getConfig().put("failure_mode_allow", true);
        assertEquals(AiRoute.EnterpriseAuthStatus.INVALID, service.query("enterprise-jwt-a").getEnterpriseAuthStatus());
    }

    @Test
    void manualRouteNeedsTheActualIngressBindingAndPersonalRoutesSkipPluginReads() throws Exception {
        AiRoute manual = service.query("model-a");
        assertNull(manual.getEnterpriseAuthStatus());
        verify(kube, never()).readWasmPlugin(anyString());
        manual.setPathPredicate(new RoutePredicate("PRE", "/v1-ent/v1", false));
        maps.put("ai-route-model-a", converter.aiRoute2ConfigMap(manual));
        assertEquals(AiRoute.EnterpriseAuthStatus.MISSING, service.query("model-a").getEnterpriseAuthStatus());
        EnterpriseRouteGuardTest.allow(kube, "ai-route-model-a.internal");
        assertEquals(AiRoute.EnterpriseAuthStatus.BOUND, service.query("model-a").getEnterpriseAuthStatus());
        V1alpha1WasmPlugin plugin = kube.readWasmPlugin("ext-auth-1.0.0");
        plugin.getSpec().setMatchRules(Collections.singletonList(null));
        assertEquals(AiRoute.EnterpriseAuthStatus.INVALID, service.query("model-a").getEnterpriseAuthStatus());
    }

    @Test
    void legacyRoutesAreEnabled() {
        assertEquals(true, service.query("model-a").getEnabled());
    }

    @Test
    void disableRetainsDefinitionPluginsAndFallbackConfiguration() throws Exception {
        AiRoute disabled = service.setEnabled("model-a", "1", false);
        assertEquals(false, disabled.getEnabled());
        assertEquals(false, service.query("model-a").getEnabled());
        assertEquals(1, maps.size());
        verify(kube).deleteIngress("ai-route-model-a.internal");
        verify(kube).deleteIngress("ai-route-model-a.fallback.internal");
        verifyNoInteractions(routes, plugins, providers);
        verify(kube, never()).deleteEnvoyFilter(anyString());
    }

    @Test
    void oldClientEditDoesNotReactivateDisabledRoute() {
        AiRoute disabled = service.setEnabled("model-a", "1", false);
        disabled.setEnabled(null);
        disabled.setDomains(Collections.singletonList("changed.example.com"));
        AiRoute edited = service.update(disabled);
        assertEquals(false, edited.getEnabled());
        assertEquals("changed.example.com", edited.getDomains().get(0));
        verifyNoInteractions(routes, plugins, providers);
    }

    @Test
    void enablingRecreatesForwarding() {
        AiRoute disabled = service.setEnabled("model-a", "1", false);
        AiRoute enabled = service.setEnabled("model-a", disabled.getVersion(), true);
        assertEquals(true, enabled.getEnabled());
        verify(routes).add(argThat(r -> "ai-route-model-a.internal".equals(r.getName())));
    }

    @Test
    void disableAndEnableRetainAndRestoreFallback() throws Exception {
        AiRoute original = service.query("model-a");
        AiRouteFallbackConfig fallback = new AiRouteFallbackConfig();
        fallback.setEnabled(true);
        fallback.setUpstreams(original.getUpstreams());
        fallback.setResponseCodes(Collections.singletonList("5xx"));
        original.setFallbackConfig(fallback);
        maps.put("ai-route-model-a", converter.aiRoute2ConfigMap(original));
        AiRoute disabled = service.setEnabled("model-a", "1", false);
        assertTrue(disabled.getFallbackConfig().getEnabled());
        verifyNoInteractions(routes, plugins);
        service.setEnabled("model-a", disabled.getVersion(), true);
        verify(routes).add(argThat(r -> "ai-route-model-a.internal".equals(r.getName())));
        verify(routes).add(argThat(r -> "ai-route-model-a.fallback.internal".equals(r.getName())));
        verify(kube).createEnvoyFilter(any());
    }

    @Test
    void staleVersionDoesNotTouchForwarding() throws Exception {
        assertThrows(ResourceConflictException.class, () -> service.setEnabled("model-a", "stale", false));
        verify(kube, never()).deleteIngress(anyString());
        verifyNoInteractions(routes, plugins);
        assertEquals(1, maps.size());
    }

    @Test
    void duplicateAddDoesNotTouchExistingResources() {
        assertThrows(ResourceConflictException.class, () -> service.add(service.query("model-a")));
        verifyNoInteractions(routes, plugins);
    }

    @Test
    void failureDoesNotReportDisabledAndCanBeRetried() throws Exception {
        doThrow(new ApiException(503, "unavailable")).doNothing()
            .when(kube).deleteIngress("ai-route-model-a.fallback.internal");
        assertThrows(BusinessException.class, () -> service.setEnabled("model-a", "1", false));
        assertTrue(service.query("model-a").getEnabled());
        assertFalse(service.setEnabled("model-a", "1", false).getEnabled());
    }

    @Test
    void asynchronousDeletionIsNotReportedAsDisabled() throws Exception {
        when(kube.readIngress("ai-route-model-a.internal")).thenReturn(new V1Ingress());
        assertThrows(BusinessException.class, () -> service.setEnabled("model-a", "1", false));
        assertTrue(service.query("model-a").getEnabled());
    }

    @Test
    void failedEnableRemovesPartiallyCreatedForwarding() throws Exception {
        AiRoute disabled = service.setEnabled("model-a", "1", false);
        clearInvocations(kube);
        doThrow(new RuntimeException("partial failure")).when(routes).add(any());
        assertThrows(RuntimeException.class, () -> service.setEnabled("model-a", disabled.getVersion(), true));
        assertFalse(service.query("model-a").getEnabled());
        verify(kube).deleteIngress("ai-route-model-a.internal");
        verify(kube).deleteIngress("ai-route-model-a.fallback.internal");
    }

    @Test
    void lockExcludesAnotherConsoleInstanceAndIsNotStolen() throws Exception {
        AiRouteServiceImpl other = new AiRouteServiceImpl(converter, kube, routes, providers, plugins);
        doAnswer(i -> {
            assertThrows(ResourceConflictException.class, () -> other.setEnabled("model-a", "1", true));
            return null;
        }).when(kube).deleteIngress("ai-route-model-a.internal");
        assertFalse(service.setEnabled("model-a", "1", false).getEnabled());
        assertEquals(1, maps.size());
    }
}
