package top.egon.cola.component.yaoguang.admin.config;

import static top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties.PATH;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties;
import top.egon.cola.component.yaoguang.admin.file.controller.PortalAvatarEndpoint;
import top.egon.cola.component.yaoguang.admin.file.converter.PortalAvatarReceiptConverter;
import top.egon.cola.component.yaoguang.admin.file.service.PortalAvatarService;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpAuthenticationToken;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpBearerAuthenticationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpEndpointAuthenticationPolicy;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpJwtVerifier;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpObservedVerificationComponent;
import top.egon.cola.platform.tianquan.shoubing.starter.security.IdpSecurityObservationFilter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.TenantIssuerAuthenticationManagerComponent;
import top.egon.cola.platform.tianquan.shoubing.starter.security.VerifiedPrincipalConverter;
import top.egon.cola.platform.tianquan.shoubing.starter.security.impl.DatabaseOAuthRevocationReader;
import top.egon.cola.platform.tianquan.shoubing.starter.state.IdentityAuthorityClientResolver;

@Configuration(value = "portalAvatarSecurityConfiguration", proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "yaoguang.portal-avatar", name = "enabled", havingValue = "true")
public class PortalAvatarSecurityConfiguration {

    @Bean("portalAvatarSecurityFilterChain")
    @Order(3)
    SecurityFilterChain portalAvatarSecurityFilterChain(HttpSecurity http,
            @Qualifier(PortalAvatarProperties.BEAN_NAME) PortalAvatarProperties properties,
            @Qualifier("idpClock") Clock clock,
            @Qualifier("tenantIssuerAuthenticationManagerComponent") TenantIssuerAuthenticationManagerComponent issuers,
            @Qualifier("identityAuthorityClientResolver") IdentityAuthorityClientResolver authority,
            @Qualifier("verifiedPrincipalConverter") VerifiedPrincipalConverter converter,
            @Qualifier("idpObservedVerificationComponent") IdpObservedVerificationComponent observations,
            @Qualifier("portalAvatarService") PortalAvatarService avatars,
            @Qualifier("portalAvatarReceiptConverterImpl") PortalAvatarReceiptConverter receiptConverter,
            @Qualifier("gatewayPersistenceContextComponent") GatewayPersistenceContextComponent persistence,
            @Qualifier("jacksonObjectMapper") ObjectMapper mapper) throws Exception {
        var verifier = IdpJwtVerifier.createDatabaseConfigured(properties.resource(), clock, issuers,
                new DatabaseOAuthRevocationReader(authority, properties.resource()), converter, observations);
        var bearer = new IdpBearerAuthenticationFilter(verifier, mapper);
        var observationFilter = new IdpSecurityObservationFilter(observations, new IdpEndpointAuthenticationPolicy());
        var endpoint = new PortalAvatarEndpoint(avatars, receiptConverter, persistence, mapper);
        return chain(http, properties, bearer, observationFilter, endpoint, mapper);
    }

    static SecurityFilterChain chain(HttpSecurity http, PortalAvatarProperties properties,
            IdpBearerAuthenticationFilter bearer, IdpSecurityObservationFilter observationFilter,
            PortalAvatarEndpoint endpoint, ObjectMapper mapper) throws Exception {
        return http.securityMatcher(PATH, PATH + "/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(bearer, AnonymousAuthenticationFilter.class)
                .addFilterBefore(observationFilter, IdpBearerAuthenticationFilter.class)
                .addFilterAfter(endpoint, AuthorizationFilter.class)
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.POST, PATH)
                        .access((authentication, request) -> new AuthorizationDecision(allowed(authentication.get(), properties)))
                        .requestMatchers(HttpMethod.GET, PATH + "/{fileId}")
                        .access((authentication, request) -> new AuthorizationDecision(allowed(authentication.get(), properties)))
                        .anyRequest().denyAll())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, failure) -> GatewayAdminSecurityConfiguration.writeSecurityError(
                                request, response, mapper, HttpServletResponse.SC_UNAUTHORIZED, "PORTAL_AVATAR_AUTHENTICATION_REQUIRED"))
                        .accessDeniedHandler((request, response, failure) -> GatewayAdminSecurityConfiguration.writeSecurityError(
                                request, response, mapper, HttpServletResponse.SC_FORBIDDEN, "PORTAL_AVATAR_ACCESS_DENIED")))
                .build();
    }

    private static boolean allowed(Authentication authentication, PortalAvatarProperties properties) {
        return authentication instanceof IdpAuthenticationToken token && token.isAuthenticated()
                && token.getPrincipal() instanceof IdentityPrincipal identity
                && properties.issuer().equals(token.verifiedIssuer())
                && properties.tenantId().equals(identity.tenantId())
                && identity.audience().equals(Set.of(properties.resource().toASCIIString()))
                && token.getAuthorities().stream().anyMatch(authority -> "SCOPE_portal:entry".equals(authority.getAuthority()));
    }
}
