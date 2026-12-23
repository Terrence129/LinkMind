package com.linkmind.finance.result;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Non-retainable inputs, calculations and short-lived grants must not leave a replayable database payload.
 * A rollback removes any provisional revision. Public readers still need V's committed message binding. */
final class TemporaryResults<K,T> {
    private record Entry<T>(T value,Instant expiry) {}

    private final Map<K,Entry<T>> entries=new ConcurrentHashMap<>();

    T get(K key) {
        var item=entries.get(key);
        if (item==null) return null;
        if (item.expiry().isAfter(Instant.now())) return item.value();
        entries.remove(key,item);
        return null;
    }

    void add(K key,T value,Instant expiry) {
        if (entries.size()>=4096) throw new IllegalStateException("temporary_capacity");
        var item=new Entry<>(value,expiry);
        if (entries.putIfAbsent(key,item)!=null) throw new IllegalStateException("duplicate_revision");
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status!=STATUS_COMMITTED) entries.remove(key,item);
                }
            });
        }
    }

    void replaceOnCommit(K key,T value,Instant expiry) {
        if (entries.size()>=4096 && !entries.containsKey(key)) throw new IllegalStateException("temporary_capacity");
        var item=new Entry<>(value,expiry);
        if (!TransactionSynchronizationManager.isSynchronizationActive())
            throw new IllegalStateException("transaction_required");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { entries.put(key,item); }
        });
    }

    void expire() {
        var now=Instant.now();
        entries.values().removeIf(item->!item.expiry().isAfter(now));
    }
}
