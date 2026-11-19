package top.egon.cola.component.yaoguang.admin.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.DefaultCredentialsResolver;
import org.redisson.config.BaseConfig;
import org.redisson.config.Config;
import org.redisson.config.ReadMode;
import org.redisson.config.SslVerificationMode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Owns only the cloud writer's deployment-mounted common-ID authority connection. */
@Configuration(value = "yaoguangIdAuthorityConfiguration", proxyBeanMethods = false)
@Profile("cloud-native")
public class YaoguangIdAuthorityConfiguration {
    private static final String ID = "egon.cola.component.id.";
    private static final int MAX_CONFIG_BYTES = 32 * 1024;
    private static final String INVALID = "YAOGUANG_ID_AUTHORITY_BOOTSTRAP_INVALID";

    /** Publishes one owned client under CommonID's exact selection name and closes it once. */
    @Bean(name = {"redissonClient", "yaoguangIdAuthorityRedissonClient"}, destroyMethod = "shutdown")
    RedissonClient yaoguangIdAuthorityRedissonClient(
            @Value("${yaoguang.id-authority.redis.config-file:}") String configFile,
            @Qualifier("environment") Environment environment) {
        Config config = authorityConfig(configFile, environment);
        try {
            return Redisson.create(config);
        } catch (RuntimeException unavailable) {
            throw new IllegalStateException("YAOGUANG_ID_AUTHORITY_UNAVAILABLE");
        }
    }

    /** Parses Redisson's installed standard format; performs no network operations. */
    static Config authorityConfig(String configFile, Environment environment) {
        try {
            if (!environment.getProperty(ID + "enabled", Boolean.class, false)
                    || !environment.getProperty(ID + "redis.enabled", Boolean.class, false)
                    || environment.containsProperty(ID + "machine-id")) throw invalid();
            poolPart(environment.getProperty(ID + "redis.env"));
            poolPart(environment.getProperty(ID + "redis.app"));
            if (configFile == null || configFile.isBlank()) throw invalid();
            Path path = Path.of(configFile);
            if (!path.isAbsolute() || !path.equals(path.normalize())) throw invalid();
            Config config = Config.fromYAML(readConfiguration(path));
            if (config.isClusterConfig()) {
                var cluster = config.useClusterServers();
                addresses(cluster.getNodeAddresses());
                serverSettings(config, cluster);
                cluster.setReadMode(ReadMode.MASTER);
            } else if (config.isSingleConfig()) {
                var single = config.useSingleServer();
                addresses(List.of(single.getAddress()));
                if (single.getDatabase() != 0) throw invalid();
                serverSettings(config, single);
            } else {
                throw invalid();
            }
            config.setSslVerificationMode(SslVerificationMode.STRICT);
            return config;
        } catch (IOException | RuntimeException rejected) {
            // Parser and connection settings contain credentials; they never become an outward cause.
            throw invalid();
        }
    }

    private static String readConfiguration(Path path) throws IOException {
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class);
        if (!before.isRegularFile() || before.size() < 1 || before.size() > MAX_CONFIG_BYTES) throw invalid();
        byte[] bytes;
        try (var input = Files.newInputStream(path)) {
            bytes = input.readNBytes(MAX_CONFIG_BYTES + 1);
        }
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class);
        if (!after.isRegularFile() || bytes.length < 1 || bytes.length > MAX_CONFIG_BYTES
                || before.size() != bytes.length || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey())) throw invalid();
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static void poolPart(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) throw invalid();
    }

    private static void addresses(List<String> nodes) {
        if (nodes == null || nodes.isEmpty() || nodes.size() > 16) throw invalid();
        var unique = new HashSet<String>();
        String scheme = null;
        for (String node : nodes) {
            if (node == null) throw invalid();
            URI uri = URI.create(node);
            if (!("redis".equals(uri.getScheme()) || "rediss".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !uri.getRawPath().isEmpty()) throw invalid();
            String identity = uri.getScheme() + "://" + uri.getHost().toLowerCase(Locale.ROOT) + ':' + uri.getPort();
            if (!unique.add(identity) || scheme != null && !scheme.equals(uri.getScheme())) throw invalid();
            scheme = uri.getScheme();
        }
    }

    private static void serverSettings(Config config, BaseConfig<?> server) {
        String username = credential(config.getUsername(), server.getUsername());
        String password = credential(config.getPassword(), server.getPassword());
        if (username == null || !username.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || password == null || password.isBlank() || password.length() > 8192
                || config.getCredentialsResolver() != null && !(config.getCredentialsResolver() instanceof DefaultCredentialsResolver)
                || server.getCredentialsResolver() != null && !(server.getCredentialsResolver() instanceof DefaultCredentialsResolver)
                || server.getConnectTimeout() < 100 || server.getConnectTimeout() > 10_000
                || server.getTimeout() < 100 || server.getTimeout() > 10_000) throw invalid();
        server.setUsername(username).setPassword(password).setRetryAttempts(0)
                .setSslVerificationMode(SslVerificationMode.STRICT).setSslEnableEndpointIdentification(true);
    }

    private static String credential(String global, String specific) {
        if (global != null && specific != null && !global.equals(specific)) throw invalid();
        return specific == null ? global : specific;
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException(INVALID);
    }
}
