package com.linkmind.connector.execution;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** The turn already imposes a width. Bound simultaneous automatic reads across turns, too. */
@Component
public final class ReadLimits {
    private final int total, service, account;
    private final Map<String,Integer> services=new HashMap<>();
    private final Map<UUID,Integer> accounts=new HashMap<>();
    private final Map<UUID,Long> retryAfter=new HashMap<>();
    private int active;

    ReadLimits(@Value("${linkmind.connectors.max-reads:16}") int total,
               @Value("${linkmind.connectors.max-service-reads:6}") int service,
               @Value("${linkmind.connectors.max-account-reads:4}") int account) {
        if (Math.min(total,Math.min(account,service))<1) throw new IllegalArgumentException("Invalid connector limits");
        this.total=total;
        this.service=service;
        this.account=account;
    }

    public interface Permit extends AutoCloseable { void close(); }
    static final class Limited extends IllegalStateException {}

    public synchronized Permit acquire(UUID id,String host) {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(24);
        retryAfter.values().removeIf(time->time<=System.nanoTime());
        while (true) {
            if (retryAfter.containsKey(id)) throw new Limited();
            if (active<total && services.getOrDefault(host,0)<service && accounts.getOrDefault(id,0)<account) break;
            long remaining=deadline-System.nanoTime();
            if (remaining<=0) throw new Limited();
            try { TimeUnit.NANOSECONDS.timedWait(this,remaining); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Limited(); }
        }
        active++;
        services.merge(host,1,Integer::sum);
        accounts.merge(id,1,Integer::sum);
        return ()->release(id,host);
    }

    public synchronized void busy(UUID id,int seconds) {
        retryAfter.merge(id,System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds),Math::max);
        notifyAll();
    }

    private synchronized void release(UUID id,String host) {
        active--;
        accounts.compute(id,(k,v)->v==1?null:v-1);
        services.compute(host,(k,v)->v==1?null:v-1);
        notifyAll();
    }
}
