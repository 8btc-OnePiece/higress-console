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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import com.alibaba.higress.sdk.exception.ResourceConflictException;
import com.alibaba.higress.sdk.exception.BusinessException;
import com.alibaba.higress.sdk.exception.ValidationException;
import com.alibaba.higress.sdk.model.Route;
import com.alibaba.higress.sdk.model.WasmPluginInstance;
import com.alibaba.higress.sdk.model.ai.AiModelPredicate;
import com.alibaba.higress.sdk.model.ai.AiRoute;
import com.alibaba.higress.sdk.model.ai.AiUpstream;
import com.alibaba.higress.sdk.model.route.ProxyNextUpstreamConfig;
import com.alibaba.higress.sdk.model.route.RoutePredicate;
import com.alibaba.higress.sdk.model.route.UpstreamService;
import com.alibaba.higress.sdk.service.RouteService;
import com.alibaba.higress.sdk.service.WasmPluginInstanceService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesClientService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesModelConverter;
import com.alibaba.higress.sdk.service.kubernetes.crd.istio.V1alpha3EnvoyFilter;
import io.kubernetes.client.openapi.models.V1ConfigMap;
import io.kubernetes.client.openapi.models.V1Ingress;
import io.kubernetes.client.openapi.models.V1IngressTLS;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.MatchRule;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.V1alpha1WasmPlugin;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.V1alpha1WasmPluginSpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableMap;

import io.kubernetes.client.openapi.ApiException;

class EnterpriseRouteGuardTest {
    private static final String PROXY = EnterpriseMatpoolBindings.PROXY;
    private static final String REPORT = EnterpriseMatpoolBindings.REPORT;
    private static final String OPT_IN = EnterpriseMatpoolBindings.OPT_IN;
    private static final String OWNED = EnterpriseMatpoolBindings.OWNED;
    private static final String OWNED_SERVICE = "wujie.ai/enterprise-matpool-service";
    private static final String SECOND = "ai-route-enterprise-jwt-second.internal";

    @Test
    void onlyManagedMatpoolMappingsDefaultToChatResponsesAndMessages() {
        AiUpstream upstream = new AiUpstream();
        upstream.setModelMapping(Collections.singletonMap("*", "GPT-6.2-Sol"));
        Map<String, Object> config = new HashMap<>();
        upstream.setProvider("tuzi");
        AiRouteServiceImpl.configureModelMapping(config, upstream, true);
        assertNull(config.get("enableOnPathSuffix"));
        upstream.setProvider("matpool");
        AiRouteServiceImpl.configureModelMapping(config, upstream, false);
        assertNull(config.get("enableOnPathSuffix"));
        AiRouteServiceImpl.configureModelMapping(config, upstream, true);
        assertEquals(Arrays.asList("/chat/completions", "/responses", "/messages"), config.get("enableOnPathSuffix"));
        assertEquals(upstream.getModelMapping(), config.get("modelMapping"));
        config.put("enableOnPathSuffix", Collections.singletonList("/custom"));
        AiRouteServiceImpl.configureModelMapping(config, upstream, true);
        assertEquals(Collections.singletonList("/custom"), config.get("enableOnPathSuffix"));
    }

    @Test
    void upgradesOnlyThePreviousManagedMatpoolDefault() {
        AiUpstream upstream = new AiUpstream();
        upstream.setProvider("matpool");
        upstream.setModelMapping(Collections.singletonMap("*", "GPT-6.3-Astra"));
        Map<String, Object> config = new HashMap<>();
        List<String> previous = Arrays.asList("/chat/completions", "/responses");
        config.put("enableOnPathSuffix", previous);
        AiRouteServiceImpl.configureModelMapping(config, upstream, false);
        assertEquals(previous, config.get("enableOnPathSuffix"));
        upstream.setProvider("tuzi");
        AiRouteServiceImpl.configureModelMapping(config, upstream, true);
        assertEquals(previous, config.get("enableOnPathSuffix"));
        upstream.setProvider("matpool");
        AiRouteServiceImpl.configureModelMapping(config, upstream, true);
        AiRouteServiceImpl.configureModelMapping(config, upstream, true);
        assertEquals(Arrays.asList("/chat/completions", "/responses", "/messages"), config.get("enableOnPathSuffix"));
        assertEquals(upstream.getModelMapping(), config.get("modelMapping"));
    }

    @Test
    void buildRouteRewritesOnlyManagedEnterprisePaths() {
        AiRouteServiceImpl service = mock(AiRouteServiceImpl.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        AiRoute route = new AiRoute();
        route.setName("enterprise-jwt-glm");
        route.setPathPredicate(new RoutePredicate("PRE", "/v1-ent", false));
        assertNull(service.buildRoute(NAME, route).getRewrite());
        route.setCustomLabels(Collections.singletonMap("wujie.ai/enterprise-model-route", "true"));
        assertEquals("/v1", service.buildRoute(NAME, route).getRewrite().getPath());
        AiModelPredicate lower = new AiModelPredicate();
        lower.setMatchType("EQUAL");
        lower.setMatchValue("glm-5.3");
        AiModelPredicate upper = new AiModelPredicate();
        upper.setMatchType("EQUAL");
        upper.setMatchValue("GLM-5.3");
        route.setModelPredicates(Arrays.asList(lower, upper));
        assertEquals("^(glm-5\\.3|GLM-5\\.3)$", service.buildRoute(NAME, route).getHeaders().get(0).getMatchValue());
    }

    private static final String NAME = "ai-route-enterprise-jwt-glm-5.3-flash.internal";
    private final KubernetesClientService kube = mock(KubernetesClientService.class);
    private final AiRoute route = new AiRoute();
    private final List<UpstreamService> services = Arrays.asList(
        new UpstreamService("matpool.dns", 443, null, 100), new UpstreamService("old.dns", 443, null, 0));

    static void allow(KubernetesClientService kube, String ingressName) throws ApiException {
        MatchRule auth = MatchRule.forIngress(ingressName);
        auth.setConfig(ImmutableMap.of("failure_mode_allow", false, "match_type", "blacklist", "match_list",
            Collections.singletonList(ImmutableMap.of("match_rule_path", "/v1-ent", "match_rule_type", "prefix")),
            "http_service", ImmutableMap.of("endpoint", ImmutableMap.of("service_name", "auth", "path", "/test"))));
        bind(kube, "ext-auth-1.0.0", auth);
    }

    private static void bind(KubernetesClientService kube, String name, MatchRule rule) throws ApiException {
        V1alpha1WasmPlugin plugin = new V1alpha1WasmPlugin();
        plugin.setSpec(new V1alpha1WasmPluginSpec());
        plugin.getSpec().setMatchRules(Collections.singletonList(rule));
        when(kube.readWasmPlugin(name)).thenReturn(plugin);
    }

    private void check() {
        EnterpriseRouteGuard.check(kube, NAME, services, route);
    }

    @Test
    void confirmsIngressDeletionBeforePluginCleanup() throws Exception {
        when(kube.readIngress(NAME)).thenReturn(null);
        assertDoesNotThrow(() -> AiRouteServiceImpl.requireIngressRemoved(kube, NAME));
        when(kube.readIngress(NAME)).thenReturn(new V1Ingress());
        assertThrows(BusinessException.class, () -> AiRouteServiceImpl.requireIngressRemoved(kube, NAME));
    }

    @Test
    void requiresAnEnabledFailClosedRuleForThisIngress() throws Exception {
        route.setUpstreams(Collections.singletonList(new AiUpstream("old", 100, null)));
        assertThrows(ValidationException.class, this::check);
        allow(kube, "other");
        assertThrows(ValidationException.class, this::check);
        allow(kube, NAME);
        check();
        kube.readWasmPlugin("ext-auth-1.0.0").getSpec().getMatchRules().get(0).setConfigDisable(true);
        assertThrows(ValidationException.class, this::check);
    }

    @Test
    void rejectsConcurrentMappingEditsDuringAdoption() throws Exception {
        route.setUpstreams(Arrays.asList(new AiUpstream("matpool", 100, ImmutableMap.of("*", "GLM-5.3-Flash")),
            new AiUpstream("old", 0, null)));
        MatchRule mapper = MatchRule.forIngress(NAME);
        mapper.setService(Collections.singletonList("matpool.dns"));
        List<String> previous = Arrays.asList("/chat/completions", "/responses");
        mapper.setConfig(ImmutableMap.of("modelMapping", ImmutableMap.of("*", "GLM-5.3-Flash"),
            "enableOnPathSuffix", previous));
        bind(kube, "model-mapper.internal", mapper);
        EnterpriseRouteGuard.verifyMappings(kube, NAME, services, route);
        assertEquals(previous, mapper.getConfig().get("enableOnPathSuffix"));
        assertThrows(ResourceConflictException.class,
            () -> EnterpriseRouteGuard.verifyMappings(kube, NAME, services, route, true));
        mapper.setConfig(ImmutableMap.of("modelMapping", ImmutableMap.of("*", "different")));
        assertThrows(ResourceConflictException.class,
            () -> EnterpriseRouteGuard.verifyMappings(kube, NAME, services, route));
    }

    @Test
    void requiresBothMatpoolPluginsAndRejectsUnscopedMixedTraffic() throws Exception {
        allow(kube, NAME);
        route.setUpstreams(Arrays.asList(new AiUpstream("matpool", 100, ImmutableMap.of("*", "GLM-5.3-Flash")),
            new AiUpstream("old", 0, null)));
        route.setProxyNextUpstream(new ProxyNextUpstreamConfig(false, null, null, null));
        MatchRule proxy = MatchRule.forIngress(NAME);
        proxy.setConfig(ImmutableMap.of("activeProviderId", "matpool"));
        bind(kube, "ope12886-proxy", proxy);
        assertThrows(ValidationException.class, this::check);
        MatchRule report = MatchRule.forIngress(NAME);
        report.setConfig(ImmutableMap.of("matpool", ImmutableMap.of("accountRef", "test", "signingKey", "test-fixture")));
        bind(kube, "ope12886-report", report);
        check();
        route.getUpstreams().get(0).setModelMapping(null);
        assertThrows(ValidationException.class, this::check);
        route.getUpstreams().get(0).setModelMapping(ImmutableMap.of("*", "GLM-5.3-Flash"));
        services.get(1).setName("matpool.dns");
        assertThrows(ValidationException.class, this::check);
        services.get(1).setName("old.dns");
        route.getProxyNextUpstream().setEnabled(true);
        assertThrows(ValidationException.class, this::check);
        route.getProxyNextUpstream().setEnabled(false);
        route.getUpstreams().get(1).setWeight(10);
        route.getUpstreams().get(0).setWeight(90);
        services.get(1).setWeight(10);
        services.get(0).setWeight(90);
        assertThrows(ValidationException.class, this::check);
        report.setService(Collections.singletonList("matpool.dns"));
        proxy.setService(report.getService());
        MatchRule disabled = MatchRule.forIngress(NAME);
        disabled.setService(report.getService());
        disabled.setConfigDisable(true);
        bind(kube, "ai-proxy.internal", disabled);
        bind(kube, "ai-token-report-1.0.0", disabled);
        assertThrows(ValidationException.class, this::check);
        report.setService(Collections.singletonList("other.dns"));
        assertThrows(ValidationException.class, this::check);
    }

    @Test
    void rejectsOverlappingGeneralProxyBeforeWritingEitherBinding() throws Exception {
        allow(kube, NAME);
        route.setUpstreams(Collections.singletonList(matpool(100)));
        route.setProxyNextUpstream(new ProxyNextUpstreamConfig(false, null, null, null));
        stubPluginWrites(optedIn(PROXY), optedIn(REPORT));
        MatchRule active = MatchRule.forService("matpool.dns");
        active.setConfig(ImmutableMap.of("activeProviderId", "matpool"));
        MatchRule disabled = MatchRule.forIngress(NAME);
        disabled.setConfigDisable(true);
        bind(kube, "ai-proxy.internal", active);
        V1alpha1WasmPluginSpec general = kube.readWasmPlugin("ai-proxy.internal").getSpec();
        general.setMatchRules(Arrays.asList(disabled, active));
        assertThrows(ValidationException.class, () -> EnterpriseRouteGuard.prepare(kube, NAME, services, route));
        active.setIngress(Collections.singletonList(NAME));
        active.setConfig(ImmutableMap.of("activeProviderId", "other"));
        assertThrows(ValidationException.class, () -> EnterpriseRouteGuard.prepare(kube, NAME, services, route));
        active.setIngress(Collections.singletonList(SECOND));
        general.setDefaultConfig(ImmutableMap.of("activeProviderId", "matpool"));
        assertThrows(ValidationException.class, () -> EnterpriseRouteGuard.prepare(kube, NAME, services, route));
        verify(kube, never()).replaceWasmPluginPreservingMetadata(any());
        general.setDefaultConfig(ImmutableMap.of("providers", Collections.emptyList()));
        EnterpriseRouteGuard.prepare(kube, NAME, services, route);
        active.setIngress(null);
        assertThrows(ValidationException.class, this::check);
        active.setConfigDisable(true);
        check();
        active.setConfigDisable(false);
        active.setService(Collections.singletonList("other.dns"));
        check();
    }

    @Test
    void followsTheActualProviderServiceAndRemovesOnlyThatBinding() throws Exception {
        allow(kube, NAME);
        route.setUpstreams(Collections.singletonList(matpool(100)));
        route.setProxyNextUpstream(new ProxyNextUpstreamConfig(false, null, null, null));
        stubPluginWrites(optedIn(PROXY), optedIn(REPORT));
        OpenaiLlmProviderHandler handler = new OpenaiLlmProviderHandler();
        Map<String, Object> config = new HashMap<>();
        config.put("openaiCustomUrl", "https://example.org/v1");
        for (String expected : Arrays.asList("llm-matpool.internal.dns", "custom-upstream.dns")) {
            UpstreamService upstream = handler.buildUpstreamService("matpool", config);
            assertEquals(expected, upstream.getName());
            services.set(0, upstream);
            EnterpriseRouteGuard.prepare(kube, NAME, services, route);
            EnterpriseRouteGuard.prepare(kube, NAME, services, route);
            for (String name : Arrays.asList(PROXY, REPORT)) {
                V1alpha1WasmPlugin plugin = kube.readWasmPlugin(name);
                assertEquals(1, plugin.getSpec().getMatchRules().size());
                assertEquals(Collections.singletonList(expected), plugin.getSpec().getMatchRules().get(0).getService());
                assertEquals(expected, plugin.getMetadata().getAnnotations().get(OWNED_SERVICE));
            }
            upstream.setName("different.dns");
            assertThrows(ValidationException.class, () -> EnterpriseRouteGuard.prepare(kube, NAME, services, route));
            EnterpriseMatpoolBindings.remove(kube, NAME);
            for (String name : Arrays.asList(PROXY, REPORT)) {
                V1alpha1WasmPlugin plugin = kube.readWasmPlugin(name);
                assertNull(plugin.getMetadata().getAnnotations().get(OWNED_SERVICE));
                assertNull(plugin.getMetadata().getAnnotations().get(OWNED));
                assertEquals(Collections.emptyList(), plugin.getSpec().getMatchRules());
            }
            config.put("openaiCustomServiceName", "custom-upstream.dns");
            config.put("openaiCustomServicePort", 443);
        }
        verify(kube, org.mockito.Mockito.times(8)).replaceWasmPluginPreservingMetadata(any());
    }

    @Test
    void rejectsInvalidOrAmbiguousDestinationsBeforeWriting() throws Exception {
        allow(kube, NAME);
        route.setUpstreams(Collections.singletonList(matpool(100)));
        route.setProxyNextUpstream(new ProxyNextUpstreamConfig(false, null, null, null));
        stubPluginWrites(optedIn(PROXY), optedIn(REPORT));
        for (String value : Arrays.asList(null, "", " ", "*.dns", "a.dns,b.dns", "a.dns:443", "a..dns", "https://a")) {
            services.get(0).setName(value);
            assertThrows(ValidationException.class, () -> EnterpriseRouteGuard.prepare(kube, NAME, services, route));
        }
        services.get(0).setName("valid.dns");
        route.setUpstreams(Arrays.asList(matpool(50), matpool(50)));
        assertThrows(ValidationException.class, () -> EnterpriseRouteGuard.prepare(kube, NAME, services, route));
        verify(kube, never()).replaceWasmPluginPreservingMetadata(any());
    }

    @Test
    void rejectsOwnershipDriftAndDuplicateCandidatesBeforeCleanup() throws Exception {
        V1alpha1WasmPlugin proxy = optedIn(PROXY);
        V1alpha1WasmPlugin report = optedIn(REPORT);
        when(kube.readWasmPlugin(PROXY)).thenReturn(proxy);
        when(kube.readWasmPlugin(REPORT)).thenReturn(report);
        proxy.getMetadata().putAnnotationsItem(OWNED, NAME);
        MatchRule rule = MatchRule.forIngress(NAME);
        rule.setService(Collections.singletonList("manual.dns"));
        rule.setConfig(proxy.getSpec().getDefaultConfig());
        proxy.getSpec().setMatchRules(Collections.singletonList(rule));
        assertThrows(ResourceConflictException.class, () -> EnterpriseMatpoolBindings.remove(kube, NAME));
        proxy.getMetadata().putAnnotationsItem(OWNED_SERVICE, "expected.dns");
        assertThrows(ResourceConflictException.class, () -> EnterpriseMatpoolBindings.remove(kube, NAME));
        rule.setService(Arrays.asList("expected.dns", "manual.dns"));
        assertThrows(ResourceConflictException.class, () -> EnterpriseMatpoolBindings.remove(kube, NAME));
        rule.setService(Collections.singletonList("expected.dns"));
        proxy.getSpec().setMatchRules(Arrays.asList(rule, rule));
        assertThrows(ResourceConflictException.class, () -> EnterpriseMatpoolBindings.remove(kube, NAME));
        verify(kube, never()).replaceWasmPluginPreservingMetadata(any());
    }

    @Test
    void sharedRulesHaveIndependentTemplatesAndPreserveUnownedRules() throws Exception {
        V1alpha1WasmPlugin proxy = optedIn(PROXY);
        V1alpha1WasmPlugin report = optedIn(REPORT);
        MatchRule personal = MatchRule.forIngress("ai-route-personal.internal");
        MatchRule legacy = MatchRule.forIngress("ai-route-enterprise-jwt-legacy.internal");
        proxy.getSpec().setMatchRules(Arrays.asList(personal, legacy));
        stubPluginWrites(proxy, report);
        EnterpriseMatpoolBindings bindings = EnterpriseMatpoolBindings.read(kube);
        bindings.write(bindings.prepare(NAME, "matpool.dns"));
        bindings = EnterpriseMatpoolBindings.read(kube);
        bindings.write(bindings.prepare(SECOND, "matpool.dns"));
        for (String name : Arrays.asList(PROXY, REPORT)) {
            V1alpha1WasmPlugin plugin = kube.readWasmPlugin(name);
            MatchRule shared = plugin.getSpec().getMatchRules().get(0);
            assertEquals(Arrays.asList(NAME, SECOND), shared.getIngress());
            assertEquals(Collections.singletonList("matpool.dns"), shared.getService());
            assertEquals(plugin.getSpec().getDefaultConfig(), shared.getConfig());
            assertEquals(NAME + "," + SECOND, plugin.getMetadata().getAnnotations().get(OWNED));
        }
        EnterpriseMatpoolBindings.remove(kube, NAME);
        assertEquals(SECOND, kube.readWasmPlugin(PROXY).getMetadata().getAnnotations().get(OWNED));
        EnterpriseMatpoolBindings.remove(kube, SECOND);
        assertEquals(Arrays.asList(personal, legacy), kube.readWasmPlugin(PROXY).getSpec().getMatchRules());
        assertEquals(Collections.emptyList(), kube.readWasmPlugin(REPORT).getSpec().getMatchRules());
        assertNull(kube.readWasmPlugin(REPORT).getMetadata().getAnnotations().get(OWNED));
    }

    @Test
    void requiresBothOptInsAndBothTemplatesBeforeWriting() throws Exception {
        allow(kube, NAME);
        route.setUpstreams(Collections.singletonList(matpool(100)));
        route.setProxyNextUpstream(new ProxyNextUpstreamConfig(false, null, null, null));
        V1alpha1WasmPlugin proxy = optedIn(PROXY);
        V1alpha1WasmPlugin report = optedIn(REPORT);
        report.getMetadata().setAnnotations(null);
        when(kube.readWasmPlugin(PROXY)).thenReturn(proxy);
        when(kube.readWasmPlugin(REPORT)).thenReturn(report);
        assertThrows(ValidationException.class, () -> EnterpriseRouteGuard.prepare(kube, NAME, services, route));
        report.getMetadata().putAnnotationsItem(OPT_IN, "true");
        report.getSpec().setDefaultConfig(null);
        assertThrows(ValidationException.class, () -> EnterpriseRouteGuard.prepare(kube, NAME, services, route));
        verify(kube, never()).replaceWasmPluginPreservingMetadata(any());
    }

    @Test
    void legacyPairIsNotAdoptedOrRemovedEvenWhenOptedIn() throws Exception {
        allow(kube, NAME);
        route.setUpstreams(Collections.singletonList(matpool(100)));
        route.setProxyNextUpstream(new ProxyNextUpstreamConfig(false, null, null, null));
        for (String name : Arrays.asList(PROXY, REPORT)) {
            V1alpha1WasmPlugin plugin = optedIn(name);
            MatchRule legacy = MatchRule.forIngress(NAME);
            legacy.setConfig(plugin.getSpec().getDefaultConfig());
            plugin.getSpec().setMatchRules(Collections.singletonList(legacy));
            when(kube.readWasmPlugin(name)).thenReturn(plugin);
        }
        EnterpriseRouteGuard.prepare(kube, NAME, services, route);
        EnterpriseMatpoolBindings.remove(kube, NAME);
        verify(kube, never()).replaceWasmPluginPreservingMetadata(any());
    }

    @Test
    void conflictDoesNotOpenTrafficAndRetryCompletesBothBindings() throws Exception {
        allow(kube, NAME);
        RouteService forwarding = mock(RouteService.class);
        AiRouteServiceImpl sdk = service(forwarding);
        stubPluginWrites(optedIn(PROXY), optedIn(REPORT));
        org.mockito.Mockito.doThrow(new ApiException(409, "sensitive response body")).doAnswer(invocation -> {
            V1alpha1WasmPlugin plugin = invocation.getArgument(0);
            when(kube.readWasmPlugin(REPORT)).thenReturn(plugin);
            return plugin;
        }).when(kube).replaceWasmPluginPreservingMetadata(org.mockito.ArgumentMatchers.argThat(plugin ->
            plugin != null && REPORT.equals(plugin.getMetadata().getName())));
        ResourceConflictException error = assertThrows(ResourceConflictException.class,
            () -> sdk.ensureEnterprise("glm-5.3-flash", Collections.singletonList(matpool(100)), null));
        assertNull(error.getCause());
        verify(forwarding, never()).add(any());
        sdk.ensureEnterprise("glm-5.3-flash", Collections.singletonList(matpool(100)), null);
        verify(forwarding).add(any());
        assertEquals(NAME, kube.readWasmPlugin(PROXY).getMetadata().getAnnotations().get(OWNED));
        assertEquals(NAME, kube.readWasmPlugin(REPORT).getMetadata().getAnnotations().get(OWNED));
    }

    @Test
    void adoptionPreservesTlsAcrossEditsAndRestartWithoutADefaultDomain() throws Exception {
        allow(kube, NAME);
        RouteService forwarding = mock(RouteService.class);
        AiRouteServiceImpl sdk = service(forwarding);
        KubernetesModelConverter converter = new KubernetesModelConverter(kube);
        List<AiUpstream> upstreams = Collections.singletonList(new AiUpstream("old", 100, null));
        when(forwarding.add(any())).thenAnswer(call -> call.getArgument(0));
        AiRoute seed = sdk.ensureEnterprise("glm-5.3-flash", upstreams, null);
        String configName = converter.aiRouteName2ConfigMapName(seed.getName());
        ArgumentCaptor<Route> created = ArgumentCaptor.forClass(Route.class);
        verify(forwarding).add(created.capture());
        V1Ingress existing = converter.route2Ingress(created.getValue());
        assertNull(existing.getSpec().getTls());
        existing.getMetadata().setResourceVersion("live-1");
        List<V1IngressTLS> original = Arrays.asList(new V1IngressTLS().secretName("first"),
            new V1IngressTLS().secretName("second").addHostsItem("example.test"));
        existing.getSpec().setTls(original);
        when(kube.readIngress(NAME)).thenReturn(existing);
        assertThrows(ResourceConflictException.class, () -> sdk.ensureEnterprise("glm-5.3-flash", upstreams, "stale"));
        verify(forwarding, never()).update(any());
        when(forwarding.update(any())).thenAnswer(call -> call.getArgument(0));
        AiRoute adopted = sdk.ensureEnterprise("glm-5.3-flash", upstreams, "live-1");
        verify(forwarding).update(created.capture());
        assertEquals("live-1", created.getValue().getVersion());
        assertEquals(original, converter.route2Ingress(created.getValue()).getSpec().getTls());
        assertEquals(original, adopted.getEnterpriseTls());
        ObjectMapper http = new ObjectMapper();
        assertNull(http.readValue("{\"enterpriseTls\":[{\"secretName\":\"client\"}]}", AiRoute.class).getEnterpriseTls());
        assertNull(http.readTree(http.writeValueAsString(adopted)).get("enterpriseTls"));
        when(kube.readConfigMap(configName)).thenReturn(converter.aiRoute2ConfigMap(adopted));
        List<V1IngressTLS> rotated = Collections.singletonList(new V1IngressTLS().secretName("rotated"));
        existing.getSpec().setTls(rotated);
        adopted.setEnterpriseTls(original);
        AiRoute edited = sdk.update(adopted);
        assertEquals(rotated, edited.getEnterpriseTls());
        when(kube.readConfigMap(configName)).thenReturn(converter.aiRoute2ConfigMap(edited));
        org.mockito.Mockito.doAnswer(call -> {
            when(kube.readIngress(NAME)).thenReturn(null);
            return null;
        }).when(kube).deleteIngress(NAME, "live-1");
        edited.setEnabled(false);
        AiRoute stopped = sdk.update(edited);
        when(kube.readConfigMap(configName)).thenReturn(converter.aiRoute2ConfigMap(stopped));
        stopped.setEnterpriseTls(original);
        stopped.setEnabled(true);
        org.mockito.Mockito.clearInvocations(forwarding);
        service(forwarding).update(stopped);
        verify(forwarding).add(created.capture());
        assertEquals(rotated, converter.route2Ingress(created.getValue()).getSpec().getTls());
        verify(kube, never()).replaceConfigMap(org.mockito.ArgumentMatchers.argThat(cm ->
            cm != null && "domain-higress-default-domain".equals(cm.getMetadata().getName())));
    }

    @Test
    void disableReenableAndDeleteRespectForwardingOrder() throws Exception {
        allow(kube, NAME);
        RouteService forwarding = mock(RouteService.class);
        AiRouteServiceImpl sdk = service(forwarding);
        stubPluginWrites(optedIn(PROXY), optedIn(REPORT));
        KubernetesModelConverter converter = new KubernetesModelConverter(kube);
        when(forwarding.add(any())).thenAnswer(invocation -> {
            Route live = invocation.getArgument(0);
            live.setVersion("ingress-v1");
            V1Ingress ingress = converter.route2Ingress(live);
            when(kube.readIngress(NAME)).thenReturn(ingress);
            return live;
        });
        AiRoute current = sdk.ensureEnterprise("glm-5.3-flash", Collections.singletonList(matpool(100)), null);
        String configName = converter.aiRouteName2ConfigMapName(current.getName());
        when(kube.readConfigMap(configName)).thenReturn(converter.aiRoute2ConfigMap(current));
        org.mockito.Mockito.doAnswer(invocation -> {
            when(kube.readIngress(NAME)).thenReturn(null);
            return null;
        }).when(kube).deleteIngress(NAME, "ingress-v1");
        current.setEnabled(false);
        AiRoute stopped = sdk.update(current);
        assertEquals(Boolean.FALSE, stopped.getEnabled());
        InOrder order = inOrder(kube, forwarding);
        order.verify(kube).replaceWasmPluginPreservingMetadata(org.mockito.ArgumentMatchers.argThat(plugin ->
            plugin != null && PROXY.equals(plugin.getMetadata().getName())
                && plugin.getMetadata().getAnnotations().containsKey(OWNED)));
        order.verify(kube).replaceWasmPluginPreservingMetadata(org.mockito.ArgumentMatchers.argThat(plugin ->
            plugin != null && REPORT.equals(plugin.getMetadata().getName())
                && plugin.getMetadata().getAnnotations().containsKey(OWNED)));
        order.verify(forwarding).add(any());
        order.verify(kube).deleteIngress(NAME, "ingress-v1");
        order.verify(kube).replaceWasmPluginPreservingMetadata(org.mockito.ArgumentMatchers.argThat(plugin ->
            plugin != null && PROXY.equals(plugin.getMetadata().getName())
                && !plugin.getMetadata().getAnnotations().containsKey(OWNED)));
        when(kube.readConfigMap(configName)).thenReturn(converter.aiRoute2ConfigMap(stopped));
        stopped.setEnabled(true);
        AiRoute restarted = sdk.update(stopped);
        assertEquals(Boolean.TRUE, restarted.getEnabled());
        assertEquals(NAME, kube.readWasmPlugin(REPORT).getMetadata().getAnnotations().get(OWNED));
        when(kube.readConfigMap(configName)).thenReturn(converter.aiRoute2ConfigMap(restarted));
        org.mockito.Mockito.clearInvocations(kube);
        sdk.deleteEnterprise("glm-5.3-flash", restarted.getVersion());
        InOrder deletion = inOrder(kube);
        deletion.verify(kube).deleteIngress(NAME, "ingress-v1");
        deletion.verify(kube, org.mockito.Mockito.times(2)).replaceWasmPluginPreservingMetadata(any());
        deletion.verify(kube).deleteConfigMap(configName, restarted.getVersion());
        assertNull(kube.readWasmPlugin(REPORT).getMetadata().getAnnotations().get(OWNED));
    }

    @Test
    void savingLiveEnterpriseRouteUpgradesOnlyItsLegacyMatpoolSuffixes() throws Exception {
        String model = "gpt-6.3-astra";
        String ingress = "ai-route-enterprise-jwt-" + model + ".internal";
        allow(kube, ingress);
        RouteService forwarding = mock(RouteService.class);
        AiRouteServiceImpl sdk = service(forwarding);
        stubPluginWrites(optedIn(PROXY), optedIn(REPORT));
        KubernetesModelConverter converter = new KubernetesModelConverter(kube);
        when(forwarding.add(any())).thenAnswer(invocation -> {
            Route live = invocation.getArgument(0);
            live.setVersion("ingress-v1");
            V1Ingress existing = converter.route2Ingress(live);
            when(kube.readIngress(ingress)).thenReturn(existing);
            return live;
        });
        AiUpstream upstream = new AiUpstream("matpool", 100, Collections.singletonMap("*", "GPT-6.3-Astra"));
        AiRoute current = sdk.ensureEnterprise(model, Collections.singletonList(upstream), null);
        V1ConfigMap config = converter.aiRoute2ConfigMap(current);
        when(kube.readConfigMap(config.getMetadata().getName())).thenReturn(config);
        List<String> previous = Arrays.asList("/chat/completions", "/responses");
        MatchRule mapper = MatchRule.forIngress(ingress);
        mapper.setService(Collections.singletonList("matpool.dns"));
        mapper.setConfig(ImmutableMap.of("modelMapping", upstream.getModelMapping(), "enableOnPathSuffix", previous,
            "modelKey", "model"));
        MatchRule personal = MatchRule.forIngress("ai-route-gpt-6.3-astra.internal");
        personal.setService(mapper.getService());
        personal.setConfig(mapper.getConfig());
        V1alpha1WasmPlugin plugin = new V1alpha1WasmPlugin();
        plugin.setMetadata(new V1ObjectMeta().name("model-mapper.internal").resourceVersion("27"));
        plugin.setSpec(new V1alpha1WasmPluginSpec());
        plugin.getSpec().setMatchRules(Arrays.asList(personal, mapper));
        when(kube.readWasmPlugin("model-mapper.internal")).thenReturn(plugin);
        org.mockito.Mockito.doReturn(plugin).when(kube).replaceWasmPluginPreservingMetadata(plugin);
        org.mockito.Mockito.clearInvocations(kube, forwarding);
        sdk.update(current);
        ArgumentCaptor<V1alpha1WasmPlugin> saved = ArgumentCaptor.forClass(V1alpha1WasmPlugin.class);
        verify(kube).replaceWasmPluginPreservingMetadata(saved.capture());
        assertEquals("27", saved.getValue().getMetadata().getResourceVersion());
        List<MatchRule> rules = saved.getValue().getSpec().getMatchRules();
        assertEquals(previous, rules.get(0).getConfig().get("enableOnPathSuffix"));
        assertEquals(Arrays.asList("/chat/completions", "/responses", "/messages"),
            rules.get(1).getConfig().get("enableOnPathSuffix"));
        assertEquals("model", rules.get(1).getConfig().get("modelKey"));
        assertEquals(upstream.getModelMapping(), rules.get(1).getConfig().get("modelMapping"));
        when(kube.readWasmPlugin("model-mapper.internal")).thenReturn(saved.getValue());
        sdk.update(current);
        verify(kube).replaceWasmPluginPreservingMetadata(any());
        verify(kube, never()).deleteIngress(any(), any());

        mapper.setConfig(ImmutableMap.of("modelMapping", upstream.getModelMapping(), "enableOnPathSuffix",
            Collections.singletonList("/chat/completions")));
        sdk.update(current);
        verify(kube).replaceWasmPluginPreservingMetadata(any());

        mapper.setConfig(personal.getConfig());
        org.mockito.Mockito.clearInvocations(forwarding);
        org.mockito.Mockito.doThrow(new ApiException(409, "concurrent edit"))
            .when(kube).replaceWasmPluginPreservingMetadata(any());
        assertThrows(ResourceConflictException.class, () -> sdk.update(current));
        verify(forwarding, never()).update(any());
    }

    @Test
    void weightToZeroUpdatesForwardingBeforeRemovingBindings() throws Exception {
        allow(kube, NAME);
        RouteService forwarding = mock(RouteService.class);
        AiRouteServiceImpl sdk = service(forwarding);
        stubPluginWrites(optedIn(PROXY), optedIn(REPORT));
        KubernetesModelConverter converter = new KubernetesModelConverter(kube);
        when(forwarding.add(any())).thenAnswer(invocation -> {
            Route live = invocation.getArgument(0);
            live.setVersion("ingress-v1");
            V1Ingress ingress = converter.route2Ingress(live);
            when(kube.readIngress(NAME)).thenReturn(ingress);
            return live;
        });
        AiRoute current = sdk.ensureEnterprise("glm-5.3-flash",
            Arrays.asList(matpool(100), new AiUpstream("old", 0, null)), null);
        V1ConfigMap config = converter.aiRoute2ConfigMap(current);
        when(kube.readConfigMap(config.getMetadata().getName())).thenReturn(config);
        MatchRule mapper = MatchRule.forIngress(NAME);
        mapper.setService(Collections.singletonList("matpool.dns"));
        mapper.setConfig(ImmutableMap.of("modelMapping", matpool(100).getModelMapping(), "enableOnPathSuffix",
            Arrays.asList("/chat/completions", "/responses")));
        bind(kube, "model-mapper.internal", mapper);
        current.setUpstreams(Arrays.asList(matpool(0), new AiUpstream("old", 100, null)));
        org.mockito.Mockito.clearInvocations(kube, forwarding);
        sdk.update(current);
        InOrder order = inOrder(kube, forwarding);
        order.verify(forwarding).update(org.mockito.ArgumentMatchers.argThat(live ->
            "ingress-v1".equals(live.getVersion()) && live.getServices().size() == 1
                && "old.dns".equals(live.getServices().get(0).getName())));
        order.verify(kube, org.mockito.Mockito.times(2)).replaceWasmPluginPreservingMetadata(any());
        assertNull(kube.readWasmPlugin(PROXY).getMetadata().getAnnotations().get(OWNED));
    }

    private AiRouteServiceImpl service(RouteService forwarding) throws ApiException {
        LlmProviderService providers = mock(LlmProviderService.class);
        when(providers.buildUpstreamService("matpool")).thenAnswer(invocation ->
            new UpstreamService("matpool.dns", 443, null, null));
        when(providers.buildUpstreamService("old")).thenAnswer(invocation ->
            new UpstreamService("old.dns", 443, null, null));
        WasmPluginInstanceService plugins = mock(WasmPluginInstanceService.class);
        when(plugins.createEmptyInstance(any())).thenAnswer(invocation -> new WasmPluginInstance());
        when(kube.loadFromYaml(any(), org.mockito.ArgumentMatchers.eq(V1alpha3EnvoyFilter.class)))
            .thenReturn(new V1alpha3EnvoyFilter());
        org.mockito.Mockito.doAnswer(invocation -> versionedConfig(invocation.getArgument(0))).when(kube).createConfigMap(any());
        org.mockito.Mockito.doAnswer(invocation -> versionedConfig(invocation.getArgument(0))).when(kube).replaceConfigMap(any());
        return new AiRouteServiceImpl(new KubernetesModelConverter(kube), kube, forwarding, providers, plugins);
    }

    private static V1ConfigMap versionedConfig(V1ConfigMap config) {
        config.getMetadata().setResourceVersion("config-v1");
        return config;
    }

    private static AiUpstream matpool(int weight) {
        return new AiUpstream("matpool", weight, Collections.singletonMap("*", "model"));
    }

    private static V1alpha1WasmPlugin optedIn(String name) {
        V1alpha1WasmPlugin plugin = new V1alpha1WasmPlugin();
        plugin.setMetadata(new V1ObjectMeta().name(name).resourceVersion("1").putAnnotationsItem(OPT_IN, "true"));
        V1alpha1WasmPluginSpec spec = new V1alpha1WasmPluginSpec();
        spec.setDefaultConfigDisable(true);
        spec.setDefaultConfig(PROXY.equals(name) ? ImmutableMap.of("activeProviderId", "matpool")
            : ImmutableMap.of("matpool", ImmutableMap.of("accountRef", "account", "signingKey", "test-fixture")));
        plugin.setSpec(spec);
        return plugin;
    }

    private void stubPluginWrites(V1alpha1WasmPlugin proxy, V1alpha1WasmPlugin report) throws ApiException {
        Map<String, V1alpha1WasmPlugin> state = new HashMap<>();
        state.put(PROXY, proxy);
        state.put(REPORT, report);
        io.kubernetes.client.openapi.JSON json = new io.kubernetes.client.openapi.JSON();
        for (String name : state.keySet()) {
            when(kube.readWasmPlugin(name)).thenAnswer(invocation ->
                json.deserialize(json.serialize(state.get(name)), V1alpha1WasmPlugin.class));
        }
        when(kube.replaceWasmPluginPreservingMetadata(any())).thenAnswer(invocation -> {
            V1alpha1WasmPlugin plugin = invocation.getArgument(0);
            String name = plugin.getMetadata().getName();
            assertEquals(state.get(name).getMetadata().getResourceVersion(), plugin.getMetadata().getResourceVersion());
            V1alpha1WasmPlugin saved = json.deserialize(json.serialize(plugin), V1alpha1WasmPlugin.class);
            saved.getMetadata().setResourceVersion(String.valueOf(Integer.parseInt(plugin.getMetadata().getResourceVersion()) + 1));
            state.put(name, saved);
            return saved;
        });
    }
}
