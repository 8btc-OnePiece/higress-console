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

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import com.alibaba.higress.sdk.exception.BusinessException;
import com.alibaba.higress.sdk.exception.ResourceConflictException;
import com.alibaba.higress.sdk.exception.ValidationException;
import com.alibaba.higress.sdk.model.ai.AiRoute;
import com.alibaba.higress.sdk.model.ai.AiUpstream;
import com.alibaba.higress.sdk.model.route.UpstreamService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesClientService;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.MatchRule;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.V1alpha1WasmPlugin;

import io.kubernetes.client.openapi.ApiException;

/** Validate the effective enterprise bindings before publishing any forwarding resource. */
final class EnterpriseRouteGuard {
    private EnterpriseRouteGuard() {}

    static void check(KubernetesClientService kube, String ingress, List<UpstreamService> services, AiRoute route) {
        try {
            MatchRule auth = binding(kube, "ext-auth-1.0.0", ingress, null);
            if (!enabled(auth) || !guardsEnterprisePath(auth.getConfig())) {
                throw new ValidationException("Missing fail-closed enterprise authentication for " + ingress);
            }
            checkBilling(kube, ingress, services, route);
        } catch (ApiException ex) {
            throw new BusinessException("Unable to verify enterprise route bindings", ex);
        }
    }

    // The mapper has its own resource version. Adoption must never overwrite a concurrent mapping edit.
    static void verifyMappings(KubernetesClientService kube, String ingress, List<UpstreamService> services, AiRoute route) {
        try {
            V1alpha1WasmPlugin plugin = kube.readWasmPlugin("model-mapper.internal");
            List<MatchRule> rules = plugin == null || plugin.getSpec() == null ? null : plugin.getSpec().getMatchRules();
            Set<String> seen = new HashSet<>();
            for (MatchRule rule : CollectionUtils.emptyIfNull(rules)) {
                if (rule.getIngress() == null || !rule.getIngress().contains(ingress)) {
                    continue;
                }
                if (!enabled(rule) || rule.getIngress().size() != 1 || CollectionUtils.size(rule.getService()) != 1
                    || CollectionUtils.isNotEmpty(rule.getDomain()) || !seen.add(rule.getService().get(0))) {
                    throw new ResourceConflictException();
                }
                String service = rule.getService().get(0);
                int index = 0;
                while (index < services.size() && !service.equals(services.get(index).getName())) {
                    index++;
                }
                if (index == services.size() || !Objects.equals(rule.getConfig().get("modelMapping"),
                    route.getUpstreams().get(index).getModelMapping())) {
                    throw new ResourceConflictException();
                }
            }
            for (int i = 0; i < services.size(); i++) {
                if (route.getUpstreams().get(i).getModelMapping() != null && !seen.contains(services.get(i).getName())) {
                    throw new ResourceConflictException();
                }
            }
        } catch (ApiException e) {
            throw new BusinessException("Cannot verify the original model mappings", e);
        }
    }

    private static boolean guardsEnterprisePath(Map<String, Object> config) {
        Object paths = config.get("match_list");
        if (!"blacklist".equals(config.get("match_type")) || !Boolean.FALSE.equals(config.get("failure_mode_allow"))
            || !(config.get("http_service") instanceof Map) || !(paths instanceof List)
            || !hasEndpoint(((Map<?, ?>)config.get("http_service")).get("endpoint"))) {
            return false;
        }
        for (Object path : (List<?>)paths) {
            if (path instanceof Map && "prefix".equals(((Map<?, ?>)path).get("match_rule_type"))
                && "/v1-ent".equals(((Map<?, ?>)path).get("match_rule_path"))) {
                return true;
            }
        }
        return false;
    }

    private static void checkBilling(KubernetesClientService kube, String ingress, List<UpstreamService> services,
        AiRoute route) throws ApiException {
        String service = null;
        boolean other = false;
        Set<String> destinations = new HashSet<>();
        for (int i = 0; i < route.getUpstreams().size(); i++) {
            AiUpstream upstream = route.getUpstreams().get(i);
            if (!destinations.add(services.get(i).getName())) {
                throw new ValidationException("Multiple enterprise providers point at the same service");
            }
            if (upstream.getWeight() <= 0) {
                continue;
            }
            if ("matpool".equals(upstream.getProvider())) {
                Map<String, String> mapping = upstream.getModelMapping();
                if (mapping == null || (!text(mapping.get("*")) && (CollectionUtils.isEmpty(route.getModelPredicates())
                    || route.getModelPredicates().stream().anyMatch(p -> !text(mapping.get(p.getMatchValue())))))) {
                    throw new ValidationException("Map each enterprise model name to its Matpool model before enabling traffic");
                }
                service = services.get(i).getName();
            } else {
                other = true;
            }
        }
        MatchRule proxy = binding(kube, "ope12886-proxy", ingress, service);
        MatchRule report = binding(kube, "ope12886-report", ingress, service);
        if (service == null) {
            if (enabled(proxy) || enabled(report)) {
                throw new ValidationException("Remove route-wide Matpool bindings before switching providers");
            }
            return;
        }
        if (route.getProxyNextUpstream() == null || !Boolean.FALSE.equals(route.getProxyNextUpstream().getEnabled())) {
            throw new ValidationException("Matpool requires proxy next upstream to be disabled");
        }
        if (!enabled(proxy) || !"matpool".equals(proxy.getConfig().get("activeProviderId"))
            || !enabled(report) || !hasAccount(report.getConfig().get("matpool"))) {
            throw new ValidationException("Configure Matpool proxy and receipt reporting before enabling traffic");
        }
        // Existing test routes are Matpool-only. A split needs isolated rules on both plugin pairs.
        if (other && (CollectionUtils.isEmpty(proxy.getService()) || CollectionUtils.isEmpty(report.getService())
            || !disabledForService(binding(kube, "ai-proxy.internal", ingress, service))
            || !disabledForService(binding(kube, "ai-token-report-1.0.0", ingress, service)))) {
            throw new ValidationException("Mixed traffic requires service-scoped Matpool and general plugin rules");
        }
    }

    private static boolean hasEndpoint(Object value) {
        if (!(value instanceof Map)) {
            return false;
        }
        Map<?, ?> endpoint = (Map<?, ?>)value;
        return text(endpoint.get("service_name")) && text(endpoint.get("path"))
            && ((String)endpoint.get("path")).startsWith("/");
    }

    private static boolean hasAccount(Object value) {
        if (!(value instanceof Map)) {
            return false;
        }
        Map<?, ?> account = (Map<?, ?>)value;
        return text(account.get("accountRef")) && text(account.get("signingKey"));
    }

    private static boolean text(Object value) {
        return value instanceof String && StringUtils.isNotBlank((String)value);
    }

    private static boolean enabled(MatchRule rule) {
        return rule != null && !Boolean.TRUE.equals(rule.getConfigDisable()) && rule.getConfig() != null;
    }

    private static boolean disabledForService(MatchRule rule) {
        return rule != null && Boolean.TRUE.equals(rule.getConfigDisable()) && CollectionUtils.isNotEmpty(rule.getService());
    }

    private static MatchRule binding(KubernetesClientService kube, String plugin, String ingress, String service)
        throws ApiException {
        V1alpha1WasmPlugin resource = kube.readWasmPlugin(plugin);
        if (resource == null || resource.getSpec() == null) {
            return null;
        }
        MatchRule result = null;
        for (MatchRule rule : CollectionUtils.emptyIfNull(resource.getSpec().getMatchRules())) {
            if (rule.getIngress() == null || !rule.getIngress().contains(ingress)) {
                continue;
            }
            if (CollectionUtils.isNotEmpty(rule.getDomain()) || (CollectionUtils.isNotEmpty(rule.getService())
                && (service == null || !rule.getService().equals(Collections.singletonList(service))))) {
                continue;
            }
            if (result != null) {
                throw new ValidationException("Ambiguous " + plugin + " binding for " + ingress);
            }
            result = rule;
        }
        return result;
    }
}
