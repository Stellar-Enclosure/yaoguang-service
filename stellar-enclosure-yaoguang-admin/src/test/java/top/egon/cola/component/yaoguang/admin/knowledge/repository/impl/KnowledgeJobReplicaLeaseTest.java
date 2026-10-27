package top.egon.cola.component.yaoguang.admin.knowledge.repository.impl;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import top.egon.cola.component.yaoguang.admin.config.properties.KnowledgeProperties;
import top.egon.cola.component.yaoguang.admin.knowledge.converter.KnowledgeJobPersistenceConverter;
import top.egon.cola.component.yaoguang.admin.knowledge.dao.KnowledgeJobDAO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.enums.KnowledgeJobStageEnum;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.enums.KnowledgeJobStatusEnum;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.po.KnowledgeJobPO;
import top.egon.cola.component.yaoguang.admin.knowledge.repository.mp.KnowledgeJobPersistenceRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeJobReplicaLeaseTest {
    @Test
    void heartbeatAndFinishUseCommittedClaimEvenWhenReplicaIsStale() throws Exception {
        var dao = mock(KnowledgeJobDAO.class);
        var persistence = mock(KnowledgeJobPersistenceRepository.class);
        var version = new AtomicLong(7L);
        Instant now = Instant.now();
        var candidate = KnowledgeJobPO.builder().id(42L).tenantId(1L).version(7L).revision(3L)
                .type("DOCUMENT_INGEST").status("QUEUED").stage("QUEUED").attempt(0)
                .nextAttemptAt(now).leaseToken(0L).build();
        when(dao.selectClaimable(any(), anyInt())).thenReturn(List.of(candidate));
        when(dao.claimJob(any(), anyString(), anyLong(), any(), any()))
                .thenAnswer(call -> version.compareAndSet(7L, 8L) ? 1 : 0);
        when(dao.heartbeatJob(any(), anyLong(), any(), any())).thenAnswer(call -> {
            KnowledgeJobPO row = call.getArgument(0);
            return version.compareAndSet(row.getVersion(), row.getVersion() + 1) ? 1 : 0;
        });
        when(dao.finishJob(any(), anyLong(), any())).thenAnswer(call -> {
            KnowledgeJobPO row = call.getArgument(0);
            return version.compareAndSet(row.getVersion(), row.getVersion() + 1) ? 1 : 0;
        });
        var repository = new MpKnowledgeRepository(null, null, null, null, persistence, null, null, null, null,
                new KnowledgeJobPersistenceConverter(), null, dao, null, new KnowledgeProperties());
        var claim = repository.claimNext(1).getFirst();
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> heartbeat(repository, start));
            var second = workers.submit(() -> heartbeat(repository, start));
            start.countDown();
            assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS))).containsExactly(true, true);
        }
        MDC.put("tenantId", "1");
        try {
            var observed = repository.findClaimedJob("42", 1L).orElseThrow();
            assertThat(observed.getStatus()).isEqualTo(KnowledgeJobStatusEnum.RUNNING);
            claim.setStatus(KnowledgeJobStatusEnum.SUCCEEDED).setStage(KnowledgeJobStageEnum.DONE).setAttempt(1);
            assertThat(repository.finish(claim, 1L)).isTrue();
            assertThat(version.get()).isEqualTo(11L);
            assertThat(repository.heartbeat("42", 1L, now.plusSeconds(150))).isFalse();
        } finally {
            MDC.clear();
        }
        verify(persistence, never()).getById(any());
    }

    @Test
    void lostPrimaryCasDiscardsTheSnapshotAndCannotFinishTheJob() {
        var dao = mock(KnowledgeJobDAO.class);
        var candidate = KnowledgeJobPO.builder().id(42L).tenantId(1L).version(7L).revision(3L)
                .type("DOCUMENT_INGEST").status("QUEUED").stage("QUEUED").attempt(0)
                .nextAttemptAt(Instant.now()).leaseToken(0L).build();
        when(dao.selectClaimable(any(), anyInt())).thenReturn(List.of(candidate));
        when(dao.claimJob(any(), anyString(), anyLong(), any(), any())).thenReturn(1);
        when(dao.heartbeatJob(any(), anyLong(), any(), any())).thenReturn(0);
        var repository = new MpKnowledgeRepository(null, null, null, null, null, null, null, null, null,
                new KnowledgeJobPersistenceConverter(), null, dao, null, new KnowledgeProperties());
        var claim = repository.claimNext(1).getFirst();
        MDC.put("tenantId", "1");
        try {
            assertThat(repository.heartbeat("42", 1L, Instant.now().plusSeconds(120))).isFalse();
            claim.setStatus(KnowledgeJobStatusEnum.SUCCEEDED).setStage(KnowledgeJobStageEnum.DONE);
            assertThat(repository.finish(claim, 1L)).isFalse();
        } finally {
            MDC.clear();
        }
        verify(dao, never()).finishJob(any(), anyLong(), any());
    }

    private static boolean heartbeat(MpKnowledgeRepository repository, CountDownLatch start) throws InterruptedException {
        MDC.put("tenantId", "1");
        try {
            start.await();
            return repository.heartbeat("42", 1L, Instant.now().plusSeconds(120));
        } finally {
            MDC.clear();
        }
    }
}
