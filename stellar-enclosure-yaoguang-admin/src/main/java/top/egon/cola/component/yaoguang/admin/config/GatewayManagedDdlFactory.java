package top.egon.cola.component.yaoguang.admin.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.shardingsphere.driver.api.yaml.YamlShardingSphereDataSourceFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import top.egon.cola.component.common.mybatis.ddl.EgonColaDdlManifestBO;
import top.egon.cola.component.common.mybatis.ddl.EgonColaDdlResult;
import top.egon.cola.component.common.mybatis.ddl.EgonColaManagedDdlInitializer;
import top.egon.cola.component.common.mybatis.ddl.EgonColaDdlTargetBO;
import top.egon.cola.component.common.mybatis.ddl.EgonColaPostgreDdlRunner;
import top.egon.cola.component.common.mybatis.exception.EgonColaMybatisPlusConfigurationException;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingDataSourceBootstrapper;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingTopologyValidator;

/**
 * 中文说明：{@code GatewayManagedDdlConfiguration} 提供的组件扩展点实现：在组件已经建好物理连接池并校验过 YAML 之后、
 * 逻辑数据源创建<b>之前</b>，按进程职责执行迁移或只读校验，只有全部目标成功才把创建逻辑数据源的工作交回组件原厂的
 * {@link YamlShardingSphereDataSourceFactory}。拓扑不重新发明：再次调用组件 {@link EgonColaShardingTopologyValidator}
 * 得到同一份 profiles/schema/fingerprint，因此绝不自行拼接 hash 算法，也不复制 bootstrapper。
 * English summary: The component extension point contributed by {@code GatewayManagedDdlConfiguration}: once the component
 * has built the physical pools and validated the YAML, and <b>before</b> the logical datasource exists, the managed DDL is
 * executed by migration credentials or verified read-only by runtime credentials before logical-datasource creation uses the component's own
 * {@link YamlShardingSphereDataSourceFactory}. The topology is never re-derived locally — the component
 * {@link EgonColaShardingTopologyValidator} is invoked again to obtain the same profiles/schema/fingerprint, so no
 * fingerprint hashing algorithm is reinvented and no bootstrapper copy is made.
 *
 * 用法 / Usage: 仅由 {@code GatewayManagedDdlConfiguration} 以 {@code egonColaShardingLogicalDataSourceFactory} 名义装配；
 * 业务代码不得直接调用。失败一律向上抛出以 fail-closed 启动，空库外的未知 schema 由 runner 拒绝而不是本机修复。
 */
@Slf4j
@RequiredArgsConstructor
public final class GatewayManagedDdlFactory implements EgonColaShardingDataSourceBootstrapper.LogicalDataSourceFactory {

    private static final String MANIFEST_RESOURCE = "db/egon-mp/repository-manifest.json";

    private final EgonColaShardingProperties shardingProperties;
    private final ObjectMapper objectMapper;
    private final GatewayPersistenceProperties persistenceProperties;
    @Qualifier("egonColaShardingTopologyValidator")
    private final EgonColaShardingTopologyValidator topologyValidator;
    @Qualifier("egonColaPostgreDdlRunner")
    private final EgonColaPostgreDdlRunner ddlRunner;
    private final Duration topologyReadyTimeout;

    public GatewayManagedDdlFactory(EgonColaShardingProperties shardingProperties, ObjectMapper objectMapper,
                                    GatewayPersistenceProperties persistenceProperties,
                                    EgonColaShardingTopologyValidator topologyValidator, EgonColaPostgreDdlRunner ddlRunner) {
        this(shardingProperties, objectMapper, persistenceProperties, topologyValidator, ddlRunner, Duration.ofSeconds(60));
    }

    @Override
    public DataSource create(Map<String, DataSource> physical, byte[] yaml) throws Exception {
        byte[] prepared = prepareSchema(physical, yaml);
        return YamlShardingSphereDataSourceFactory.createDataSource(physical, prepared);
    }

    /** Uses the same manifests for the one-shot migration and read-only runtime verification. */
    public byte[] prepareSchema(Map<String, DataSource> physical, byte[] yaml) throws SQLException {
        // 期望版本/摘要先于拓扑与任何连接动作校验：配置错配是部署错误，不该表现为一次半途而废的 DDL 尝试。
        // The expected version/checksum is checked before the topology and any connection work: a mis-deployment is a
        // configuration error and must not surface as a half-executed DDL attempt.
        EgonColaDdlManifestBO manifest = readManifest();
        requireExpectedScript(manifest);
        var topology = topologyValidator.validate(shardingProperties, yaml);
        var targets = targets(physical, topology, manifest);
        if (Boolean.TRUE.equals(persistenceProperties.getManagedDdlEnabled())) {
            for (var target : targets) {
                reconcileCompatibleOutboxFingerprint(target);
            }
            ddlRunner.run(targets).stream()
                    .filter(result -> EgonColaDdlResult.StatusEnum.APPLIED.equals(result.status()))
                    .forEach(result -> log.info("managed ddl applied alias={} schema={} version={}",
                            result.alias(), result.schema(), result.version()));
        } else {
            for (var target : targets) {
                verifyInstalledSchema(target);
            }
        }
        if (shardingProperties.getMode() == EgonColaShardingProperties.ModeEnum.SHARDING_READWRITE) {
            var primaries = new LinkedHashMap<String, EgonColaShardingProperties.PhysicalDataSourceProperties>();
            shardingProperties.getDataSources().stream()
                    .filter(source -> source.role() == EgonColaShardingProperties.DataSourceRoleEnum.PRIMARY)
                    .forEach(source -> primaries.put(source.logicalName(), source));
            EgonColaManagedDdlInitializer.awaitReplicaReplay(shardingProperties.getDataSources(), primaries,
                    physical, topologyReadyTimeout);
        }
        return topology.yaml();
    }

    /**
     * Advances {@code egon_outbox.ddl_history} from a verified compatible pre-additive-table route fingerprint to
     * {@code target.routeFingerprint()} when all component outbox scripts are already installed.
     */
    static void reconcileCompatibleOutboxFingerprint(EgonColaDdlTargetBO target) throws SQLException {
        if (!"egon_outbox".equals(target.schema()) || target.compatibleRouteFingerprints().isEmpty()) {
            return;
        }
        String historyTable = target.getDdlGenerator().getDdlHistory();
        try (var connection = target.dataSource().getConnection()) {
            if (connection == null) {
                return;
            }
            connection.setAutoCommit(false);
            try {
                try (var existsStmt = connection.prepareStatement("SELECT to_regclass(?)")) {
                    if (existsStmt == null) {
                        connection.rollback();
                        return;
                    }
                    existsStmt.setQueryTimeout(30);
                    existsStmt.setString(1, historyTable);
                    try (var existsRs = existsStmt.executeQuery()) {
                        if (existsRs == null || !existsRs.next() || existsRs.getString(1) == null) {
                            connection.rollback();
                            return;
                        }
                    }
                }
                try (var lockStmt = connection.prepareStatement("LOCK TABLE " + historyTable + " IN SHARE ROW EXCLUSIVE MODE")) {
                    lockStmt.setQueryTimeout(30);
                    lockStmt.execute();
                }
                int installed = 0;
                String latestFingerprint = null;
                try (var statement = connection.prepareStatement(
                        "SELECT script,type,version,checksum,route_fingerprint,tenant_id FROM "
                                + historyTable + " ORDER BY version")) {
                    statement.setQueryTimeout(30);
                    try (var rows = statement.executeQuery()) {
                        while (rows.next()) {
                            if (installed >= target.manifest().scripts().size()) {
                                connection.rollback();
                                return;
                            }
                            var script = target.manifest().scripts().get(installed++);
                            String fingerprint = rows.getString(5);
                            if (!script.path().equals(rows.getString(1)) || !"SQL".equals(rows.getString(2))
                                    || !script.version().equals(rows.getString(3))
                                    || !script.sha256().equals(rows.getString(4)) || rows.getLong(6) != 0
                                    || !(target.routeFingerprint().equals(fingerprint)
                                        || target.compatibleRouteFingerprints().contains(fingerprint))) {
                                connection.rollback();
                                return;
                            }
                            latestFingerprint = fingerprint;
                        }
                    }
                }
                if (installed == target.manifest().scripts().size()
                        && latestFingerprint != null
                        && !target.routeFingerprint().equals(latestFingerprint)
                        && target.compatibleRouteFingerprints().contains(latestFingerprint)) {
                    for (String compatible : target.compatibleRouteFingerprints()) {
                        try (var update = connection.prepareStatement(
                                "UPDATE " + historyTable + " SET route_fingerprint = ? WHERE tenant_id = 0 AND route_fingerprint = ?")) {
                            update.setQueryTimeout(30);
                            update.setString(1, target.routeFingerprint());
                            update.setString(2, compatible);
                            update.executeUpdate();
                        }
                    }
                    connection.commit();
                    return;
                }
                connection.rollback();
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    /** Runtime credentials only read history; a pending, changed or foreign schema must be migrated separately. */
    static void verifyInstalledSchema(EgonColaDdlTargetBO target) throws SQLException {
        try (var connection = target.dataSource().getConnection()) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement(
                    "SELECT script,type,version,checksum,route_fingerprint,tenant_id FROM "
                            + target.getDdlGenerator().getDdlHistory() + " ORDER BY version")) {
                statement.setQueryTimeout(30);
                try (var rows = statement.executeQuery()) {
                    int installed = 0;
                    String latestFingerprint = null;
                    while (rows.next()) {
                        if (installed >= target.manifest().scripts().size()) {
                            throw new IllegalStateException("SCHEMA_HISTORY_MISMATCH");
                        }
                        var script = target.manifest().scripts().get(installed++);
                        String fingerprint = rows.getString(5);
                        if (!script.path().equals(rows.getString(1)) || !"SQL".equals(rows.getString(2))
                                || !script.version().equals(rows.getString(3))
                                || !script.sha256().equals(rows.getString(4)) || rows.getLong(6) != 0
                                || !(target.routeFingerprint().equals(fingerprint)
                                    || target.compatibleRouteFingerprints().contains(fingerprint))) {
                            throw new IllegalStateException("SCHEMA_HISTORY_MISMATCH");
                        }
                        latestFingerprint = fingerprint;
                    }
                    if (installed != target.manifest().scripts().size()
                            || !target.routeFingerprint().equals(latestFingerprint)) {
                        throw new IllegalStateException("SCHEMA_MIGRATION_REQUIRED");
                    }
                }
            } finally {
                connection.rollback();
            }
        }
    }

    private EgonColaDdlManifestBO readManifest() {
        return readManifest(MANIFEST_RESOURCE);
    }

    private EgonColaDdlManifestBO readManifest(String resource) {
        try (InputStream manifestStream = getClass().getClassLoader().getResourceAsStream(resource)) {
            if (manifestStream == null) {
                throw new EgonColaMybatisPlusConfigurationException("DDL_MANIFEST_MISSING");
            }
            return objectMapper.readValue(manifestStream, EgonColaDdlManifestBO.class);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private void requireExpectedScript(EgonColaDdlManifestBO manifest) {
        EgonColaDdlManifestBO.ScriptBO head = manifest.scripts().get(manifest.scripts().size() - 1);
        if (!head.version().equals(persistenceProperties.getExpectedSchemaVersion())
                || !head.sha256().equals(persistenceProperties.getExpectedSchemaSha256())) {
            throw new EgonColaMybatisPlusConfigurationException("SCHEMA_MANIFEST_MISMATCH");
        }
    }

    private List<EgonColaDdlTargetBO> targets(Map<String, DataSource> physical,
                                              EgonColaShardingTopologyValidator.TopologyBO topology,
                                              EgonColaDdlManifestBO manifest) {
        // Preserve installed history compatibility across additive table evolutions (avatar + workspace tree/category/acl + multimodal asset).
        var preAssetProfiles = new java.util.TreeMap<>(topology.profiles());
        preAssetProfiles.remove("yaoguang_knowledge_asset");
        String preAssetFingerprint = EgonColaShardingTopologyValidator.fingerprint(preAssetProfiles, topology.schemas());

        var preWorkspaceProfiles = new java.util.TreeMap<>(preAssetProfiles);
        preWorkspaceProfiles.remove("yaoguang_knowledge_category");
        preWorkspaceProfiles.remove("yaoguang_knowledge_folder");
        preWorkspaceProfiles.remove("yaoguang_knowledge_acl");
        String preWorkspaceFingerprint = EgonColaShardingTopologyValidator.fingerprint(preWorkspaceProfiles, topology.schemas());

        var preAvatarProfiles = new java.util.TreeMap<>(preWorkspaceProfiles);
        preAvatarProfiles.remove("yaoguang_portal_avatar");
        String preAvatarFingerprint = EgonColaShardingTopologyValidator.fingerprint(preAvatarProfiles, topology.schemas());

        var compatibleFingerprints = java.util.stream.Stream.of(preAssetFingerprint, preWorkspaceFingerprint, preAvatarFingerprint)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        java.util.Set<String> shardLogicalGroups = topology.profiles().values().stream()
                .filter(profile -> profile.kind() != top.egon.cola.component.common.mybatis.routing.EgonColaRoutingProfileBO.TableKindEnum.SINGLE)
                .flatMap(profile -> profile.actualNodes().values().stream())
                .flatMap(List::stream)
                .map(top.egon.cola.component.common.mybatis.routing.EgonColaPhysicalTargetBO::group)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        boolean emptyProfilesFallback = topology.profiles().isEmpty();
        boolean hasDedicatedSingleGroup = !emptyProfilesFallback && shardingProperties.getDataSources().stream()
                .filter(ds -> EgonColaShardingProperties.DataSourceRoleEnum.PRIMARY.equals(ds.role()))
                .anyMatch(ds -> !shardLogicalGroups.contains(ds.logicalName()));

        List<EgonColaDdlTargetBO> targets = new ArrayList<>();
        for (EgonColaShardingProperties.PhysicalDataSourceProperties dataSource : shardingProperties.getDataSources()) {
            if (!EgonColaShardingProperties.DataSourceRoleEnum.PRIMARY.equals(dataSource.role())) {
                continue;
            }
            DataSource physicalDataSource = physical.get(dataSource.name());
            String schema = topology.schemas().get(dataSource.logicalName());
            if (physicalDataSource == null || schema == null) {
                throw new EgonColaMybatisPlusConfigurationException("DDL_PRIMARY_TARGET_UNRESOLVED");
            }
            boolean isShardGroup = emptyProfilesFallback || shardLogicalGroups.contains(dataSource.logicalName());
            if (isShardGroup) {
                targets.add(new EgonColaDdlTargetBO(dataSource.name(), schema,
                        EgonColaDdlTargetBO.RoleEnum.SHARD, physicalDataSource, manifest, topology.fingerprint(),
                        compatibleFingerprints));
            }
            if (!hasDedicatedSingleGroup || !isShardGroup) {
                targets.add(new EgonColaDdlTargetBO(dataSource.name(), "egon_outbox",
                        EgonColaDdlTargetBO.RoleEnum.MASTER_DATA, physicalDataSource,
                        readManifest("db/egon-outbox-mp/manifest.json"), topology.fingerprint(),
                        compatibleFingerprints));
            }
        }
        if (targets.isEmpty()) {
            throw new EgonColaMybatisPlusConfigurationException("DDL_PRIMARY_TARGET_UNRESOLVED");
        }
        return List.copyOf(targets);
    }
}
