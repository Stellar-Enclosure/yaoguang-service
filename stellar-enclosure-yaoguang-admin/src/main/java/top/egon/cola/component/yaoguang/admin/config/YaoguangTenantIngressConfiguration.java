package top.egon.cola.component.yaoguang.admin.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.RemoteIpValve;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.http11.Http11NioProtocol;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressErrorEnum;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressErrorWriter;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressProperties;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressReceiverEnum;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressTransportVO;

@Configuration(value = "yaoguangTenantIngressConfiguration", proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "egon.cola.platform.tianquan.shoubing", name = "enabled", havingValue = "true")
public class YaoguangTenantIngressConfiguration {

    @Bean("yaoguangTenantIngressTomcatCustomizer")
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> yaoguangTenantIngressTomcatCustomizer(
            @Qualifier("tenantIngressProperties") TenantIngressProperties properties, ServerProperties server) {
        return factory -> configure(factory, properties, server.getForwardHeadersStrategy());
    }

    static void configure(TomcatServletWebServerFactory factory, TenantIngressProperties properties,
            ServerProperties.ForwardHeadersStrategy forwarding) {
        int port = TenantIngressProperties.PORT;
        if (factory.getPort() == port || factory.getAdditionalConnectors().stream().anyMatch(other -> other.getPort() == port)) {
            throw new IllegalStateException("YAOGUANG_TENANT_INGRESS_PORT_RESERVED");
        }
        Connector connector = null;
        if (properties.isEnabled()) {
            if (properties.getReceiver() != TenantIngressReceiverEnum.YAOGUANG
                    || forwarding != ServerProperties.ForwardHeadersStrategy.NONE
                    || factory.getEngineValves().stream().anyMatch(RemoteIpValve.class::isInstance)) {
                throw new IllegalStateException("YAOGUANG_TENANT_INGRESS_CONFIGURATION_INVALID");
            }
            var protocol = new Http11NioProtocol();
            if (factory.getAddress() != null) {
                protocol.setAddress(factory.getAddress());
            }
            connector = new Connector(protocol);
            connector.setPort(port);
            connector.setEncodedReverseSolidusHandling("reject");
            connector.setRejectSuspiciousURIs(true);
            factory.addAdditionalConnectors(connector);
        }
        var valves = new ArrayList<>(factory.getEngineValves());
        valves.addFirst(new TenantIngressTransportValve(connector));
        factory.setEngineValves(valves);
    }

    @Bean("yaoguangTenantIngressErrorWriter")
    TenantIngressErrorWriter yaoguangTenantIngressErrorWriter(@Qualifier("jacksonObjectMapper") ObjectMapper mapper) {
        return new TenantIngressErrorWriter(mapper) {
            @Override
            protected void writeApi(HttpServletRequest request, HttpServletResponse response, TenantIngressErrorEnum error)
                    throws IOException {
                if (HttpMethod.HEAD.matches(request.getMethod())) {
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    return;
                }
                GatewayAdminSecurityConfiguration.writeSecurityError(request, response, mapper, error.status(), error.code());
            }
        };
    }

    private static final class TenantIngressTransportValve extends ValveBase {
        private final Connector tenantConnector;

        private TenantIngressTransportValve(Connector tenantConnector) {
            super(true);
            this.tenantConnector = tenantConnector;
        }

        @Override
        public void invoke(Request request, Response response) throws IOException, ServletException {
            var hosts = Collections.list(request.getCoyoteRequest().getMimeHeaders().values(HttpHeaders.HOST));
            TenantIngressTransportVO.capture(request.getRequest(),
                    tenantConnector != null && request.getConnector() == tenantConnector,
                    request.getLocalPort(), request.getPeerAddr(), hosts);
            getNext().invoke(request, response);
        }
    }
}
