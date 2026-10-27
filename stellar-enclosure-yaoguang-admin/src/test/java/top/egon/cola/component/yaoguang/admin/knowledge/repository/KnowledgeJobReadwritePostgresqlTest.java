package top.egon.cola.component.yaoguang.admin.knowledge.repository;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import jakarta.validation.Validation;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.shardingsphere.driver.api.yaml.YamlShardingSphereDataSourceFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaPhysicalDataSourceFactory;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingDataSourceBootstrapper;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingTopologyValidator;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingYamlLoader;
import top.egon.cola.component.common.mybatis.sharding.strategy.EgonColaShardingStrategyFactory;
import top.egon.cola.component.common.mybatis.sharding.strategy.EgonColaSingleTableShardingStrategy;
import top.egon.cola.component.yaoguang.admin.knowledge.dao.KnowledgeJobDAO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.po.KnowledgeJobPO;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in only; the URLs must identify one dedicated PostgreSQL primary/physical replica pair. */
@EnabledIfEnvironmentVariable(named = "YAOGUANG_PG_READWRITE_IT", matches = "true")
class KnowledgeJobReadwritePostgresqlTest {
    @Test
    void replicaCandidatesPrimaryCasRollbackAndConcurrentClaim() throws Exception {
        Properties config = loadProtectedConfig();
        String primaryUrl = required(config, "primaryUrl");
        String replicaUrl = required(config, "replicaUrl");
        String username = required(config, "username");
        String password = required(config, "password");
        String database = required(config, "database");
        if (primaryUrl.equals(replicaUrl)) throw new IllegalStateException("DEDICATED_REPLICA_REQUIRED");
        String table = "it_yaoguang_job_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        boolean created = false;
        DataSource logical = null;
        try (var validators = Validation.buildDefaultValidatorFactory()) {
            try (var connection = DriverManager.getConnection(primaryUrl, username, password);
                 var statement = connection.createStatement();
                 var check = statement.executeQuery("SELECT current_database(), pg_is_in_recovery()")) {
                if (!check.next() || !database.equals(check.getString(1)) || check.getBoolean(2)) {
                    throw new IllegalStateException("DEDICATED_PRIMARY_REQUIRED");
                }
            }
            try (var connection = DriverManager.getConnection(primaryUrl, username, password);
                 var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE public." + table + " (id bigint PRIMARY KEY, tenant_id bigint, "
                        + "create_user_id text, create_time timestamptz, update_user_id text, update_time timestamptz, "
                        + "deleted_at timestamp, version bigint, kb_id bigint, type text, resource_id text, actor_id text, "
                        + "payload jsonb, idempotency_key text, request_hash text, status text, stage text, attempt integer, "
                        + "next_attempt_at timestamptz, lease_owner text, lease_token bigint, lease_expires_at timestamptz, "
                        + "error_code text, result jsonb, retry_of_job_id bigint, revision bigint)");
                created = true;
                statement.execute("INSERT INTO public." + table + " (id,tenant_id,version,status,lease_token,revision,next_attempt_at) "
                        + "VALUES (42,1,7,'QUEUED',0,1,CURRENT_TIMESTAMP - INTERVAL '1 minute')");
            }
            awaitReplica(replicaUrl, username, password, database, table);
            var validation = new ValidationUtils(validators.getValidator());
            var primary = source("writer", "shard_0", EgonColaShardingProperties.DataSourceRoleEnum.PRIMARY, primaryUrl, username, password);
            var replica = source("reader", "shard_0", EgonColaShardingProperties.DataSourceRoleEnum.REPLICA, replicaUrl, username, password);
            var properties = EgonColaShardingProperties.builder()
                    .mode(EgonColaShardingProperties.ModeEnum.SHARDING_READWRITE)
                    .configStyle(EgonColaShardingProperties.ConfigStyleEnum.STRATEGY)
                    .dataSources(List.of(primary, replica))
                    .tables(Map.of(table, new EgonColaShardingProperties.TableProperties("SINGLE", "shard_0", null, null, null)))
                    .build();
            var loader = new EgonColaShardingYamlLoader(new EgonColaShardingStrategyFactory(validation,
                    Map.of("SINGLE", new EgonColaSingleTableShardingStrategy())), new DefaultResourceLoader(), new StandardEnvironment());
            logical = new EgonColaShardingDataSourceBootstrapper(new EgonColaPhysicalDataSourceFactory(), loader,
                    new EgonColaShardingTopologyValidator(validation), YamlShardingSphereDataSourceFactory::createDataSource)
                    .createDataSource(properties);
            var jdbc = new JdbcTemplate(logical);
            var transaction = new TransactionTemplate(new DataSourceTransactionManager(logical));
            var configuration = new MybatisConfiguration();
            String resource = "mybatis/mapper/knowledge/KnowledgeJobDAO.xml";
            try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
                new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
            }
            var now = Instant.now();
            var row = KnowledgeJobPO.builder().id(42L).tenantId(1L).version(7L).status("QUEUED").leaseToken(0L).build();
            String prefix = KnowledgeJobDAO.class.getName() + ".";
            String select = configuration.getMappedStatement(prefix + "selectClaimable")
                    .getBoundSql(Map.of("now", now, "slots", 1)).getSql().replace("yaoguang_knowledge_job", table);
            String claim = configuration.getMappedStatement(prefix + "claimJob")
                    .getBoundSql(Map.of("et", row, "leaseOwner", "worker", "leaseToken", 1L,
                            "leaseExpiresAt", now.plusSeconds(120), "now", now, "MP_OPTLOCK_VERSION_ORIGINAL", 7L))
                    .getSql().replace("yaoguang_knowledge_job", table);
            String heartbeat = configuration.getMappedStatement(prefix + "heartbeatJob")
                    .getBoundSql(Map.of("et", row, "leaseToken", 1L, "leaseExpiresAt", now.plusSeconds(120),
                            "now", now, "MP_OPTLOCK_VERSION_ORIGINAL", 8L))
                    .getSql().replace("yaoguang_knowledge_job", table);
            String finish = configuration.getMappedStatement(prefix + "finishJob")
                    .getBoundSql(Map.of("et", row, "leaseToken", 1L, "now", now,
                            "MP_OPTLOCK_VERSION_ORIGINAL", 9L))
                    .getSql().replace("yaoguang_knowledge_job", table);
            transaction.executeWithoutResult(status -> {
                assertThat(claim(jdbc, claim, now)).isEqualTo(1);
                status.setRollbackOnly();
            });
            var barrier = new CyclicBarrier(2);
            try (var workers = Executors.newFixedThreadPool(2)) {
                var first = workers.submit(() -> transaction.execute(status -> attempt(jdbc, select, claim, now, barrier)));
                var second = workers.submit(() -> transaction.execute(status -> attempt(jdbc, select, claim, now, barrier)));
                assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(0, 1);
            }
            transaction.executeWithoutResult(status -> {
                assertThat(heartbeat(jdbc, heartbeat, now, 8L, 1L)).isEqualTo(1);
                status.setRollbackOnly();
            });
            int renewed = transaction.execute(status -> heartbeat(jdbc, heartbeat, now, 8L, 1L));
            int wrongToken = transaction.execute(status -> heartbeat(jdbc, heartbeat, now, 9L, 2L));
            assertThat(renewed).isEqualTo(1);
            assertThat(wrongToken).isZero();
            transaction.executeWithoutResult(status -> {
                assertThat(finish(jdbc, finish, now)).isEqualTo(1);
                status.setRollbackOnly();
            });
            int finished = transaction.execute(status -> finish(jdbc, finish, now));
            assertThat(finished).isEqualTo(1);
            try (var connection = DriverManager.getConnection(primaryUrl, username, password);
                 var result = connection.createStatement().executeQuery("SELECT version, lease_token, status FROM public." + table)) {
                assertThat(result.next()).isTrue();
                assertThat(result.getLong(1)).isEqualTo(10L);
                assertThat(result.getLong(2)).isEqualTo(1L);
                assertThat(result.getString(3)).isEqualTo("SUCCEEDED");
            }
        } finally {
            try {
                if (logical instanceof AutoCloseable closeable) closeable.close();
            } finally {
                if (created) {
                    try (var connection = DriverManager.getConnection(primaryUrl, username, password);
                         var statement = connection.createStatement()) {
                        statement.execute("DROP TABLE public." + table);
                    }
                }
            }
        }
    }

    private static int attempt(JdbcTemplate jdbc, String select, String claim, Instant now, CyclicBarrier barrier) {
        assertThat(jdbc.query(select, (row, index) -> row.getLong("id"), Timestamp.from(now), Timestamp.from(now), 1)).containsExactly(42L);
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IllegalStateException("CLAIM_BARRIER_FAILED", failure);
        }
        return claim(jdbc, claim, now);
    }

    private static int claim(JdbcTemplate jdbc, String sql, Instant now) {
        return jdbc.update(sql, "worker", 1L, Timestamp.from(now.plusSeconds(120)), "worker", Timestamp.from(now),
                42L, 1L, 7L, "QUEUED", 0L, Timestamp.from(now), Timestamp.from(now));
    }

    private static int heartbeat(JdbcTemplate jdbc, String sql, Instant now, long version, long token) {
        return jdbc.update(sql, Timestamp.from(now.plusSeconds(180)), "worker", Timestamp.from(now),
                42L, 1L, version, token, Timestamp.from(now));
    }

    private static int finish(JdbcTemplate jdbc, String sql, Instant now) {
        return jdbc.update(sql, "SUCCEEDED", "DONE", 1, Timestamp.from(now), null, null,
                "worker", Timestamp.from(now), 42L, 1L, 9L, 1L, Timestamp.from(now));
    }

    private static void awaitReplica(String url, String user, String password, String database, String table) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        SQLException last = null;
        while (System.nanoTime() < deadline) {
            try (var connection = DriverManager.getConnection(url, user, password);
                 var result = connection.createStatement().executeQuery("SELECT current_database(), pg_is_in_recovery(), id FROM public." + table)) {
                if (result.next() && database.equals(result.getString(1)) && result.getBoolean(2) && result.getLong(3) == 42L) return;
            } catch (SQLException failure) {
                last = failure;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Dedicated replica did not replay the fixture", last);
    }

    private static EgonColaShardingProperties.PhysicalDataSourceProperties source(String name, String group,
            EgonColaShardingProperties.DataSourceRoleEnum role, String url, String username, String password) {
        return new EgonColaShardingProperties.PhysicalDataSourceProperties(name, group, role,
                "org.postgresql.Driver", url, username, password);
    }

    private static Properties loadProtectedConfig() throws Exception {
        String configured = System.getenv("YAOGUANG_PG_TEST_CONFIG");
        if (configured == null || configured.isBlank()) throw new IllegalStateException("DEDICATED_TEST_CONFIG_REQUIRED");
        Path path = Path.of(configured);
        if (!path.isAbsolute() || Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("DEDICATED_TEST_CONFIG_REQUIRED");
        }
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (permissions.stream().anyMatch(permission -> permission.name().startsWith("GROUP_")
                || permission.name().startsWith("OTHERS_"))) {
            throw new IllegalStateException("DEDICATED_TEST_CONFIG_PERMISSIONS_UNSAFE");
        }
        var result = new Properties();
        try (var input = Files.newInputStream(path)) { result.load(input); }
        return result;
    }

    private static String required(Properties config, String name) {
        String value = config.getProperty(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing dedicated test setting: " + name);
        return value;
    }
}
