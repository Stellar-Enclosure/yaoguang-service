package top.egon.cola.component.yaoguang.admin.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.redisson.Redisson;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.Codec;
import org.redisson.config.Config;
import org.redisson.config.ReadMode;
import org.redisson.config.SslVerificationMode;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class YaoguangIdAuthorityConfigurationTest {
    private static final String ID = "egon.cola.component.id.";
    private static final String CONFIG = "yaoguang.id-authority.redis.config-file";
    private static final String CONFIGURATION = "top.egon.cola.component.common.id.autoconfigure.IdGeneratorAutoConfiguration";
    private static final String SNOWFLAKE = "top.egon.cola.component.common.id.snowflake.SnowflakeIdGenerator";
    @TempDir Path directory;

    @Test
    void standardSingleAndClusterConfigurationsAreExplicitAndBounded() throws IOException {
        var single = load(single("redis://id-primary.data-system.svc.cluster.local:6379"));
        assertThat(single.isSingleConfig()).isTrue();
        assertThat(single.useSingleServer().getAddress()).isEqualTo("redis://id-primary.data-system.svc.cluster.local:6379");
        assertThat(single.useSingleServer().getRetryAttempts()).isZero();
        assertThat(single.useSingleServer().getUsername()).isEqualTo("yaoguang-id");
        var cluster = load(cluster("rediss://id-a.data-system.svc.cluster.local:6379", "rediss://id-b.data-system.svc.cluster.local:6379"));
        assertThat(cluster.isClusterConfig()).isTrue();
        assertThat(cluster.useClusterServers().getReadMode()).isEqualTo(ReadMode.MASTER);
        assertThat(cluster.useClusterServers().getRetryAttempts()).isZero();
        assertThat(cluster.useClusterServers().getTimeout()).isEqualTo(1200);
        assertThat(cluster.getSslVerificationMode()).isEqualTo(SslVerificationMode.STRICT);
        assertThat(cluster.useClusterServers().isSslEnableEndpointIdentification()).isTrue();
    }

    @Test
    void projectedSecretSymlinkCanBeReadWithoutReplacingTheStandardParser() throws IOException {
        Path target = write(single("redis://127.0.0.1:24191"));
        Path projection = directory.resolve("redis.yml");
        Files.createSymbolicLink(projection, target.getFileName());
        assertThat(YaoguangIdAuthorityConfiguration.authorityConfig(projection.toString(), environment()).isSingleConfig()).isTrue();
    }

    @Test
    void missingUnboundedOrMalformedMountedFilesFailWithoutLeakingTheirContents() throws IOException {
        var environment = environment();
        for (String file : List.of("", "relative.yml", directory.resolve("missing.yml").toString(), directory.toString())) rejected(file, environment);
        rejected(write("password: fixture-secret-must-not-escape\nsingleServerConfig: [invalid\n").toString(), environment);
        rejected(write("x".repeat(32 * 1024 + 1)).toString(), environment);
        Path invalidUtf8 = directory.resolve("invalid-utf8.yml");
        Files.write(invalidUtf8, new byte[] {(byte) 0xc3, (byte) 0x28});
        rejected(invalidUtf8.toString(), environment);
    }

    @Test
    void endpointsCannotSmuggleCredentialsPathsOrAnotherTopology() throws IOException {
        for (String endpoint : List.of("http://id.example:6379", "redis://user:password@id.example:6379",
                "redis://id.example:6379/1", "redis://id.example:6379?redirect=1", "redis://id.example:6379#fragment",
                "redis://id.example", "redis://id.example:0", "redis://id.example:65536")) rejected(write(single(endpoint)).toString(), environment());
        rejected(write(cluster("redis://id.example:6379", "redis://ID.EXAMPLE:6379")).toString(), environment());
        rejected(write(cluster("redis://id-a.example:6379", "rediss://id-b.example:6379")).toString(), environment());
        rejected(write("username: yaoguang-id\npassword: fixture-secret\nsentinelServersConfig:\n"
                + "  masterName: redis-primary\n  sentinelAddresses: [\"redis://id.example:26379\"]\n").toString(), environment());
        rejected(write(single("redis://id.example:6379") + "  database: 1\n").toString(), environment());
    }

    @Test
    void cloudPoolMustBeExplicitAndCannotUseAStaticProductionMachineId() throws IOException {
        Path path = write(single("redis://id-primary.example:6379"));
        for (String absent : List.of("enabled", "redis.enabled", "redis.env", "redis.app")) {
            var missing = new MockEnvironment();
            for (String key : List.of("enabled", "redis.enabled", "redis.env", "redis.app")) {
                if (!key.equals(absent)) missing.setProperty(ID + key, switch (key) {
                    case "enabled", "redis.enabled" -> "true";
                    case "redis.env" -> "prod";
                    default -> "shared-domain";
                });
            }
            rejected(path.toString(), missing);
        }
        for (String invalid : List.of("", "prod:other", "{prod}", "prod env")) rejected(path.toString(), environment().withProperty(ID + "redis.env", invalid));
        rejected(path.toString(), environment().withProperty(ID + "machine-id", "0"));
        rejected(path.toString(), environment().withProperty(ID + "enabled", "false"));
    }

    @Test
    void aclAndNetworkBudgetsCannotBeAbsentOrUnbounded() throws IOException {
        String valid = single("redis://id-primary.example:6379");
        for (String invalid : List.of(valid.replace("username: yaoguang-id\n", ""), valid.replace("password: fixture-secret\n", ""),
                valid.replace("timeout: 1200", "timeout: 10001"), valid.replace("connectTimeout: 1200", "connectTimeout: 0"))) rejected(write(invalid).toString(), environment());
    }

    @Test
    void dedicatedNamedClientWinsRealCommonIdSelectionAndHasOneOwnedShutdown() throws Exception {
        Path file = write(single("redis://id-primary.example:6379"));
        var client = mock(RedissonClient.class);
        var unrelated = mock(RedissonClient.class);
        var script = mock(RScript.class);
        var acquired = new AtomicInteger();
        var released = new AtomicInteger();
        when(client.getScript(any(Codec.class))).thenReturn(script);
        when(script.eval(any(), anyString(), any(), anyList(), any(Object[].class))).thenAnswer(call -> {
            String lua = call.getArgument(1);
            List<Object> keys = call.getArgument(3);
            if (lua.contains("common-id:machine-lease:acquire")) {
                assertThat(keys).hasSize(1025);
                assertThat(keys.getFirst()).isEqualTo("egon:cola:id:{prod:shared-domain}:cursor");
                acquired.incrementAndGet();
                long now = System.currentTimeMillis();
                return List.of(1L, 17L, now, now + 300_000L, 0L, now + 300_000L, "a".repeat(40) + ":1");
            }
            if (lua.contains("common-id:machine-lease:release")) { released.incrementAndGet(); return 1L; }
            throw new AssertionError("Only acquisition and drained close belong to this bounded fixture");
        });
        ClassLoader loader = isolatedIdLoader();
        Class<?> configuration = loader.loadClass(CONFIGURATION);
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        ApplicationContextRunner runner;
        thread.setContextClassLoader(loader);
        try { runner = runner(file).withClassLoader(loader).withConfiguration(AutoConfigurations.of(configuration)); }
        finally { thread.setContextClassLoader(previous); }
        try (var factory = mockStatic(Redisson.class)) {
            factory.when(() -> Redisson.create(any(Config.class))).thenReturn(client);
            runner.withBean("otherRedis", RedissonClient.class, () -> unrelated).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean("redissonClient")).isSameAs(client);
                assertThat(context.getBean("yaoguangIdAuthorityRedissonClient")).isSameAs(client);
                configuration.getMethod("assertIssuanceAvailable").invoke(context.getBean(configuration));
                long id = (long) loader.loadClass(SNOWFLAKE).getMethod("nextLongId").invoke(null);
                assertThat(id).isPositive();
                assertThat((id >>> 12) & 1023L).isEqualTo(17L);
            });
            factory.verify(() -> Redisson.create(any(Config.class)), times(1));
        }
        assertThat(acquired).hasValue(1);
        assertThat(released).hasValue(1);
        verify(client, times(1)).shutdown();
        verifyNoInteractions(unrelated);
    }

    @Test
    void ordinaryLocalProfileDoesNotCreateAnAuthorityConnectionAndCloudRequiresTheMount() {
        try (var factory = mockStatic(Redisson.class)) {
            new ApplicationContextRunner().withUserConfiguration(YaoguangIdAuthorityConfiguration.class)
                    .withInitializer(context -> context.getEnvironment().setActiveProfiles("local"))
                    .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean("redissonClient"));
            runner(null).run(context -> assertThat(context).hasFailed());
            factory.verifyNoInteractions();
        }
    }

    @Test
    void connectionFailureDoesNotExposeTheParserOrCredentialCause() throws IOException {
        Path file = write(single("redis://id-primary.example:6379"));
        try (var factory = mockStatic(Redisson.class)) {
            factory.when(() -> Redisson.create(any(Config.class))).thenThrow(new IllegalStateException("fixture-secret"));
            runner(file).run(context -> {
                assertThat(context).hasFailed();
                Throwable failure = context.getStartupFailure();
                while (failure.getCause() != null) failure = failure.getCause();
                assertThat(failure).hasMessage("YAOGUANG_ID_AUTHORITY_UNAVAILABLE").hasNoCause();
            });
        }
    }

    private ApplicationContextRunner runner(Path file) {
        var runner = new ApplicationContextRunner().withUserConfiguration(YaoguangIdAuthorityConfiguration.class)
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("cloud-native"))
                .withPropertyValues(ID + "enabled=true", ID + "redis.enabled=true", ID + "redis.env=prod", ID + "redis.app=shared-domain");
        return file == null ? runner : runner.withPropertyValues(CONFIG + '=' + file);
    }

    private MockEnvironment environment() {
        return new MockEnvironment().withProperty(ID + "enabled", "true").withProperty(ID + "redis.enabled", "true")
                .withProperty(ID + "redis.env", "prod").withProperty(ID + "redis.app", "shared-domain");
    }

    private Config load(String text) throws IOException { return YaoguangIdAuthorityConfiguration.authorityConfig(write(text).toString(), environment()); }
    private Path write(String text) throws IOException { return Files.writeString(Files.createTempFile(directory, "id-", ".yml"), text); }
    private void rejected(String file, MockEnvironment environment) {
        var failure = assertThrows(IllegalStateException.class, () -> YaoguangIdAuthorityConfiguration.authorityConfig(file, environment));
        assertThat(failure).hasMessage("YAOGUANG_ID_AUTHORITY_BOOTSTRAP_INVALID").hasNoCause();
    }

    private static String single(String address) {
        return "username: yaoguang-id\npassword: fixture-secret\nsingleServerConfig:\n  address: \"" + address
                + "\"\n  connectTimeout: 1200\n  timeout: 1200\n  retryAttempts: 7\n";
    }

    private static String cluster(String first, String second) {
        return "username: yaoguang-id\npassword: fixture-secret\nclusterServersConfig:\n  nodeAddresses: [\"" + first
                + "\", \"" + second + "\"]\n  readMode: SLAVE\n  connectTimeout: 1200\n  timeout: 1200\n  retryAttempts: 7\n";
    }

    /** Production has no static-engine reset; isolate the real CommonID facade as its own tests do. */
    private static ClassLoader isolatedIdLoader() {
        return new ClassLoader(YaoguangIdAuthorityConfigurationTest.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(CONFIGURATION) && !name.startsWith(CONFIGURATION + '$')
                        && !name.startsWith("top.egon.cola.component.common.id.snowflake.")) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) {
                        try (var input = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                            if (input == null) throw new ClassNotFoundException(name);
                            byte[] bytes = input.readAllBytes();
                            loaded = defineClass(name, bytes, 0, bytes.length);
                        } catch (IOException failure) { throw new ClassNotFoundException(name, failure); }
                    }
                    if (resolve) resolveClass(loaded);
                    return loaded;
                }
            }
        };
    }
}
