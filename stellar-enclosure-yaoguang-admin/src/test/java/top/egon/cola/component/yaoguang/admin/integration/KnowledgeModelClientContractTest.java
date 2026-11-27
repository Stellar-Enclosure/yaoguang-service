package top.egon.cola.component.yaoguang.admin.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.yaoguang.admin.config.properties.KnowledgeModelClientProperties;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.bo.KnowledgeBaseBO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.enums.KnowledgeEgressPolicyEnum;
import top.egon.cola.component.yaoguang.admin.knowledge.repository.KnowledgeRepository;
import top.egon.cola.component.yaoguang.admin.knowledge.service.impl.KnowledgeModelClientServiceImpl;

import java.io.ByteArrayInputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.net.URI;
import java.time.Instant;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceProperties;
import top.egon.cola.platform.tianquan.shoubing.contract.ServiceTokenContext;
import top.egon.cola.platform.tianquan.shoubing.starter.autoconfigure.IdpStarterProperties;
import top.egon.cola.platform.tianquan.shoubing.starter.client.IdpServiceOAuth2Client;
import top.egon.cola.platform.tianquan.shoubing.starter.client.IdpServiceTokenRequest;
import top.egon.cola.platform.tianquan.shoubing.starter.client.IdpTransportBindingRegistry;
import top.egon.cola.platform.tianquan.shoubing.starter.client.IdpTransportBindingVO;
import top.egon.cola.platform.tianquan.shoubing.starter.client.ServiceAuthorizationKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.eq;

class KnowledgeModelClientContractTest {
    @TempDir
    Path directory;

    @Test
    void modelPoliciesUseOnlyTheConfiguredGatewayAndRejectExtraUpstreamFields() throws Exception {
        var http = mock(HttpClient.class);
        var client = client(http, mock(KnowledgeRepository.class));
        var response = response("[{\"modelKey\":\"chat-main\",\"kind\":\"CHAT\",\"protocols\":[\"OPENAI_CHAT\"],"
                + "\"revision\":2,\"dimensions\":null,\"embeddingSpaceId\":null,\"allRoutesEnabled\":true,\"deployments\":[\"LOCAL\"]}]");
        doReturn(response).when(http).send(any(), any());
        assertThat(client.describeModels(List.of("chat-main"))).singleElement()
                .satisfies(policy -> assertThat(policy.getRevision()).isEqualTo(2));
        var request = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).send(request.capture(), any());
        assertThat(request.getValue().uri().toString()).isEqualTo("https://gateway.invalid/v1/model-policies?model=chat-main");
        assertThat(request.getValue().method()).isEqualTo("GET");
        assertThat(request.getValue().headers().firstValue("Authorization")).isPresent();

        doReturn(response("[{\"modelKey\":\"chat-main\",\"baseUrl\":\"https://provider.invalid\"}]"))
                .when(http).send(any(), any());
        assertThatThrownBy(() -> client.describeModels(List.of("chat-main")))
                .isInstanceOfSatisfying(CommonException.class, error -> assertThat(error.getCode()).isEqualTo(503));
    }

    @Test
    void chatRequestsCarryTheStoredEgressLimitWithoutChangingTheNativeBody() throws Exception {
        var http = mock(HttpClient.class);
        var repository = mock(KnowledgeRepository.class);
        when(repository.findBase("7001")).thenReturn(Optional.of(new KnowledgeBaseBO().setId("7001")
                .setChatModel("chat-main").setEgressPolicy(KnowledgeEgressPolicyEnum.LOCAL_ONLY)));
        var client = client(http, repository);
        doReturn(response("{\"choices\":[{\"message\":{\"content\":\"answer\"}}]}"))
                .when(http).send(any(), any());
        assertThat(client.generate("7001", "question", 32)).isEqualTo("answer");
        var request = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).send(request.capture(), any());
        assertThat(request.getValue().uri().getPath()).isEqualTo("/v1/chat/completions");
        assertThat(request.getValue().headers().firstValue("X-Egon-Llm-Egress-Policy")).contains("LOCAL_ONLY");
    }

    @Test
    void managedPolicyRequestsFreezeTheInternalRouteBeforeNativeTokenAcquisition() throws Exception {
        var http = mock(HttpClient.class);
        var oauth = oauth();
        var bindings = bindings();
        var client = managedClient(http, oauth, bindings, mock(KnowledgeRepository.class));
        doReturn(response("[{\"modelKey\":\"chat-main\",\"kind\":\"CHAT\",\"protocols\":[\"OPENAI_CHAT\"],"
                + "\"revision\":2,\"dimensions\":null,\"embeddingSpaceId\":null,\"allRoutesEnabled\":true,\"deployments\":[\"LOCAL\"]}]"))
                .when(http).send(any(), any());
        try (var ignored = MDC.putCloseable("tenantId", "20")) {
            assertThat(client.describeModels(List.of("chat-main"))).hasSize(1);
        }
        var sent = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).send(sent.capture(), any());
        assertThat(sent.getValue().uri().toString()).isEqualTo("http://model-access-service.stellar-apps-test.svc.cluster.local:8080/v1/model-policies?model=chat-main");
        var token = org.mockito.ArgumentCaptor.forClass(IdpServiceTokenRequest.class);
        verify(oauth).authorizeBounded(token.capture(), eq("https://idp.invalid/tenants/20"), any());
        assertThat(token.getValue().tenantId()).isEqualTo("20");
        assertThat(token.getValue().context()).isEqualTo(ServiceTokenContext.TENANT);
        assertThat(token.getValue().audience()).isEqualTo(URI.create("https://gateway.invalid/llm"));
        assertThat(token.getValue().scopes()).containsExactly("yuheng:llm:read");
    }

    @Test
    void managedChatUsesOnlyTheInvokeGrantAndItsExactPostBinding() throws Exception {
        var http = mock(HttpClient.class);
        var oauth = oauth();
        var repository = mock(KnowledgeRepository.class);
        when(repository.findBase("7001")).thenReturn(Optional.of(new KnowledgeBaseBO().setId("7001")
                .setChatModel("chat-main").setEgressPolicy(KnowledgeEgressPolicyEnum.LOCAL_ONLY)));
        var bound = new IdpTransportBindingRegistry(List.of(new IdpTransportBindingVO("model-chat", 1,
                URI.create("https://idp.invalid/tenants/20"), URI.create("https://gateway.invalid/v1/chat/completions"),
                URI.create("https://gateway.invalid/llm"), "knowledge-tenant", IdpTransportBindingVO.Operation.RESOURCE,
                "POST", "/v1/chat/completions", "stellar-apps-test", "model-access-service", 8080,
                IdpTransportBindingVO.Transport.HTTP)));
        var client = managedClient(http, oauth, bound, repository);
        doReturn(response("{\"choices\":[{\"message\":{\"content\":\"answer\"}}]}"))
                .when(http).send(any(), any());
        try (var ignored = MDC.putCloseable("tenantId", "20")) {
            assertThat(client.generate("7001", "question", 32)).isEqualTo("answer");
        }
        var sent = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).send(sent.capture(), any());
        assertThat(sent.getValue().uri().toString()).isEqualTo("http://model-access-service.stellar-apps-test.svc.cluster.local:8080/v1/chat/completions");
        assertThat(sent.getValue().headers().firstValue("X-Egon-Llm-Egress-Policy")).contains("LOCAL_ONLY");
        var token = org.mockito.ArgumentCaptor.forClass(IdpServiceTokenRequest.class);
        verify(oauth).authorizeBounded(token.capture(), eq("https://idp.invalid/tenants/20"), any());
        assertThat(token.getValue().scopes()).containsExactly("yuheng:llm:invoke");
    }

    @Test
    void managedTokensRequireTheCurrentVerifiedPersistenceTenant() {
        var http = mock(HttpClient.class);
        var oauth = oauth();
        var client = managedClient(http, oauth, bindings(), mock(KnowledgeRepository.class));
        assertThatThrownBy(() -> client.describeModels(List.of("chat-main"))).isInstanceOf(CommonException.class);
        try (var ignored = MDC.putCloseable("tenantId", "21")) {
            assertThatThrownBy(() -> client.describeModels(List.of("chat-main"))).isInstanceOf(CommonException.class);
        }
        verifyNoInteractions(oauth, http);
    }

    @Test
    void missingManagedResourceBindingCannotObtainATokenOrReachTheNetwork() {
        var http = mock(HttpClient.class);
        var oauth = oauth();
        var client = managedClient(http, oauth, IdpTransportBindingRegistry.empty(), mock(KnowledgeRepository.class));
        try (var ignored = MDC.putCloseable("tenantId", "20")) {
            assertThatThrownBy(() -> client.describeModels(List.of("chat-main"))).isInstanceOf(CommonException.class);
        }
        verify(oauth, never()).authorizeBounded(any(), any(), any());
        verifyNoInteractions(http);
    }

    @Test
    void managedAuthorizationFailureDoesNotExposeItsCredentialBearingCause() {
        var http = mock(HttpClient.class);
        var oauth = oauth();
        when(oauth.authorizeBounded(any(), any(), any())).thenThrow(new IllegalStateException("private-fixture-credential"));
        var client = managedClient(http, oauth, bindings(), mock(KnowledgeRepository.class));
        try (var ignored = MDC.putCloseable("tenantId", "20")) {
            assertThatThrownBy(() -> client.describeModels(List.of("chat-main")))
                    .isInstanceOfSatisfying(CommonException.class, error -> {
                        assertThat(error.getCode()).isEqualTo(503);
                        assertThat(error.getMessage()).doesNotContain("private-fixture-credential");
                        assertThat(error.getCause()).isNull();
                    });
        }
        verifyNoInteractions(http);
    }

    private IdpServiceOAuth2Client oauth() {
        var oauth = mock(IdpServiceOAuth2Client.class);
        when(oauth.authorizationKey(any())).thenAnswer(invocation -> {
            IdpServiceTokenRequest request = invocation.getArgument(0);
            return new ServiceAuthorizationKey("https://idp.invalid/tenants/20", request.registrationId(),
                    "knowledge-service", 1, request.appId(), request.audience(), request.context(), request.tenantId(), request.scopes(), "", 0);
        });
        when(oauth.authorizeBounded(any(), any(), any())).thenReturn(new OAuth2AccessToken(
                OAuth2AccessToken.TokenType.BEARER, "unit-test-managed-token", Instant.now(),
                Instant.now().plusSeconds(300), Set.of("yuheng:llm:read", "yuheng:llm:invoke")));
        return oauth;
    }

    private IdpTransportBindingRegistry bindings() {
        return new IdpTransportBindingRegistry(List.of(new IdpTransportBindingVO("model-policy", 1,
                URI.create("https://idp.invalid/tenants/20"), URI.create("https://gateway.invalid/v1/model-policies"),
                URI.create("https://gateway.invalid/llm"), "knowledge-tenant", IdpTransportBindingVO.Operation.RESOURCE,
                "GET", "/v1/model-policies", "stellar-apps-test", "model-access-service", 8080,
                IdpTransportBindingVO.Transport.HTTP)));
    }

    private KnowledgeModelClientServiceImpl managedClient(HttpClient http, IdpServiceOAuth2Client oauth,
            IdpTransportBindingRegistry bindings, KnowledgeRepository repository) {
        var properties = new KnowledgeModelClientProperties().setBaseUrl("https://gateway.invalid")
                .setTokenMode(KnowledgeModelClientProperties.TokenModeEnum.MANAGED_OAUTH)
                .setServiceRegistrationId("knowledge-tenant").setResourceUri(URI.create("https://gateway.invalid/llm"))
                .setScopes(Set.of("yuheng:llm:read", "yuheng:llm:invoke"));
        var identity = new IdpStarterProperties();
        identity.getServiceClient().setAppId("yaoguang");
        identity.getServiceClient().setTenantRegistrationIds(java.util.Map.of("20", "knowledge-tenant"));
        var persistence = new GatewayPersistenceProperties().setTenantId(20L).setIdentityTenantId(20L);
        var client = new KnowledgeModelClientServiceImpl(properties, repository, new ObjectMapper(),
                provider(oauth, IdpServiceOAuth2Client.class), provider(bindings, IdpTransportBindingRegistry.class),
                provider(identity, IdpStarterProperties.class), provider(persistence, GatewayPersistenceProperties.class),
                provider(new EgonColaMybatisPlusProperties(), EgonColaMybatisPlusProperties.class));
        ReflectionTestUtils.setField(client, "httpClient", http);
        return client;
    }

    private <T> ObjectProvider<T> provider(T bean, Class<T> type) {
        var factory = new StaticListableBeanFactory();
        factory.addBean("fixture", bean);
        return factory.getBeanProvider(type);
    }

    private KnowledgeModelClientServiceImpl client(HttpClient http, KnowledgeRepository repository) throws Exception {
        Path token = directory.resolve("model-service-token");
        Files.writeString(token, "unit-test-token");
        var properties = new KnowledgeModelClientProperties().setBaseUrl("https://gateway.invalid")
                .setServiceTokenRef(token.toString());
        var client = new KnowledgeModelClientServiceImpl(properties, repository, new ObjectMapper());
        ReflectionTestUtils.setField(client, "httpClient", http);
        return client;
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<java.io.InputStream> response(String body) {
        HttpResponse<java.io.InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return response;
    }
}
