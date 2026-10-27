package top.egon.cola.component.yaoguang.admin.knowledge.repository.impl;

import java.time.Instant;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.po.KnowledgeJobPO;

/** Process-local snapshots of successful claims; the database CAS remains the ownership authority. */
final class KnowledgeJobLeaseRegistry {
    record Key(long tenantId, long jobId, long token) { }
    private record Snapshot(long version, Instant expiresAt, boolean finished) { }

    static final class Lease {
        final KnowledgeJobPO claimed;
        final ReentrantLock lock = new ReentrantLock();
        long version;
        volatile Instant expiresAt;
        boolean finished;
        boolean enlisted;

        Lease(KnowledgeJobPO claimed, long version, Instant expiresAt) {
            this.claimed = claimed;
            this.version = version;
            this.expiresAt = expiresAt;
        }
    }

    private final ConcurrentHashMap<Key, Lease> leases = new ConcurrentHashMap<>();

    void remember(Key key, KnowledgeJobPO claimed, long version, Instant expiresAt) {
        boolean transaction = transactionActive();
        // Entries abandoned by a stopped worker can be discarded once the lease has expired.
        Instant now = Instant.now();
        leases.forEach((oldKey, old) -> {
            if (!old.expiresAt.isAfter(now) && old.lock.tryLock()) {
                try {
                    if (!old.enlisted && !old.expiresAt.isAfter(now)) { leases.remove(oldKey, old); }
                } finally {
                    old.lock.unlock();
                }
            }
        });
        Lease lease = new Lease(claimed, version, expiresAt);
        leases.put(key, lease);
        if (transaction) {
            lease.lock.lock();
            try {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    private final Set<Object> laterSavepoints = Collections.newSetFromMap(new IdentityHashMap<>());

                    @Override
                    public void savepoint(Object savepoint) { laterSavepoints.add(savepoint); }

                    @Override
                    public void savepointRollback(Object savepoint) {
                        if (!laterSavepoints.contains(savepoint)) { leases.remove(key, lease); }
                    }

                    @Override
                    public void afterCompletion(int status) {
                        try {
                            if (status != STATUS_COMMITTED) { leases.remove(key, lease); }
                        } finally {
                            lease.lock.unlock();
                        }
                    }
                });
            } catch (RuntimeException failure) {
                leases.remove(key, lease);
                lease.lock.unlock();
                throw failure;
            }
        }
    }

    <T> Optional<T> read(Key key, Function<Lease, T> reader) {
        Lease lease = leases.get(key);
        if (lease == null) { return Optional.empty(); }
        lease.lock.lock();
        try {
            return leases.get(key) == lease && !lease.finished ? Optional.ofNullable(reader.apply(lease)) : Optional.empty();
        } finally {
            lease.lock.unlock();
        }
    }

    boolean write(Key key, Function<Lease, Boolean> action) {
        Lease lease = leases.get(key);
        if (lease == null) { return false; }
        lease.lock.lock();
        boolean release = true;
        try {
            if (leases.get(key) != lease || lease.finished) { return false; }
            if (transactionActive() && !lease.enlisted) {
                Snapshot original = new Snapshot(lease.version, lease.expiresAt, lease.finished);
                lease.enlisted = true;
                try {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        private final Map<Object, Snapshot> savepoints = new IdentityHashMap<>();

                        @Override
                        public void savepoint(Object savepoint) {
                            savepoints.put(savepoint, new Snapshot(lease.version, lease.expiresAt, lease.finished));
                        }

                        @Override
                        public void savepointRollback(Object savepoint) {
                            restore(lease, savepoints.getOrDefault(savepoint, original));
                            savepoints.remove(savepoint);
                        }

                        @Override
                        public void afterCompletion(int status) {
                            try {
                                if (status != STATUS_COMMITTED) {
                                    restore(lease, original);
                                } else if (lease.finished) {
                                    leases.remove(key, lease);
                                }
                                lease.enlisted = false;
                            } finally {
                                lease.lock.unlock();
                            }
                        }
                    });
                } catch (RuntimeException failure) {
                    lease.enlisted = false;
                    throw failure;
                }
                release = false;
            }
            boolean updated = action.apply(lease);
            if (!updated) { lease.finished = true; }
            if (lease.finished && !lease.enlisted) { leases.remove(key, lease); }
            return updated;
        } finally {
            if (release) { lease.lock.unlock(); }
        }
    }

    private static void restore(Lease lease, Snapshot snapshot) {
        lease.version = snapshot.version();
        lease.expiresAt = snapshot.expiresAt();
        lease.finished = snapshot.finished();
    }

    private static boolean transactionActive() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) { return false; }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("KNOWLEDGE_JOB_TRANSACTION_SYNCHRONIZATION_REQUIRED");
        }
        return true;
    }
}
