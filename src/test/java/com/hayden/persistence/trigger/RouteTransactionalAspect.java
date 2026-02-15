package com.hayden.persistence.trigger;

import com.hayden.utilitymodule.db.DbDataSourceTrigger;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;

@Aspect
@Component
@RequiredArgsConstructor
@Slf4j
public class RouteTransactionalAspect {

    private final DbDataSourceTrigger t;

    /**
     * Must be the *target* AbstractRoutingDataSource (NOT TransactionAwareDataSourceProxy)
     * because the proxy consults TSM resources keyed by the target DS.
     */
    private final DataSource routingTarget;

    @Value("${spring.datasource.maximum-pool-size:10}")
    private int maxPoolSize;

    /**
     * Per-thread cache: routeKey -> open connection context
     */
    private static final ThreadLocal<Map<String, ConnCtx>> CONNS =
            ThreadLocal.withInitial(HashMap::new);

    /**
     * Per-thread call stack of route keys (for restoring previous binding)
     */
    private static final ThreadLocal<Deque<String>> KEY_STACK =
            ThreadLocal.withInitial(ArrayDeque::new);

    private Semaphore permits;

    @PostConstruct
    public void init() {
        // Use your real pool size here (ideally spring.datasource.hikari.maximum-pool-size)
        this.permits = new Semaphore(Math.max(1, maxPoolSize - 1), true);
    }

    @Around("@annotation(rt)")
    public Object around(ProceedingJoinPoint pjp, RouteTransactional rt) throws Throwable {
        String key = t.currentKey();

        Map<String, ConnCtx> map = CONNS.get();
        Deque<String> stack = KEY_STACK.get();

        stack.push(key);

        ConnCtx ctx = map.get(key);
        boolean owner = false;
        boolean startedPermit = false;

        try {
            if (map.isEmpty()) {
                permits.acquire();
                startedPermit = true;
            }

            if (ctx == null) {
                // First time this thread touches this key: create + begin tx
                owner = true;

                // RoutingContext must already be set so routingTarget selects the correct DS
                // (If you use a RoutingContext stack, push it before getConnection())
                Connection c = routingTarget.getConnection();
                boolean prevAutoCommit = c.getAutoCommit();
                c.setAutoCommit(false);

                ConnectionHolder holder = new ConnectionHolder(c);

                ctx = new ConnCtx(key, c, holder, prevAutoCommit);
                map.put(key, ctx);
            }

            ctx.refCount++;

            // Bind this key's connection into TSM (suspends whatever was bound)
            rebindTo(ctx);

            Object out = pjp.proceed();

            // Only commit if this interceptor is defining the tx boundary.
            // If you want “commit only when refCount goes to 0”, move commit to finally at refCount==0.
            // Most people want per-annotation boundary => commit here if this call opened the tx.
            if (owner) {
                ctx.connection.commit();
            }

            return out;

        } catch (Throwable ex) {
            if (owner && ctx != null) {
                try {
                    ctx.connection.rollback();
                } catch (Throwable ignored) {
                }
            }
            throw ex;

        } finally {
            // Pop this call's key
            String popped = stack.pop();

            // Decrement refcount
            ConnCtx cur = map.get(popped);
            if (cur != null) {
                cur.refCount--;
            }

            // Restore previous binding
            String restoreKey = stack.peek(); // now top after pop
            if (restoreKey != null) {
                ConnCtx restore = map.get(restoreKey);
                if (restore != null) {
                    rebindTo(restore);
                } else {
                    // No ctx (shouldn’t happen): unbind
                    unbindIfBound();
                }
            } else {
                // No previous frame: unbind
                unbindIfBound();
            }


            // If this key’s ctx is no longer needed, close and remove
            if (cur != null && cur.refCount == 0) {
                // Ensure it's not currently bound when closing (safe)
                if (isBoundTo(cur)) {
                    unbindIfBound();
                }

                try {
                    cur.connection.setAutoCommit(cur.prevAutoCommit);
                } catch (Throwable ignored) {
                }
                try {
                    cur.connection.close();
                } catch (Throwable ignored) {
                }
                map.remove(popped);
            }

            if (startedPermit)
                permits.release();

            // Cleanup TLs if empty
            if (stack.isEmpty())
                KEY_STACK.remove();
            if (map.isEmpty())
                CONNS.remove();
        }
    }

    private void rebindTo(ConnCtx ctx) {
        // Unbind current if present
        if (TransactionSynchronizationManager.hasResource(routingTarget)) {
            TransactionSynchronizationManager.unbindResource(routingTarget);
        }
        TransactionSynchronizationManager.bindResource(routingTarget, ctx.holder);
    }

    private void unbindIfBound() {
        if (TransactionSynchronizationManager.hasResource(routingTarget)) {
            TransactionSynchronizationManager.unbindResource(routingTarget);
        }
    }

    private boolean isBoundTo(ConnCtx ctx) {
        Object bound = TransactionSynchronizationManager.getResource(routingTarget);
        return bound == ctx.holder;
    }

    private static final class ConnCtx {
        final String key;
        final Connection connection;
        final ConnectionHolder holder;
        final boolean prevAutoCommit;
        int refCount = 0;

        ConnCtx(String key, Connection connection, ConnectionHolder holder, boolean prevAutoCommit) {
            this.key = key;
            this.connection = connection;
            this.holder = holder;
            this.prevAutoCommit = prevAutoCommit;
        }
    }
}