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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import com.alibaba.higress.sdk.exception.BusinessException;
import com.alibaba.higress.sdk.exception.ResourceConflictException;
import com.alibaba.higress.sdk.exception.ValidationException;
import com.alibaba.higress.sdk.http.HttpStatus;
import com.alibaba.higress.sdk.model.ai.AiRoute;
import com.alibaba.higress.sdk.model.ai.AiRoute.EnterpriseAuthStatus;
import com.alibaba.higress.sdk.model.ai.AiUpstream;
import com.alibaba.higress.sdk.model.route.UpstreamService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesClientService;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.MatchRule;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.V1alpha1WasmPlugin;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.V1alpha1WasmPluginSpec;

import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.models.V1ObjectMeta;

/** Validate the effective enterprise bindings before publishing any forwarding resource. */
final class EnterpriseRouteGuard {
    static final String EXT_AUTH = "ext-auth-1.0.0";

    private static final String MAPPER = "model-mapper.internal";
    private static final String PATHS = "enableOnPathSuffix";
    private static final List<String> LEGACY_PATHS = Arrays.asList("/chat/completions", "/responses");

    private EnterpriseRouteGuard() {}

    static EnterpriseAuthStatus authStatus(V1alpha1WasmPlugin plugin, String ingress) {
        if (plugin != null && (plugin.getSpec() == null
            || CollectionUtils.emptyIfNull(plugin.getSpec().getMatchRules()).stream().anyMatch(Objects::isNull))) {
            return EnterpriseAuthStatus.INVALID;
        }
        MatchRule auth;
        try {
            auth = binding(plugin, EXT_AUTH, ingress, null);
        } catch (ValidationException ambiguous) {
            return EnterpriseAuthStatus.INVALID;
        }
        if (auth == null) {
            return EnterpriseAuthStatus.MISSING;
        }
        return guardsEnterpriseRoute(auth) ? EnterpriseAuthStatus.BOUND : EnterpriseAuthStatus.INVALID;
    }

    private static boolean guardsEnterpriseRoute(MatchRule auth) {
        return enabled(auth) && guardsEnterprisePath(auth.getConfig());
    }

    static void check(KubernetesClientService kube, String ingress, List<UpstreamService> services, AiRoute route) {
        check(kube, ingress, services, route, false);
    }

    static void prepare(KubernetesClientService kube, String ingress, List<UpstreamService> services, AiRoute route) {
        check(kube, ingress, services, route, true);
    }

    private static void check(KubernetesClientService kube, String ingress, List<UpstreamService> services,
        AiRoute route, boolean prepare) {
        try {
            MatchRule auth = binding(kube, EXT_AUTH, ingress, null);
            if (!guardsEnterpriseRoute(auth)) {
                throw new ValidationException("Missing fail-closed enterprise authentication for " + ingress);
            }
            checkBilling(kube, ingress, services, route, prepare);
        } catch (ApiException ex) {
            throw EnterpriseMatpoolBindings.apiFailure(ex);
        }
    }

    static void configureMatpoolPaths(Map<String, Object> config) {
        if (config.get(PATHS) == null || LEGACY_PATHS.equals(config.get(PATHS))) {
            config.put(PATHS, Arrays.asList("/chat/completions", "/responses", "/messages"));
        }
    }

    static void verifyMappings(KubernetesClientService kube, String ingress, List<UpstreamService> services, AiRoute route) {
        verifyMappings(kube, ingress, services, route, false);
    }

    // Only a live edit can propose a write, using the same mapper version that passed validation.
    static V1alpha1WasmPlugin verifyMappings(KubernetesClientService kube, String ingress,
        List<UpstreamService> services, AiRoute route, boolean upgradePaths) {
        try {
            V1alpha1WasmPlugin plugin = kube.readWasmPlugin(MAPPER);
            List<MatchRule> rules = plugin == null || plugin.getSpec() == null ? null : plugin.getSpec().getMatchRules();
            Set<String> seen = new HashSet<>();
            MatchRule matpool = null;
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
                AiUpstream upstream = route.getUpstreams().get(index);
                if (upgradePaths && "matpool".equals(upstream.getProvider()) && upstream.getWeight() > 0
                    && LEGACY_PATHS.equals(rule.getConfig().get(PATHS))) {
                    matpool = rule;
                }
            }
            for (int i = 0; i < services.size(); i++) {
                if (route.getUpstreams().get(i).getModelMapping() != null && !seen.contains(services.get(i).getName())) {
                    throw new ResourceConflictException();
                }
            }
            if (matpool == null) {
                return null;
            }
            if (plugin.getMetadata() == null || !MAPPER.equals(plugin.getMetadata().getName())
                || StringUtils.isBlank(plugin.getMetadata().getResourceVersion())) {
                throw new ResourceConflictException();
            }
            Map<String, Object> updated = new HashMap<>(matpool.getConfig());
            configureMatpoolPaths(updated);
            matpool.setConfig(updated);
            return plugin;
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
        AiRoute route, boolean prepare) throws ApiException {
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
                if (mapping == null || !text(mapping.get("*")) && (CollectionUtils.isEmpty(route.getModelPredicates())
                    || route.getModelPredicates().stream().anyMatch(p -> !text(mapping.get(p.getMatchValue()))))) {
                    throw new ValidationException("Map each enterprise model name to its Matpool model before enabling traffic");
                }
                if (service != null) {
                    throw new ValidationException("Multiple active Matpool destinations");
                }
                service = services.get(i).getName();
                if (!EnterpriseMatpoolBindings.exactService(service)) {
                    throw new ValidationException("Matpool requires an exact upstream service name");
                }
            } else {
                other = true;
            }
        }
        if (service != null) {
            requireExclusiveProxy(kube.readWasmPlugin("ai-proxy.internal"), ingress, service);
        }
        EnterpriseMatpoolBindings bindings = EnterpriseMatpoolBindings.read(kube);
        List<V1alpha1WasmPlugin> changes = prepare && service != null ? bindings.prepare(ingress, service)
            : Collections.emptyList();
        MatchRule proxy = bindings.proxy(ingress, service);
        MatchRule report = bindings.report(ingress, service);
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
        // Disabled match rules can be omitted during translation, exposing a global fallback.
        if (other) {
            throw new ValidationException("Mixed Matpool traffic requires verified general plugin isolation");
        }
        if (!changes.isEmpty()) {
            bindings.write(changes);
            check(kube, ingress, services, route);
        }
    }

    private static void requireExclusiveProxy(V1alpha1WasmPlugin general, String ingress, String service) {
        V1alpha1WasmPluginSpec spec = general == null ? null : general.getSpec();
        if (spec == null) {
            return;
        }
        if (!Boolean.TRUE.equals(spec.getDefaultConfigDisable()) && selectsProvider(spec.getDefaultConfig())) {
            throw new ValidationException("The global AI proxy must not select a provider for Matpool traffic");
        }
        // Disabled ingress rules disappear from the data plane and cannot mask a service-wide rule.
        for (MatchRule rule : CollectionUtils.emptyIfNull(spec.getMatchRules())) {
            if (enabled(rule) && selectsProvider(rule.getConfig())
                && (CollectionUtils.isEmpty(rule.getIngress()) || rule.getIngress().contains(ingress))
                && (CollectionUtils.isEmpty(rule.getService()) || rule.getService().contains(service))) {
                throw new ValidationException("General AI proxy overlaps the dedicated Matpool proxy for " + ingress);
            }
        }
    }

    private static boolean selectsProvider(Map<String, Object> config) {
        return config != null && (text(config.get("activeProviderId")) || config.get("provider") instanceof Map);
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

    private static MatchRule binding(KubernetesClientService kube, String plugin, String ingress, String service)
        throws ApiException {
        return binding(kube.readWasmPlugin(plugin), plugin, ingress, service);
    }

    static MatchRule binding(V1alpha1WasmPlugin resource, String plugin, String ingress, String service) {
        if (resource == null || resource.getSpec() == null) {
            return null;
        }
        MatchRule result = null;
        for (MatchRule rule : CollectionUtils.emptyIfNull(resource.getSpec().getMatchRules())) {
            if (rule.getIngress() == null || !rule.getIngress().contains(ingress)) {
                continue;
            }
            if (CollectionUtils.isNotEmpty(rule.getDomain()) || CollectionUtils.isNotEmpty(rule.getService())
                && (service == null || !rule.getService().contains(service))) {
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

final class EnterpriseMatpoolBindings {
    static final String PROXY = "ope12886-proxy";
    static final String REPORT = "ope12886-report";
    static final String OPT_IN = "wujie.ai/enterprise-matpool-bindings";
    static final String OWNED = "wujie.ai/enterprise-matpool-ingresses";
    static final String OWNED_SERVICE = "wujie.ai/enterprise-matpool-service";
    private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";

    static boolean exactService(String service) {
        return service != null && service.length() <= 253 && service.matches(LABEL + "(?:\\." + LABEL + ")+");
    }

    private final KubernetesClientService kube;
    private final V1alpha1WasmPlugin proxy;
    private final V1alpha1WasmPlugin report;

    static EnterpriseMatpoolBindings read(KubernetesClientService kube) throws ApiException {
        return new EnterpriseMatpoolBindings(kube, kube.readWasmPlugin(PROXY), kube.readWasmPlugin(REPORT));
    }

    private EnterpriseMatpoolBindings(KubernetesClientService kube, V1alpha1WasmPlugin proxy,
        V1alpha1WasmPlugin report) {
        this.kube = kube;
        this.proxy = proxy;
        this.report = report;
    }

    MatchRule proxy(String ingress, String service) {
        if (service != null) {
            requireGateForOwned(ingress);
            if (owns(proxy, ingress) || owns(report, ingress)) {
                requireOwnedService(proxy, ingress, service);
                requireOwnedService(report, ingress, service);
            }
        }
        return EnterpriseRouteGuard.binding(proxy, PROXY, ingress, service);
    }

    MatchRule report(String ingress, String service) {
        return EnterpriseRouteGuard.binding(report, REPORT, ingress, service);
    }

    List<V1alpha1WasmPlugin> prepare(String ingress, String service) {
        requireGateForOwned(ingress);
        if (!optedIn()) {
            return Collections.emptyList();
        }
        boolean legacyProxy = hasLegacyBinding(proxy, ingress, service);
        boolean legacyReport = hasLegacyBinding(report, ingress, service);
        if (legacyProxy || legacyReport) {
            if (!legacyProxy || !legacyReport || owns(proxy, ingress) || owns(report, ingress)) {
                throw new ValidationException("Conflicting legacy and managed Matpool bindings");
            }
            return Collections.emptyList();
        }
        requireTemplate(proxy, PROXY);
        requireTemplate(report, REPORT);
        return plan(ingress, service);
    }

    private static void requireOwnedService(V1alpha1WasmPlugin plugin, String ingress, String service) {
        Set<String> members = members(plugin);
        if (!members.contains(ingress) || !service.equals(annotation(plugin, OWNED_SERVICE))) {
            throw new ResourceConflictException("Managed Matpool binding no longer matches the upstream");
        }
        ownedRule(plugin, members);
    }

    private boolean optedIn() {
        return "true".equals(annotation(proxy, OPT_IN)) && "true".equals(annotation(report, OPT_IN));
    }

    private void requireGateForOwned(String ingress) {
        if (!optedIn() && (owns(proxy, ingress) || owns(report, ingress))) {
            throw new ValidationException("Both Matpool plugins must opt in to manage this ingress");
        }
    }

    static void remove(KubernetesClientService kube, String ingress) {
        try {
            EnterpriseMatpoolBindings bindings = read(kube);
            bindings.requireGateForOwned(ingress);
            if (bindings.optedIn()) {
                bindings.write(bindings.plan(ingress, null));
            }
        } catch (ApiException e) {
            throw apiFailure(e);
        }
    }

    private List<V1alpha1WasmPlugin> plan(String ingress, String service) {
        List<V1alpha1WasmPlugin> changes = new ArrayList<>();
        if (change(proxy, PROXY, ingress, service)) {
            changes.add(proxy);
        }
        if (change(report, REPORT, ingress, service)) {
            changes.add(report);
        }
        return changes;
    }

    void write(List<V1alpha1WasmPlugin> changes) throws ApiException {
        for (V1alpha1WasmPlugin plugin : changes) {
            kube.replaceWasmPluginPreservingMetadata(plugin);
        }
    }

    private static boolean change(V1alpha1WasmPlugin plugin, String name, String ingress, String service) {
        Set<String> members = members(plugin);
        if (service == null && !members.contains(ingress)) {
            return false;
        }
        V1alpha1WasmPluginSpec spec = plugin.getSpec();
        MatchRule owned = ownedRule(plugin, members);
        if (service != null && owned != null && (!Collections.singletonList(service).equals(owned.getService())
            || !spec.getDefaultConfig().equals(owned.getConfig()))) {
            throw new ValidationException("Existing managed Matpool rule differs from the service or template: " + name);
        }
        if (!(service == null ? members.remove(ingress) : members.add(ingress))) {
            return false;
        }
        V1ObjectMeta metadata = plugin.getMetadata();
        if (!name.equals(metadata.getName()) || StringUtils.isBlank(metadata.getResourceVersion())) {
            throw new ResourceConflictException("Missing Matpool plugin identity or resource version: " + name);
        }
        List<MatchRule> rules = new ArrayList<>(CollectionUtils.emptyIfNull(spec.getMatchRules()));
        Map<String, String> annotations = new HashMap<>(metadata.getAnnotations());
        int index = owned == null ? 0 : rules.indexOf(owned);
        if (owned != null) {
            rules.remove(index);
        }
        if (members.isEmpty()) {
            annotations.remove(OWNED);
            annotations.remove(OWNED_SERVICE);
        } else {
            List<String> list = new ArrayList<>(members);
            rules.add(index, new MatchRule(false, owned == null ? spec.getDefaultConfig() : owned.getConfig(),
                null, list, owned == null ? Collections.singletonList(service) : owned.getService()));
            annotations.put(OWNED, String.join(",", members));
            if (owned == null) {
                annotations.put(OWNED_SERVICE, service);
            }
        }
        metadata.setAnnotations(annotations);
        spec.setMatchRules(rules);
        return true;
    }

    private static boolean hasLegacyBinding(V1alpha1WasmPlugin plugin, String ingress, String service) {
        MatchRule owned = ownedRule(plugin, members(plugin));
        for (MatchRule rule : rules(plugin)) {
            if (rule != owned && CollectionUtils.emptyIfNull(rule.getIngress()).contains(ingress)
                && (CollectionUtils.isEmpty(rule.getService()) || rule.getService().contains(service))) {
                return true;
            }
        }
        return false;
    }

    private static MatchRule ownedRule(V1alpha1WasmPlugin plugin, Set<String> members) {
        String service = annotation(plugin, OWNED_SERVICE);
        if (members.isEmpty() && service == null) {
            return null;
        }
        if (members.isEmpty() || !exactService(service)) {
            throw new ResourceConflictException("Invalid managed Matpool service ownership");
        }
        MatchRule owned = null;
        for (MatchRule rule : rules(plugin)) {
            if (CollectionUtils.size(rule.getIngress()) == members.size() && members.containsAll(rule.getIngress())
                && CollectionUtils.isEmpty(rule.getDomain()) && Collections.singletonList(service).equals(rule.getService())
                && members.equals(new TreeSet<>(rule.getIngress()))) {
                if (owned != null) {
                    throw new ResourceConflictException("Ambiguous managed Matpool rule");
                }
                owned = rule;
            }
        }
        if (owned == null || Boolean.TRUE.equals(owned.getConfigDisable()) || owned.getConfig() == null) {
            throw new ResourceConflictException("Managed Matpool rule does not match its ownership annotation");
        }
        return owned;
    }

    private static List<MatchRule> rules(V1alpha1WasmPlugin plugin) {
        return plugin == null || plugin.getSpec() == null || plugin.getSpec().getMatchRules() == null
            ? Collections.emptyList() : plugin.getSpec().getMatchRules();
    }

    private static void requireTemplate(V1alpha1WasmPlugin plugin, String name) {
        V1alpha1WasmPluginSpec spec = plugin.getSpec();
        if (spec == null || !Boolean.TRUE.equals(spec.getDefaultConfigDisable()) || spec.getDefaultConfig() == null
            || spec.getDefaultConfig().isEmpty()) {
            throw new ValidationException("Missing disabled default Matpool template: " + name);
        }
    }

    private static boolean owns(V1alpha1WasmPlugin plugin, String ingress) {
        String value = annotation(plugin, OWNED);
        return value != null && Arrays.asList(value.split(",", -1)).contains(ingress);
    }

    private static Set<String> members(V1alpha1WasmPlugin plugin) {
        Set<String> members = new TreeSet<>();
        String value = annotation(plugin, OWNED);
        if (value != null) {
            for (String ingress : value.split(",", -1)) {
                if (!ingress.matches("ai-route-enterprise-jwt-[a-z0-9][a-z0-9.-]{0,100}\\.internal")
                    || !members.add(ingress)) {
                    throw new ResourceConflictException("Invalid managed Matpool ownership annotation");
                }
            }
        }
        return members;
    }

    private static String annotation(V1alpha1WasmPlugin plugin, String key) {
        V1ObjectMeta metadata = plugin == null ? null : plugin.getMetadata();
        return metadata == null || metadata.getAnnotations() == null ? null : metadata.getAnnotations().get(key);
    }

    static RuntimeException apiFailure(ApiException e) {
        return e.getCode() == HttpStatus.CONFLICT
            ? new ResourceConflictException("Matpool plugins changed concurrently. Retry the operation.")
            : new BusinessException("Unable to reconcile Matpool route bindings. Retry the operation.");
    }
}
