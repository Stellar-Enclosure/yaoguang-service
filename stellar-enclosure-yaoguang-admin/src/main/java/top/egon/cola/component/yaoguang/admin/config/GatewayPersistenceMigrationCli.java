package top.egon.cola.component.yaoguang.admin.config;

import jakarta.validation.Validation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.common.mybatis.ddl.EgonColaPostgreDdlRunner;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaPhysicalDataSourceFactory;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingTopologyValidator;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingYamlLoader;
import top.egon.cola.component.common.mybatis.sharding.strategy.EgonColaShardingStrategyFactory;
import top.egon.cola.component.common.mybatis.sharding.strategy.EgonColaSingleTableShardingStrategy;
import top.egon.cola.component.common.mybatis.sharding.strategy.EgonColaStandardTenantIdShardingStrategy;
import top.egon.cola.component.common.mybatis.sharding.strategy.EgonColaTechnicalGroupShardingStrategy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;

/** Runs the existing application and Outbox manifests once with a separately mounted migration configuration. */
@Slf4j
public final class GatewayPersistenceMigrationCli {
    private GatewayPersistenceMigrationCli() {
    }

    public static void run(String[] args) {
        requireInvocation(args);
        var environment = new StandardEnvironment();
        Path config = Path.of(environment.getRequiredProperty("YAOGUANG_MIGRATION_CONFIG"));
        if (!config.isAbsolute() || !Files.isRegularFile(config) || !Files.isReadable(config)) {
            throw new IllegalArgumentException("YAOGUANG_MIGRATION_CONFIG_REQUIRED");
        }
        environment.getPropertySources().addFirst(new MapPropertySource("migrationConfig", Map.of(
                "spring.config.location", config.toUri().toString(), "spring.profiles.active", "migration")));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        Binder binder = Binder.get(environment);
        var sharding = binder.bind(EgonColaShardingProperties.PREFIX, EgonColaShardingProperties.class).get();
        var deployment = binder.bind("yaoguang.persistence", GatewayPersistenceProperties.class).get();
        if (!Boolean.TRUE.equals(deployment.getManagedDdlEnabled())) {
            throw new IllegalArgumentException("YAOGUANG_MIGRATION_DDL_OWNERSHIP_REQUIRED");
        }
        try (var validators = Validation.buildDefaultValidatorFactory()) {
            var validation = new ValidationUtils(validators.getValidator());
            validation.validate(sharding);
            validation.validate(deployment);
            var topology = new EgonColaShardingTopologyValidator(validation);
            var mapper = Jackson2ObjectMapperBuilder.json().build();
            var runner = new EgonColaPostgreDdlRunner(validation, new PathMatchingResourcePatternResolver(),
                    Clock.systemUTC(), Duration.ofSeconds(30), Duration.ofSeconds(300));
            var managed = new GatewayManagedDdlFactory(sharding, mapper, deployment, topology, runner);
            var strategies = new EgonColaShardingStrategyFactory(validation, Map.of(
                    "STANDARD_TENANT_ID", new EgonColaStandardTenantIdShardingStrategy(),
                    "SINGLE", new EgonColaSingleTableShardingStrategy(),
                    "TECHNICAL_GROUP", new EgonColaTechnicalGroupShardingStrategy()));
            byte[] yaml = new EgonColaShardingYamlLoader(strategies, new DefaultResourceLoader(), environment)
                    .load(sharding);
            var factory = new EgonColaPhysicalDataSourceFactory();
            var physical = factory.create(sharding);
            try {
                byte[] prepared = managed.prepareSchema(physical, yaml);
                var materialized = topology.validate(sharding, prepared);
                log.info("Yaoguang persistence migration completed: routeFingerprint={}", materialized.fingerprint());
            } finally {
                factory.close(physical.values());
            }
        } catch (java.sql.SQLException failure) {
            throw new IllegalStateException("YAOGUANG_MIGRATION_FAILED", failure);
        }
    }

    static void requireInvocation(String[] args) {
        if (args == null || args.length != 1 || !"migrate-only".equals(args[0])) {
            throw new IllegalArgumentException("USAGE: migrate-only");
        }
    }
}
