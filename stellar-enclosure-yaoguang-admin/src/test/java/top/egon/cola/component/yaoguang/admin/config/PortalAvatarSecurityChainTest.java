package top.egon.cola.component.yaoguang.admin.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties.PATH;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockPart;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;
import top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties;
import top.egon.cola.component.yaoguang.admin.file.controller.PortalAvatarEndpoint;
import top.egon.cola.component.yaoguang.admin.file.converter.PortalAvatarReceiptConverterImpl;
import top.egon.cola.component.yaoguang.admin.file.domain.bo.PortalAvatarContentBO;
import top.egon.cola.component.yaoguang.admin.file.domain.bo.PortalAvatarReceiptBO;
import top.egon.cola.component.yaoguang.admin.file.service.PortalAvatarService;
import top.egon.cola.platform.tianquan.shoubing.contract.AuthenticationContext;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.starter.security.AccessTokenVerification;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpBearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpEndpointAuthenticationPolicy;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpObservedVerificationComponent;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpSecurityObservationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.ServiceAccessTokenVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.UserAccessTokenVerifier;

class PortalAvatarSecurityChainTest {
    private static final URI ISSUER = URI.create("https://identity.example/tenants/11");
    private static final URI PORTAL = URI.create("https://portal.example/api");
    private static final String FILE_ID = "11111111-1111-4111-8111-111111111111";
    private static final String UPLOAD_URL = "https://portal.example" + PATH + "/" + FILE_ID;
    private static final byte[] BYTES = {1, 2, 3};

    @Test
    void acceptsPortalBearerForMultipartAndBinaryResponseWithoutAnApplicationRbacIdentity() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Fixture.class);
            context.refresh();
            var now = Instant.now();
            var owner = new IdentityPrincipal("owner", "11", "1", Set.of(PORTAL.toString()), now,
                    now.plusSeconds(600), new AuthenticationContext("PASSWORD", now));
            var verifier = context.getBean(UserAccessTokenVerifier.class);
            when(verifier.verify("entry")).thenReturn(new AccessTokenVerification.Valid<>(owner, Set.of("portal:entry"), null, ISSUER));
            when(verifier.verify("missing-entry")).thenReturn(new AccessTokenVerification.Valid<>(owner, Set.of("openid"), null, ISSUER));
            var service = context.getBean(PortalAvatarService.class);
            when(service.upload(eq(owner), any(MultipartFile.class))).thenAnswer(invocation -> {
                assertThat(MDC.get("tenantId")).isEqualTo("11");
                assertThat(invocation.<MultipartFile>getArgument(1).getBytes()).isEqualTo(BYTES);
                return new PortalAvatarReceiptBO(FILE_ID, UPLOAD_URL, "avatar.png", "image/png", BYTES.length);
            });
            when(service.download(owner, FILE_ID)).thenReturn(new PortalAvatarContentBO("image/png", BYTES));

            var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
            mvc.perform(get(PATH + "/" + FILE_ID)).andExpect(status().isUnauthorized());
            mvc.perform(get(PATH + "/" + FILE_ID).header("Authorization", "Bearer missing-entry"))
                    .andExpect(status().isForbidden());
            var deleted = new AtomicBoolean();
            var part = new MockPart("file", "avatar.png", BYTES) {
                @Override public void delete() {
                    deleted.set(true);
                }
            };
            mvc.perform(multipart(PATH).part(part).header("Authorization", "Bearer entry"))
                    .andExpect(status().isCreated()).andExpect(header().string("Location", UPLOAD_URL))
                    .andExpect(jsonPath("$.fileId").value(FILE_ID));
            assertThat(deleted.get()).isTrue();
            mvc.perform(get(PATH + "/" + FILE_ID).header("Authorization", "Bearer entry").accept("application/octet-stream"))
                    .andExpect(status().isOk()).andExpect(content().contentType("image/png"))
                    .andExpect(content().bytes(BYTES));
            when(service.download(owner, FILE_ID)).thenThrow(new IllegalStateException("Storage fixture failure"));
            mvc.perform(get(PATH + "/" + FILE_ID).header("Authorization", "Bearer entry"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("PORTAL_AVATAR_REQUEST_FAILED"));
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @EnableWebMvc
    static class Fixture {
        @Bean
        UserAccessTokenVerifier userVerifier() {
            return mock(UserAccessTokenVerifier.class);
        }

        @Bean
        PortalAvatarService avatarService() {
            return mock(PortalAvatarService.class);
        }

        @Bean
        SecurityFilterChain avatarChain(HttpSecurity http, UserAccessTokenVerifier verifier, PortalAvatarService service) throws Exception {
            var properties = new PortalAvatarProperties(true, PORTAL, ISSUER, "11", URI.create("https://s3.example"),
                    "us-east-1", "private-files", "test-access", "test-secret");
            var installation = new GatewayPersistenceProperties(11L, 11L, "yaoguang", "20261129_001", "a".repeat(64), false);
            var persistence = new GatewayPersistenceContextComponent(installation, new EgonColaMybatisPlusProperties());
            var mapper = new ObjectMapper().findAndRegisterModules();
            var policy = new IdpEndpointAuthenticationPolicy();
            var bearer = new IdpBearerAuthenticationFilter(verifier, mock(ServiceAccessTokenVerifier.class), policy, mapper);
            var observation = new IdpSecurityObservationFilter(mock(IdpObservedVerificationComponent.class), policy);
            var endpoint = new PortalAvatarEndpoint(service, new PortalAvatarReceiptConverterImpl(), persistence, mapper);
            return PortalAvatarSecurityConfiguration.chain(http, properties, bearer, observation, endpoint, mapper);
        }
    }
}
