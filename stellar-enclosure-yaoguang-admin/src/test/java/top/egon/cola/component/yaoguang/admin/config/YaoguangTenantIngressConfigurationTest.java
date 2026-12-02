package top.egon.cola.component.yaoguang.admin.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.RemoteIpValve;
import org.apache.catalina.valves.ValveBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.web.server.autoconfigure.ServerProperties.ForwardHeadersStrategy;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressProperties;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressReceiverEnum;
import top.egon.cola.platform.tianquan.shoubing.starter.ingress.TenantIngressTransportVO;

class YaoguangTenantIngressConfigurationTest {
    @Test
    void reservesTheDedicatedPortAndKeepsTheAdditionalConnectorOffByDefault() {
        var defaults = new TenantIngressProperties();
        var legacy = new TomcatServletWebServerFactory(8080);
        YaoguangTenantIngressConfiguration.configure(legacy, defaults, ForwardHeadersStrategy.NONE);
        assertThat(legacy.getAdditionalConnectors()).isEmpty();
        assertThat(legacy.getEngineValves()).hasSize(1);

        var conflicting = new TomcatServletWebServerFactory(TenantIngressProperties.PORT);
        assertThatThrownBy(() -> YaoguangTenantIngressConfiguration.configure(conflicting, defaults, ForwardHeadersStrategy.NONE))
                .hasMessage("YAOGUANG_TENANT_INGRESS_PORT_RESERVED");
        assertThatThrownBy(() -> YaoguangTenantIngressConfiguration.configure(
                new TomcatServletWebServerFactory(8080), enabled(), ForwardHeadersStrategy.NATIVE))
                .hasMessage("YAOGUANG_TENANT_INGRESS_CONFIGURATION_INVALID");
        assertThatThrownBy(() -> YaoguangTenantIngressConfiguration.configure(new TomcatServletWebServerFactory(8080),
                enabled(), new ServerProperties().getForwardHeadersStrategy()))
                .hasMessage("YAOGUANG_TENANT_INGRESS_CONFIGURATION_INVALID");
    }

    @Test
    void rejectsExistingRemoteIpValveOnlyWhenTenantIngressIsEnabled() {
        var factory = new TomcatServletWebServerFactory(8080);
        var forwarding = new RemoteIpValve();
        factory.addEngineValves(forwarding);

        assertThatThrownBy(() -> YaoguangTenantIngressConfiguration.configure(factory, enabled(), ForwardHeadersStrategy.NONE))
                .hasMessage("YAOGUANG_TENANT_INGRESS_CONFIGURATION_INVALID");
        assertThat(factory.getAdditionalConnectors()).isEmpty();

        YaoguangTenantIngressConfiguration.configure(factory, new TenantIngressProperties(), ForwardHeadersStrategy.NATIVE);
        assertThat(factory.getAdditionalConnectors()).isEmpty();
        assertThat(factory.getEngineValves()).hasSize(2);
        assertThat(List.copyOf(factory.getEngineValves()).getLast()).isSameAs(forwarding);
    }

    @Test
    void identifiesTheRealConnectorPeerAndAuthorityBeforeALaterValveMutatesHeaders(@TempDir Path temp) throws Exception {
        var factory = new TomcatServletWebServerFactory(0);
        var loopback = InetAddress.getByName("127.0.0.1");
        factory.setAddress(loopback);
        factory.setBaseDirectory(temp.toFile());
        factory.addEngineValves(new ValveBase(true) {
            @Override
            public void invoke(Request request, Response response) throws IOException, ServletException {
                request.getCoyoteRequest().getMimeHeaders().setValue("Host").setString("rewritten.example");
                getNext().invoke(request, response);
            }
        });
        YaoguangTenantIngressConfiguration.configure(factory, enabled(), ForwardHeadersStrategy.NONE);
        assertThat(factory.getAdditionalConnectors()).hasSize(1);
        var tenantConnector = factory.getAdditionalConnectors().getFirst();
        assertThat(tenantConnector.getPort()).isEqualTo(TenantIngressProperties.PORT);
        tenantConnector.setPort(0);
        var captured = new AtomicReference<TenantIngressTransportVO>();
        var server = factory.getWebServer(servletContext -> {
            var probe = servletContext.addServlet("ingressTransportProbe", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) {
                    captured.set((TenantIngressTransportVO) request.getAttribute(TenantIngressTransportVO.class.getName()));
                    response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                }
            });
            probe.addMapping("/probe");
        });
        String host = "test2.stellar.k8s.internal.egon.top";
        try {
            server.start();
            probe(loopback, server.getPort(), host);
            assertThat(captured.get()).isEqualTo(new TenantIngressTransportVO(false, server.getPort(), "127.0.0.1", List.of(host)));
            probe(loopback, tenantConnector.getLocalPort(), host);
            assertThat(captured.get()).isEqualTo(new TenantIngressTransportVO(true, tenantConnector.getLocalPort(), "127.0.0.1", List.of(host)));
        } finally {
            server.stop();
        }
    }

    private static TenantIngressProperties enabled() {
        var properties = new TenantIngressProperties();
        properties.setEnabled(true);
        properties.setReceiver(TenantIngressReceiverEnum.YAOGUANG);
        return properties;
    }

    private static void probe(InetAddress address, int port, String host) throws IOException {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 2_000);
            socket.setSoTimeout(2_000);
            var bytes = ("GET /probe HTTP/1.1\r\nHost: " + host + "\r\nForwarded: host=untrusted.example\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
            socket.getOutputStream().write(bytes);
            assertThat(new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII))
                    .startsWith("HTTP/1.1 204");
        }
    }
}
