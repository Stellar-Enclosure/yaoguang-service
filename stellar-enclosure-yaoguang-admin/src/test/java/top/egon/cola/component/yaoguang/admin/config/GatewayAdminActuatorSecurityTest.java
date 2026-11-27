package top.egon.cola.component.yaoguang.admin.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.HttpRequestHandler;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3BearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpBearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpEndpointAuthenticationPolicy;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Exercises HTTP authorization and native endpoint selection without contacting external authorities. */
class GatewayAdminActuatorSecurityTest {
    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void nativePolicyMakesOnlyExactOperationalReadsPublic() {
        var policy = new GatewayAdminSecurityConfiguration().gatewayAdminEndpointAuthenticationPolicy();
        assertThat(policy.requirement(new MockHttpServletRequest("GET", "/actuator/prometheus")))
                .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.PUBLIC);
        for (String path : List.of("/actuator/health", "/actuator/health/readiness",
                "/actuator/env", "/actuator/metrics", "/actuator/prometheus/extra")) {
            assertThat(policy.requirement(new MockHttpServletRequest("GET", path)))
                    .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.USER);
        }
        assertThat(policy.requirement(new MockHttpServletRequest("GET", "/api/v1/yuheng/admin/knowledge-bases")))
                .isEqualTo(IdpEndpointAuthenticationPolicy.Requirement.USER_OR_SERVICE);
    }

    @Test
    void anonymousPrometheusReadKeepsBusinessAndUnrelatedActuatorEndpointsProtected() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(GatewayAdminSecurityConfiguration.class, SecurityFixture.class);
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
            mvc.perform(get("/actuator/prometheus").accept("text/plain"))
                    .andExpect(status().isOk())
                    .andExpect(content().string("# TYPE fixture_ready gauge\nfixture_ready 1\n"));
            mvc.perform(get("/actuator/health")).andExpect(status().isOk());
            mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
            mvc.perform(post("/actuator/prometheus")).andExpect(status().isUnauthorized());
            for (String path : List.of("/actuator/env", "/actuator/metrics", "/actuator/prometheus/extra",
                    "/api/v1/yuheng/admin/knowledge-bases")) {
                mvc.perform(get(path)).andExpect(status().isUnauthorized())
                        .andExpect(jsonPath("$.code").value("YUHENG_ADMIN_AUTHENTICATION_REQUIRED"));
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @EnableWebMvc
    static class SecurityFixture {
        @Bean("jacksonObjectMapper")
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean("idpBearerAuthenticationFilter")
        IdpBearerAuthenticationFilter identityFilter() throws Exception {
            var filter = mock(IdpBearerAuthenticationFilter.class);
            doAnswer(invocation -> {
                ((FilterChain) invocation.getArgument(2)).doFilter(invocation.getArgument(0), invocation.getArgument(1));
                return null;
            }).when(filter).doFilter(any(), any(), any());
            return filter;
        }

        @Bean("rbac3BearerAuthenticationFilter")
        Rbac3BearerAuthenticationFilter authorizationFilter() throws Exception {
            var filter = mock(Rbac3BearerAuthenticationFilter.class);
            doAnswer(invocation -> {
                ((FilterChain) invocation.getArgument(2)).doFilter(invocation.getArgument(0), invocation.getArgument(1));
                return null;
            }).when(filter).doFilter(any(), any(), any());
            return filter;
        }

        @Bean(name = {"/actuator/prometheus", "/actuator/health", "/actuator/health/readiness"})
        HttpRequestHandler operationalReadFixture() {
            return (request, response) -> {
                response.setContentType("text/plain");
                response.getWriter().write(request.getRequestURI().equals("/actuator/prometheus")
                        ? "# TYPE fixture_ready gauge\nfixture_ready 1\n" : "UP");
            };
        }
    }
}
