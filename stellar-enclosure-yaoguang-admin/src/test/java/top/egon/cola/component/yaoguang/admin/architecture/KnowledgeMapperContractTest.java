package top.egon.cola.component.yaoguang.admin.architecture;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.ResultMapping;
import org.apache.ibatis.reflection.DefaultReflectorFactory;
import org.apache.ibatis.reflection.MetaClass;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.yaoguang.admin.file.dao.PortalAvatarDAO;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeMapperContractTest {
    @Test
    void allLocalMapperFilesParseAndEveryMappedPropertyBelongsToItsCarrier() throws Exception {
        var configuration = new MybatisConfiguration();
        Path root = Path.of("src/main/resources/mybatis/mapper");
        try (var files = Files.walk(root)) {
            var mappers = files.filter(path -> path.toString().endsWith(".xml")).sorted().toList();
            assertThat(mappers).hasSize(10);
            for (Path mapper : mappers) {
                assertThat(Files.readString(mapper)).doesNotContain("gateway_group", "gateway_release", "release_id");
                try (var input = Files.newInputStream(mapper)) {
                    new XMLMapperBuilder(input, configuration, mapper.toString(), configuration.getSqlFragments()).parse();
                }
            }
        }
        for (var result : configuration.getResultMaps()) {
            if (Map.class.isAssignableFrom(result.getType())) { continue; }
            var carrier = MetaClass.forClass(result.getType(), new DefaultReflectorFactory());
            for (var field : result.getResultMappings()) {
                if (field.getProperty() != null) {
                    assertThat(carrier.hasSetter(field.getProperty()))
                            .as("%s must expose mapped property %s", result.getType().getName(), field.getProperty())
                            .isTrue();
                }
            }
        }
        for (Class<?> mapper : configuration.getMapperRegistry().getMappers()) {
            for (String method : List.of("selectActiveById", "selectActiveByIds", "deleteVersionedById")) {
                String statementId = mapper.getName() + '.' + method;
                assertThat(configuration.hasStatement(statementId, false))
                        .as("%s must satisfy the native Mapper XML startup contract", statementId)
                        .isTrue();
                assertThat(configuration.getMappedStatement(statementId, false).getResource())
                        .as("%s must be backed by an XML statement", statementId)
                        .endsWith(".xml");
            }
        }
    }

    @Test
    void ownedAvatarQuerySelectsEveryMappedColumnForPersistedModelValidation() throws Exception {
        var configuration = new MybatisConfiguration();
        Path mapper = Path.of("src/main/resources/mybatis/mapper/file/PortalAvatarDAO.xml");
        try (var input = Files.newInputStream(mapper)) {
            new XMLMapperBuilder(input, configuration, mapper.toString(), configuration.getSqlFragments()).parse();
        }
        var statement = configuration.getMappedStatement(PortalAvatarDAO.class.getName() + ".selectOwned");
        var bound = statement.getBoundSql(Map.of(
                "tenantId", 11L, "identityTenantId", 12L, "ownerSubject", "owner", "fileId", "file"));
        var sql = bound.getSql();
        var columns = sql.substring("SELECT".length(), sql.indexOf("FROM"));
        assertThat(Arrays.stream(columns.split(",")).map(String::strip))
                .containsExactlyInAnyOrderElementsOf(statement.getResultMaps().getFirst().getResultMappings().stream()
                        .map(ResultMapping::getColumn).toList());
        assertThat(sql.replaceAll("\\s+", " ").trim()).endsWith(
                "WHERE tenant_id = ? AND identity_tenant_id = ? AND owner_subject = ? AND file_id = ? AND deleted_at IS NULL");
        assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                .containsExactly("tenantId", "identityTenantId", "ownerSubject", "fileId");
    }

    @Test
    void auditLifecycleStatementRequiresTenantAndOriginalVersionWithoutPhysicalDelete() throws Exception {
        var configuration = new MybatisConfiguration();
        Path mapper = Path.of("src/main/resources/mybatis/mapper/observability/GatewayAuditLogDAO.xml");
        try (var input = Files.newInputStream(mapper)) {
            new XMLMapperBuilder(input, configuration, mapper.toString(), configuration.getSqlFragments()).parse();
        }
        var statement = configuration.getMappedStatement(
                "top.egon.cola.component.yaoguang.admin.observability.dao.GatewayAuditLogDAO.deleteVersionedById");
        var bound = statement.getBoundSql(Map.of(
                "et", Map.of("id", 7L, "tenantId", 11L, "updateUserId", "test-actor",
                        "updateTime", java.time.Instant.EPOCH),
                "MP_OPTLOCK_VERSION_ORIGINAL", 3L));
        assertThat(bound.getSql().replaceAll("\\s+", " ").trim())
                .startsWith("UPDATE yaoguang_audit_log SET deleted_at =")
                .contains("version = version + 1")
                .endsWith("WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL AND version = ?")
                .doesNotContain("DELETE FROM");
        assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                .containsExactly("et.updateUserId", "et.updateTime", "et.id", "et.tenantId", "MP_OPTLOCK_VERSION_ORIGINAL");
    }
}
