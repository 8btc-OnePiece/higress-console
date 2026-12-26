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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.Signature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.alibaba.higress.console.aop.ApiStandardizationAspect;
import com.alibaba.higress.console.model.User;
import com.alibaba.higress.console.service.SessionService;
import com.alibaba.higress.sdk.service.ai.AiRouteService;

class EnterpriseRoutesControllerTest {
    private static final String TOKEN = "enterprise-route-unit-test-credential";
    private static final String PATH = "/v1/ai/enterprise-routes";
    private final AiRouteService service = mock(AiRouteService.class);
    private final EnterpriseRoutesController controller = new EnterpriseRoutesController(service);
    private final SessionService sessions = mock(SessionService.class);
    private final ApiStandardizationAspect aspect = new ApiStandardizationAspect();

    @AfterEach
    void releaseRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    private int invoke(Object target, String configured, String auth, boolean admin) throws Throwable {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        if (auth != null) {
            request.addHeader("Authorization", auth);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request, new MockHttpServletResponse()));
        aspect.setSessionService(sessions);
        ReflectionTestUtils.setField(aspect, "enterpriseRouteToken", configured);
        when(sessions.validateSession(request)).thenReturn(admin ? mock(User.class) : null);
        ProceedingJoinPoint point = mock(ProceedingJoinPoint.class);
        Signature signature = mock(Signature.class);
        when(signature.toShortString()).thenReturn("test.create()");
        when(point.getSignature()).thenReturn(signature);
        when(point.getTarget()).thenReturn(target);
        when(point.proceed()).thenReturn(ResponseEntity.noContent().build());
        ResponseEntity<?> result = (ResponseEntity<?>)aspect.intercept(point);
        verify(point, times(result.getStatusCodeValue() == 204 ? 1 : 0)).proceed();
        return result.getStatusCodeValue();
    }

    @Test
    void separatesServiceAndInteractiveAccess() throws Throwable {
        assertEquals(204, invoke(controller, TOKEN, "Bearer " + TOKEN, false));
        assertEquals(401, invoke(controller, TOKEN, "Bearer wrong", true));
        assertEquals(401, invoke(controller, TOKEN, null, true));
        assertEquals(401, invoke(controller, "", "Bearer ", false));
        assertEquals(401, invoke(controller, "short", "Bearer short", false));
        assertEquals(401, invoke(new Object(), TOKEN, "Bearer " + TOKEN, false));
        assertEquals(204, invoke(new Object(), TOKEN, null, true));
    }

    @Test
    void passesTheVersionAndTheEntireSplitToTheService() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(
            "{\"model\":\"glm-5.3-flash\",\"ingressVersion\":\"11\",\"upstreams\":["
                + "{\"provider\":\"matpool\",\"weight\":100,\"modelMapping\":{\"*\":\"GLM-5.3-Flash\"}},"
                + "{\"provider\":\"other\",\"weight\":0}]}"))
            .andExpect(status().isNoContent());
        verify(service).ensureEnterprise(eq("glm-5.3-flash"), argThat(upstreams -> upstreams.size() == 2
            && "GLM-5.3-Flash".equals(upstreams.get(0).getModelMapping().get("*"))
            && upstreams.get(1).getWeight() == 0), eq("11"));
        mvc.perform(delete(PATH + "/glm-5.3-flash")).andExpect(status().isBadRequest());
        mvc.perform(delete(PATH + "/glm-5.3-flash").param("version", "22")).andExpect(status().isNoContent());
        verify(service).deleteEnterprise("glm-5.3-flash", "22");
    }
}
