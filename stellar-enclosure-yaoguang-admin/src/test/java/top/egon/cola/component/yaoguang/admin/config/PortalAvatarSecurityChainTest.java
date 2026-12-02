package top.egon.cola.component.yaoguang.admin.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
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
import java.util.List;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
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
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressContextFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressMaterialCodec;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressProperties;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressReceiverEnum;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressSnapshotLeaseStore;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressSnapshotStateEnum;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressTransportVO;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.dto.TenantIngressSnapshotLeaseEntryDTO;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.dto.TenantIngressSnapshotLeaseResponseDTO;
import top.egon.cola.platform.tianquan.shoubing.starter.security.AccessTokenVerification;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpBearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpEndpointAuthenticationPolicy;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpJwtVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpObservedVerificationComponent;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpSecurityObservationFilter;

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
            var verifier = context.getBean(IdpJwtVerifier.class);
            when(verifier.verifyUser("entry")).thenReturn(new AccessTokenVerification.Valid<>(owner, Set.of("portal:entry"), null, ISSUER));
            when(verifier.verifyUser("missing-entry")).thenReturn(new AccessTokenVerification.Valid<>(owner, Set.of("openid"), null, ISSUER));
            var service = context.getBean(PortalAvatarService.class);
            when(service.upload(eq(owner), any(MultipartFile.class), eq(PORTAL.resolve(PATH + "/")))).thenAnswer(invocation -> {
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

    @Test
    void usesOnlyTheVerifiedTenantHostAndPortalBindingBeforeSharedAvatarStorage() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Fixture.class);
            context.refresh();
            String host = "test2.stellar.k8s.internal.egon.top";
            String authHost = "auth-" + host;
            URI issuer = URI.create("https://" + authHost);
            URI audience = URI.create("https://" + host + "/portal/api");
            URI avatarDirectory = URI.create("https://" + host + "/portal" + PATH + "/");
            var now = Instant.now();
            var identity = new AuthenticationContext("PASSWORD", now);
            var owner = new IdentityPrincipal("owner", "12", "1", Set.of(audience.toString()), now,
                    now.plusSeconds(600), identity);
            var wrongTenant = new IdentityPrincipal("owner", "11", "1", Set.of(audience.toString()), now,
                    now.plusSeconds(600), identity);
            var wrongAudience = new IdentityPrincipal("owner", "12", "1", Set.of(audience.toString(), PORTAL.toString()), now,
                    now.plusSeconds(600), identity);
            var verifier = context.getBean(IdpJwtVerifier.class);
            var valid = new AccessTokenVerification.Valid<>(owner, Set.of("portal:entry"), null, issuer);
            when(verifier.verifyUser("entry")).thenReturn(valid);
            when(verifier.verifyTenantIngressUser(eq("entry"), any())).thenReturn(valid);
            when(verifier.verifyTenantIngressUser(eq("wrong-tenant"), any()))
                    .thenReturn(new AccessTokenVerification.Valid<>(wrongTenant, Set.of("portal:entry"), null, issuer));
            when(verifier.verifyTenantIngressUser(eq("wrong-audience"), any()))
                    .thenReturn(new AccessTokenVerification.Valid<>(wrongAudience, Set.of("portal:entry"), null, issuer));
            when(verifier.verifyTenantIngressUser(eq("wrong-issuer"), any()))
                    .thenReturn(new AccessTokenVerification.Valid<>(owner, Set.of("portal:entry"), null, ISSUER));
            when(verifier.verifyTenantIngressUser(eq("missing-scope"), any()))
                    .thenReturn(new AccessTokenVerification.Valid<>(owner, Set.of("openid"), null, issuer));
            when(verifier.verifyTenantIngressUser(eq("guard-rejected"), any()))
                    .thenReturn(new AccessTokenVerification.Invalid<>("TENANT_INGRESS_IDENTITY_MISMATCH"));
            var service = context.getBean(PortalAvatarService.class);
            var mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(ingressFilter(host, authHost, now))
                    .apply(springSecurity()).build();
            RequestPostProcessor throughIngress = request -> {
                TenantIngressTransportVO.capture(request, true, TenantIngressProperties.PORT, "127.0.0.1", List.of(host));
                request.addHeader("X-Stellar-Tenant-Id", "12");
                request.addHeader("X-Stellar-App-Code", "portal");
                request.addHeader("X-Stellar-Entry-Revision", "3");
                return request;
            };

            mvc.perform(get(PATH + "/" + FILE_ID).header("Authorization", "Bearer entry"))
                    .andExpect(status().isUnauthorized());
            mvc.perform(get(PATH + "/" + FILE_ID).header("Host", host).header("Authorization", "Bearer entry"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TENANT_INGRESS_UNTRUSTED"));
            mvc.perform(get(PATH + "/" + FILE_ID).with(throughIngress)).andExpect(status().isUnauthorized());
            mvc.perform(get(PATH + "/" + FILE_ID).with(throughIngress).header("Authorization", "Bearer guard-rejected"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TENANT_INGRESS_IDENTITY_MISMATCH"))
                    .andExpect(jsonPath("$.timestamp").exists());
            for (String rejected : Set.of("wrong-tenant", "wrong-audience", "wrong-issuer", "missing-scope")) {
                mvc.perform(get(PATH + "/" + FILE_ID).with(throughIngress)
                        .header("Authorization", "Bearer " + rejected)).andExpect(status().isForbidden());
            }
            verifyNoInteractions(service);

            when(service.upload(eq(owner), any(MultipartFile.class), eq(avatarDirectory))).thenAnswer(invocation -> {
                assertThat(MDC.get("tenantId")).isEqualTo("11");
                var directory = invocation.<URI>getArgument(2);
                return new PortalAvatarReceiptBO(FILE_ID, directory.resolve(FILE_ID).toString(), "avatar.png", "image/png", BYTES.length);
            });
            when(service.download(owner, FILE_ID)).thenAnswer(invocation -> {
                assertThat(MDC.get("tenantId")).isEqualTo("11");
                return new PortalAvatarContentBO("image/png", BYTES);
            });
            var part = new MockPart("file", "avatar.png", BYTES) {
                @Override public void delete() { }
            };
            mvc.perform(multipart(PATH).part(part).with(throughIngress)
                            .header("Authorization", "Bearer entry").header("X-Forwarded-Host", "untrusted.example")
                            .header("Forwarded", "host=untrusted.example;proto=https").header("X-Forwarded-Prefix", "/other"))
                    .andExpect(status().isCreated()).andExpect(header().string("Location", avatarDirectory.resolve(FILE_ID).toString()))
                    .andExpect(jsonPath("$.url").value(avatarDirectory.resolve(FILE_ID).toString()));
            mvc.perform(get(PATH + "/" + FILE_ID).with(throughIngress).header("Authorization", "Bearer entry"))
                    .andExpect(status().isOk()).andExpect(content().bytes(BYTES));
            assertThat(MDC.get("tenantId")).isNull();
        }
    }

    private static TenantIngressContextFilter ingressFilter(String host, String authHost, Instant now) throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        var codec = new TenantIngressMaterialCodec(mapper);
        var store = new TenantIngressSnapshotLeaseStore(codec, () -> 1);
        var material = mapper.readTree("""
                {"identityTenantId":"12","host":"%1$s","authHost":"%2$s","revision":"3",
                 "apps":[{"appCode":"portal","enabled":true,"routes":["%3$s"]},
                         {"appCode":"tianquan-shoubing","enabled":true,"routes":[]}],
                 "issuerBindings":{"portal":{"issuer":"https://%2$s","audience":"https://%1$s/portal/api",
                                             "clientId":"portal-tenant-two"}},
                 "configs":{"portal":{"portalEnvironment":"test","childBindings":{},"portalManifest":{},"oauthConfig":{
                    "activeResource":"portal-path-v1","registrations":[{
                    "id":"portal-path-v1","tenantId":"12","issuer":"https://%2$s","clientId":"portal-tenant-two",
                    "resource":"https://%1$s/portal/api","apiBaseUrl":"https://%1$s/portal","scopes":["openid","portal:entry"],
                    "authorizationEndpoint":"https://%2$s/oauth2/authorize","tokenEndpoint":"https://%2$s/oauth2/token",
                    "jwksUri":"https://%2$s/.well-known/jwks.json","browserBound":true,
                    "redirectUri":"https://%1$s/portal/auth/oidc/callback/portal-path-v1"}]}}}}
                """.formatted(host, authHost, PATH));
        var entry = new TenantIngressSnapshotLeaseEntryDTO(host, "3", codec.digest(material), "1",
                TenantIngressSnapshotStateEnum.SERVING, material);
        assertThat(store.apply(1, new TenantIngressSnapshotLeaseResponseDTO(now, now.plusSeconds(15), List.of(entry)))).isTrue();
        var properties = new TenantIngressProperties();
        properties.setEnabled(true);
        properties.setReceiver(TenantIngressReceiverEnum.YAOGUANG);
        properties.setTrustedPeerCidrs(List.of("127.0.0.1/32"));
        var errors = new YaoguangTenantIngressConfiguration().yaoguangTenantIngressErrorWriter(mapper);
        return new TenantIngressContextFilter(properties, store, errors);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @EnableWebMvc
    static class Fixture {
        @Bean
        IdpJwtVerifier verifier() {
            return mock(IdpJwtVerifier.class);
        }

        @Bean
        PortalAvatarService avatarService() {
            return mock(PortalAvatarService.class);
        }

        @Bean
        SecurityFilterChain avatarChain(HttpSecurity http, IdpJwtVerifier verifier, PortalAvatarService service) throws Exception {
            var properties = new PortalAvatarProperties(true, PORTAL, ISSUER, "11", URI.create("https://s3.example"),
                    "us-east-1", "private-files", "test-access", "test-secret");
            var installation = new GatewayPersistenceProperties(11L, 11L, "yaoguang", "20261129_001", "a".repeat(64), false);
            var persistence = new GatewayPersistenceContextComponent(installation, new EgonColaMybatisPlusProperties());
            var mapper = new ObjectMapper().findAndRegisterModules();
            var policy = new IdpEndpointAuthenticationPolicy();
            var bearer = new IdpBearerAuthenticationFilter(verifier, mapper);
            var observation = new IdpSecurityObservationFilter(mock(IdpObservedVerificationComponent.class), policy);
            var endpoint = new PortalAvatarEndpoint(service, new PortalAvatarReceiptConverterImpl(), persistence, properties, mapper);
            return PortalAvatarSecurityConfiguration.chain(http, properties, bearer, observation, endpoint, mapper);
        }
    }
}
