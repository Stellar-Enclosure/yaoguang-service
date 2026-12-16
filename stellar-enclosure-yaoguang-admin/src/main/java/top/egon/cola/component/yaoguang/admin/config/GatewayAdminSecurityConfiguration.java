package top.egon.cola.component.yaoguang.admin.config;


import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpSecurityObservationFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorResolver;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanSessionBridgeFilter;
import top.egon.cola.platform.tianquan.auth.starter.TianquanJwtVerifier;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeProvider;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanHttpDataScopeClient;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;
import top.egon.cola.platform.tianquan.jianshen.starter.permission.PermissionPolicyRegistry;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpBearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpEndpointAuthenticationPolicy;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3BearerAuthenticationFilter;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 中文说明：{@code GatewayAdminSecurityConfiguration} 是配置类，位于当前 Gateway 模块的相关包中，负责网关管理端安全配置相关的职责与边界。
 * English summary: {@code GatewayAdminSecurityConfiguration} is a gateway admin security configuration configuration in the current Gateway module; it owns the gateway admin security configuration-related responsibility and boundary.
 *
 * 用法 / Usage: 通过 Spring 容器或上层组件使用该类型；/ Use this type through the Spring container or an enclosing component; its public contract is the supported extension and invocation boundary.
 */
@Slf4j
@Configuration(value = "gatewayAdminSecurityConfiguration", proxyBeanMethods = false)
@EnableMethodSecurity
public class GatewayAdminSecurityConfiguration {
    private static final String KNOWLEDGE_BASES = "/api/v1/yuheng/admin/knowledge-bases/**";
    private static final String KNOWLEDGE_JOBS = "/api/v1/yuheng/admin/knowledge-jobs/**";

    /** Allows the management API to serve both Tianquan-Jianshen users and scoped publishers. */
    @Bean("gatewayAdminEndpointAuthenticationPolicy")
    public IdpEndpointAuthenticationPolicy
            gatewayAdminEndpointAuthenticationPolicy() {
        return new IdpEndpointAuthenticationPolicy(
                List.of("/actuator/prometheus"),
                List.of(),
                List.of(KNOWLEDGE_BASES, KNOWLEDGE_JOBS),
                true
        );
    }

    /**
     * Creates the narrow SERVICE-scope adapter used by Gateway Admin control-plane calls.
     *
     * @return service-scope authority adapter
     */
    @Bean("gatewayAdminServiceAuthorityFilter")
    public GatewayAdminServiceAuthorityFilter gatewayAdminServiceAuthorityFilter() {
        return new GatewayAdminServiceAuthorityFilter();
    }

    @Bean("yaoguangPublicCorsConfigurationSource")
    CorsConfigurationSource yaoguangPublicCorsConfigurationSource(@Qualifier("environment") Environment environment) {
        List<String> origins = Binder.get(environment)
                .bind("yaoguang.public-http.allowed-origins", Bindable.listOf(String.class)).orElseGet(List::of);
        boolean local = environment.matchesProfiles("local | test");
        List<String> approved = origins.stream().map(origin -> exactOrigin(origin, local)).distinct().toList();
        var business = new CorsConfiguration();
        business.setAllowedOrigins(approved);
        business.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE"));
        business.setAllowedHeaders(List.of(
                HttpHeaders.AUTHORIZATION,
                HttpHeaders.CONTENT_TYPE,
                "Idempotency-Key",
                "X-Yuheng-Contract-Version",
                "traceparent",
                "tracestate"));
        business.setExposedHeaders(List.of(HttpHeaders.LOCATION, HttpHeaders.RETRY_AFTER, "X-Egon-Request-Id"));
        business.setAllowCredentials(false);
        var permissionReads = new CorsConfiguration(business);
        permissionReads.setAllowedMethods(List.of("GET"));
        permissionReads.setAllowedHeaders(List.of(
                HttpHeaders.AUTHORIZATION,
                "X-Yuheng-Contract-Version",
                "traceparent",
                "tracestate"));

        var routes = new UrlBasedCorsConfigurationSource();
        routes.registerCorsConfiguration(KNOWLEDGE_BASES, business);
        routes.registerCorsConfiguration(KNOWLEDGE_JOBS, business);
        routes.registerCorsConfiguration("/api/v1/yaoguang/auth/bootstrap", permissionReads);
        routes.registerCorsConfiguration("/api/v1/authorization/effective-permissions", permissionReads);
        routes.registerCorsConfiguration("/api/v1/authorization/field-catalog", permissionReads);
        routes.registerCorsConfiguration("/**", new CorsConfiguration());
        return routes;
    }

    private static String exactOrigin(String value, boolean local) {
        URI origin;
        try {
            origin = URI.create(value);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("YAOGUANG_CORS_ORIGIN_INVALID");
        }
        String host = origin.getHost();
        String authority = host + (origin.getPort() < 0 ? "" : ":" + origin.getPort());
        boolean loopbackHttp = local && "http".equals(origin.getScheme()) && host != null
                && List.of("localhost", "127.0.0.1", "[::1]").contains(host);
        if (host == null || !"https".equals(origin.getScheme()) && !loopbackHttp || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null || origin.getRawFragment() != null || !origin.getRawPath().isEmpty()
                || origin.getPort() == 0 || origin.getPort() > 65535
                || !authority.equals(origin.getRawAuthority()) || !origin.toASCIIString().equals(value)) {
            throw new IllegalArgumentException("YAOGUANG_CORS_ORIGIN_INVALID");
        }
        return value;
    }

    /**
     * 中文说明：执行 网关管理端安全过滤器Chain 操作；该方法是 {@code GatewayAdminSecurityConfiguration} 的调用入口，负责根据输入完成对应的运行时、管理面或协议处理。
     * English summary: Executes the gateway admin security filter chain operation; this method is the invocation entry point on {@code GatewayAdminSecurityConfiguration} and performs the corresponding runtime, management, or protocol work.
     *
     * 用法 / Usage: 调用方式 / Usage: {@code GatewayAdminSecurityConfiguration.gatewayAdminSecurityFilterChain(...)}。调用方应准备合法参数并处理返回值或异常；/ Call it with valid arguments and handle the return value or exception according to the owning component's lifecycle.
     * @param http 参数 http；parameter http。
     * @param objectMapper 参数 object映射器；parameter object mapper。
     * @param idpFilters 参数 idpFilters；parameter idp filters。
     * @param rbac3Filters 参数 rbac3Filters；parameter rbac3 filters。
     * @return 返回 网关管理端安全过滤器Chain 的处理结果；returns the result of the operation.
     */
    @Bean("gatewayAdminSecurityFilterChain")
    public SecurityFilterChain gatewayAdminSecurityFilterChain(
            HttpSecurity http,
            @Qualifier("jacksonObjectMapper") ObjectMapper objectMapper,
            @Qualifier("yaoguangPublicCorsConfigurationSource") CorsConfigurationSource corsSource,
            @Qualifier("idpBearerAuthenticationFilter") ObjectProvider<IdpBearerAuthenticationFilter> idpFilters,
            @Qualifier("rbac3BearerAuthenticationFilter") ObjectProvider<Rbac3BearerAuthenticationFilter> rbac3Filters,
            @Qualifier("gatewayAdminServiceAuthorityFilter") ObjectProvider<GatewayAdminServiceAuthorityFilter> serviceAuthorityFilters,
            @Qualifier("idpSecurityObservationFilter") ObjectProvider<IdpSecurityObservationFilter> observations,
            ObjectProvider<YaoguangTianquanActorResolver> tianquanActorResolvers,
            ObjectProvider<PermissionPolicyRegistry> policyRegistries,
            ObjectProvider<GatewayPersistenceProperties> persistencePropertiesProvider,
            ObjectProvider<TianquanJwtVerifier> tianquanJwtVerifiers,
            ObjectProvider<TianquanDataScopeProvider> tianquanDataScopeProviders)
            throws Exception {
        IdpBearerAuthenticationFilter idpFilter = idpFilters.getIfAvailable();
        Rbac3BearerAuthenticationFilter rbac3Filter = rbac3Filters.getIfAvailable();
        GatewayAdminServiceAuthorityFilter serviceAuthorityFilter =
                serviceAuthorityFilters.getIfAvailable();
        http
                .csrf(csrf -> csrf.disable())
                .cors(cors -> cors.configurationSource(corsSource))
                .sessionManagement(session -> session.sessionCreationPolicy(
                        SessionCreationPolicy.STATELESS
                ))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus").permitAll()
                        .anyRequest().authenticated()
                )
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, error) ->
                                writeSecurityError(request, response, objectMapper,
                                        HttpServletResponse.SC_UNAUTHORIZED,
                                        "YUHENG_ADMIN_AUTHENTICATION_REQUIRED"))
                        .accessDeniedHandler((request, response, error) ->
                                writeSecurityError(request, response, objectMapper,
                                        HttpServletResponse.SC_FORBIDDEN,
                                        "YUHENG_ADMIN_CAPABILITY_REQUIRED")));
        if (idpFilter != null && rbac3Filter != null
                && serviceAuthorityFilter != null) {
            http.addFilterBefore(idpFilter, AnonymousAuthenticationFilter.class);
            var tianquanActorResolver = tianquanActorResolvers.getIfAvailable();
            var tianquanJwtVerifier = tianquanJwtVerifiers.getIfAvailable();
            var tianquanDataScopeProvider = tianquanDataScopeProviders.getIfAvailable();
            if (tianquanActorResolver != null || tianquanJwtVerifier != null) {
                http.addFilterBefore(
                        new YaoguangTianquanSessionBridgeFilter(
                                tianquanActorResolver,
                                policyRegistries.getIfAvailable(),
                                persistencePropertiesProvider.getIfAvailable(),
                                tianquanJwtVerifier,
                                tianquanDataScopeProvider),
                        IdpBearerAuthenticationFilter.class);
            }
            var observation = observations.getIfAvailable();
            if (observation != null) { http.addFilterBefore(observation, IdpBearerAuthenticationFilter.class); }
            http.addFilterAfter(
                    serviceAuthorityFilter,
                    IdpBearerAuthenticationFilter.class);
            http.addFilterAfter(
                    rbac3Filter,
                    GatewayAdminServiceAuthorityFilter.class);
        } else {
            throw new IllegalStateException(
                    "Tianquan-Shoubing, Gateway service, and Tianquan-Jianshen authentication filters must be configured together");
        }
        return http.build();
    }

    @Bean("yaoguangTianquanDataScopeProviderPostProcessor")
    @org.springframework.context.annotation.Role(org.springframework.beans.factory.config.BeanDefinition.ROLE_INFRASTRUCTURE)
    static TianquanDataScopeProviderPostProcessor yaoguangTianquanDataScopeProviderPostProcessor(
            ObjectProvider<TianquanJwtVerifier> tianquanJwtVerifiers) {
        return new TianquanDataScopeProviderPostProcessor(tianquanJwtVerifiers);
    }

    static final class TianquanDataScopeProviderPostProcessor
            implements org.springframework.beans.factory.config.BeanPostProcessor,
            org.springframework.core.PriorityOrdered {
        private final ObjectProvider<TianquanJwtVerifier> jwtVerifierProvider;

        TianquanDataScopeProviderPostProcessor(ObjectProvider<TianquanJwtVerifier> jwtVerifierProvider) {
            this.jwtVerifierProvider = jwtVerifierProvider;
        }

        @Override
        public int getOrder() {
            return org.springframework.core.Ordered.HIGHEST_PRECEDENCE;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof TianquanHttpDataScopeClient delegate) {
                return new LegacyJwtSkippingDataScopeProvider(delegate, jwtVerifierProvider);
            }
            return bean;
        }
    }

    private static final class LegacyJwtSkippingDataScopeProvider implements TianquanDataScopeProvider {
        private final TianquanDataScopeProvider delegate;
        private final ObjectProvider<TianquanJwtVerifier> jwtVerifierProvider;

        LegacyJwtSkippingDataScopeProvider(
                TianquanDataScopeProvider delegate,
                ObjectProvider<TianquanJwtVerifier> jwtVerifierProvider) {
            this.delegate = delegate;
            this.jwtVerifierProvider = jwtVerifierProvider;
        }

        @Override
        public Optional<TianquanMeDataScopeVO> load(String rawBearerToken, String appCode) {
            if (rawBearerToken == null || rawBearerToken.isBlank()) {
                return Optional.empty();
            }
            String token = rawBearerToken.trim();
            if (token.regionMatches(true, 0, "Bearer ", 0, 7)) {
                token = token.substring(7).trim();
            }
            if (token.indexOf('.') >= 0) {
                TianquanJwtVerifier verifier = jwtVerifierProvider.getIfAvailable();
                if (verifier != null && !verifier.isTianquanJwt(token)) {
                    return Optional.empty();
                }
            }
            return delegate.load(rawBearerToken, appCode);
        }

        @Override
        public void invalidateCache() {
            delegate.invalidateCache();
        }
    }

    @Bean("yaoguangTianquanSessionRbac3ClientPostProcessor")
    @org.springframework.context.annotation.Role(org.springframework.beans.factory.config.BeanDefinition.ROLE_INFRASTRUCTURE)
    static TianquanSessionRbac3ClientPostProcessor yaoguangTianquanSessionRbac3ClientPostProcessor() {
        return new TianquanSessionRbac3ClientPostProcessor();
    }

    static final class TianquanSessionRbac3ClientPostProcessor
            implements org.springframework.beans.factory.config.BeanPostProcessor,
            org.springframework.core.PriorityOrdered {
        private static final org.slf4j.Logger LOG =
                org.slf4j.LoggerFactory.getLogger(TianquanSessionRbac3ClientPostProcessor.class);

        @Override
        public int getOrder() {
            return org.springframework.core.Ordered.HIGHEST_PRECEDENCE;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient delegate
                    && !(bean instanceof TianquanSessionAwareRbac3Client)) {
                LOG.info("Wrapped Rbac3AuthorizationClient [{}] with TianquanSessionAwareRbac3Client", beanName);
                return new TianquanSessionAwareRbac3Client(delegate);
            }
            return bean;
        }
    }

    private static final class TianquanSessionAwareRbac3Client
            implements top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient {
        private final top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient delegate;

        TianquanSessionAwareRbac3Client(
                top.egon.cola.platform.tianquan.jianshen.starter.client.Rbac3AuthorizationClient delegate) {
            this.delegate = delegate;
        }

        private top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot bridgedSnapshot(
                top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal identity) {
            if (identity == null || identity.tokenId() == null
                    || !identity.tokenId().startsWith(YaoguangTianquanSessionBridgeFilter.TOKEN_ID_PREFIX)) {
                return null;
            }
            var snapshot = YaoguangTianquanSessionBridgeFilter.getBridgedSnapshot(identity.tokenId());
            if (snapshot != null) {
                return snapshot;
            }
            var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()
                    && auth.getPrincipal() instanceof top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3UserDetails user
                    && identity.equals(user.identity())) {
                return user.snapshot();
            }
            return null;
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot fetch(
                String systemCode,
                top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal identity) throws InterruptedException {
            var bridged = bridgedSnapshot(identity);
            return bridged != null ? bridged : delegate.fetch(systemCode, identity);
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot fetch(
                String systemCode,
                top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal identity,
                String requestId) throws InterruptedException {
            var bridged = bridgedSnapshot(identity);
            return bridged != null ? bridged : delegate.fetch(systemCode, identity, requestId);
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot fetchCurrentPermission(
                String systemCode,
                top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal identity,
                String userAccessToken,
                java.time.Duration timeout) throws InterruptedException {
            var bridged = bridgedSnapshot(identity);
            return bridged != null ? bridged : delegate.fetchCurrentPermission(systemCode, identity, userAccessToken, timeout);
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.ServicePolicySnapshot fetchPolicy(
                String systemCode,
                top.egon.cola.platform.tianquan.shoubing.contract.ServiceIdentityPrincipal principal) throws InterruptedException {
            return delegate.fetchPolicy(systemCode, principal);
        }

        @Override
        public top.egon.cola.platform.tianquan.jianshen.contract.authorization.SystemAuthorizationSnapshot fetchDelegated(
                String systemCode, String tenantId, String subject) throws InterruptedException {
            return delegate.fetchDelegated(systemCode, tenantId, subject);
        }
    }

    /**
     * 中文说明：执行 write安全Error 操作；该方法是 {@code GatewayAdminSecurityConfiguration} 的调用入口，负责根据输入完成对应的运行时、管理面或协议处理。
     * English summary: Executes the write security error operation; this method is the invocation entry point on {@code GatewayAdminSecurityConfiguration} and performs the corresponding runtime, management, or protocol work.
     *
     * 用法 / Usage: 调用方式 / Usage: {@code GatewayAdminSecurityConfiguration.writeSecurityError(...)}。调用方应准备合法参数并处理返回值或异常；/ Call it with valid arguments and handle the return value or exception according to the owning component's lifecycle.
     * @param response 参数 响应；parameter response。
     * @param objectMapper 参数 object映射器；parameter object mapper。
     * @param status 参数 status；parameter status。
     * @param code 参数 code；parameter code。
     */
    static void writeSecurityError(
            HttpServletRequest request,
            HttpServletResponse response,
            ObjectMapper objectMapper,
            int status,
            String code) throws IOException {
        boolean delivered = status == HttpServletResponse.SC_UNAUTHORIZED
                ? IdpSecurityObservationFilter.beforeAuthenticationFailure(request) : IdpSecurityObservationFilter.beforeAuthorizationDenied(request);
        response.setStatus(delivered ? status : HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setHeader("Cache-Control", "no-store");
        if (delivered && status == HttpServletResponse.SC_UNAUTHORIZED) { response.setHeader("WWW-Authenticate", "Bearer"); }
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), Map.of(
                "code", delivered ? code : "OAUTH_AUDIT_DELIVERY_UNAVAILABLE",
                "message", delivered ? code : "OAUTH_AUDIT_DELIVERY_UNAVAILABLE",
                "timestamp", Instant.now().toString()
        ));
    }
    @Bean("gatewayAdminAuditReadinessHealthIndicator")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix = "egon.cola.platform.tianquan.shoubing.usage-observation", name = "enabled", havingValue = "true")
    org.springframework.boot.health.contributor.HealthIndicator gatewayAdminAuditReadinessHealthIndicator(
            @Qualifier("idpSecurityAuditReady") java.util.function.BooleanSupplier ready) {
        return () -> ready.getAsBoolean() ? org.springframework.boot.health.contributor.Health.up().build()
                : org.springframework.boot.health.contributor.Health.down().build();
    }

    @Bean("gatewayAdminIdentityStartupGuard")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix = "egon.cola.platform.tianquan.shoubing.usage-observation", name = "enabled", havingValue = "true")
    Object gatewayAdminIdentityStartupGuard(@Qualifier("environment") org.springframework.core.env.Environment environment,
            @Qualifier("idpStarterProperties") top.egon.cola.platform.tianquan.shoubing.starter.autoconfigure.IdpStarterProperties properties,
            @Qualifier("idpSecurityAuditReady") java.util.function.BooleanSupplier ready) {
        properties.validate();
        if (!ready.getAsBoolean() || !properties.isMultiIssuerConfigured()
                || environment.getProperty("server.ssl.enabled", Boolean.class, false)
                || environment.getProperty("server.http2.enabled", Boolean.class, false)
                || !"none".equalsIgnoreCase(environment.getProperty("server.forward-headers-strategy", "none"))) {
            throw new IllegalStateException("OAUTH_HOST_SECURITY_NOT_READY");
        }
        if (properties.getTrustedIssuers().values().stream().anyMatch(issuer -> !issuer.getIssuer().startsWith("https://") || !issuer.getJwksUri().startsWith("https://"))
                || !"https".equalsIgnoreCase(properties.getResourceUri().getScheme())
                || !environment.getProperty("egon.cola.platform.tianquan.jianshen.authorization.endpoint", "").startsWith("https://")) {
            throw new IllegalStateException("OAUTH_HOST_TLS_REQUIRED");
        }
        return Boolean.TRUE;
    }

}
