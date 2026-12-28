package dev.epi.controlplane;

import dev.epi.runner.ContainerSpec;
import dev.epi.schema.EpiConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Decides what the gateway lets through. Each run gets a token that is only good for what the
 * run was granted, and only while its steps run.
 */
@Component
class Gateway {

    /** What a container needs in order to use the gateway. */
    record Access(String certificates, Map<String, String> environment) {

        static final Access NONE = new Access(null, Map.of());
    }

    /** @param secrets the real value of each placeholder that may be used with the host */
    record HostDecision(boolean allowed, String reason, Map<String, String> secrets) {}

    /** The parts of the AI provider's API that a run may use. Others could read or change the account. */
    private static final Pattern AI_PATHS =
            Pattern.compile("/v1/(messages|messages/count_tokens|models(/[A-Za-z0-9._-]+)?)(\\?.*)?");

    /** Programs differ in where they look for certificate authorities. */
    private static final List<String> CERTIFICATE_VARIABLES = List.of("SSL_CERT_FILE", "NODE_EXTRA_CA_CERTS",
            "CURL_CA_BUNDLE", "GIT_SSL_CAINFO", "REQUESTS_CA_BUNDLE", "PIP_CERT", "CARGO_HTTP_CAINFO");

    private record Grant(UUID runId, boolean ai, List<String> hosts) {}

    private final JdbcClient db;
    private final Secrets secrets;
    private final Audit audit;
    private final EpiProperties.Gateway settings;
    private final SecureRandom random = new SecureRandom();

    Gateway(JdbcClient db, Secrets secrets, Audit audit, EpiProperties properties) {
        this.db = db;
        this.secrets = secrets;
        this.audit = audit;
        this.settings = properties.gateway();
    }

    /** Finds out before a run starts whether it could get what it was approved for. */
    void checkAvailable(EpiConfig.Requests requests) {
        if (requests.describe().isEmpty()) {
            return;
        }
        if (!settings.enabled()) {
            throw new BadRequestException("This backend runs without a gateway, so 'requests' can't be granted");
        }
        for (EpiConfig.Secret secret : requests.secrets()) {
            if (secret.name().equals(Secrets.AI_KEY)) {
                throw new BadRequestException(Secrets.AI_KEY + " can't be requested as a secret. Use 'ai: true'");
            }
            secrets.get(secret.name());
        }
        if (requests.ai()) {
            secrets.get(Secrets.AI_KEY);
        }
    }

    @Transactional
    Access open(UUID run, EpiConfig.Requests requests) {
        if (requests.describe().isEmpty()) {
            return Access.NONE;
        }
        String token = randomText();
        List<String> hosts = new ArrayList<>(requests.network());
        requests.secrets().forEach(secret -> hosts.add(secret.host()));
        db.sql("insert into run_grants (run_id, token_hash, ai, hosts) values (?, ?, ?, ?)")
                .params(run, hash(token), requests.ai(), hosts.stream().distinct().toArray(String[]::new))
                .update();

        Map<String, String> environment = new TreeMap<>();
        for (EpiConfig.Secret secret : requests.secrets()) {
            // One placeholder for each name, because the container has one variable for it.
            String placeholder = environment.computeIfAbsent(secret.name(), name -> "epi-secret-" + randomText());
            db.sql("insert into run_grant_secrets (run_id, name, host, placeholder) values (?, ?, ?, ?)")
                    .params(run, secret.name(), secret.host(), placeholder)
                    .update();
        }
        requests.describe().forEach(line -> audit.record(run, Audit.Kind.GRANT, line, true));

        String proxy = "http://epi:" + token + "@" + settings.proxyAddress();
        for (String name : List.of("HTTPS_PROXY", "HTTP_PROXY", "https_proxy", "http_proxy")) {
            environment.put(name, proxy);
        }
        String direct = "localhost,127.0.0.1," + settings.aiAddress().split(":")[0];
        environment.put("NO_PROXY", direct);
        environment.put("no_proxy", direct);
        environment.put("NODE_USE_ENV_PROXY", "1");
        CERTIFICATE_VARIABLES.forEach(name -> environment.put(name, ContainerSpec.CERTIFICATES_FILE));
        if (requests.ai()) {
            environment.put("ANTHROPIC_BASE_URL", "http://" + settings.aiAddress());
            environment.put("ANTHROPIC_AUTH_TOKEN", token);
        }
        return new Access(certificates(), environment);
    }

    HostDecision authorizeHost(String token, String host, int port) {
        Grant grant = find(token).orElse(null);
        if (grant == null) {
            return new HostDecision(false, "this run's token is not valid (any more)", Map.of());
        }
        boolean allowed = grant.hosts().contains(host);
        audit.record(grant.runId(), Audit.Kind.HOST, host + ":" + port, allowed);
        if (!allowed) {
            return new HostDecision(false, host + " is not in this project's approved 'requests'", Map.of());
        }
        Map<String, String> values = new TreeMap<>();
        db.sql("select name, placeholder from run_grant_secrets where run_id = ? and host = ?")
                .params(grant.runId(), host)
                .query((row, n) -> Map.entry(row.getString("placeholder"), row.getString("name")))
                .list()
                .forEach(entry -> secrets.find(entry.getValue()).ifPresent(value -> values.put(entry.getKey(), value)));
        return new HostDecision(true, null, values);
    }

    /** @return the AI provider key, if the run may make this call */
    Optional<String> authorizeAi(String token, String method, String path) {
        Grant grant = find(token).orElse(null);
        if (grant == null) {
            return Optional.empty();
        }
        boolean allowed = grant.ai() && AI_PATHS.matcher(path).matches();
        audit.record(grant.runId(), Audit.Kind.AI, method + " " + path.split("\\?")[0], allowed);
        return allowed ? secrets.find(Secrets.AI_KEY) : Optional.empty();
    }

    private Optional<Grant> find(String token) {
        return db.sql("""
                select run_id, ai, hosts from run_grants join runs on runs.id = run_id
                 where token_hash = ? and state in ('PREPARING', 'RUNNING')
                """)
                .param(hash(token))
                .query((row, n) -> new Grant(row.getObject("run_id", UUID.class), row.getBoolean("ai"),
                        List.of((String[]) row.getArray("hosts").getArray())))
                .optional();
    }

    private String randomText() {
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The usual public authorities and the outbound proxy's own, which signs its
     * certificates for hosts that need a secret.
     */
    private String certificates() {
        var pem = new StringBuilder();
        try {
            pem.append(Files.readString(settings.certificateFile())).append('\n');
            var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init((KeyStore) null);
            var encoder = Base64.getMimeEncoder(64, new byte[] {'\n'});
            for (X509Certificate authority : ((X509TrustManager) factory.getTrustManagers()[0]).getAcceptedIssuers()) {
                pem.append("-----BEGIN CERTIFICATE-----\n")
                        .append(encoder.encodeToString(authority.getEncoded()))
                        .append("\n-----END CERTIFICATE-----\n");
            }
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Could not read the gateway's certificate", e);
        }
        return pem.toString();
    }
}
