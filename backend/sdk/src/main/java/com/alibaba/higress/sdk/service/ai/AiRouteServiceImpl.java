/*
 * Copyright (c) 2022-2024 Alibaba Group Holding Ltd.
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

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.velocity.Template;
import org.apache.velocity.VelocityContext;
import org.apache.velocity.app.VelocityEngine;
import org.apache.velocity.runtime.RuntimeConstants;
import org.apache.velocity.runtime.resource.loader.ClasspathResourceLoader;

import com.alibaba.higress.sdk.constant.CommonKey;
import com.alibaba.higress.sdk.constant.HigressConstants;
import com.alibaba.higress.sdk.constant.KubernetesConstants;
import com.alibaba.higress.sdk.constant.plugin.BuiltInPluginName;
import com.alibaba.higress.sdk.constant.plugin.config.AiStatisticsConfig;
import com.alibaba.higress.sdk.constant.plugin.config.ModelMapperConfig;
import com.alibaba.higress.sdk.constant.plugin.config.ModelRouterConfig;
import com.alibaba.higress.sdk.exception.BusinessException;
import com.alibaba.higress.sdk.exception.ResourceConflictException;
import com.alibaba.higress.sdk.exception.ValidationException;
import com.alibaba.higress.sdk.http.HttpStatus;
import com.alibaba.higress.sdk.model.CommonPageQuery;
import com.alibaba.higress.sdk.model.PaginatedResult;
import com.alibaba.higress.sdk.model.Route;
import com.alibaba.higress.sdk.model.WasmPluginInstance;
import com.alibaba.higress.sdk.model.WasmPluginInstanceScope;
import com.alibaba.higress.sdk.model.ai.AiModelPredicate;
import com.alibaba.higress.sdk.model.ai.AiRoute;
import com.alibaba.higress.sdk.model.ai.AiRoute.EnterpriseAuthStatus;
import com.alibaba.higress.sdk.model.ai.AiRouteFallbackConfig;
import com.alibaba.higress.sdk.model.ai.AiRouteFallbackStrategy;
import com.alibaba.higress.sdk.model.ai.AiUpstream;
import com.alibaba.higress.sdk.model.route.KeyedRoutePredicate;
import com.alibaba.higress.sdk.model.route.ProxyNextUpstreamConfig;
import com.alibaba.higress.sdk.model.route.RewriteConfig;
import com.alibaba.higress.sdk.model.route.RoutePredicate;
import com.alibaba.higress.sdk.model.route.RoutePredicateTypeEnum;
import com.alibaba.higress.sdk.model.route.UpstreamService;
import com.alibaba.higress.sdk.service.RouteService;
import com.alibaba.higress.sdk.service.WasmPluginInstanceService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesClientService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesModelConverter;
import com.alibaba.higress.sdk.service.kubernetes.crd.istio.V1alpha3EnvoyFilter;
import com.alibaba.higress.sdk.service.kubernetes.crd.wasm.V1alpha1WasmPlugin;
import com.alibaba.higress.sdk.util.EnvUtil;
import com.alibaba.higress.sdk.util.MapUtil;
import com.alibaba.higress.sdk.util.StringUtil;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;

import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.models.V1ConfigMap;
import io.kubernetes.client.openapi.models.V1Ingress;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class AiRouteServiceImpl implements AiRouteService {

    private static final String ENTERPRISE_LABEL = "wujie.ai/enterprise-model-route";
    private static final String ENTERPRISE_PREFIX = "enterprise-jwt-";
    private static final Set<String> MATPOOL_PLUGINS = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList(EnterpriseMatpoolBindings.PROXY, EnterpriseMatpoolBindings.REPORT)));

    private static final String AI_ROUTE_AUTO_ENABLE_AI_STATS_ENV_KEY = "AI_ROUTE_AUTO_ENABLE_AI_STATS";
    private static final String AI_ROUTE_AUTO_ENABLE_MODEL_ROUTER_ENV_KEY = "AI_ROUTE_AUTO_ENABLE_MODEL_ROUTER";

    private static final String ROUTE_FALLBACK_ENVOY_FILTER_CONFIG_PATH = "/templates/envoyfilter-route-fallback.yaml";

    private static final ProxyNextUpstreamConfig DEFAULT_PROXY_NEXT_UPSTREAM_CONFIG =
        new ProxyNextUpstreamConfig(true, 3, 120, new String[] {"error", "timeout", "non_idempotent"});

    private static final Map<String, String> AI_ROUTE_LABEL_SELECTORS = MapUtil
        .of(KubernetesConstants.Label.CONFIG_MAP_TYPE_KEY, KubernetesConstants.Label.CONFIG_MAP_TYPE_VALUE_AI_ROUTE);

    private static final RoutePredicate DEFAULT_PATH_PREDICATE =
        new RoutePredicate(RoutePredicateTypeEnum.PRE.name(), "/", true);

    private final KubernetesModelConverter kubernetesModelConverter;

    private final KubernetesClientService kubernetesClientService;

    private final RouteService routeService;

    private final LlmProviderService llmProviderService;

    private final WasmPluginInstanceService wasmPluginInstanceService;

    private final VelocityEngine velocityEngine;

    private final Template routeFallbackEnvoyFilterConfigTemplate;

    public AiRouteServiceImpl(KubernetesModelConverter kubernetesModelConverter,
        KubernetesClientService kubernetesClientService, RouteService routeService,
        LlmProviderService llmProviderService, WasmPluginInstanceService wasmPluginInstanceService) {
        this.kubernetesModelConverter = kubernetesModelConverter;
        this.kubernetesClientService = kubernetesClientService;
        this.routeService = routeService;
        this.llmProviderService = llmProviderService;
        this.wasmPluginInstanceService = wasmPluginInstanceService;
        this.velocityEngine = new VelocityEngine();
        velocityEngine.setProperty(RuntimeConstants.RESOURCE_LOADER, "classpath");
        velocityEngine.setProperty("classpath.resource.loader.class", ClasspathResourceLoader.class.getName());
        velocityEngine.init();

        try {
            this.routeFallbackEnvoyFilterConfigTemplate =
                velocityEngine.getTemplate(ROUTE_FALLBACK_ENVOY_FILTER_CONFIG_PATH, StandardCharsets.UTF_8.name());
            String routeFallbackEnvoyFilterConfig =
                getRouteFallbackEnvoyFilterConfig(new ArrayList<>(HigressConstants.VALID_FALLBACK_RESPONSE_CODES));
            V1alpha3EnvoyFilter filter =
                kubernetesClientService.loadFromYaml(routeFallbackEnvoyFilterConfig, V1alpha3EnvoyFilter.class);
            assert filter != null;
        } catch (Exception e) {
            throw new IllegalStateException("Error occurs when loading route fallback envoy filter  from resource.", e);
        }
    }

    private static String enterpriseName(String model) {
        if (model == null || !model.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,100}")) {
            throw new ValidationException("Invalid enterprise model name");
        }
        return ENTERPRISE_PREFIX + model.toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private static boolean managed(AiRoute route) {
        return route != null && enterpriseCandidate(route.getName()) && route.getCustomLabels() != null
            && "true".equals(route.getCustomLabels().get(ENTERPRISE_LABEL));
    }

    private static boolean enterpriseCandidate(String name) {
        return name != null && name.startsWith(ENTERPRISE_PREFIX);
    }

    private static AiModelPredicate exactModel(String model) {
        AiModelPredicate predicate = new AiModelPredicate();
        predicate.setMatchType(RoutePredicateTypeEnum.EQUAL.name());
        predicate.setMatchValue(model);
        return predicate;
    }

    private static void setEnterpriseFields(AiRoute route, String model) {
        if (CollectionUtils.isNotEmpty(route.getHeaderPredicates()) || CollectionUtils.isNotEmpty(route.getUrlParamPredicates())
            || CollectionUtils.isNotEmpty(route.getDomains()) || MapUtils.isNotEmpty(route.getCustomConfigs())) {
            throw new ValidationException("Enterprise route matching and annotations are managed by the catalog");
        }
        if (route.getFallbackConfig() != null && Boolean.TRUE.equals(route.getFallbackConfig().getEnabled())) {
            throw new ValidationException("Enterprise routes do not support a separate fallback route");
        }
        if (CollectionUtils.isEmpty(route.getUpstreams()) || route.getUpstreams().stream().anyMatch(upstream -> upstream == null
            || upstream.getWeight() == null || upstream.getWeight() < 0 || upstream.getWeight() > 100)) {
            throw new ValidationException("Invalid enterprise upstream weights");
        }
        Map<String, String> labels = new HashMap<>();
        if (route.getCustomLabels() != null) {
            labels.putAll(route.getCustomLabels());
        }
        labels.put(ENTERPRISE_LABEL, "true");
        route.setCustomLabels(labels);
        route.setPathPredicate(new RoutePredicate("PRE", "/v1-ent", false));
        route.setModelPredicates(Arrays.asList(exactModel(model), exactModel(model.toUpperCase(Locale.ROOT))));
        route.validate();
    }

    private static String enterpriseModel(AiRoute route) {
        if (!managed(route) || route.getPathPredicate() == null || !"PRE".equals(route.getPathPredicate().getMatchType())
            || !"/v1-ent".equals(route.getPathPredicate().getMatchValue()) || CollectionUtils.isEmpty(route.getModelPredicates())) {
            throw new ResourceConflictException();
        }
        String model = route.getModelPredicates().get(0).getMatchValue();
        if (!enterpriseName(model).equals(route.getName()) || route.getModelPredicates().size() != 2
            || !"EQUAL".equals(route.getModelPredicates().get(0).getMatchType())
            || !model.equals(route.getModelPredicates().get(0).getMatchValue())
            || !"EQUAL".equals(route.getModelPredicates().get(1).getMatchType())
            || !model.toUpperCase(Locale.ROOT).equals(route.getModelPredicates().get(1).getMatchValue())) {
            throw new ResourceConflictException();
        }
        return model;
    }

    private V1Ingress readEnterpriseIngress(String name) {
        try {
            return kubernetesClientService.readIngress(buildRouteResourceName(name));
        } catch (ApiException e) {
            throw new BusinessException("Cannot read the enterprise Ingress", e);
        }
    }

    private Route checkedIngress(V1Ingress ingress, AiRoute route) {
        String model = enterpriseModel(route);
        V1ObjectMeta metadata = ingress.getMetadata();
        Map<String, String> annotations = metadata == null ? null : metadata.getAnnotations();
        if (metadata == null || StringUtils.isBlank(metadata.getResourceVersion())
            || !buildRouteResourceName(route.getName()).equals(metadata.getName()) || metadata.getLabels() == null
            || !"true".equals(metadata.getLabels().get(ENTERPRISE_LABEL)) || ingress.getSpec() == null
            || CollectionUtils.size(ingress.getSpec().getRules()) != 1 || ingress.getSpec().getRules().get(0).getHttp() == null
            || CollectionUtils.size(ingress.getSpec().getRules().get(0).getHttp().getPaths()) != 1
            || annotations == null || !"/v1".equals(annotations.get("higress.io/rewrite-target"))) {
            throw new ResourceConflictException();
        }
        String exact = annotations.get("higress.io/exact-match-header-x-higress-llm-model");
        String regex = annotations.get("higress.io/regex-match-header-x-higress-llm-model");
        Route current = kubernetesModelConverter.ingress2Route(ingress);
        if (current == null || current.getPath() == null || !"PRE".equals(current.getPath().getMatchType())
            || !"/v1-ent".equals(current.getPath().getMatchValue()) || CollectionUtils.size(current.getHeaders()) != 1
            || !(exact == null && (buildModelRoutingHeaderRegex(route.getModelPredicates()) + "$").equals(regex)
                || regex == null && model.equals(exact))) {
            throw new ResourceConflictException();
        }
        return current;
    }

    @Override
    public AiRoute ensureEnterprise(String model, List<AiUpstream> upstreams, String ingressVersion) {
        AiRoute route = new AiRoute();
        route.setName(enterpriseName(model));
        route.setUpstreams(upstreams);
        return createEnterprise(model, route, ingressVersion);
    }

    private AiRoute createEnterprise(String model, AiRoute route, String ingressVersion) {
        String name = route.getName();
        return withEnterpriseLock(name, () -> {
            if (readRoute(name) != null) {
                throw new ResourceConflictException();
            }
            setEnterpriseFields(route, model);
            V1Ingress existing = readEnterpriseIngress(name);
            if (existing == null && ingressVersion != null || existing != null && (StringUtils.isBlank(ingressVersion)
                || existing.getMetadata() == null || !ingressVersion.equals(existing.getMetadata().getResourceVersion()))) {
                throw new ResourceConflictException();
            }
            Route previous = existing == null ? null : checkedIngress(existing, route);
            route.setEnterpriseTls(existing == null ? null : existing.getSpec().getTls());
            route.setProxyNextUpstream(previous == null || previous.getProxyNextUpstream() == null
                ? new ProxyNextUpstreamConfig(false, null, null, null) : previous.getProxyNextUpstream());
            fillDefaultValues(route);
            String ingressName = buildRouteResourceName(name);
            List<UpstreamService> services = servicesFor(route);
            if (previous != null) {
                EnterpriseRouteGuard.verifyMappings(kubernetesClientService, ingressName, services, route);
            }
            boolean enabled = !Boolean.FALSE.equals(route.getEnabled());
            Route published = null;
            if (enabled) {
                published = publishEnterprise(route, services, previous, previous == null);
            } else {
                stopEnterprise(ingressName, previous);
                EnterpriseMatpoolBindings.remove(kubernetesClientService, ingressName);
            }
            V1ConfigMap configMap = kubernetesModelConverter.aiRoute2ConfigMap(route);
            try {
                return configMap2AiRoute(kubernetesClientService.createConfigMap(configMap));
            } catch (ApiException e) {
                if (previous == null && published != null && e.getCode() >= 400 && e.getCode() < 500
                    && e.getCode() != HttpStatus.CONFLICT) {
                    rollbackEnterpriseRoute(ingressName, published);
                }
                if (e.getCode() == HttpStatus.CONFLICT) {
                    throw new ResourceConflictException();
                }
                throw new BusinessException("Error occurs when adding an enterprise AI route.", e);
            }
        });
    }

    @Override
    public void deleteEnterprise(String model, String version) {
        String name = enterpriseName(model);
        withEnterpriseLock(name, () -> {
            AiRoute current = readRoute(name);
            if (current == null || StringUtils.isBlank(version) || !version.equals(current.getVersion())
                || !model.equals(enterpriseModel(current))) {
                throw new ResourceConflictException();
            }
            deleteEnterpriseLocked(current);
            return null;
        });
    }

    private void deleteEnterpriseLocked(AiRoute current) {
        enterpriseModel(current);
        if (StringUtils.isBlank(current.getVersion())) {
            throw new ResourceConflictException();
        }
        String name = current.getName();
        String ingressName = buildRouteResourceName(name);
        V1Ingress ingress = readEnterpriseIngress(name);
        stopEnterprise(ingressName, ingress == null ? null : checkedIngress(ingress, current));
        cleanupEnterprise(ingressName);
        try {
            kubernetesClientService.deleteConfigMap(kubernetesModelConverter.aiRouteName2ConfigMapName(name),
                current.getVersion());
        } catch (ApiException e) {
            if (e.getCode() == HttpStatus.CONFLICT) {
                throw new ResourceConflictException();
            }
            throw new BusinessException("Unable to delete enterprise AI route", e);
        }
    }

    private void stopEnterprise(String ingressName, Route live) {
        if (live != null) {
            if (StringUtils.isBlank(live.getVersion())) {
                throw new ResourceConflictException();
            }
            try {
                kubernetesClientService.deleteIngress(ingressName, live.getVersion());
            } catch (ApiException e) {
                if (e.getCode() == HttpStatus.CONFLICT) {
                    throw new ResourceConflictException();
                }
                throw new BusinessException("Unable to remove enterprise forwarding", e);
            }
        }
        requireIngressRemoved(kubernetesClientService, ingressName);
    }

    private void cleanupEnterprise(String ingressName) {
        EnterpriseMatpoolBindings.remove(kubernetesClientService, ingressName);
        wasmPluginInstanceService.deleteAll(Collections.singletonMap(WasmPluginInstanceScope.ROUTE, ingressName),
            MATPOOL_PLUGINS);
    }

    private Route publishEnterprise(AiRoute route, List<UpstreamService> services, Route previous, boolean writeMapping) {
        String ingressName = buildRouteResourceName(route.getName());
        EnterpriseRouteGuard.prepare(kubernetesClientService, ingressName, services, route);
        if (writeMapping) {
            writeModelRouterResources(route.getModelPredicates());
            writeModelMappingResources(ingressName, route.getUpstreams(), true);
            writeAiStatisticsResources(ingressName);
        }
        EnterpriseRouteGuard.check(kubernetesClientService, ingressName, services, route);
        Route forwarding = buildRoute(ingressName, route);
        forwarding.setEnterpriseTls(route.getEnterpriseTls());
        forwarding.setServices(services.stream().filter(service -> service.getWeight() > 0)
            .collect(Collectors.toList()));
        Route published;
        if (previous == null) {
            published = routeService.add(forwarding);
        } else {
            forwarding.setVersion(previous.getVersion());
            published = routeService.update(forwarding);
        }
        if (route.getUpstreams().stream().noneMatch(upstream -> "matpool".equals(upstream.getProvider())
            && upstream.getWeight() > 0)) {
            EnterpriseMatpoolBindings.remove(kubernetesClientService, ingressName);
        }
        return published;
    }

    private List<UpstreamService> servicesFor(AiRoute route) {
        List<UpstreamService> services = new ArrayList<>();
        for (AiUpstream upstream : route.getUpstreams()) {
            UpstreamService service = llmProviderService.buildUpstreamService(upstream.getProvider());
            service.setVersion(null);
            service.setWeight(upstream.getWeight());
            services.add(service);
        }
        return services;
    }

    private void rollbackEnterpriseRoute(String ingressName, Route published) {
        try {
            stopEnterprise(ingressName, published);
            cleanupEnterprise(ingressName);
        } catch (RuntimeException e) {
            log.error("Enterprise route rollback incomplete for {}; retry or inspect route state", ingressName);
        }
    }

    static void requireIngressRemoved(KubernetesClientService kubernetesClientService, String ingressName) {
        try {
            if (kubernetesClientService.readIngress(ingressName) != null) {
                throw new BusinessException("Enterprise forwarding removal is still pending. Retry the operation.");
            }
        } catch (ApiException e) {
            throw new BusinessException("Unable to verify enterprise forwarding removal.", e);
        }
    }

    private <T> T withEnterpriseLock(String name, Supplier<T> operation) {
        String lockName = "ai-route-write-" + UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
        V1ConfigMap lock = new V1ConfigMap().metadata(new V1ObjectMeta().name(lockName))
            .putDataItem("route", name);
        try {
            kubernetesClientService.createConfigMap(lock);
        } catch (ApiException e) {
            if (e.getCode() == HttpStatus.CONFLICT) {
                throw new ResourceConflictException("AI route is being modified. Refresh and retry.");
            }
            throw new BusinessException("Unable to acquire enterprise AI route lock.", e);
        }
        try {
            return operation.get();
        } finally {
            try {
                kubernetesClientService.deleteConfigMap(lockName);
            } catch (ApiException e) {
                log.error("Unable to release AI route lock {}. Operator recovery required.", lockName, e);
            }
        }
    }

    @Override
    public AiRoute add(AiRoute route) {
        if (managed(route)) {
            return createEnterprise(enterpriseModel(route), route, null);
        }
        return withRouteLock(route.getName(), () -> {
            if (readRoute(route.getName()) != null || enterpriseCandidate(route.getName())
                && isManagedIngress(readEnterpriseIngress(route.getName()))) {
                throw new ResourceConflictException();
            }
            return addLocked(route);
        });
    }

    private AiRoute addLocked(AiRoute route) {
        fillDefaultValues(route);

        reconcileRouteResources(route);

        V1ConfigMap configMap = kubernetesModelConverter.aiRoute2ConfigMap(route);
        V1ConfigMap newConfigMap;
        try {
            newConfigMap = kubernetesClientService.createConfigMap(configMap);
        } catch (ApiException e) {
            if (e.getCode() == HttpStatus.CONFLICT) {
                throw new ResourceConflictException();
            }
            throw new BusinessException("Error occurs when adding a new AI route.", e);
        }

        return configMap2AiRoute(newConfigMap);
    }

    @Override
    public PaginatedResult<AiRoute> list(CommonPageQuery query) {
        List<V1ConfigMap> configMaps;
        try {
            configMaps = kubernetesClientService.listConfigMap(AI_ROUTE_LABEL_SELECTORS);
        } catch (ApiException e) {
            throw new BusinessException("Error occurs when listing ConfigMap.", e);
        }
        PaginatedResult<AiRoute> page = PaginatedResult.createFromFullList(configMaps, query, this::configMap2AiRoute);
        fillEnterpriseAuth(page.getData());
        return page;
    }

    @Override
    public AiRoute query(String routeName) {
        AiRoute route = readRoute(routeName);
        if (route != null) {
            fillEnterpriseAuth(Collections.singletonList(route));
        }
        return route;
    }

    private void fillEnterpriseAuth(List<AiRoute> routes) {
        List<AiRoute> enterprise = routes.stream().filter(route -> managed(route) || isEnterprisePath(route))
            .collect(Collectors.toList());
        if (enterprise.isEmpty()) {
            return;
        }
        V1alpha1WasmPlugin plugin;
        try {
            plugin = kubernetesClientService.readWasmPlugin(EnterpriseRouteGuard.EXT_AUTH);
        } catch (ApiException | RuntimeException e) {
            log.warn("Unable to read enterprise ext-auth bindings ({})", e.getClass().getSimpleName());
            enterprise.forEach(route -> route.setEnterpriseAuthStatus(EnterpriseAuthStatus.UNKNOWN));
            return;
        }
        for (AiRoute route : enterprise) {
            route.setEnterpriseAuthStatus(isEnterprisePath(route)
                ? EnterpriseRouteGuard.authStatus(plugin, buildRouteResourceName(route.getName()))
                : EnterpriseAuthStatus.INVALID);
        }
    }

    private static boolean isEnterprisePath(AiRoute route) {
        RoutePredicate path = route.getPathPredicate();
        return path != null && "PRE".equals(path.getMatchType()) && ("/v1-ent".equals(path.getMatchValue())
            || StringUtils.startsWith(path.getMatchValue(), "/v1-ent/"));
    }

    private AiRoute readRoute(String routeName) {
        V1ConfigMap configMap;
        String configMapName = kubernetesModelConverter.aiRouteName2ConfigMapName(routeName);
        try {
            configMap = kubernetesClientService.readConfigMap(configMapName);
        } catch (ApiException e) {
            throw new BusinessException("Error occurs when reading the ConfigMap with name: " + configMapName, e);
        }
        return Optional.ofNullable(configMap).map(this::configMap2AiRoute).orElse(null);
    }

    @Override
    public void delete(String routeName) {
        withRouteLock(routeName, () -> {
            if (enterpriseCandidate(routeName)) {
                AiRoute current = readRoute(routeName);
                if (managed(current)) {
                    deleteEnterpriseLocked(current);
                    return null;
                }
                if (isManagedIngress(readEnterpriseIngress(routeName))) {
                    throw new ResourceConflictException();
                }
            }
            deleteLocked(routeName);
            return null;
        });
    }

    private void deleteLocked(String routeName) {
        deleteAiRouteResources(routeName);

        String configMapName = kubernetesModelConverter.aiRouteName2ConfigMapName(routeName);
        try {
            kubernetesClientService.deleteConfigMap(configMapName);
        } catch (ApiException e) {
            throw new BusinessException("Error occurs when deleting the ConfigMap with name: " + configMapName, e);
        }
    }

    private static boolean isManagedIngress(V1Ingress ingress) {
        return ingress != null && ingress.getMetadata() != null
            && "true".equals(MapUtils.getString(ingress.getMetadata().getLabels(), ENTERPRISE_LABEL));
    }

    @Override
    public AiRoute update(AiRoute route) {
        return withRouteLock(route.getName(), () -> {
            AiRoute current = requireVersion(route.getName(), route.getVersion());
            // Old clients do not send enabled. Editing a disabled route must not reactivate it.
            if (route.getEnabled() == null) {
                route.setEnabled(current.getEnabled());
            }
            return updateLocked(route, current);
        });
    }

    @Override
    public AiRoute setEnabled(String routeName, String version, boolean enabled) {
        return withRouteLock(routeName, () -> {
            AiRoute current = requireVersion(routeName, version);
            AiRoute route = readRoute(routeName);
            route.setEnabled(enabled);
            return updateLocked(route, current);
        });
    }

    private AiRoute requireVersion(String name, String version) {
        AiRoute current = readRoute(name);
        if (current == null || StringUtils.isBlank(version) || !version.equals(current.getVersion())) {
            throw new ResourceConflictException("AI route changed or no longer exists. Refresh and retry.");
        }
        return current;
    }

    private AiRoute updateEnterprise(AiRoute route, AiRoute current) {
        if (StringUtils.isBlank(route.getVersion()) || !route.getVersion().equals(current.getVersion())) {
            throw new ResourceConflictException();
        }
        setEnterpriseFields(route, enterpriseModel(current));
        if (route.getUpstreams().size() != current.getUpstreams().size() || route.getUpstreams().stream().anyMatch(
            upstream -> current.getUpstreams().stream().noneMatch(existing ->
                upstream.getProvider().equals(existing.getProvider())
                    && Objects.equals(upstream.getModelMapping(), existing.getModelMapping())))) {
            throw new ValidationException("Enterprise route edits may change weights and enabled state, not providers or mappings");
        }
        if (route.getEnabled() == null) {
            route.setEnabled(current.getEnabled());
        }
        route.setProxyNextUpstream(current.getProxyNextUpstream());
        fillDefaultValues(route);
        String ingressName = buildRouteResourceName(route.getName());
        V1Ingress ingress = readEnterpriseIngress(route.getName());
        Route live = ingress == null ? null : checkedIngress(ingress, current);
        // The live resource wins after certificate rotation. A stopped route has only its stored definition.
        route.setEnterpriseTls(ingress == null ? current.getEnterpriseTls() : ingress.getSpec().getTls());
        if (Boolean.FALSE.equals(route.getEnabled())) {
            stopEnterprise(ingressName, live);
            EnterpriseMatpoolBindings.remove(kubernetesClientService, ingressName);
        } else {
            List<UpstreamService> services = servicesFor(route);
            if (live != null) {
                EnterpriseRouteGuard.verifyMappings(kubernetesClientService, ingressName, services, route);
            }
            publishEnterprise(route, services, live, live == null);
        }
        return replaceRouteConfig(route);
    }

    private AiRoute replaceRouteConfig(AiRoute route) {
        V1ConfigMap configMap = kubernetesModelConverter.aiRoute2ConfigMap(route);
        V1ConfigMap updatedConfigMap;
        try {
            updatedConfigMap = kubernetesClientService.replaceConfigMap(configMap);
        } catch (ApiException e) {
            if (e.getCode() == HttpStatus.CONFLICT) {
                throw new ResourceConflictException();
            }
            throw new BusinessException(
                "Error occurs when replacing the ConfigMap generated by AI route: " + route.getName(), e);
        }

        return configMap2AiRoute(updatedConfigMap);
    }

    private AiRoute updateLocked(AiRoute route, AiRoute current) {
        if (managed(current)) {
            try {
                return updateEnterprise(route, current);
            } catch (RuntimeException e) {
                restoreDisabledOnFailure(current, e);
                throw e;
            }
        }
        if (managed(route) || enterpriseCandidate(route.getName()) && isManagedIngress(readEnterpriseIngress(route.getName()))) {
            throw new ResourceConflictException();
        }
        fillDefaultValues(route);
        try {
            reconcileRouteResources(route);
            V1ConfigMap configMap = kubernetesModelConverter.aiRoute2ConfigMap(route);
            return configMap2AiRoute(kubernetesClientService.replaceConfigMap(configMap));
        } catch (ApiException e) {
            restoreDisabledOnFailure(current, e);
            if (e.getCode() == HttpStatus.CONFLICT) {
                throw new ResourceConflictException();
            }
            throw new BusinessException(
                "Error occurs when replacing the ConfigMap generated by AI route: " + route.getName(), e);
        } catch (RuntimeException e) {
            restoreDisabledOnFailure(current, e);
            throw e;
        }
    }

    private void restoreDisabledOnFailure(AiRoute previous, Exception failure) {
        if (Boolean.FALSE.equals(previous.getEnabled())) {
            try {
                suspendForwarding(previous.getName());
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }

    /** Cross-instance exclusion. No expiry: a paused writer must never resume after losing its lock. */
    private <T> T withRouteLock(String routeName, Supplier<T> operation) {
        String lockName = "ai-route-write-" + UUID.nameUUIDFromBytes(routeName.getBytes(StandardCharsets.UTF_8));
        V1ConfigMap lock = new V1ConfigMap().metadata(new V1ObjectMeta().name(lockName))
            .putDataItem("route", routeName).putDataItem("startedAt", java.time.Instant.now().toString());
        try {
            kubernetesClientService.createConfigMap(lock);
        } catch (ApiException e) {
            if (e.getCode() == HttpStatus.CONFLICT) {
                throw new ResourceConflictException("AI route is being modified. Refresh and retry. "
                    + "If the writer terminated unexpectedly, an operator must recover lock " + lockName);
            }
            throw new BusinessException("Unable to acquire AI route write lock.", e);
        }
        try {
            return operation.get();
        } finally {
            try {
                kubernetesClientService.deleteConfigMap(lockName);
            } catch (ApiException e) {
                log.error("Unable to release AI route lock {}. Operator recovery required.", lockName, e);
            }
        }
    }

    private void reconcileRouteResources(AiRoute route) {
        if (Boolean.FALSE.equals(route.getEnabled())) {
            suspendForwarding(route.getName());
        } else {
            writeAiRouteResources(route);
            writeAiRouteFallbackResources(route);
        }
    }

    /** Do not call RouteService.delete: that also removes plugins and consumer bindings. */
    private void suspendForwarding(String routeName) {
        try {
            kubernetesClientService.deleteIngress(buildRouteResourceName(routeName));
            kubernetesClientService.deleteIngress(buildFallbackRouteResourceName(routeName));
            // Keep the fallback filter as inert configuration: its route no longer exists.
            if (kubernetesClientService.readIngress(buildRouteResourceName(routeName)) != null
                || kubernetesClientService.readIngress(buildFallbackRouteResourceName(routeName)) != null) {
                throw new BusinessException("AI route forwarding removal is still pending. Retry the operation.");
            }
        } catch (ApiException e) {
            throw new BusinessException("Unable to disable AI route forwarding: " + routeName, e);
        }
    }

    private AiRoute configMap2AiRoute(V1ConfigMap configMap) {
        AiRoute route = kubernetesModelConverter.configMap2AiRoute(configMap);
        if (route != null) {
            fillDefaultValues(route);
        }
        return route;
    }

    private void fillDefaultValues(AiRoute route) {
        if (route.getEnabled() == null) {
            route.setEnabled(true);
        }
        if (route.getPathPredicate() == null) {
            route.setPathPredicate(DEFAULT_PATH_PREDICATE);
        }
        fillDefaultWeights(route.getUpstreams());
        AiRouteFallbackConfig fallbackConfig = route.getFallbackConfig();
        if (fallbackConfig != null && Boolean.TRUE.equals(fallbackConfig.getEnabled())) {
            fillDefaultWeights(fallbackConfig.getUpstreams());
            if (StringUtils.isEmpty(fallbackConfig.getFallbackStrategy())) {
                fallbackConfig.setFallbackStrategy(AiRouteFallbackStrategy.RANDOM);
            }
        }
        if (route.getProxyNextUpstream() == null) {
            route.setProxyNextUpstream(DEFAULT_PROXY_NEXT_UPSTREAM_CONFIG);
        }
    }

    private void fillDefaultWeights(List<AiUpstream> upstreams) {
        if (upstreams == null || upstreams.size() != 1) {
            return;
        }
        AiUpstream upstream = upstreams.get(0);
        if (upstream != null) {
            upstream.setWeight(100);
        }
    }

    private void writeAiRouteResources(AiRoute aiRoute) {
        String routeName = buildRouteResourceName(aiRoute.getName());
        Route route = buildRoute(routeName, aiRoute);
        setUpstreams(route, aiRoute.getUpstreams());
        saveRoute(route);
        writeModelRouterResources(aiRoute.getModelPredicates());
        writeModelMappingResources(routeName, aiRoute.getUpstreams(), managed(aiRoute));
        writeAiStatisticsResources(routeName);
    }

    private void writeAiRouteFallbackResources(AiRoute aiRoute) {
        AiRouteFallbackConfig fallbackConfig = aiRoute.getFallbackConfig();
        if (fallbackConfig == null || !Boolean.TRUE.equals(fallbackConfig.getEnabled())
            || CollectionUtils.isEmpty(fallbackConfig.getUpstreams())) {
            deleteFallbackRouteResources(aiRoute.getName());
            return;
        }

        final String originalRouteName = buildRouteResourceName(aiRoute.getName());

        final String fallbackRouteName = buildFallbackRouteResourceName(aiRoute.getName());
        Route route = buildRoute(fallbackRouteName, aiRoute);
        KeyedRoutePredicate fallbackHeaderPredicate = new KeyedRoutePredicate(HigressConstants.FALLBACK_FROM_HEADER);
        fallbackHeaderPredicate.setMatchType(RoutePredicateTypeEnum.EQUAL.name());
        fallbackHeaderPredicate.setMatchValue(originalRouteName);
        fallbackHeaderPredicate.setCaseSensitive(true);
        if (route.getHeaders() == null) {
            route.setHeaders(new ArrayList<>());
        } else {
            route.setHeaders(new ArrayList<>(route.getHeaders()));
        }
        route.getHeaders().add(fallbackHeaderPredicate);
        String fallbackStrategy = fallbackConfig.getFallbackStrategy();
        List<AiUpstream> fallbackUpStreams;
        if (StringUtils.isEmpty(fallbackStrategy) || AiRouteFallbackStrategy.RANDOM.equals(fallbackStrategy)) {
            fallbackUpStreams = fallbackConfig.getUpstreams();
            fallbackUpStreams.forEach(upstream -> upstream.setWeight(1));
        } else if (AiRouteFallbackStrategy.SEQUENCE.equals(fallbackStrategy)) {
            fallbackUpStreams = Lists.newArrayList(fallbackConfig.getUpstreams().get(0));
        } else {
            throw new BusinessException("Unknown fallback strategy: " + fallbackStrategy);
        }
        setUpstreams(route, fallbackUpStreams);
        saveRoute(route);

        String fallbackEnvoyFilterConfig = getRouteFallbackEnvoyFilterConfig(fallbackConfig.getResponseCodes());
        StringBuilder envoyFilterBuilder = new StringBuilder(fallbackEnvoyFilterConfig);
        StringUtil.replace(envoyFilterBuilder, "${name}", originalRouteName);
        StringUtil.replace(envoyFilterBuilder, "${routeName}", originalRouteName);
        StringUtil.replace(envoyFilterBuilder, "${fallbackHeader}", HigressConstants.FALLBACK_FROM_HEADER);
        V1alpha3EnvoyFilter envoyFilter =
            kubernetesClientService.loadFromYaml(envoyFilterBuilder.toString(), V1alpha3EnvoyFilter.class);
        try {
            V1alpha3EnvoyFilter existedFilter =
                kubernetesClientService.readEnvoyFilter(envoyFilter.getMetadata().getName());
            if (existedFilter == null) {
                kubernetesClientService.createEnvoyFilter(envoyFilter);
            } else {
                envoyFilter.getMetadata().setResourceVersion(existedFilter.getMetadata().getResourceVersion());
                kubernetesClientService.replaceEnvoyFilter(envoyFilter);
            }
        } catch (ApiException e) {
            throw new BusinessException(
                "Error occurs when writing the fallback EnvoyFilter for AI route: " + aiRoute.getName(), e);
        }

        writeModelMappingResources(fallbackRouteName, fallbackUpStreams, false);
        writeAiStatisticsResources(fallbackRouteName);
    }

    private void writeModelRouterResources(List<AiModelPredicate> modelPredicates) {
        if (CollectionUtils.isEmpty(modelPredicates)) {
            return;
        }

        if (!EnvUtil.getBooleanEnv(AI_ROUTE_AUTO_ENABLE_MODEL_ROUTER_ENV_KEY, true)) {
            return;
        }

        final String pluginName = BuiltInPluginName.MODEL_ROUTER;
        WasmPluginInstance instance =
            wasmPluginInstanceService.query(WasmPluginInstanceScope.GLOBAL, null, pluginName, true);
        if (instance == null) {
            instance = wasmPluginInstanceService.createEmptyInstance(pluginName);
            instance.setInternal(true);
            instance.setGlobalTarget();
        }
        instance.setEnabled(true);

        Map<String, Object> configurations = instance.getConfigurations();
        if (MapUtils.isEmpty(configurations)) {
            // Just in case it is a readonly empty map.
            configurations = new HashMap<>();
            instance.setConfigurations(configurations);
        }

        configurations.put(ModelRouterConfig.MODEL_TO_HEADER, HigressConstants.MODEL_ROUTING_HEADER);

        wasmPluginInstanceService.addOrUpdate(instance);
    }

    private void writeModelMappingResources(String routeName, List<AiUpstream> upstreams, boolean enterprise) {
        if (CollectionUtils.isEmpty(upstreams)) {
            wasmPluginInstanceService.delete(WasmPluginInstanceScope.ROUTE, routeName, BuiltInPluginName.MODEL_MAPPER,
                true);
            return;
        }

        final String pluginName = BuiltInPluginName.MODEL_MAPPER;
        for (AiUpstream upstream : upstreams) {
            UpstreamService upstreamService = llmProviderService.buildUpstreamService(upstream.getProvider());

            Map<WasmPluginInstanceScope, String> targets = MapUtil.of(WasmPluginInstanceScope.ROUTE, routeName,
                WasmPluginInstanceScope.SERVICE, upstreamService.getName());

            if (MapUtils.isEmpty(upstream.getModelMapping())) {
                wasmPluginInstanceService.delete(targets, pluginName, true);
                continue;
            }

            WasmPluginInstance instance = wasmPluginInstanceService.query(targets, pluginName, true);
            if (instance == null) {
                instance = wasmPluginInstanceService.createEmptyInstance(pluginName);
                instance.setInternal(true);
                instance.setTargets(targets);
            }
            instance.setEnabled(true);

            Map<String, Object> configurations = instance.getConfigurations();
            if (MapUtils.isEmpty(configurations)) {
                // Just in case it is a readonly empty map.
                configurations = new HashMap<>();
                instance.setConfigurations(configurations);
            }

            configureModelMapping(configurations, upstream, enterprise);

            wasmPluginInstanceService.addOrUpdate(instance);
        }
    }

    static void configureModelMapping(Map<String, Object> configurations, AiUpstream upstream, boolean enterprise) {
        configurations.put(ModelMapperConfig.MODEL_MAPPING, new HashMap<>(upstream.getModelMapping()));
        if (enterprise && "matpool".equals(upstream.getProvider())) {
            Object suffixes = configurations.get("enableOnPathSuffix");
            // Upgrade only the exact default written by earlier console versions.
            if (suffixes == null || Arrays.asList("/chat/completions", "/responses").equals(suffixes)) {
                configurations.put("enableOnPathSuffix", Arrays.asList("/chat/completions", "/responses", "/messages"));
            }
        }
    }

    private void writeAiStatisticsResources(String routeName) {
        if (!EnvUtil.getBooleanEnv(AI_ROUTE_AUTO_ENABLE_AI_STATS_ENV_KEY, true)) {
            return;
        }

        WasmPluginInstance existedInstance = wasmPluginInstanceService.query(WasmPluginInstanceScope.ROUTE, routeName,
            BuiltInPluginName.AI_STATISTICS, false);
        if (existedInstance != null) {
            return;
        }

        WasmPluginInstance instance = wasmPluginInstanceService.createEmptyInstance(BuiltInPluginName.AI_STATISTICS);
        instance.setTarget(WasmPluginInstanceScope.ROUTE, routeName);
        instance.setEnabled(true);
        instance.setInternal(false);

        instance.setConfigurations(MapUtil.of(AiStatisticsConfig.USE_DEFAULT_RESPONSE_ATTRIBUTES, true));

        wasmPluginInstanceService.addOrUpdate(instance);
    }

    @VisibleForTesting
    Route buildRoute(String routeName, AiRoute aiRoute) {
        Route route = new Route();
        route.setName(routeName);
        route.setPath(Optional.ofNullable(aiRoute.getPathPredicate()).orElse(DEFAULT_PATH_PREDICATE));
        route.setDomains(aiRoute.getDomains());

        List<KeyedRoutePredicate> headerPredicates = new ArrayList<>();
        if (CollectionUtils.isNotEmpty(aiRoute.getHeaderPredicates())) {
            headerPredicates.addAll(aiRoute.getHeaderPredicates());
        }
        List<AiModelPredicate> modelPredicates = aiRoute.getModelPredicates();
        if (CollectionUtils.isNotEmpty(modelPredicates)) {
            KeyedRoutePredicate headerRoutePredicate = new KeyedRoutePredicate(HigressConstants.MODEL_ROUTING_HEADER);
            if (modelPredicates.size() == 1) {
                AiModelPredicate modelPredicate = modelPredicates.get(0);
                headerRoutePredicate.setMatchType(modelPredicate.getMatchType());
                headerRoutePredicate.setMatchValue(modelPredicate.getMatchValue());
            } else {
                headerRoutePredicate.setMatchType(RoutePredicateTypeEnum.REGULAR.toString());
                String regex = buildModelRoutingHeaderRegex(modelPredicates);
                headerRoutePredicate.setMatchValue(managed(aiRoute) ? regex + "$" : regex);
            }
            headerPredicates.add(headerRoutePredicate);
        }
        route.setHeaders(headerPredicates);
        route.setUrlParams(aiRoute.getUrlParamPredicates());

        route.setAuthConfig(aiRoute.getAuthConfig());

        route.setCors(aiRoute.getCors());
        route.setHeaderControl(aiRoute.getHeaderControl());
        route.setProxyNextUpstream(aiRoute.getProxyNextUpstream());
        route.setCustomConfigs(aiRoute.getCustomConfigs());
        route.setCustomLabels(aiRoute.getCustomLabels());
        if (managed(aiRoute)) {
            route.setRewrite(RewriteConfig.builder().enabled(true).path("/v1").build());
        }

        return route;
    }

    @VisibleForTesting
    String buildModelRoutingHeaderRegex(List<AiModelPredicate> modelPredicates) {
        StringBuilder regexBuilder = new StringBuilder();
        regexBuilder.append("^(");
        for (int i = 0; i < modelPredicates.size(); i++) {
            AiModelPredicate modelPredicate = modelPredicates.get(i);
            if (i > 0) {
                regexBuilder.append("|");
            }
            if (modelPredicate.getMatchType().equals(RoutePredicateTypeEnum.REGULAR.toString())) {
                // Shouldn't happen as we have checked it in the caller.
                throw new IllegalArgumentException(
                    "Regular expression match is not supported for model routing header.");
            }
            regexBuilder.append(escapeForRegexMatch(modelPredicate.getMatchValue()));
            if (RoutePredicateTypeEnum.PRE == RoutePredicateTypeEnum.fromName(modelPredicate.getMatchType())) {
                regexBuilder.append(".*");
            }
        }
        regexBuilder.append(")");
        return regexBuilder.toString();
    }

    @VisibleForTesting
    String escapeForRegexMatch(String value) {
        return value.replaceAll("[\\[\\]{}()^$|*+?.\\\\]", "\\\\$0");
    }

    private String getRouteFallbackEnvoyFilterConfig(List<String> responseCodes) {
        VelocityContext context = new VelocityContext();
        context.put("responseCodes", responseCodes);
        StringWriter writer = new StringWriter();
        routeFallbackEnvoyFilterConfigTemplate.merge(context, writer);
        return writer.toString();
    }

    private void setUpstreams(Route route, List<AiUpstream> upstreams) {
        if (CollectionUtils.isEmpty(upstreams)) {
            route.setServices(Lists.newArrayList());
            return;
        }

        List<UpstreamService> services = new ArrayList<>(upstreams.size());
        for (AiUpstream upstream : upstreams) {
            UpstreamService service = llmProviderService.buildUpstreamService(upstream.getProvider());
            service.setVersion(null);
            service.setWeight(upstream.getWeight());
            services.add(service);
        }
        route.setServices(services);
    }

    private void deleteAiRouteResources(String aiRouteName) {
        String resourceName = buildRouteResourceName(aiRouteName);
        routeService.delete(resourceName);

        try {
            kubernetesClientService.deleteEnvoyFilter(resourceName);
        } catch (ApiException e) {
            if (e.getCode() != HttpStatus.NOT_FOUND) {
                throw new BusinessException("Error occurs when deleting the EnvoyFilter with name: " + resourceName, e);
            }
        }

        deleteFallbackRouteResources(aiRouteName);
    }

    private void deleteFallbackRouteResources(String aiRouteName) {
        final String originalResourceName = buildRouteResourceName(aiRouteName);
        try {
            kubernetesClientService.deleteEnvoyFilter(originalResourceName);
        } catch (ApiException e) {
            if (e.getCode() != HttpStatus.NOT_FOUND) {
                throw new BusinessException(
                    "Error occurs when deleting the fallback EnvoyFilter: " + originalResourceName, e);
            }
        }

        String fallbackResourceName = buildFallbackRouteResourceName(aiRouteName);
        routeService.delete(fallbackResourceName);
    }

    private void saveRoute(Route route) {
        Route existedRoute = routeService.query(route.getName());
        if (existedRoute == null) {
            routeService.add(route);
        } else {
            route.setVersion(existedRoute.getVersion());
            routeService.update(route);
        }
    }

    private static String buildRouteResourceName(String routeName) {
        return CommonKey.AI_ROUTE_PREFIX + routeName + HigressConstants.INTERNAL_RESOURCE_NAME_SUFFIX;
    }

    private static String buildFallbackRouteResourceName(String routeName) {
        return CommonKey.AI_ROUTE_PREFIX + routeName + HigressConstants.FALLBACK_ROUTE_NAME_SUFFIX
            + HigressConstants.INTERNAL_RESOURCE_NAME_SUFFIX;
    }
}
