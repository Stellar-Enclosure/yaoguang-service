package top.egon.cola.component.yaoguang.admin.permission;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.boot.servlet.filter.OrderedRequestContextFilter;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockMultipartHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockServletContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.authorization.method.AuthorizationManagerBeforeMethodInterceptor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import top.egon.cola.component.common.desensitize.strategy.SensitiveStrategyRegistry;
import top.egon.cola.component.yaoguang.admin.auth.controller.GatewayAuthBootstrapController;
import top.egon.cola.component.yaoguang.admin.config.GatewayAdminSecurityConfiguration;
import top.egon.cola.component.yaoguang.admin.knowledge.controller.*;
import top.egon.cola.component.yaoguang.admin.knowledge.converter.KnowledgeUploadReceiptConverter;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.dto.*;
import top.egon.cola.component.yaoguang.admin.knowledge.service.KnowledgeService;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.vo.KnowledgePageVO;
import top.egon.cola.component.yaoguang.admin.knowledge.converter.KnowledgeMembersConverter;
import top.egon.cola.component.yaoguang.admin.shared.controller.GatewayAdminActorArgumentResolver;
import top.egon.cola.component.yaoguang.admin.shared.controller.GatewayAdminExceptionHandler;
import top.egon.cola.component.yaoguang.admin.shared.converter.KnowledgePermissionProjectionConverter;
import top.egon.cola.component.yaoguang.admin.wiki.controller.WikiController;
import top.egon.cola.platform.tianquan.jianshen.contract.authorization.*;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.*;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.starter.authorization.AuthorizationService;
import top.egon.cola.platform.tianquan.jianshen.starter.authorization.Rbac3AboutService;
import top.egon.cola.platform.tianquan.jianshen.starter.cache.AuthorizationSnapshotLoader;
import top.egon.cola.platform.tianquan.jianshen.starter.cache.SingleFlightSnapshotLoader;
import top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient;
import top.egon.cola.platform.tianquan.jianshen.starter.field.*;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.*;
import top.egon.cola.platform.tianquan.jianshen.starter.security.*;
import top.egon.cola.platform.tianquan.shoubing.contract.AuthenticationContext;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.core.observability.IdpSecurityMetricsRecorder;
import top.egon.cola.platform.tianquan.shoubing.starter.autoconfigure.IdpStarterProperties;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpBearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpJwtVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.OAuthRevocationReader;
import top.egon.cola.platform.tianquan.shoubing.starter.security.ProjectedJwksTrustStore;
import top.egon.cola.platform.tianquan.shoubing.starter.security.ServiceAccessTokenVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.TenantIssuerAuthenticationManagerComponent;
import top.egon.cola.platform.tianquan.shoubing.starter.security.TrustedIssuerRegistry;
import top.egon.cola.platform.tianquan.shoubing.starter.security.UserAccessTokenVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedPrincipalConverter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedTenantContextFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.state.IdentityOAuthClientStateReader;
import top.egon.cola.platform.tianquan.shoubing.starter.state.IdentityResourceServerStateReader;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs the real shared executors against compiler policies without a server or an authorization database. */
@EnabledIfSystemProperty(named = "permission.producer.enabled", matches = "true")
class YaoguangManagedEntryPointTest {
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String ARTIFACT = "a".repeat(64);
    private static final String PUBLIC_ORIGIN = "https://portal.example";
    private static final String KNOWLEDGE_BASES = "/api/v1/yuheng/admin/knowledge-bases";
    private static final String BOOTSTRAP = "/api/v1/yaoguang/auth/bootstrap";
    private static final URI RESOURCE = URI.create("https://public.apps.example/yaoguang");
    private static final String TEST_ISSUER = "https://id.example/tenants/20";
    private static final CatalogScope SCOPE = new CatalogScope("10", "20", "xingyuan", "yaoguang", "default", "test");
    private static final IdentityPrincipal USER = new IdentityPrincipal("30", "20", "40", Set.of("https://api.example/yaoguang"),
            NOW.minusSeconds(10), NOW.plusSeconds(300), AuthenticationContext.of("PASSWORD", NOW.minusSeconds(20)));

    @AfterEach void clear() {
        SecurityContextHolder.clearContext();
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void browser_can_preflight_the_approved_direct_bearer_request_without_a_cookie() throws Exception {
        try (var context = directContext(mock(IdpBearerAuthenticationFilter.class), mock(Rbac3BearerAuthenticationFilter.class))) {
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
            mvc.perform(options(KNOWLEDGE_BASES).header("Origin", PUBLIC_ORIGIN)
                            .header("Access-Control-Request-Method", "GET")
                            .header("Access-Control-Request-Headers", "authorization"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Access-Control-Allow-Origin", PUBLIC_ORIGIN))
                    .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"))
                    .andExpect(header().doesNotExist("Set-Cookie"));
            mvc.perform(options(KNOWLEDGE_BASES).header("Origin", "https://other.example")
                            .header("Access-Control-Request-Method", "GET").header("Access-Control-Request-Headers", "authorization"))
                    .andExpect(status().isForbidden()).andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
            mvc.perform(options(BOOTSTRAP).header("Origin", PUBLIC_ORIGIN)
                            .header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", "authorization"))
                    .andExpect(status().isForbidden());
            mvc.perform(options(KNOWLEDGE_BASES).header("Origin", PUBLIC_ORIGIN)
                            .header("Access-Control-Request-Method", "GET").header("Access-Control-Request-Headers", "x-egon-tenant-id"))
                    .andExpect(status().isForbidden());
            mvc.perform(options("/actuator/health").header("Origin", PUBLIC_ORIGIN)
                            .header("Access-Control-Request-Method", "GET"))
                    .andExpect(status().isForbidden());
            verifyNoInteractions(context.getBean(IdpBearerAuthenticationFilter.class),
                    context.getBean(Rbac3BearerAuthenticationFilter.class));
        }
    }

    @Test
    void the_direct_resource_uses_verified_user_scope_and_distinguishes_denial_from_authority_outages(@TempDir Path projection) throws Exception {
        Instant now = Instant.now();
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        var key = new RSAKeyGenerator(2048).keyID("direct-test").algorithm(JWSAlgorithm.RS256).generate();
        String userToken = signedUserToken(key, RESOURCE, YaoguangPermissionCodes.READ, now);
        var outcome = new AtomicReference<>(OAuthRevocationReader.Result.valid());
        var mapper = new ObjectMapper().findAndRegisterModules();
        var filter = signedBearerFilter(projection, key, mapper, clock, outcome);

        var permissionManifest = manifest();
        var authorization = mock(Rbac3AuthorizationClient.class);
        when(authorization.fetch(eq("yaoguang"), any(IdentityPrincipal.class), anyString()))
                .thenReturn(snapshot(permissionManifest, Set.of(YaoguangPermissionCodes.READ), TEST_ISSUER, now));
        var snapshotLoader = new AuthorizationSnapshotLoader(authorization, "yaoguang", clock);
        var registry = new PermissionPolicyRegistry(permissionManifest, ARTIFACT, clock, List.of(SCOPE));
        var manager = new Rbac3MethodAuthorizationManager(mock(AuthorizationService.class),
                new PermissionExecutionGuard(registry, new CurrentRbac3User(), snapshotLoader, null, userScopePolicy()));
        Advisor advisor = new AuthorizationManagerBeforeMethodInterceptor(new StaticMethodMatcherPointcut() {
            @Override public boolean matches(Method method, Class<?> type) { return manager.supports(method, type); }
        }, manager);
        var knowledge = mock(KnowledgeService.class);
        when(knowledge.listBases(any(), any())).thenReturn(new KnowledgePageVO<>(List.of(), 1, 20, 0));

        try (var context = directContext(filter, new Rbac3BearerAuthenticationFilter(snapshotLoader, mapper))) {
            context.register(GatewayAuthBootstrapController.class, GatewayAdminExceptionHandler.class, KnowledgeController.class);
            context.addBeanFactoryPostProcessor(factory -> {
                factory.registerSingleton("rbac3AboutService", new Rbac3AboutService(new CurrentRbac3User()));
                factory.registerSingleton("directPermissionAdvisor", advisor);
                factory.registerSingleton("knowledgeServiceImpl", knowledge);
                factory.registerSingleton("knowledgePermissionProjectionConverter", new KnowledgePermissionProjectionConverter());
                factory.registerSingleton("knowledgeMembersConverter", mock(KnowledgeMembersConverter.class));
            });
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
            mvc.perform(get(BOOTSTRAP).header("Origin", PUBLIC_ORIGIN).header("Authorization", "Bearer " + userToken)
                            .header("X-Egon-User-Id", "999").header("X-Egon-Tenant-Id", "999")
                            .header("Forwarded", "host=other.example;proto=https"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(header().doesNotExist("Set-Cookie")).andExpect(jsonPath("$.user.identitySub").value(USER.subject()))
                    .andExpect(jsonPath("$.user.tenantId").value(USER.tenantId()));
            assertDirectHttp11Bootstrap(context, projection, userToken, mapper);
            mvc.perform(get(KNOWLEDGE_BASES).header("Origin", PUBLIC_ORIGIN).header("Authorization", "Bearer " + userToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
            verify(knowledge).listBases(argThat(actor -> USER.subject().equals(actor.actorId())), any());

            mvc.perform(get(BOOTSTRAP).param("tenantId", "999").header("Authorization", "Bearer " + userToken))
                    .andExpect(status().isUnprocessableEntity());
            mvc.perform(get(BOOTSTRAP).header("X-Egon-User-Id", USER.subject()).header("X-Egon-Tenant-Id", USER.tenantId()))
                    .andExpect(status().isUnauthorized());

            String wrongResource = signedUserToken(key, URI.create("https://public.apps.example/other"),
                    YaoguangPermissionCodes.READ, now);
            mvc.perform(get(KNOWLEDGE_BASES).header("Authorization", "Bearer " + wrongResource))
                    .andExpect(status().isUnauthorized());
            String wrongScope = signedUserToken(key, RESOURCE, YaoguangPermissionCodes.WRITE, now);
            mvc.perform(get(KNOWLEDGE_BASES).header("Authorization", "Bearer " + wrongScope))
                    .andExpect(status().isForbidden());

            outcome.set(OAuthRevocationReader.Result.revoked("OAUTH_TOKEN_REVOKED"));
            mvc.perform(get(KNOWLEDGE_BASES).header("Authorization", "Bearer " + userToken))
                    .andExpect(status().isUnauthorized());
            outcome.set(OAuthRevocationReader.Result.unavailable("OAUTH_SECURITY_STATE_UNAVAILABLE"));
            mvc.perform(get(KNOWLEDGE_BASES).header("Authorization", "Bearer " + userToken))
                    .andExpect(status().isServiceUnavailable());
            outcome.set(OAuthRevocationReader.Result.valid());
            when(authorization.fetch(eq("yaoguang"), any(IdentityPrincipal.class), anyString()))
                    .thenThrow(new Rbac3AuthorizationClient.AuthorizationUnavailableException("TIANQUAN_JIANSHEN_AUTHORIZATION_UNAVAILABLE"));
            mvc.perform(get(KNOWLEDGE_BASES).header("Authorization", "Bearer " + userToken))
                    .andExpect(status().isServiceUnavailable());
            verifyNoMoreInteractions(knowledge);
        }
    }

    private static void assertDirectHttp11Bootstrap(AnnotationConfigWebApplicationContext context, Path directory,
            String userToken, ObjectMapper mapper) throws Exception {
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName("127.0.0.1"));
        factory.setBaseDirectory(Files.createDirectory(directory.resolve("tomcat")).toFile());
        var server = factory.getWebServer(servletContext -> {
            var dispatcher = servletContext.addServlet("yaoguangDirectFixture", new DispatcherServlet(context));
            dispatcher.setLoadOnStartup(1);
            dispatcher.addMapping("/");
            servletContext.addFilter("requestContextFilter", new OrderedRequestContextFilter())
                    .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true, "/*");
            servletContext.addFilter("springSecurityFilterChain", context.getBean("springSecurityFilterChain", Filter.class))
                    .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true, "/*");
        });
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            server.start();
            var response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + BOOTSTRAP))
                    .timeout(Duration.ofSeconds(3)).header("Authorization", "Bearer " + userToken)
                    .header("Origin", PUBLIC_ORIGIN).header("Forwarded", "host=untrusted.example;proto=https")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
            assertThat(response.statusCode())
                    .as("resource response code %s", mapper.readTree(response.body()).path("code").asText())
                    .isEqualTo(200);
            assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).contains(PUBLIC_ORIGIN);
            assertThat(response.headers().firstValue("Set-Cookie")).isEmpty();
            assertThat(mapper.readTree(response.body()).path("user").path("tenantId").asText()).isEqualTo(USER.tenantId());
        } finally {
            server.stop();
        }
    }

    private static AnnotationConfigWebApplicationContext directContext(
            IdpBearerAuthenticationFilter identity, Rbac3BearerAuthenticationFilter authorization) {
        var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("direct-http-fixture",
                Map.of("yaoguang.public-http.allowed-origins[0]", PUBLIC_ORIGIN)));
        context.register(GatewayAdminSecurityConfiguration.class, DirectHttpFixtureConfiguration.class);
        context.addBeanFactoryPostProcessor(factory -> {
            factory.registerSingleton("idpBearerAuthenticationFilter", identity);
            factory.registerSingleton("rbac3BearerAuthenticationFilter", authorization);
        });
        return context;
    }

    private static IdpBearerAuthenticationFilter signedBearerFilter(Path directory, RSAKey key, ObjectMapper mapper,
            Clock clock, AtomicReference<OAuthRevocationReader.Result> outcome) throws Exception {
        String jwks = TEST_ISSUER + "/jwks";
        var tenant = new IdpStarterProperties.TrustedIssuerSettings();
        tenant.setIssuer(TEST_ISSUER);
        tenant.setJwksUri(jwks);
        tenant.setRealmKey("tenant:20");
        tenant.setRealmType("TENANT");
        tenant.setTenantId("20");
        tenant.setStatus("ACTIVE");
        tenant.setTrustVersion(1);
        var properties = new IdpStarterProperties();
        properties.setResourceServerId("yaoguang-resource");
        properties.setResourceUri(RESOURCE);
        properties.setTrustedIssuers(Map.of("tenant-20", tenant));
        Path trustFile = directory.resolve("projected-jwks.json");
        mapper.writeValue(trustFile.toFile(), Map.of("issuers", List.of(Map.of(
                "issuer", TEST_ISSUER, "jwksUri", jwks, "trustVersion", 1,
                "validUntil", clock.instant().plusSeconds(600).toString(),
                "keys", List.of(key.toPublicJWK().toJSONObject())))));
        var issuers = new TrustedIssuerRegistry(properties);
        var manager = new TenantIssuerAuthenticationManagerComponent(issuers, properties, clock,
                IdpSecurityMetricsRecorder.NOOP, new ProjectedJwksTrustStore(trustFile, mapper, clock));
        manager.initialize();
        var converter = org.mapstruct.factory.Mappers.getMapper(VerifiedPrincipalConverter.class);
        var verifier = IdpJwtVerifier.createConfigured(null, mock(IdentityResourceServerStateReader.class),
                mock(IdentityOAuthClientStateReader.class), "yaoguang-resource", RESOURCE, "fixture",
                clock, manager, verified -> outcome.get(), converter, null);
        return IdpBearerAuthenticationFilter.create(new UserAccessTokenVerifier(verifier), new ServiceAccessTokenVerifier(verifier),
                new GatewayAdminSecurityConfiguration().gatewayAdminEndpointAuthenticationPolicy(), mapper, new VerifiedTenantContextFilter(), verifier);
    }

    private static String signedUserToken(RSAKey key, URI resource, String scope, Instant now) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer(TEST_ISSUER).subject(USER.subject()).audience(resource.toASCIIString())
                .claim("iat", now.minusSeconds(15).getEpochSecond()).claim("nbf", now.minusSeconds(15).getEpochSecond())
                .claim("exp", now.plusSeconds(300).getEpochSecond()).jwtID(USER.tokenId())
                .claim("tenant_id", USER.tenantId()).claim("client_id", "yaoguang-browser")
                .claim("principal_type", "USER").claim("scope_context", "TENANT")
                .claim("authorization_id", "801").claim("client_registration_id", "501")
                .claim("security_version", Map.of("realm", 1L, "client", 2L, "subject", 3L))
                .claim("scope", List.of(scope)).build();
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(new JOSEObjectType("at+jwt"))
                .keyID(key.getKeyID()).build(), claims);
        token.sign(new RSASSASigner(key));
        return token.serialize();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class DirectHttpFixtureConfiguration implements WebMvcConfigurer {
        @Bean("jacksonObjectMapper")
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }

        @Override
        public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
            resolvers.add(new GatewayAdminActorArgumentResolver());
        }
    }

    @Test
    void fieldCatalogReportsActualAdapterInputsAndRejectsUnverifiedOrForeignQueries() throws Exception {
        var manifest = manifest();
        authenticate(manifest, Set.of());
        var registry = registry(manifest);
        var view = new top.egon.cola.platform.tianquan.jianshen.starter.permission.CurrentEffectivePermissionView(new CurrentRbac3User(), registry, CLOCK);
        var fields = new top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionFieldCatalog(registry, view, new CurrentRbac3User());
        var adapter = new org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter();
        adapter.setMessageConverters(List.of(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(new ObjectMapper().findAndRegisterModules())));
        var routes = new org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("adapter", adapter);
        beans.addBean("routes", routes);
        var controller = new top.egon.cola.component.yaoguang.admin.auth.controller.GatewayFieldCatalogController(fields,
                beans.getBeanProvider(org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter.class),
                beans.getBeanProvider(org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class));
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/authorization/field-catalog");
        request.addParameter("keys", "yaoguang.field.KnowledgeUploadCommandDTO.content", "yaoguang.field.KnowledgeUploadReceiptVO.documentId");
        assertThatThrownBy(() -> controller.current(request)).isInstanceOf(AuthenticationCredentialsNotFoundException.class);
        top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedUserTokenCarrier.set(request, "verified-user-fixture");
        var response = controller.current(request);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody().data().catalogScope()).isEqualTo(SCOPE);
        assertThat(response.getBody().data().fields().get("yaoguang.field.KnowledgeUploadCommandDTO.content").inputBinding()).isTrue();
        assertThat(response.getBody().data().fields().get("yaoguang.field.KnowledgeUploadReceiptVO.documentId").inputBinding()).isFalse();
        request.addParameter("tenantId", "other");
        assertThatThrownBy(() -> controller.current(request)).isInstanceOf(IllegalArgumentException.class);
        request.removeParameter("tenantId");
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> controller.current(request)).isInstanceOf(AuthenticationCredentialsNotFoundException.class);
    }

    @Test
    void everyDirectControllerCallRejectsMissingIdentityBeforeEnteringItsBody() throws Exception {
        var manifest = manifest();
        var registry = registry(manifest);
        var loader = mock(SingleFlightSnapshotLoader.class);
        var manager = new Rbac3MethodAuthorizationManager(mock(AuthorizationService.class),
                new PermissionExecutionGuard(registry, new CurrentRbac3User(), loader));
        var interceptor = new AuthorizationManagerBeforeMethodInterceptor(new StaticMethodMatcherPointcut() {
            @Override public boolean matches(Method method, Class<?> targetClass) { return manager.supports(method, targetClass); }
        }, manager);
        int count = 0;
        for (Class<?> type : List.of(KnowledgeController.class, KnowledgeDocumentController.class,
                KnowledgeJobController.class, WikiController.class, GatewayAuthBootstrapController.class,
                top.egon.cola.component.yaoguang.admin.auth.controller.GatewayCurrentPermissionController.class)) {
            Object target = mock(type, CALLS_REAL_METHODS);
            var factory = new ProxyFactory(target);
            factory.setProxyTargetClass(true);
            factory.addAdvisor(interceptor);
            Object proxy = factory.getProxy();
            for (Method method : type.getDeclaredMethods()) {
                if (method.getAnnotation(PermissionResource.class) == null) continue;
                Object[] arguments = Arrays.stream(method.getParameterTypes()).map(parameter -> {
                    if (parameter == int.class) return (Object) 1;
                    if (parameter == long.class) return (Object) 1L;
                    if (parameter == boolean.class) return (Object) false;
                    return null;
                }).toArray();
                assertThatThrownBy(() -> method.invoke(proxy, arguments)).as(method.toString())
                        .isInstanceOf(InvocationTargetException.class)
                        .hasCauseInstanceOf(AuthenticationCredentialsNotFoundException.class);
                count++;
            }
        }
        assertThat(count).isEqualTo(24);
        verifyNoInteractions(loader);
    }

    @Test
    void multipartReadOnlyUserIsRejectedBeforeFileBytesAndBusinessCalls() throws Exception {
        var manifest = manifest();
        authenticate(manifest, Set.of(YaoguangPermissionCodes.READ));
        var fields = new PermissionFieldBindingGuard(registry(manifest), new CurrentRbac3User());
        var service = mock(KnowledgeService.class);
        var controller = new KnowledgeDocumentController(new KnowledgePermissionProjectionConverter(), service,
                new KnowledgeUploadReceiptConverter(), fields);
        var request = new MockMultipartHttpServletRequest();
        request.addFile(new MockMultipartFile("file", "test.txt", "text/plain", new byte[] {1}));
        MultipartFile file = mock(MultipartFile.class);
        assertThatThrownBy(() -> controller.uploadKnowledgeDocument("1", file, null, null, null, "valid-intent-key-1", request))
                .isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(file, service);
    }

    @Test
    void multipartUnknownPartsAreRejectedBeforeBindingOrWrites() {
        var fields = mock(PermissionFieldBindingGuard.class);
        var service = mock(KnowledgeService.class);
        var controller = new KnowledgeDocumentController(new KnowledgePermissionProjectionConverter(), service,
                new KnowledgeUploadReceiptConverter(), fields);
        var request = new MockMultipartHttpServletRequest();
        request.addFile(new MockMultipartFile("file", new byte[] {1}));
        request.addPart(new org.springframework.mock.web.MockPart("ownerActorId", "untrusted".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        MultipartFile file = mock(MultipartFile.class);
        assertThatThrownBy(() -> controller.uploadKnowledgeDocument("1", file, null, null, null, "valid-intent-key-1", request))
                .isInstanceOf(AuthorizationDeniedException.class).hasMessage("FIELD_BINDING_UNDECLARED");
        verifyNoInteractions(file, fields, service);
    }

    @Test
    void jsonInputChecksExplicitNullNestedFieldsAndReadonlyOutput() throws Exception {
        var manifest = manifest();
        authenticate(manifest, Set.of(YaoguangPermissionCodes.WRITE));
        var registry = registry(manifest);
        var fields = new PermissionFieldBindingGuard(registry, new CurrentRbac3User(), () -> null, userScopePolicy());
        var module = new PermissionJsonMapperFactory(new CurrentRbac3User(), SensitiveStrategyRegistry.defaults(), registry, fields);
        var converter = new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(new ObjectMapper().findAndRegisterModules());
        new top.egon.cola.component.yaoguang.admin.config.GatewayAiJsonConfiguration(module)
                .extendMessageConverters(List.of(converter));
        var mapper = converter.getObjectMappersForType(KnowledgeBaseCreateCommandDTO.class).get(org.springframework.http.MediaType.ALL);
        assertThat(converter.getObjectMapper().getRegisteredModuleIds()).contains("Rbac3FieldJacksonModule");
        assertThat(mapper.readValue("{\"name\":null}", KnowledgeBaseCreateCommandDTO.class).getName()).isNull();
        assertThatThrownBy(() -> mapper.readValue("{\"name\":null}", KnowledgeBaseCommandDTO.class))
                .hasStackTraceContaining("FIELD_ACCESS_DENIED");
        assertThatThrownBy(() -> mapper.readValue("{\"members\":[{\"actorId\":\"1\",\"role\":\"OWNER\"}]}", KnowledgeMembersReplaceCommandDTO.class))
                .hasStackTraceContaining("FIELD_ACCESS_DENIED");
        assertThatThrownBy(() -> mapper.readValue("{\"ownerActorId\":\"1\"}", KnowledgeBaseCreateCommandDTO.class))
                .hasStackTraceContaining("FIELD_BINDING_UNKNOWN_OR_DUPLICATE");
        assertThatThrownBy(() -> mapper.readValue("{\"id\":\"1\"}",
                top.egon.cola.component.yaoguang.admin.knowledge.domain.vo.KnowledgeBaseCreatedVO.class))
                .hasStackTraceContaining("FIELD_ACCESS_DENIED");
    }

    @Test
    void bootMvcFirstReaderAndWriterRetainProtectedPerTypeCopiesAndRawTransportOrder() throws Exception {
        var manifest = manifest();
        authenticate(manifest, Set.of(YaoguangPermissionCodes.WRITE));
        var registry = registry(manifest);
        var fields = new PermissionFieldBindingGuard(registry, new CurrentRbac3User(), () -> null, userScopePolicy());
        var factory = new PermissionJsonMapperFactory(new CurrentRbac3User(), SensitiveStrategyRegistry.defaults(), registry, fields);
        var properties = new org.springframework.boot.env.YamlPropertySourceLoader().load("application",
                new org.springframework.core.io.ClassPathResource("application.yml"));
        String preferred = properties.stream().map(value -> value.getProperty("spring.http.converters.preferred-json-mapper"))
                .filter(Objects::nonNull).map(Object::toString).findFirst().orElseThrow();
        String codecsPreferred = properties.stream().map(value -> value.getProperty("spring.http.codecs.preferred-json-mapper"))
                .filter(Objects::nonNull).map(Object::toString).findFirst().orElseThrow();
        assertThat(preferred).isEqualTo("jackson2");
        assertThat(codecsPreferred).isEqualTo("jackson2");
        new org.springframework.boot.test.context.runner.WebApplicationContextRunner()
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(
                        org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration.class,
                        org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration.class,
                        org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration.class,
                        org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration.class))
                .withPropertyValues("spring.http.converters.preferred-json-mapper=" + preferred,
                        "spring.http.codecs.preferred-json-mapper=" + codecsPreferred)
                .withBean(PermissionJsonMapperFactory.class, () -> factory)
                .withUserConfiguration(top.egon.cola.component.yaoguang.admin.config.GatewayAiJsonConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getServletContext()).isInstanceOf(org.springframework.mock.web.MockServletContext.class);
                    var converters = context.getBean(org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter.class)
                            .getMessageConverters();
                    var normal = firstJsonReader(converters, KnowledgeReindexCommandDTO.class);
                    var strict = firstJsonReader(converters, KnowledgeBaseCreateCommandDTO.class);
                    assertThat(strict).isSameAs(normal);
                    var writer = converters.stream().filter(value -> value.canWrite(
                            top.egon.cola.component.yaoguang.admin.knowledge.domain.vo.KnowledgeBaseCreatedVO.class, MediaType.APPLICATION_JSON))
                            .findFirst().orElseThrow();
                    assertThat(writer).isSameAs(normal);
                    var shared = context.getBean(ObjectMapper.class);
                    assertThat(normal.getObjectMapper()).isNotSameAs(shared);
                    assertThat(normal.getObjectMapper().getRegisteredModuleIds()).contains("Rbac3FieldJacksonModule");
                    assertThat(shared.getRegisteredModuleIds()).doesNotContain("Rbac3FieldJacksonModule");
                    var perType = strict.getObjectMappersForType(KnowledgeBaseCreateCommandDTO.class).get(MediaType.ALL);
                    assertThat(perType).isNotSameAs(normal.getObjectMapper());
                    assertThat(perType.getRegisteredModuleIds()).contains("Rbac3FieldJacksonModule");
                    assertThat(perType.isEnabled(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)).isTrue();
                    assertThat(((KnowledgeReindexCommandDTO) normal.read(KnowledgeReindexCommandDTO.class,
                            jsonInput("{\"expectedRevision\":null}"))).getExpectedRevision()).isNull();
                    assertThat(((KnowledgeBaseCreateCommandDTO) strict.read(KnowledgeBaseCreateCommandDTO.class,
                            jsonInput("{\"name\":null}"))).getName()).isNull();
                    assertThatThrownBy(() -> strict.read(KnowledgeBaseCommandDTO.class, jsonInput("{\"name\":null}")))
                            .hasStackTraceContaining("FIELD_ACCESS_DENIED");
                    assertThatThrownBy(() -> strict.read(KnowledgeBaseCreateCommandDTO.class, jsonInput("{\"ownerActorId\":\"1\"}")))
                            .hasStackTraceContaining("FIELD_BINDING_UNKNOWN_OR_DUPLICATE");
                    var output = new org.springframework.mock.http.MockHttpOutputMessage();
                    normal.write(new top.egon.cola.component.yaoguang.admin.knowledge.domain.vo.KnowledgeBaseCreatedVO().setId("42"),
                            MediaType.APPLICATION_JSON, output);
                    assertThat(shared.readTree(output.getBodyAsBytes()).has("id")).isFalse();
                    assertRawTransportOrder(converters, normal);
                });
    }

    @Test
    void userWriteScopeCannotRevealReadFieldsFromTheSameResponse() throws Exception {
        var manifest = manifest();
        authenticate(manifest, Set.of(YaoguangPermissionCodes.READ, YaoguangPermissionCodes.WRITE));
        var user = (Rbac3UserDetails) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(user,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("SCOPE_" + YaoguangPermissionCodes.WRITE))));
        var registry = registry(manifest);
        var fields = new PermissionFieldBindingGuard(registry, new CurrentRbac3User(), () -> null, userScopePolicy());
        var mapper = new PermissionJsonMapperFactory(new CurrentRbac3User(), SensitiveStrategyRegistry.defaults(), registry, fields)
                .forTransport(new ObjectMapper().findAndRegisterModules());
        assertThat(mapper.readValue("{\"name\":\"Created\"}", KnowledgeBaseCreateCommandDTO.class).getName()).isEqualTo("Created");
        var response = new top.egon.cola.component.yaoguang.admin.knowledge.domain.vo.KnowledgeBaseCreatedVO().setId("42");
        assertThat(mapper.readTree(mapper.writeValueAsString(response)).has("id")).isFalse();
        authenticate(manifest, Set.of(YaoguangPermissionCodes.READ, YaoguangPermissionCodes.WRITE));
        assertThat(mapper.readTree(mapper.writeValueAsString(response)).get("id").asText()).isEqualTo("42");
    }

    @Test
    void currentPermissionViewRequiresTheVerifiedHostUserAndNoTargetQuery() throws Exception {
        var manifest = manifest();
        authenticate(manifest, Set.of());
        var view = new CurrentEffectivePermissionView(new CurrentRbac3User(), registry(manifest), CLOCK);
        var controller = new top.egon.cola.component.yaoguang.admin.auth.controller.GatewayCurrentPermissionController(view);
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/authorization/effective-permissions");
        assertThatThrownBy(() -> controller.current(request)).isInstanceOf(AuthenticationCredentialsNotFoundException.class);
        top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedUserTokenCarrier.set(request, "verified-user-fixture");
        var response = controller.current(request);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody().data().catalogScope()).isEqualTo(SCOPE);
        assertThat(response.getBody().data().permissionCodes()).isEmpty();
        request.addParameter("tenantId", "21");
        assertThatThrownBy(() -> controller.current(request)).isInstanceOf(IllegalArgumentException.class);
        request.removeAllParameters();
        authenticateService(YaoguangPermissionCodes.READ);
        assertThatThrownBy(() -> controller.current(request)).isInstanceOf(AuthenticationCredentialsNotFoundException.class);
    }

    @Test
    void serviceOperationProjectionsKeepCreateAndAdminScopesIndependent() throws Exception {
        var manifest = manifest();
        var registry = registry(manifest);
        var policyClient = serviceClient(manifest, ARTIFACT);
        var servicePolicies = new PermissionServicePolicyGuard(registry, policyClient, "yaoguang", CLOCK);
        var fields = new PermissionFieldBindingGuard(registry, new CurrentRbac3User(), servicePolicies);
        var mapper = new ObjectMapper().findAndRegisterModules().registerModule(new Rbac3FieldJacksonModule(
                new CurrentRbac3User(), SensitiveStrategyRegistry.defaults(), registry, fields));
        authenticateService(YaoguangPermissionCodes.WRITE);
        selectHandler(KnowledgeController.class, "createKnowledgeBase", new org.springframework.mock.web.MockHttpServletRequest());
        assertThat(mapper.readValue("{\"name\":null}", KnowledgeBaseCreateCommandDTO.class).getName()).isNull();
        var created = new top.egon.cola.component.yaoguang.admin.knowledge.domain.vo.KnowledgeBaseCreatedVO().setName("created");
        assertThat(mapper.readTree(mapper.writeValueAsString(created)).get("name").asText()).isEqualTo("created");
        assertThatThrownBy(() -> mapper.readValue("{\"name\":null}", KnowledgeBaseCommandDTO.class))
                .hasStackTraceContaining("FIELD_SERVICE_SCOPE_DENIED");
        assertThatThrownBy(() -> mapper.readValue("{\"id\":\"1\"}", created.getClass()))
                .hasStackTraceContaining("FIELD_ACCESS_DENIED");
        authenticateService(YaoguangPermissionCodes.ADMIN);
        selectHandler(KnowledgeController.class, "replaceKnowledgeBase", new org.springframework.mock.web.MockHttpServletRequest());
        assertThat(mapper.readValue("{\"name\":null}", KnowledgeBaseCommandDTO.class).getName()).isNull();
        var managed = new top.egon.cola.component.yaoguang.admin.knowledge.domain.vo.KnowledgeBaseManagedVO().setName("managed");
        assertThat(mapper.readTree(mapper.writeValueAsString(managed)).get("name").asText()).isEqualTo("managed");
        assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal())
                .isInstanceOf(top.egon.cola.platform.tianquan.shoubing.contract.ServiceIdentityPrincipal.class);
    }

    @Test
    void serviceMultipartRequiresWriteScopeAndReturnsOnlyTheWriteResponseProjection() throws Exception {
        var manifest = manifest();
        var registry = registry(manifest);
        var fields = new PermissionFieldBindingGuard(registry, new CurrentRbac3User(),
                new PermissionServicePolicyGuard(registry, serviceClient(manifest, ARTIFACT), "yaoguang", CLOCK));
        var service = mock(KnowledgeService.class);
        var controller = new KnowledgeDocumentController(new KnowledgePermissionProjectionConverter(), service,
                new KnowledgeUploadReceiptConverter(), fields);
        var request = new MockMultipartHttpServletRequest();
        request.addFile(new MockMultipartFile("file", "test.txt", "text/plain", new byte[] {1}));
        selectHandler(KnowledgeDocumentController.class, "uploadKnowledgeDocument", request);
        MultipartFile file = mock(MultipartFile.class);
        authenticateService(YaoguangPermissionCodes.READ);
        assertThatThrownBy(() -> controller.uploadKnowledgeDocument("1", file, null, null, null, "valid-intent-key-1", request))
                .isInstanceOf(AuthorizationDeniedException.class).hasMessage("FIELD_SERVICE_SCOPE_DENIED");
        verifyNoInteractions(file, service);
        authenticateService(YaoguangPermissionCodes.WRITE);
        when(file.getOriginalFilename()).thenReturn("test.txt");
        when(file.getContentType()).thenReturn("text/plain");
        when(file.getBytes()).thenReturn(new byte[] {1});
        when(service.uploadDocument(isNull(), eq("1"), any(), eq("valid-intent-key-1"))).thenReturn(
                new top.egon.cola.component.yaoguang.admin.knowledge.domain.bo.KnowledgeUploadReceiptBO()
                        .setDocumentId("1").setRevisionId("2").setJobId("3")
                        .setStatus(top.egon.cola.component.yaoguang.admin.knowledge.domain.enums.KnowledgeJobStatusEnum.QUEUED));
        var response = controller.uploadKnowledgeDocument("1", file, null, null, null, "valid-intent-key-1", request);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        var mapper = new ObjectMapper().findAndRegisterModules().registerModule(new Rbac3FieldJacksonModule(
                new CurrentRbac3User(), SensitiveStrategyRegistry.defaults(), registry, fields));
        assertThat(mapper.readTree(mapper.writeValueAsString(response.getBody())).get("documentId").asText()).isEqualTo("1");
        verify(service).uploadDocument(isNull(), eq("1"), any(), eq("valid-intent-key-1"));
    }

    @Test
    void serviceFieldCannotUseAnotherBuildsOtherwisePermittedPolicy() throws Exception {
        var manifest = manifest();
        var registry = registry(manifest);
        var fields = new PermissionFieldBindingGuard(registry, new CurrentRbac3User(),
                new PermissionServicePolicyGuard(registry, serviceClient(manifest, "b".repeat(64)), "yaoguang", CLOCK));
        authenticateService(YaoguangPermissionCodes.WRITE);
        selectHandler(KnowledgeController.class, "createKnowledgeBase", new org.springframework.mock.web.MockHttpServletRequest());
        assertThatThrownBy(() -> fields.require(KnowledgeBaseCreateCommandDTO.class, new SubmittedFieldSet(Set.of("name")), Set.of("name")))
                .isInstanceOf(org.springframework.security.authorization.AuthorizationDeniedException.class);
    }

    @Test
    void persistenceCarriersRemainIndependentOfRequestFieldPermissions() throws Exception {
        var manifest = manifest();
        var registry = registry(manifest);
        var mapper = new ObjectMapper().findAndRegisterModules().registerModule(new Rbac3FieldJacksonModule(
                new CurrentRbac3User(), SensitiveStrategyRegistry.defaults(), registry,
                new PermissionFieldBindingGuard(registry, new CurrentRbac3User())));
        SecurityContextHolder.clearContext();
        assertThat(mapper.readTree(mapper.writeValueAsString(new KnowledgeMemberDTO().setActorId("30")
                .setRole(top.egon.cola.component.yaoguang.admin.knowledge.domain.enums.KnowledgeMemberRoleEnum.OWNER)))
                .get("actorId").asText()).isEqualTo("30");
        assertThat(mapper.readTree(mapper.writeValueAsString(new top.egon.cola.component.yaoguang.admin.wiki.domain.dto.WikiSourceDTO()
                .setDocumentRevisionId("1").setChunkId("2").setSourceHash("a".repeat(64))))
                .get("documentRevisionId").asText()).isEqualTo("1");
    }

    private top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient serviceClient(
            PermissionManifest manifest, String artifact) throws Exception {
        var client = mock(top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient.class);
        var digests = new PermissionManifestCanonicalizer().digests(manifest);
        var policy = new ServicePolicySnapshot(SCOPE, "1", "2",
                new RuntimePolicyBinding("yaoguang-java", "1", artifact, digests.policyDigest(), digests.manifestDigest()),
                manifest.resources().stream().map(PermissionManifest.ResourceDefinition::key).collect(java.util.stream.Collectors.toSet()),
                NOW.plusSeconds(30));
        when(client.fetchPolicy(eq("yaoguang"), any())).thenReturn(policy);
        return client;
    }

    private void authenticateService(String scope) {
        var principal = new top.egon.cola.platform.tianquan.shoubing.contract.ServiceIdentityPrincipal("publisher", "20", "publisher", "token-1",
                java.net.URI.create("https://api.example/yaoguang"), 1, Set.of(scope), "xingyuan", "publisher", "test", "credential-1",
                NOW.minusSeconds(10), NOW.plusSeconds(60), "publisher", top.egon.cola.platform.tianquan.shoubing.contract.ServiceTokenContext.TENANT);
        SecurityContextHolder.getContext().setAuthentication(new top.egon.cola.platform.tianquan.shoubing.starter.security.IdpAuthenticationToken(
                principal, List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("SCOPE_" + scope)),
                java.net.URI.create("https://idp.example/tenants/20")));
    }

    private void selectHandler(Class<?> controller, String name, org.springframework.mock.web.MockHttpServletRequest request) {
        Method method = Arrays.stream(controller.getDeclaredMethods()).filter(value -> value.getName().equals(name)).findFirst().orElseThrow();
        request.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE,
                new org.springframework.web.method.HandlerMethod(mock(controller), method));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
    }

    private top.egon.cola.platform.tianquan.jianshen.starter.autoconfigure.Rbac3StarterProperties.UserScopePolicyProperties userScopePolicy() {
        var policy = new top.egon.cola.platform.tianquan.jianshen.starter.autoconfigure.Rbac3StarterProperties.UserScopePolicyProperties();
        policy.setEnabled(true);
        policy.setPermissionScopes(Map.of(YaoguangPermissionCodes.READ, Set.of(YaoguangPermissionCodes.READ),
                YaoguangPermissionCodes.WRITE, Set.of(YaoguangPermissionCodes.WRITE),
                YaoguangPermissionCodes.ADMIN, Set.of(YaoguangPermissionCodes.ADMIN)));
        return policy;
    }

    private PermissionPolicyRegistry registry(PermissionManifest manifest) {
        return new PermissionPolicyRegistry(manifest, ARTIFACT, CLOCK, List.of(SCOPE));
    }

    private MappingJackson2HttpMessageConverter firstJsonReader(List<HttpMessageConverter<?>> converters, Class<?> type) {
        var reader = converters.stream().filter(value -> value.canRead(type, MediaType.APPLICATION_JSON)).findFirst().orElseThrow();
        assertThat(reader).isInstanceOf(MappingJackson2HttpMessageConverter.class);
        return (MappingJackson2HttpMessageConverter) reader;
    }

    private MockHttpInputMessage jsonInput(String body) {
        var input = new MockHttpInputMessage(body.getBytes(StandardCharsets.UTF_8));
        input.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return input;
    }

    private void assertRawTransportOrder(List<HttpMessageConverter<?>> converters, MappingJackson2HttpMessageConverter json) throws Exception {
        var string = converters.stream().filter(value -> value.canWrite(String.class, MediaType.APPLICATION_JSON)).findFirst().orElseThrow();
        var bytes = converters.stream().filter(value -> value.canWrite(byte[].class, MediaType.APPLICATION_OCTET_STREAM)).findFirst().orElseThrow();
        var stream = converters.stream().filter(value -> value.canWrite(org.springframework.core.io.InputStreamResource.class,
                MediaType.APPLICATION_OCTET_STREAM)).findFirst().orElseThrow();
        assertThat(string).isInstanceOf(org.springframework.http.converter.StringHttpMessageConverter.class);
        assertThat(bytes).isInstanceOf(org.springframework.http.converter.ByteArrayHttpMessageConverter.class);
        assertThat(stream).isInstanceOf(org.springframework.http.converter.ResourceHttpMessageConverter.class);
        assertThat(converters.indexOf(bytes)).isLessThan(converters.indexOf(string));
        assertThat(converters.indexOf(string)).isLessThan(converters.indexOf(stream));
        assertThat(converters.indexOf(stream)).isLessThan(converters.indexOf(json));
        var raw = new org.springframework.mock.http.MockHttpOutputMessage();
        ((org.springframework.http.converter.StringHttpMessageConverter) string).write("{\"ok\":true}", MediaType.APPLICATION_JSON, raw);
        assertThat(raw.getBodyAsString()).isEqualTo("{\"ok\":true}");
        var binary = new org.springframework.mock.http.MockHttpOutputMessage();
        ((org.springframework.http.converter.ByteArrayHttpMessageConverter) bytes).write(new byte[] {1, 2, 3}, MediaType.APPLICATION_OCTET_STREAM, binary);
        assertThat(binary.getBodyAsBytes()).containsExactly(1, 2, 3);
        var streamed = new org.springframework.mock.http.MockHttpOutputMessage();
        ((org.springframework.http.converter.ResourceHttpMessageConverter) stream).write(new org.springframework.core.io.InputStreamResource(
                new java.io.ByteArrayInputStream(new byte[] {4, 5, 6})), MediaType.APPLICATION_OCTET_STREAM, streamed);
        assertThat(streamed.getBodyAsBytes()).containsExactly(4, 5, 6);
    }

    private PermissionManifest manifest() throws Exception {
        var json = new ObjectMapper();
        var fragment = new PermissionManifestReader().read(json.readValue(Files.readString(
                Path.of("target/classes/META-INF/permissions/fragment-v1.json")), new TypeReference<Map<String, Object>>() { }));
        var producer = fragment.producer();
        // Test-local completion enables executor tests; deployable FULL assembly is verified separately from packaged JARs.
        return new PermissionManifest(fragment.schemaVersion(), fragment.application(),
                new PermissionManifest.Producer(producer.id(), producer.kind(), PermissionManifest.SnapshotMode.FULL,
                        producer.ownedKeyPrefixes(), producer.expectedModules(), producer.scannedModules(), false),
                fragment.artifact(), fragment.permissionDefinitions(), fragment.permissionReferences(), fragment.resources(),
                fragment.resourceReferences(), fragment.messages());
    }

    private void authenticate(PermissionManifest manifest, Set<String> permissions) {
        var snapshot = snapshot(manifest, permissions, "https://idp.example/tenants/20", NOW);
        SecurityContextHolder.getContext().setAuthentication(new Rbac3AuthenticationToken(new Rbac3UserDetails(USER, snapshot),
                permissions.stream().map(value -> new org.springframework.security.core.authority.SimpleGrantedAuthority("SCOPE_" + value)).toList()));
    }

    private static SystemAuthorizationSnapshot snapshot(PermissionManifest manifest, Set<String> permissions, String issuer, Instant now) {
        var digests = new PermissionManifestCanonicalizer().digests(manifest);
        var view = new EffectivePermissionSnapshot(issuer, USER.subject(), SCOPE, "1", "2", "3",
                new EffectivePermissionSnapshot.ActiveRoleContext("yaoguang", List.of("50"), List.of("50")),
                permissions.stream().sorted().toList(), now.plusSeconds(30));
        return new SystemAuthorizationSnapshot("20", USER.subject(), "60", "yaoguang", 2, 3, List.of("50"), null, null,
                permissions, manifest.resources().stream().map(PermissionManifest.ResourceDefinition::key).collect(java.util.stream.Collectors.toSet()),
                Map.of(), Map.of(), "checksum", now, view.snapshotExpiresAt(), view,
                new RuntimePolicyBinding("yaoguang-java", "1", ARTIFACT, digests.policyDigest(), digests.manifestDigest()));
    }
}
