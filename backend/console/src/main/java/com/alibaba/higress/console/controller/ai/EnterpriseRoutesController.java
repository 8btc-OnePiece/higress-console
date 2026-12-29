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
package com.alibaba.higress.console.controller.ai;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.alibaba.higress.sdk.model.ai.AiUpstream;
import com.alibaba.higress.sdk.service.ai.AiRouteService;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.Data;

/** A service identity may only manage the lifecycle of the enterprise catalog. */
@Hidden
@RestController
@RequestMapping("/v1/ai/enterprise-routes")
public class EnterpriseRoutesController {
    private final AiRouteService routes;

    public EnterpriseRoutesController(AiRouteService routes) {
        this.routes = routes;
    }

    @Data
    public static class Request {
        private String model;
        private List<AiUpstream> upstreams;
        private String ingressVersion;
    }

    @PostMapping
    public ResponseEntity<Void> create(@RequestBody Request request) {
        routes.ensureEnterprise(request.getModel(), request.getUpstreams(), request.getIngressVersion());
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{model}")
    public ResponseEntity<Void> delete(@PathVariable("model") String model, @RequestParam("version") String version) {
        routes.deleteEnterprise(model, version);
        return ResponseEntity.noContent().build();
    }
}
