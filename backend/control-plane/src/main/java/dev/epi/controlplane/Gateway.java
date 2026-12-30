package dev.epi.controlplane;

import dev.epi.runner.ContainerSpec;
import dev.epi.schema.EpiConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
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
 * run was granted, and only from building its image to the end of its steps.
 */
@Component
class Gateway {

    /**
     * What a container needs in order to use the gateway.
     *
     * @param proxy the outbound proxy with the run's token, or null if the run has no network
     */
    record Access(String proxy, Map<String, String> environment, Map<String, byte[]> files) {

        static final Access NONE = new Access(null, Map.of(), Map.of());
    }

    /**
     * @param run whom to count the connection for; null if the token is not valid
     * @param secrets the real value of each placeholder that may be used with the host
     */
    record HostDecision(boolean allowed, String reason, UUID run, Map<String, String> secrets) {}

    /** The parts of the AI provider's API that a run may use. Others could read or change the account. */
    private static final Pattern AI_PATHS =
            Pattern.compile("/v1/(messages|messages/count_tokens|models(/[A-Za-z0-9._-]+)?)(\\?.*)?");

    /** Programs differ in where they look for certificate authorities. */
    private static final List<String> CERTIFICATE_VARIABLES = List.of("SSL_CERT_FILE", "NODE_EXTRA_CA_CERTS",
            "CURL_CA_BUNDLE", "GIT_SSL_CAINFO", "REQUESTS_CA_BUNDLE", "PIP_CERT", "CARGO_HTTP_CAINFO");

    /** The Epi agent listens here and passes everything on to the outbound proxy with the run's token. */
    private static final String RELAY_HOST = "127.0.0.1";
    private static final int RELAY_PORT = 7071;

    private static final String PEM_FILE = "certificates.pem";
    private static final String JAVA_FILE = "certificates.p12";
    /** Java wants one, although the file has only public certificates in it. */
    private static final String JAVA_FILE_PASSWORD = "changeit";

    /** @param building whether its image is still being built */
    private record Grant(UUID runId, UUID workspaceId, boolean ai, List<String> hosts, boolean building) {}

    private final JdbcClient db;
    private final Secrets secrets;
    private final Audit audit;
    private final Traffic traffic;
    private final Models models;
    private final EpiProperties.Gateway settings;
    private final String proxyAddress;
    private final String aiAddress;
    private final SecureRandom random = new SecureRandom();

    Gateway(JdbcClient db, Secrets secrets, Audit audit, Traffic traffic, Models models, EpiProperties properties) {
        this.db = db;
        this.secrets = secrets;
        this.audit = audit;
        this.traffic = traffic;
        this.models = models;
        this.settings = properties.gateway();
        this.proxyAddress = TaskAddress.complete(settings.proxyAddress());
        this.aiAddress = TaskAddress.complete(settings.aiAddress());
    }

    /** Finds out before a run starts whether it could get what it was approved for. */
    void checkAvailable(EpiConfig.Requests requests, UUID workspace, boolean localOnly) {
        List<String> missing = whatIsMissing(requests, workspace, localOnly);
        if (!missing.isEmpty()) {
            throw new BadRequestException(missing.getFirst());
        }
    }

    /**
     * @param localOnly whether only the person's own models will be used, which need no key
     * @return why the requests can't be granted, one sentence for each reason
     */
    List<String> whatIsMissing(EpiConfig.Requests requests, UUID workspace, boolean localOnly) {
        if (requests.describe().isEmpty()) {
            return List.of();
        }
        if (!settings.enabled()) {
            return List.of("This backend runs without a gateway, so 'requests' can't be granted");
        }
        List<String> missing = new ArrayList<>();
        for (EpiConfig.Secret secret : requests.secrets()) {
            if (secret.name().startsWith(Secrets.GIT_TOKEN) || secret.name().equals(Alerts.WEBHOOK)) {
                missing.add(secret.name() + " is for Epi itself and can't be requested");
            } else if (secret.name().equals(Secrets.AI_KEY)) {
                missing.add(Secrets.AI_KEY + " can't be requested as a secret. Use 'ai: true'");
            } else {
                secrets.missing(secret.name(), workspace).ifPresent(missing::add);
            }
        }
        if (requests.ai() && !localOnly) {
            secrets.missing(Secrets.AI_KEY, workspace).ifPresent(missing::add);
        }
        return missing.stream().distinct().toList();
    }

    /**
     * @param model what the AI programs start with; empty for their own default
     * @param localOnly whether only the person's own models can be used
     * @param skills public ones, for a workspace
     */
    record Ai(String model, boolean localOnly, Skills.Ticked skills) {

        Ai(String model, boolean localOnly) {
            this(model, localOnly, Skills.Ticked.NONE);
        }
    }

    @Transactional
    Access open(UUID run, EpiConfig.Requests requests, Ai ai) {
        if (requests.describe().isEmpty()) {
            return Access.NONE;
        }
        // A run that continues in a new container gets a new token, and the old one stops working.
        db.sql("delete from run_grants where run_id = ?").param(run).update();
        String token = randomText();
        List<String> hosts = new ArrayList<>(requests.network());
        requests.secrets().forEach(secret -> hosts.add(secret.host()));
        db.sql("insert into run_grants (run_id, token_hash, ai, hosts, local_only) values (?, ?, ?, ?, ?)")
                .params(run, hash(token), requests.ai(), hosts.stream().distinct().toArray(String[]::new), ai.localOnly())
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

        String proxy = "http://epi:" + token + "@" + proxyAddress;
        environment.put("EPI_PROXY", proxy);
        for (String name : List.of("HTTPS_PROXY", "HTTP_PROXY", "https_proxy", "http_proxy")) {
            environment.put(name, "http://" + RELAY_HOST + ":" + RELAY_PORT);
        }
        String direct = "localhost,127.0.0.1," + aiAddress.split(":")[0];
        environment.put("NO_PROXY", direct);
        environment.put("no_proxy", direct);
        environment.put("NODE_USE_ENV_PROXY", "1");
        CERTIFICATE_VARIABLES.forEach(name -> environment.put(name, ContainerSpec.FILES + PEM_FILE));
        environment.put("JAVA_TOOL_OPTIONS", String.join(" ",
                "-Dhttp.proxyHost=" + RELAY_HOST, "-Dhttp.proxyPort=" + RELAY_PORT,
                "-Dhttps.proxyHost=" + RELAY_HOST, "-Dhttps.proxyPort=" + RELAY_PORT,
                "-Dhttp.nonProxyHosts=localhost|127.0.0.1",
                "-Djavax.net.ssl.trustStore=" + ContainerSpec.FILES + JAVA_FILE,
                "-Djavax.net.ssl.trustStorePassword=" + JAVA_FILE_PASSWORD));
        // Maven ignores the settings above unless it is told not to. The second name is for 3.10 and newer.
        environment.put("MAVEN_ARGS", "-Daether.connector.http.useSystemProperties=true"
                + " -Daether.transport.apache.useSystemProperties=true");
        if (requests.ai()) {
            environment.put("ANTHROPIC_BASE_URL", "http://" + aiAddress);
            environment.put("ANTHROPIC_AUTH_TOKEN", token);
            // Claude Code would otherwise try to reach hosts that are not part of the AI route.
            environment.put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1");
            environment.putAll(aiPrograms(ai));
        }
        return new Access(proxy, environment, certificates());
    }

    /** The variables that say which model to use, for a machine or for one step. */
    Map<String, String> aiPrograms(Ai ai) {
        return AiPrograms.environment("http://" + aiAddress, ai.model(), models.all(), ai.localOnly(), ai.skills());
    }

    HostDecision authorizeHost(String token, String host, int port) {
        Grant grant = find(token).orElse(null);
        if (grant == null) {
            return new HostDecision(false, "this run's token is not valid (any more)", null, Map.of());
        }
        boolean allowed = grant.hosts().contains(host);
        audit.record(grant.runId(), Audit.Kind.HOST, host + ":" + port, allowed);
        if (!allowed) {
            traffic.blocked(grant.runId(), host);
            return new HostDecision(false, host + " is not in this project's approved 'requests'", grant.runId(), Map.of());
        }
        if (grant.building()) {
            // A build has no placeholders. With a secret, the proxy would sign the host's certificate itself, and
            // the programs in an image that is not finished don't trust it.
            return new HostDecision(true, null, grant.runId(), Map.of());
        }
        Map<String, String> values = new TreeMap<>();
        db.sql("select name, placeholder from run_grant_secrets where run_id = ? and host = ?")
                .params(grant.runId(), host)
                .query((row, n) -> Map.entry(row.getString("placeholder"), row.getString("name")))
                .list()
                .forEach(entry -> secrets.find(entry.getValue(), grant.workspaceId())
                        .ifPresent(value -> values.put(entry.getKey(), value)));
        return new HostDecision(true, null, grant.runId(), values);
    }

    /** What is in the vault for a run, so that the obfuscator can hide it from the AI provider. */
    List<String> vaultValues(UUID run) {
        return secrets.vaultValues(db.sql("select workspace_id from runs where id = ?")
                .param(run)
                .query((row, n) -> Optional.ofNullable(row.getObject("workspace_id", UUID.class)))
                .optional().flatMap(found -> found).orElse(null));
    }

    /** @param key null if there is none. The person's own models need none */
    record AiAccess(UUID run, String key) {}

    /** @return the run and the AI provider's key, if the run may make this call. {@link Models#route} then decides where it goes */
    Optional<AiAccess> authorizeAi(String token, String method, String path) {
        Grant grant = find(token).orElse(null);
        if (grant == null) {
            return Optional.empty();
        }
        boolean allowed = grant.ai() && AI_PATHS.matcher(path).matches();
        audit.record(grant.runId(), Audit.Kind.AI, method + " " + path.split("\\?")[0], allowed);
        if (!allowed) {
            traffic.refusedOnTheWay(grant.runId());
        }
        return allowed
                ? Optional.of(new AiAccess(grant.runId(), secrets.find(Secrets.AI_KEY, grant.workspaceId()).orElse(null)))
                : Optional.empty();
    }

    private Optional<Grant> find(String token) {
        return db.sql("""
                select run_id, workspace_id, ai, hosts, state = 'PROVISIONING' as building
                  from run_grants join runs on runs.id = run_id
                 where token_hash = ? and state in ('PROVISIONING', 'PREPARING', 'RUNNING')
                """)
                .param(hash(token))
                .query((row, n) -> new Grant(row.getObject("run_id", UUID.class), row.getObject("workspace_id", UUID.class),
                        row.getBoolean("ai"),
                        List.of((String[]) row.getArray("hosts").getArray()), row.getBoolean("building")))
                .optional();
    }

    private String randomText() {
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static byte[] hash(String token) {
        return ProjectArchive.sha256().digest(token.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The usual public authorities and the outbound proxy's own, which signs its
     * certificates for hosts that need a secret, and those that you added. Once for Java and once for everything else.
     */
    private Map<String, byte[]> certificates() {
        try (var own = Files.newInputStream(settings.certificateFile())) {
            List<Certificate> authorities = new ArrayList<>();
            authorities.add(CertificateFactory.getInstance("X.509").generateCertificate(own));
            if (Files.exists(settings.extraCertificatesFile())) {
                try (var extra = Files.newInputStream(settings.extraCertificatesFile())) {
                    authorities.addAll(CertificateFactory.getInstance("X.509").generateCertificates(extra));
                }
            }
            var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init((KeyStore) null);
            authorities.addAll(List.of(((X509TrustManager) factory.getTrustManagers()[0]).getAcceptedIssuers()));

            var pem = new StringBuilder();
            var forJava = KeyStore.getInstance("PKCS12");
            forJava.load(null, null);
            var encoder = Base64.getMimeEncoder(64, new byte[] {'\n'});
            for (Certificate authority : authorities) {
                pem.append("-----BEGIN CERTIFICATE-----\n")
                        .append(encoder.encodeToString(authority.getEncoded()))
                        .append("\n-----END CERTIFICATE-----\n");
                forJava.setCertificateEntry("authority-" + forJava.size(), authority);
            }
            var javaFile = new ByteArrayOutputStream();
            forJava.store(javaFile, JAVA_FILE_PASSWORD.toCharArray());
            return Map.of(PEM_FILE, pem.toString().getBytes(StandardCharsets.US_ASCII), JAVA_FILE, javaFile.toByteArray());
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Could not read the gateway's certificate", e);
        }
    }
}
