package top.egon.cola.component.yaoguang.admin.knowledge.repository.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.yaoguang.admin.config.properties.KnowledgeProperties;
import top.egon.cola.component.yaoguang.admin.knowledge.converter.KnowledgeBasePersistenceConverter;
import top.egon.cola.component.yaoguang.admin.knowledge.dao.KnowledgeBaseDAO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.po.KnowledgeBasePO;
import top.egon.cola.component.yaoguang.admin.knowledge.repository.mp.KnowledgeBasePersistenceRepository;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeBaseVisibilitySqlTest {
    @Test
    @SuppressWarnings("unchecked")
    void countAndPageKeepTheSameBoundVisibilityPredicateButOnlyThePageHasOrdering() {
        var configuration = new MybatisConfiguration();
        configuration.addMapper(KnowledgeBaseDAO.class);
        var persistence = mock(KnowledgeBasePersistenceRepository.class);
        var converter = mock(KnowledgeBasePersistenceConverter.class);
        var counted = new AtomicReference<LambdaQueryWrapper<KnowledgeBasePO>>();
        var paged = new AtomicReference<LambdaQueryWrapper<KnowledgeBasePO>>();
        when(persistence.count(any())).thenAnswer(call -> {
            counted.set(call.getArgument(0));
            return 0L;
        });
        when(persistence.list(any(Page.class), any())).thenAnswer(call -> {
            paged.set(call.getArgument(1));
            return List.of();
        });
        when(converter.toBusinessList(anyList())).thenReturn(List.of());
        var repository = new MpKnowledgeRepository(persistence, null, null, null, null,
                converter, null, null, null, null, null, null, null, new KnowledgeProperties());

        assertThat(repository.countBasesOfActor("visibility-fixture")).isZero();
        assertThat(repository.listBasesOfActor("visibility-fixture", 1, 20)).isEmpty();
        String namespace = KnowledgeBaseDAO.class.getName();
        var countSql = configuration.getMappedStatement(namespace + ".selectCount")
                .getBoundSql(Map.of("ew", counted.get()));
        var pageSql = configuration.getMappedStatement(namespace + ".selectList")
                .getBoundSql(Map.of("ew", paged.get()));

        assertThat(countSql.getSql()).contains("COUNT(", "owner_actor_id", "members @> CAST(? AS jsonb)")
                .doesNotContain("ORDER BY");
        assertThat(pageSql.getSql()).containsPattern("ORDER BY\\s+create_time\\s+DESC\\s*,\\s*id\\s+DESC");
        assertThat(counted.get().getExpression().getNormal().getSqlSegment())
                .isEqualTo(paged.get().getExpression().getNormal().getSqlSegment());
        assertThat(counted.get().getParamNameValuePairs())
                .isEqualTo(paged.get().getParamNameValuePairs())
                .containsValue("visibility-fixture")
                .containsValue("[{\"actorId\":\"visibility-fixture\"}]");
        assertThat(countSql.getSql()).doesNotContain("visibility-fixture");
    }
}
