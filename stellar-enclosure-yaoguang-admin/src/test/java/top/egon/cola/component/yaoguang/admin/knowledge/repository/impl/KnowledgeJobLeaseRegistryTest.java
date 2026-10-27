package top.egon.cola.component.yaoguang.admin.knowledge.repository.impl;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.po.KnowledgeJobPO;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KnowledgeJobLeaseRegistryTest {
    private final KnowledgeJobLeaseRegistry registry = new KnowledgeJobLeaseRegistry();
    private final KnowledgeJobLeaseRegistry.Key key = new KnowledgeJobLeaseRegistry.Key(1L, 42L, 5L);
    private final Instant expiry = Instant.now().plusSeconds(120);

    @AfterEach
    void clearTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void claimRollbackRemovesUncommittedSnapshot() {
        begin();
        registry.remember(key, new KnowledgeJobPO(), 8L, expiry);
        assertThat(registry.read(key, lease -> lease.version)).contains(8L);
        complete(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertThat(registry.read(key, lease -> lease.version)).isEmpty();
    }

    @Test
    void activeTransactionWithoutSynchronizationCannotPublishOrAdvanceASnapshot() {
        registry.remember(key, new KnowledgeJobPO(), 8L, expiry);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertThatThrownBy(() -> registry.write(key, lease -> { lease.version++; return true; }))
                .isInstanceOf(IllegalStateException.class).hasMessage("KNOWLEDGE_JOB_TRANSACTION_SYNCHRONIZATION_REQUIRED");
        assertThat(registry.read(key, lease -> lease.version)).contains(8L);
        var other = new KnowledgeJobLeaseRegistry.Key(1L, 43L, 1L);
        assertThatThrownBy(() -> registry.remember(other, new KnowledgeJobPO(), 1L, expiry))
                .isInstanceOf(IllegalStateException.class).hasMessage("KNOWLEDGE_JOB_TRANSACTION_SYNCHRONIZATION_REQUIRED");
        assertThat(registry.read(other, lease -> lease.version)).isEmpty();
    }

    @Test
    void rollbackRestoresVersionAndExpiryAndCommitRemovesFinishedLease() {
        registry.remember(key, new KnowledgeJobPO(), 8L, expiry);
        begin();
        assertThat(registry.write(key, lease -> {
            lease.version = 9L; lease.expiresAt = expiry.plusSeconds(20); return true;
        })).isTrue();
        assertThat(registry.read(key, lease -> lease.version)).contains(9L);
        complete(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertThat(registry.read(key, lease -> lease.version)).contains(8L);
        assertThat(registry.read(key, lease -> lease.expiresAt)).contains(expiry);

        begin();
        assertThat(registry.write(key, lease -> { lease.version++; lease.finished = true; return true; })).isTrue();
        complete(TransactionSynchronization.STATUS_COMMITTED);
        assertThat(registry.read(key, lease -> lease.version)).isEmpty();
    }

    @Test
    void concurrentRenewalsAdvanceTheSameCommittedVersionInOrder() throws Exception {
        registry.remember(key, new KnowledgeJobPO(), 8L, expiry);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> renew(start));
            var second = workers.submit(() -> renew(start));
            start.countDown();
            assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(8L, 9L);
        }
        assertThat(registry.read(key, lease -> lease.version)).contains(10L);
    }

    @Test
    void anotherThreadCannotObserveAnUncommittedRenewal() throws Exception {
        registry.remember(key, new KnowledgeJobPO(), 8L, expiry);
        begin();
        registry.write(key, lease -> { lease.version = 9L; return true; });
        var entered = new CountDownLatch(1);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var read = workers.submit(() -> {
                entered.countDown();
                return registry.read(key, lease -> lease.version);
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> read.get(100, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            complete(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertThat(read.get(5, TimeUnit.SECONDS)).contains(8L);
        }
    }

    private long renew(CountDownLatch start) throws InterruptedException {
        start.await();
        long[] previous = new long[1];
        assertThat(registry.write(key, lease -> { previous[0] = lease.version++; return true; })).isTrue();
        return previous[0];
    }

    private static void begin() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
    }

    private static void complete(int status) {
        TransactionSynchronizationManager.getSynchronizations().forEach(synchronization -> synchronization.afterCompletion(status));
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }
}
