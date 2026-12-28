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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.alibaba.higress.sdk.exception.ResourceConflictException;
import com.alibaba.higress.sdk.exception.BusinessException;
import com.alibaba.higress.sdk.exception.ValidationException;
import com.alibaba.higress.sdk.model.ai.AiModelPredicate;
import com.alibaba.higress.sdk.model.ai.AiRoute;
import com.alibaba.higress.sdk.model.ai.AiUpstream;
import com.alibaba.higress.sdk.model.route.ProxyNextUpstreamConfig;
import com.alibaba.higress.sdk.model.route.RoutePredicate;
import com.alibaba.higress.sdk.model.route.UpstreamService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesClientService;
import io.kubernetes.client.openapi.models.V1Ingress;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.MatchRule;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.V1alpha1WasmPlugin;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.V1alpha1WasmPluginSpec;

import com.google.common.collect.ImmutableMap;

import io.kubernetes.client.openapi.ApiException;

class EnterpriseRouteGuardTest {
    @Test
    void onlyManagedMatpoolMappingsDefaultToBothProtocols() {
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
        assertEquals(Arrays.asList("/chat/completions", "/responses"), config.get("enableOnPathSuffix"));
        assertEquals(upstream.getModelMapping(), config.get("modelMapping"));
        config.put("enableOnPathSuffix", Collections.singletonList("/custom"));
        AiRouteServiceImpl.configureModelMapping(config, upstream, true);
        assertEquals(Collections.singletonList("/custom"), config.get("enableOnPathSuffix"));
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
        mapper.setConfig(ImmutableMap.of("modelMapping", ImmutableMap.of("*", "GLM-5.3-Flash")));
        bind(kube, "model-mapper.internal", mapper);
        EnterpriseRouteGuard.verifyMappings(kube, NAME, services, route);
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
        check();
        report.setService(Collections.singletonList("other.dns"));
        assertThrows(ValidationException.class, this::check);
    }
}
