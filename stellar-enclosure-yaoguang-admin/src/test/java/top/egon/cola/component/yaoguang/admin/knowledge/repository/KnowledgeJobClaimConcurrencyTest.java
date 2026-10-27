package top.egon.cola.component.yaoguang.admin.knowledge.repository;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.yaoguang.admin.config.properties.KnowledgeProperties;
import top.egon.cola.component.yaoguang.admin.knowledge.converter.KnowledgeJobPersistenceConverter;
import top.egon.cola.component.yaoguang.admin.knowledge.dao.KnowledgeJobDAO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.bo.KnowledgeJobBO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.po.KnowledgeJobPO;
import top.egon.cola.component.yaoguang.admin.knowledge.repository.impl.MpKnowledgeRepository;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeJobClaimConcurrencyTest {
    @Test
    void candidateQueryHasNoLockAndClaimRechecksTheObservedLeaseAndVersion() throws Exception {
        var configuration = new MybatisConfiguration();
        String resource = "mybatis/mapper/knowledge/KnowledgeJobDAO.xml";
        try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
        }
        String prefix = KnowledgeJobDAO.class.getName() + ".";
        String select = configuration.getMappedStatement(prefix + "selectClaimable")
                .getBoundSql(Map.of("now", Instant.now(), "slots", 1)).getSql().toLowerCase(Locale.ROOT);
        assertThat(select).contains("order by", "limit").doesNotContain("for update", "for share");
        var row = KnowledgeJobPO.builder().id(42L).tenantId(1L).version(7L).leaseToken(0L).status("QUEUED").build();
        String update = configuration.getMappedStatement(prefix + "claimJob")
                .getBoundSql(Map.of("et", row, "leaseOwner", "worker", "leaseToken", 1L,
                        "leaseExpiresAt", Instant.now(), "now", Instant.now()))
                .getSql().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        assertThat(update).contains("version = version + 1", "tenant_id = ?", "version = ?", "status = ?",
                "lease_token = ?", "next_attempt_at <= ?", "lease_expires_at <= ?");
    }

    @Test
    void competingWorkersOnlyReturnTheCandidateWhoseClaimCasSucceeds() throws Exception {
        var dao = mock(KnowledgeJobDAO.class);
        var converter = mock(KnowledgeJobPersistenceConverter.class);
        var barrier = new CyclicBarrier(2);
        var owned = new AtomicBoolean();
        when(dao.selectClaimable(any(Instant.class), anyInt())).thenAnswer(call -> {
            barrier.await(5, TimeUnit.SECONDS);
            return List.of(KnowledgeJobPO.builder().id(42L).tenantId(1L).version(7L)
                    .status("QUEUED").leaseToken(0L).revision(1L).build());
        });
        when(dao.claimJob(any(), anyString(), anyLong(), any(Instant.class), any(Instant.class)))
                .thenAnswer(call -> owned.compareAndSet(false, true) ? 1 : 0);
        when(converter.toBusiness(any())).thenAnswer(call -> {
            KnowledgeJobPO row = call.getArgument(0);
            return new KnowledgeJobBO().setId(String.valueOf(row.getId())).setLeaseToken(row.getLeaseToken());
        });
        var repository = new MpKnowledgeRepository(null, null, null, null, null, null, null, null, null,
                converter, null, dao, null, new KnowledgeProperties());
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> repository.claimNext(1));
            var second = workers.submit(() -> repository.claimNext(1));
            var results = java.util.stream.Stream.concat(first.get(10, TimeUnit.SECONDS).stream(),
                    second.get(10, TimeUnit.SECONDS).stream()).toList();
            assertThat(results).hasSize(1);
            assertThat(results.getFirst().getId()).isEqualTo("42");
            assertThat(results.getFirst().getLeaseToken()).isEqualTo(1L);
        }
    }
}
