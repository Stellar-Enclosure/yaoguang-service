package top.egon.cola.component.yaoguang.admin.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.common.mybatis.ddl.EgonColaDdlManifestBO;
import top.egon.cola.component.common.mybatis.ddl.EgonColaDdlTargetBO;
import top.egon.cola.component.common.mybatis.ddl.EgonColaPostgreDdlRunner;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingTopologyValidator;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GatewayRuntimeMigrationModeTest {
    private static final String FINGERPRINT = "a".repeat(64);

    @Test
    void runtimeOnlyReadsBothInstalledManifests() throws Exception {
        var mapper = new ObjectMapper();
        var business = manifest(mapper, "db/egon-mp/repository-manifest.json");
        var outbox = manifest(mapper, "db/egon-outbox-mp/manifest.json");
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        var businessRows = installed(connection, "public", business);
        var outboxRows = installed(connection, "egon_outbox", outbox);
        var primary = new EgonColaShardingProperties.PhysicalDataSourceProperties("primary", "yaoguang_0",
                EgonColaShardingProperties.DataSourceRoleEnum.PRIMARY, "org.postgresql.Driver",
                "jdbc:postgresql://localhost/yaoguang", "runtime", "test");
        var sharding = EgonColaShardingProperties.builder().mode(EgonColaShardingProperties.ModeEnum.SHARDING)
                .configStyle(EgonColaShardingProperties.ConfigStyleEnum.STRATEGY)
                .dataSources(List.of(primary)).build();
        var script = business.scripts().getLast();
        var deployment = new GatewayPersistenceProperties(1L, 1L, "service", script.version(), script.sha256(), false);
        var topology = mock(EgonColaShardingTopologyValidator.class);
        when(topology.validate(any(), any())).thenReturn(new EgonColaShardingTopologyValidator.TopologyBO(
                new byte[]{1}, Map.of(), Map.of("yaoguang_0", "public"), Set.of(), FINGERPRINT));
        var runner = mock(EgonColaPostgreDdlRunner.class);
        var factory = new GatewayManagedDdlFactory(sharding, mapper, deployment, topology, runner);
        assertThat(factory.prepareSchema(Map.of("primary", source), new byte[]{1})).containsExactly((byte) 1);
        verify(runner, never()).run(any());
        verify(businessRows).close();
        verify(outboxRows).close();
        verify(connection, org.mockito.Mockito.times(2)).setReadOnly(true);
        verify(connection, org.mockito.Mockito.times(2)).rollback();
    }

    @Test
    void runtimeRejectsAnEmptyHistoryWithoutMigrating() throws Exception {
        var mapper = new ObjectMapper();
        var manifest = manifest(mapper, "db/egon-mp/repository-manifest.json");
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(any())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        var target = new EgonColaDdlTargetBO("primary", "public", EgonColaDdlTargetBO.RoleEnum.SHARD,
                source, manifest, FINGERPRINT);
        assertThatThrownBy(() -> GatewayManagedDdlFactory.verifyInstalledSchema(target))
                .isInstanceOf(IllegalStateException.class).hasMessage("SCHEMA_MIGRATION_REQUIRED");
        verify(connection).rollback();
    }

    @Test
    void migrationRequiresTheExplicitSingleArgument() {
        GatewayPersistenceMigrationCli.requireInvocation(new String[]{"migrate-only"});
        assertThatThrownBy(() -> GatewayPersistenceMigrationCli.requireInvocation(new String[]{}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GatewayPersistenceMigrationCli.requireInvocation(new String[]{"migrate-only", "extra"}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static EgonColaDdlManifestBO manifest(ObjectMapper mapper, String resource) throws Exception {
        try (var input = GatewayRuntimeMigrationModeTest.class.getClassLoader().getResourceAsStream(resource)) {
            return mapper.readValue(input, EgonColaDdlManifestBO.class);
        }
    }

    private static ResultSet installed(Connection connection, String schema, EgonColaDdlManifestBO manifest) throws Exception {
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        var target = new EgonColaDdlTargetBO("primary", schema, EgonColaDdlTargetBO.RoleEnum.SHARD,
                mock(DataSource.class), manifest, FINGERPRINT);
        when(connection.prepareStatement("SELECT script,type,version,checksum,route_fingerprint,tenant_id FROM "
                + target.getDdlGenerator().getDdlHistory() + " ORDER BY version")).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        Boolean[] next = new Boolean[manifest.scripts().size() + 1];
        java.util.Arrays.fill(next, Boolean.TRUE);
        next[next.length - 1] = Boolean.FALSE;
        when(rows.next()).thenReturn(next[0], java.util.Arrays.copyOfRange(next, 1, next.length));
        when(rows.getString(1)).thenReturn(manifest.scripts().getFirst().path(),
                manifest.scripts().stream().skip(1).map(EgonColaDdlManifestBO.ScriptBO::path).toArray(String[]::new));
        when(rows.getString(2)).thenReturn("SQL");
        when(rows.getString(3)).thenReturn(manifest.scripts().getFirst().version(),
                manifest.scripts().stream().skip(1).map(EgonColaDdlManifestBO.ScriptBO::version).toArray(String[]::new));
        when(rows.getString(4)).thenReturn(manifest.scripts().getFirst().sha256(),
                manifest.scripts().stream().skip(1).map(EgonColaDdlManifestBO.ScriptBO::sha256).toArray(String[]::new));
        when(rows.getString(5)).thenReturn(FINGERPRINT);
        return rows;
    }
}
