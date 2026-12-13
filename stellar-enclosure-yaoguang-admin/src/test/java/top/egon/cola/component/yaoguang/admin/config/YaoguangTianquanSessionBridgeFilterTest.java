package top.egon.cola.component.yaoguang.admin.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorResolver;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanSessionBridgeFilter;
import top.egon.cola.component.yaoguang.admin.permission.YaoguangPermissionCodes;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.CatalogScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.DefinitionLifecycle;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionMode;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionRequirement;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceAccess;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.starter.cache.SingleFlightSnapshotLoader;
import top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionExecutionGuard;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionPolicyRegistry;
import top.egon.cola.platform.tianquan.jianshen.starter.security.CurrentRbac3User;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3UserDetails;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class YaoguangTianquanSessionBridgeFilterTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void bridgesOpaqueTianquanTokenWithDeploymentIdentityTenantAndShortCircuitsRbac3Client() throws Exception {
        CatalogScope configuredScope = new CatalogScope("82000001", "119667689788309504", "xingyuan", "yaoguang", "default", "test");
        PermissionPolicyRegistry registry = PermissionPolicyRegistry.load(
                new ObjectMapper().findAndRegisterModules(),
                "",
                Clock.systemUTC(),
                List.of(configuredScope),
                Set.of(),
                Set.of(),
                false);
        registry.registerRuntimeResource(new PermissionManifest.ResourceDefinition(
                "yaoguang.api.knowledge.listBases",
                ResourceType.API,
                Map.of("runtimeKey", "yaoguang.api.knowledge.listBases"),
                ResourceAccess.PROTECTED,
                new PermissionRequirement(PermissionMode.ALL, List.of(YaoguangPermissionCodes.READ)),
                null,
                List.of(PermissionManifest.PrincipalType.USER),
                List.of(),
                new PermissionManifest.I18nReference("yaoguang.permissions", "api.knowledge.listBases"),
                DefinitionLifecycle.ACTIVE));

        GatewayPersistenceProperties persistence = new GatewayPersistenceProperties()
                .setTenantId(119667689788309504L)
                .setIdentityTenantId(119667689788309504L)
                .setServiceUserId("stellar-test-yaoguang")
                .setExpectedSchemaVersion("20261129_001")
                .setExpectedSchemaSha256("98577ea91fe752565db4ea5bb49a2d6a1c77d0f52cc97a266480dc875e087940")
                .setManagedDdlEnabled(false);

        YaoguangTianquanActorResolver resolver = req ->
                new YaoguangTianquanActor(1L, "control", true, 1001L, "stellar-tester", Set.of("yaoguang"));

        YaoguangTianquanSessionBridgeFilter filter = new YaoguangTianquanSessionBridgeFilter(resolver, registry, persistence);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/yuheng/admin/knowledge-bases");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_opaque_test_token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        var bpp = GatewayAdminSecurityConfiguration.yaoguangTianquanSessionRbac3ClientPostProcessor();
        assertThat(bpp.getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE);
        Rbac3AuthorizationClient failingDelegate =
                (sys, id) -> { throw new AssertionError("Should not invoke legacy jianshen HTTP client for Tianquan session"); };
        var wrapped = (Rbac3AuthorizationClient)
                bpp.postProcessAfterInitialization(failingDelegate, "tenantAwareRbac3AuthorizationClient");
        var loader = new SingleFlightSnapshotLoader(wrapped, "yaoguang", Duration.ofSeconds(10), 100, Clock.systemUTC());
        var guard = new PermissionExecutionGuard(registry, new CurrentRbac3User(), loader);

        AtomicReference<Rbac3UserDetails> capturedUser = new AtomicReference<>();
        AtomicReference<String> capturedAuthHeader = new AtomicReference<>("UNSET");
        AtomicReference<Set<String>> capturedAuthorities = new AtomicReference<>();
        filter.doFilter(request, response, (req, res) -> {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes((jakarta.servlet.http.HttpServletRequest) req));
            try {
                capturedAuthHeader.set(((jakarta.servlet.http.HttpServletRequest) req).getHeader(HttpHeaders.AUTHORIZATION));
                var auth = SecurityContextHolder.getContext().getAuthentication();
                assertThat(auth).isNotNull();
                assertThat(auth.isAuthenticated()).isTrue();
                capturedAuthorities.set(auth.getAuthorities().stream()
                        .map(GrantedAuthority::getAuthority)
                        .collect(java.util.stream.Collectors.toSet()));
                Rbac3UserDetails user = (Rbac3UserDetails) auth.getPrincipal();
                capturedUser.set(user);
                var loadedSnapshot = loader.load(user.identity());
                assertThat(loadedSnapshot).isSameAs(user.snapshot());
                registry.requireActive(loadedSnapshot, "yaoguang.api.knowledge.listBases");
                var authorizedUser = guard.require("yaoguang.api.knowledge.listBases");
                assertThat(authorizedUser.tenantId()).isEqualTo("119667689788309504");
            } finally {
                RequestContextHolder.resetRequestAttributes();
            }
        });

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(capturedAuthHeader.get()).isNull();
        assertThat(capturedAuthorities.get()).contains(
                "SCOPE_yuheng:knowledge:read",
                "SCOPE_yuheng:knowledge:write",
                "SCOPE_yuheng:knowledge:admin",
                "CAP_yuheng:knowledge:read",
                "CAP_yuheng:knowledge:write",
                "CAP_yuheng:knowledge:admin"
        );
        Rbac3UserDetails user = capturedUser.get();
        assertThat(user).isNotNull();
        assertThat(user.tenantId()).isEqualTo("119667689788309504");
        assertThat(user.identitySub()).isEqualTo("stellar-tester");
        assertThat(user.snapshot().permissionSnapshot().catalogScope().tenantId()).isEqualTo("119667689788309504");
        assertThat(YaoguangTianquanSessionBridgeFilter.getBridgedSnapshot(user.identity().tokenId())).isNull();
    }

    @Test
    void skipsJwtBearerTokensAndRejectsUnsubscribedTenants() throws Exception {
        YaoguangTianquanActorResolver resolver = req ->
                new YaoguangTianquanActor(2L, "test1", false, 2002L, "alice", Set.of("tianshu"));
        YaoguangTianquanSessionBridgeFilter filter = new YaoguangTianquanSessionBridgeFilter(resolver, null, null);

        MockHttpServletRequest jwtRequest = new MockHttpServletRequest("GET", "/api/v1/yuheng/admin/knowledge-bases");
        jwtRequest.addHeader(HttpHeaders.AUTHORIZATION, "Bearer header.payload.signature");
        MockHttpServletResponse jwtResponse = new MockHttpServletResponse();
        MockFilterChain jwtChain = new MockFilterChain();
        filter.doFilter(jwtRequest, jwtResponse, jwtChain);
        assertThat(jwtChain.getRequest()).isSameAs(jwtRequest);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        MockHttpServletRequest opaqueRequest = new MockHttpServletRequest("GET", "/api/v1/yuheng/admin/knowledge-bases");
        opaqueRequest.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_unsubscribed_token");
        MockHttpServletResponse opaqueResponse = new MockHttpServletResponse();
        MockFilterChain opaqueChain = new MockFilterChain();
        filter.doFilter(opaqueRequest, opaqueResponse, opaqueChain);
        assertThat(opaqueResponse.getStatus()).isEqualTo(403);
        assertThat(opaqueChain.getRequest()).isNull();
    }

    @Test
    void verifiesTianquanUserJwtLocallyViaSessionStoreWithoutHttpCallback() throws Exception {
        var kpGen = java.security.KeyPairGenerator.getInstance("RSA");
        kpGen.initialize(2048);
        var kp = kpGen.generateKeyPair();
        var pub = (java.security.interfaces.RSAPublicKey) kp.getPublic();
        var priv = (java.security.interfaces.RSAPrivateKey) kp.getPrivate();

        var props = new top.egon.cola.platform.tianquan.auth.starter.TianquanAuthProperties();
        props.setIssuer("https://tianquan.stellar.internal");
        var sessionStore = new top.egon.cola.platform.tianquan.auth.starter.InMemoryTianquanSessionStore();
        var verifier = new top.egon.cola.platform.tianquan.auth.starter.TianquanJwtVerifier(
                props, sessionStore, () -> java.util.Map.of("kid-1", pub), Clock.systemUTC());

        java.time.Instant now = java.time.Instant.now();
        sessionStore.saveSession(1L, 1001L, "web",
                new top.egon.cola.platform.tianquan.auth.starter.TianquanSessionRecordVO(
                        "sid-y1", "at-y1", null, 0L, "rt-y1", null, 0L,
                        now.plusSeconds(900).toString(), now.plusSeconds(86400).toString(), now.toString(),
                        "127.0.0.1", "Test", "control", "stellar-tester", true, 10L, 1L),
                86400L);

        var userJwt = new com.nimbusds.jwt.SignedJWT(
                new com.nimbusds.jose.JWSHeader.Builder(com.nimbusds.jose.JWSAlgorithm.RS256)
                        .keyID("kid-1").type(new com.nimbusds.jose.JOSEObjectType("at+jwt")).build(),
                new com.nimbusds.jwt.JWTClaimsSet.Builder()
                        .issuer("https://tianquan.stellar.internal")
                        .subject("1001")
                        .jwtID("at-y1")
                        .issueTime(java.util.Date.from(now))
                        .expirationTime(java.util.Date.from(now.plusSeconds(900)))
                        .claim("sub_type", "USER")
                        .claim("tid", 1L)
                        .claim("tcode", "control")
                        .claim("ch", "web")
                        .claim("sid", "sid-y1")
                        .claim("uname", "stellar-tester")
                        .claim("sa", true)
                        .build());
        userJwt.sign(new com.nimbusds.jose.crypto.RSASSASigner(priv));

        YaoguangTianquanActorResolver failingResolver = req -> {
            throw new AssertionError("HTTP actorResolver must NOT be invoked for Tianquan JWT");
        };
        YaoguangTianquanSessionBridgeFilter filter = new YaoguangTianquanSessionBridgeFilter(
                failingResolver, null, null, verifier);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/yuheng/admin/knowledge-bases");
        req.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt.serialize());
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicReference<Rbac3UserDetails> seen = new AtomicReference<>();
        filter.doFilter(req, res, (innerReq, innerRes) ->
                seen.set((Rbac3UserDetails) SecurityContextHolder.getContext().getAuthentication().getPrincipal()));
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(seen.get().identitySub()).isEqualTo("stellar-tester");
    }
}
