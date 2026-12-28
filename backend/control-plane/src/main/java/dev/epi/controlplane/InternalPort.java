package dev.epi.controlplane;

import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.connector.Connector;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * A second port for the gateway alone. It is not published outside the network that the backend
 * and the gateway share, so being able to connect to it is the proof of identity.
 */
@Component
class InternalPort implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    static final String PATH = "/internal/";

    private final EpiProperties.Gateway gateway;

    InternalPort(EpiProperties properties) {
        this.gateway = properties.gateway();
    }

    @Override
    public void customize(TomcatServletWebServerFactory server) {
        if (gateway.enabled()) {
            var connector = new Connector();
            connector.setPort(gateway.internalPort());
            if (server.getAddress() != null) {
                connector.setProperty("address", server.getAddress().getHostAddress());
            }
            server.addAdditionalConnectors(connector);
        }
    }

    boolean received(HttpServletRequest request) {
        return gateway.enabled() && request.getLocalPort() == gateway.internalPort();
    }
}
