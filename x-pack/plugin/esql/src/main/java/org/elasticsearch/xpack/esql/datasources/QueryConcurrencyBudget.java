/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.datasources;

import org.elasticsearch.ExceptionsHelper;
import org.elasticsearch.action.support.SubscribableListener;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.logging.LogManager;
import org.elasticsearch.logging.Logger;
import org.elasticsearch.tasks.TaskCancelledException;
import org.elasticsearch.tasks.TaskId;
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionTracker;
import org.elasticsearch.xpack.esql.datasources.spi.QueryAdmission;
import org.elasticsearch.xpack.esql.datasources.spi.RowGroupIo;
import org.elasticsearch.xpack.esql.datasources.spi.RowGroupScheduler;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Per-source handle over a shared per-query {@link Core} async concurrency budget and a dedicated
 * per-source {@code syncCore} budget. Budgets are dynamically resizable:
 * {@link ConcurrencyBudgetAllocator} adjusts each query's async max permits across active queries
 * and each source's {@code syncCore} max permits across active source handles.
 * <p>
 * Async acquires ({@link #acquireAsync}) share the exact per-query {@link Core} pool. Synchronous
 * acquires ({@link #acquire}) use the per-source {@code syncCore} so sync I/O is never stricter
 * than per-source admission at the budget layer.
 * <p>
 * Note on overshoot pinning: {@code NodeByteBudgetService.tryBecomeOwner} pins via
 * {@code lease.scheduler()} (which is the shared async {@link Core}), so {@code syncCore#choose}
 * does not observe the pin on sync fallback reads. Liveness is unaffected because sync admits node
 * bytes before {@code readBytes}, making pinning a latency hint only for sync fallback.
 * <p>
 * When waiters are queued, {@link Core#choose} grants the next permit to the row-group lease
 * closest to done (fewest remaining GETs) once it leads by {@link #PREEMPT_GAP}, otherwise to the
 * oldest bound lease. Null leases stay FIFO among themselves and never become favoured, except a
 * null waiter that has sat for {@link #NULL_LEASE_MAX_WAIT_MS} takes the next grant.
 */
class QueryConcurrencyBudget implements Closeable {

    private static final Logger logger = LogManager.getLogger(QueryConcurrencyBudget.class);

    /** Outstanding-GET lead required to unseat the incumbent or skip the oldest startSeq. */
    static final int PREEMPT_GAP = 2;

    /**
     * How long a null-lease waiter may sit beside real-lease waiters before taking the next grant.
     * Code constant, not a cluster {@code Setting}.
     */
    static final long NULL_LEASE_MAX_WAIT_MS = 5_000L;

    /** Cap on the query-id prefix of stall-watchdog waiter labels. */
    static final int QUERY_ID_LABEL_MAX = 48;

    private static final long WARN_LOG_INTERVAL_MS = 30_000;
    private static final long WARN_WAIT_THRESHOLD_MS = 5_000;

    // Shared singleton for the disabled/unlimited case. Because acquire() short-circuits on
    // maxPermits <= 0, none of the mutable state (lock, condition, closed) is ever exercised.
    // Closing this instance is harmless (and must remain so).
    static final QueryConcurrencyBudget UNLIMITED = new QueryConcurrencyBudget(0, QueryAdmission.DEFAULT_ACQUIRE_TIMEOUT_MS, null);

    private final Core core;
    private final Core syncCore;
    private volatile boolean closed; // guarded by core.lock for writes
    @Nullable
    private final Object queryKey;
    private int asyncHeld; // guarded by core.lock
    private int syncHeld; // guarded by syncCore.lock

    private static TaskCancelledException cancelled() {
        return new TaskCancelledException("Cancelled while waiting for permit");
    }

    QueryConcurrencyBudget(int maxPermits, long acquireTimeoutMs, ConcurrencyBudgetAllocator allocator) {
        this(maxPermits, acquireTimeoutMs, allocator, AdmissionTracker.NOOP);
    }

    QueryConcurrencyBudget(int maxPermits, long acquireTimeoutMs, ConcurrencyBudgetAllocator allocator, AdmissionTracker tracker) {
        this(maxPermits, acquireTimeoutMs, allocator, tracker, null);
    }

    QueryConcurrencyBudget(
        int maxPermits,
        long acquireTimeoutMs,
        ConcurrencyBudgetAllocator allocator,
        AdmissionTracker tracker,
        @Nullable TaskId queryId
    ) {
        Core standalone = new Core(maxPermits, acquireTimeoutMs, allocator, tracker, queryId);
        this.core = standalone;
        this.syncCore = standalone;
        this.queryKey = null;
    }

    QueryConcurrencyBudget(Core core, Core syncCore, @Nullable Object queryKey) {
        this.core = core;
        this.syncCore = syncCore;
        this.queryKey = queryKey;
    }

    @Nullable
    TaskId queryId() {
        return core.queryId();
    }

    long acquireTimeoutMs() {
        return core.acquireTimeoutMs();
    }

    /**
     * Registers {@code io} so later grants and overshoot pins can rank it. Assigns {@code startSeq}
     * once. A second bind of the same instance is a no-op besides re-attaching this scheduler.
     */
    void bind(RowGroupIo io) {
        core.bind(io, this);
    }

    /**
     * Acquires a sync permit from {@code syncCore}, blocking if this source is at its per-source
     * limit. Throws immediately if the budget has been closed.
     */
    void acquire() throws TimeoutException, InterruptedException {
        acquire(null, false);
    }

    void acquire(RowGroupIo lease) throws TimeoutException, InterruptedException {
        acquire(lease, false);
    }

    void acquire(RowGroupIo lease, boolean countGets) throws TimeoutException, InterruptedException {
        syncCore.acquire(this, lease, countGets);
    }

    /**
     * Async permit ticket from the shared per-query {@link Core}. Completes on grant; fails on
     * close, lease finish, or cancel. Grants and failures complete inline on the releaser so
     * delivery cannot queue behind synchronous {@link #acquire} waiters on {@code esql_external_io}.
     * {@code executor} is required by callers that start a GET after the grant; it is not used to
     * deliver the ticket. A wait ends on grant, cancel, or query close.
     * <p>
     * When called from a grant continuation, an uncontended grant may complete after this
     * method returns ({@link InlineCompletionDrain} defers nested deliveries). Do not block
     * on the ticket from a grant callback.
     */
    SubscribableListener<Void> acquireAsync(RowGroupIo lease, boolean countGets, BooleanSupplier cancelSignal, Executor executor) {
        return core.acquireAsync(this, lease, countGets, cancelSignal, executor);
    }

    void wakeAsyncWaiters() {
        core.wakeAsyncWaiters();
    }

    /**
     * Releases a sync permit back to {@code syncCore}, waking the waiter chosen by
     * {@link Core#choose} when any are queued. Must be paired with a preceding {@link #acquire()}.
     */
    void release() {
        release(null, false);
    }

    void release(RowGroupIo lease, boolean countGets) {
        syncCore.release(this, lease, countGets);
    }

    /** Releases an async permit back to the shared per-query {@link Core}. */
    void releaseAsync() {
        releaseAsync(null, false);
    }

    void releaseAsync(RowGroupIo lease, boolean countGets) {
        core.release(this, lease, countGets);
    }

    /**
     * Dynamically adjusts the maximum permits. Only grants blocked waiters when the budget
     * increases to avoid thundering herd on shrink.
     */
    void updateMaxPermits(int newMax) {
        Core.runCompletions(core.updateMaxPermits(newMax));
    }

    int inFlight() {
        return core.inFlight();
    }

    /**
     * In-use permits that have been delivered to a waiter. Granted-but-undelivered
     * tickets stay in {@link #inFlight()} so admission does not over-grant, but they
     * are invisible here so the stall watchdog can see a stuck delivery.
     */
    int holders() {
        return core.holders();
    }

    /** Test-only: hold {@code deliverGrant} so tests can observe undelivered permits. */
    void pauseGrantDelivery() {
        core.pauseGrantDelivery();
    }

    /** Test-only: pair with {@link #pauseGrantDelivery()}. */
    void resumeGrantDelivery() {
        core.resumeGrantDelivery();
    }

    int maxPermits() {
        return core.maxPermits();
    }

    boolean isClosed() {
        return closed || core.isClosed();
    }

    boolean isEnabled() {
        return core.isEnabled();
    }

    /**
     * Closes this source handle, closing its {@code syncCore}, cancelling its bound leases and
     * waiters on the shared async {@link Core}, and deregistering from the allocator. Copies
     * affected leases under the core lock, unlocks, then {@link RowGroupIo#cancel()}s each lease
     * so wake runnables can take the watermark lock.
     */
    @Override
    public void close() {
        if (core.maxPermits <= 0 || closed) {
            return;
        }
        boolean[] transitioned = new boolean[1];
        try {
            core.closeScope(this, transitioned, syncCore != core ? syncCore : null);
        } finally {
            if (transitioned[0]) {
                if (core.allocator != null && queryKey != null) {
                    core.allocator.deregister(queryKey, core, this);
                } else {
                    core.closeAll();
                }
            }
        }
    }

    Core syncCore() {
        return syncCore;
    }

    int syncMaxPermits() {
        return syncCore.maxPermits();
    }

    int syncInFlight() {
        return syncCore.inFlight();
    }

    int syncHolders() {
        return syncCore == core ? 0 : syncCore.holders();
    }

    /** Prefixes {@code suffix} with query id when set. Caps length by dropping the node-id prefix. */
    static String waiterLabel(@Nullable TaskId queryId, String suffix) {
        if (queryId == null || queryId.isSet() == false) {
            return suffix;
        }
        String id = queryId.toString();
        if (id.length() > QUERY_ID_LABEL_MAX) {
            id = id.substring(id.length() - QUERY_ID_LABEL_MAX);
        }
        return id + '/' + suffix;
    }

    // ── test accessors ─────────────────────────────────────────────────────────

    int waiterCount() {
        return core.waiterCount();
    }

    int boundLeaseCount() {
        return core.boundLeaseCount();
    }

    RowGroupIo favoured() {
        return core.favoured();
    }

    boolean isLockHeldByCurrentThread() {
        return core.isLockHeldByCurrentThread();
    }

    /** Ages null waiters so {@link #NULL_LEASE_MAX_WAIT_MS} tests need not sleep. */
    void ageNullWaiters(long ms) {
        core.ageNullWaiters(ms);
    }

    Core.Waiter choose(Collection<Core.Waiter> waiting) {
        return core.choose(waiting);
    }

    static final class Core implements RowGroupScheduler {

        private final ReentrantLock lock = new ReentrantLock(true);
        private int inFlight;
        private volatile int maxPermits;
        private final long acquireTimeoutMs;
        private final ConcurrencyBudgetAllocator allocator;
        private final AdmissionTracker tracker;
        @Nullable
        private final TaskId queryId;
        private volatile boolean closed;

        private final AtomicLong lastWarnLogTime = new AtomicLong(0);
        private final Map<RowGroupIo, QueryConcurrencyBudget> registry = new LinkedHashMap<>();
        private final Set<Waiter> waiters = new LinkedHashSet<>();
        private final ArrayList<Runnable> pendingCompletions = new ArrayList<>();
        private final AtomicInteger undelivered = new AtomicInteger();
        private boolean pauseGrantDelivery;
        private long nextStartSeq;
        private RowGroupIo favoured;
        private RowGroupIo pinnedLease;
        volatile Runnable beforeSyncGrantCommitForTest;
        volatile Runnable afterSyncGrantCommitForTest;

        Core(
            int maxPermits,
            long acquireTimeoutMs,
            ConcurrencyBudgetAllocator allocator,
            AdmissionTracker tracker,
            @Nullable TaskId queryId
        ) {
            this.maxPermits = maxPermits;
            this.acquireTimeoutMs = acquireTimeoutMs;
            this.allocator = allocator;
            this.tracker = tracker == null ? AdmissionTracker.NOOP : tracker;
            this.queryId = queryId;
        }

        @Nullable
        TaskId queryId() {
            return queryId;
        }

        long acquireTimeoutMs() {
            return acquireTimeoutMs;
        }

        private String budgetGate() {
            return allocator == null ? AdmissionTracker.GATE_BUDGET : allocator.name();
        }

        void bind(RowGroupIo io, QueryConcurrencyBudget scope) {
            if (io == null) {
                return;
            }
            if (queryId != null && queryId.isSet()) {
                io.setQueryId(queryId);
            }
            if (maxPermits <= 0) {
                return;
            }
            lock.lock();
            try {
                if (closed || scope.isClosed()) {
                    return;
                }
                io.attachScheduler(this);
                if (registry.containsKey(io) == false) {
                    io.setStartSeq(nextStartSeq++);
                    registry.put(io, scope);
                }
            } finally {
                lock.unlock();
            }
        }

        void acquire(QueryConcurrencyBudget scope, RowGroupIo lease, boolean countGets) throws TimeoutException, InterruptedException {
            if (maxPermits <= 0) {
                return;
            }
            if (closed || scope.isClosed()) {
                throw new TimeoutException("Budget is closed");
            }
            long startNanos = System.nanoTime();
            long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(acquireTimeoutMs);
            List<Runnable> completions = List.of();
            lock.lock();
            try {
                if (closed || scope.isClosed()) {
                    throw new TimeoutException("Budget was closed while waiting for permit");
                }
                if (lease != null && lease.isFinished()) {
                    throw new TimeoutException("Row group lease was finished while waiting for permit");
                }
                if (waiters.isEmpty() && inFlight < maxPermits) {
                    takePermit(scope, lease, countGets);
                    return;
                }
                if (InlineCompletionDrain.draining()) {
                    throw new TimeoutException("sync acquire from a grant continuation; wait on the ticket instead");
                }
                Waiter waiter = new Waiter(scope, lease, countGets);
                waiters.add(waiter);
                AdmissionTracker.Wait tracked = tracker.waitStarted(budgetGate(), budgetWaiterLabel(lease));
                try {
                    while (waiter.granted == false) {
                        if (closed || scope.isClosed()) {
                            waiters.remove(waiter);
                            tracked.finished();
                            throw new TimeoutException("Budget was closed while waiting for permit");
                        }
                        if (lease != null && lease.isFinished()) {
                            waiters.remove(waiter);
                            tracked.finished();
                            throw new TimeoutException("Row group lease was finished while waiting for permit");
                        }
                        long waitNanos = deadlineNanos - System.nanoTime();
                        if (waitNanos <= 0) {
                            waiters.remove(waiter);
                            tracked.finished();
                            throw new TimeoutException(
                                "Timed out waiting for query concurrency budget permit after ["
                                    + acquireTimeoutMs
                                    + "]ms (max permits ["
                                    + maxPermits
                                    + "])"
                            );
                        }
                        waiter.condition.awaitNanos(waitNanos);
                    }
                    if (closed || scope.isClosed()) {
                        completions = releaseLocked(scope, lease, countGets);
                        tracked.finished();
                        throw new TimeoutException("Budget was closed while waiting for permit");
                    }
                    if (lease != null && lease.isFinished()) {
                        completions = releaseLocked(scope, lease, countGets);
                        tracked.finished();
                        throw new TimeoutException("Row group lease was finished while waiting for permit");
                    }
                    tracked.granted();
                } catch (InterruptedException e) {
                    if (waiter.granted == false) {
                        waiters.remove(waiter);
                        tracked.finished();
                        throw e;
                    }
                    if (closed || scope.isClosed() || (lease != null && lease.isFinished())) {
                        completions = releaseLocked(scope, lease, countGets);
                        tracked.finished();
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                    tracked.granted();
                    Thread.currentThread().interrupt();
                }
            } finally {
                lock.unlock();
                runCompletions(completions);
            }
            long waitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            if (waitMs > WARN_WAIT_THRESHOLD_MS) {
                long lastWarn = lastWarnLogTime.get();
                long now = System.currentTimeMillis();
                if (now - lastWarn > WARN_LOG_INTERVAL_MS && lastWarnLogTime.compareAndSet(lastWarn, now)) {
                    logger.warn(
                        "per-query storage API request waited [{}]ms for concurrency budget permit (max permits [{}])",
                        waitMs,
                        maxPermits
                    );
                }
            }
        }

        SubscribableListener<Void> acquireAsync(
            QueryConcurrencyBudget scope,
            RowGroupIo lease,
            boolean countGets,
            BooleanSupplier cancelSignal,
            Executor executor
        ) {
            SubscribableListener<Void> listener = new SubscribableListener<>();
            if (maxPermits <= 0) {
                listener.onResponse(null);
                return listener;
            }
            BooleanSupplier cancel = cancelSignal == null ? () -> false : cancelSignal;
            if (executor == null) {
                throw new IllegalArgumentException("executor is required");
            }
            if (closed || scope.isClosed()) {
                listener.onFailure(new TimeoutException("Budget is closed"));
                return listener;
            }
            if (cancel.getAsBoolean() || (lease != null && (lease.isCancelled() || lease.isFinished()))) {
                listener.onFailure(cancelled());
                return listener;
            }
            List<Runnable> completions = List.of();
            Exception failNow = null;
            lock.lock();
            try {
                if (closed || scope.isClosed()) {
                    failNow = new TimeoutException("Budget was closed while waiting for permit");
                } else if (lease != null && lease.isFinished()) {
                    failNow = cancelled();
                } else if (cancel.getAsBoolean() || (lease != null && lease.isCancelled())) {
                    failNow = cancelled();
                } else if (waiters.isEmpty() && inFlight < maxPermits) {
                    takePermit(scope, lease, countGets);
                    Waiter waiter = new Waiter(scope, lease, countGets, listener, cancel);
                    waiter.completeGrant();
                    completions = takePendingCompletions();
                } else {
                    Waiter waiter = new Waiter(scope, lease, countGets, listener, cancel);
                    waiter.tracked = tracker.waitStarted(budgetGate(), budgetWaiterLabel(lease));
                    waiters.add(waiter);
                    if (lease != null) {
                        lease.setWake(this, this::wakeAsyncWaiters);
                    }
                    grantIfSpare();
                    completions = takePendingCompletions();
                }
            } finally {
                lock.unlock();
            }
            if (failNow != null) {
                listener.onFailure(failNow);
                return listener;
            }
            runCompletions(completions);
            return listener;
        }

        void wakeAsyncWaiters() {
            List<Runnable> completions;
            lock.lock();
            try {
                grantIfSpare();
                completions = takePendingCompletions();
            } finally {
                lock.unlock();
            }
            runCompletions(completions);
        }

        void release(QueryConcurrencyBudget scope, RowGroupIo lease, boolean countGets) {
            if (maxPermits <= 0) {
                return;
            }
            List<Runnable> completions;
            lock.lock();
            try {
                completions = releaseLocked(scope, lease, countGets);
            } finally {
                lock.unlock();
            }
            runCompletions(completions);
        }

        private List<Runnable> releaseLocked(QueryConcurrencyBudget scope, RowGroupIo lease, boolean countGets) {
            assert inFlight > 0 : "release() called without a matching acquire(), inFlight=" + inFlight;
            if (this == scope.core) {
                assert scope.asyncHeld > 0 : "releaseAsync() called without a matching async acquire(), asyncHeld=" + scope.asyncHeld;
                if (scope.asyncHeld > 0) {
                    scope.asyncHeld--;
                }
            } else {
                assert scope.syncHeld > 0 : "release() called without a matching sync acquire(), syncHeld=" + scope.syncHeld;
                if (scope.syncHeld > 0) {
                    scope.syncHeld--;
                }
            }
            if (inFlight > 0) {
                inFlight--;
            }
            if (countGets && lease != null) {
                lease.onGetComplete();
            }
            grantIfSpare();
            return takePendingCompletions();
        }

        List<Runnable> updateMaxPermits(int newMax) {
            List<Runnable> completions = List.of();
            lock.lock();
            try {
                int old = maxPermits;
                maxPermits = newMax;
                if (newMax > old) {
                    grantIfSpare();
                    completions = takePendingCompletions();
                }
            } finally {
                lock.unlock();
            }
            return completions;
        }

        int inFlight() {
            lock.lock();
            try {
                return inFlight;
            } finally {
                lock.unlock();
            }
        }

        int holders() {
            lock.lock();
            try {
                return Math.max(0, inFlight - undelivered.get());
            } finally {
                lock.unlock();
            }
        }

        void pauseGrantDelivery() {
            lock.lock();
            try {
                pauseGrantDelivery = true;
            } finally {
                lock.unlock();
            }
        }

        void resumeGrantDelivery() {
            List<Runnable> completions;
            lock.lock();
            try {
                pauseGrantDelivery = false;
                completions = takePendingCompletions();
            } finally {
                lock.unlock();
            }
            runCompletions(completions);
        }

        int maxPermits() {
            return maxPermits;
        }

        boolean isClosed() {
            return closed;
        }

        boolean isEnabled() {
            return maxPermits > 0;
        }

        void closeScope(QueryConcurrencyBudget scope, boolean[] transitioned, @Nullable Core syncCoreToClose) {
            List<RowGroupIo> toCancel = new ArrayList<>();
            List<Runnable> completions;
            lock.lock();
            try {
                if (scope.closed) {
                    return;
                }
                scope.closed = true;
                transitioned[0] = true;
                Iterator<Map.Entry<RowGroupIo, QueryConcurrencyBudget>> regIt = registry.entrySet().iterator();
                while (regIt.hasNext()) {
                    Map.Entry<RowGroupIo, QueryConcurrencyBudget> entry = regIt.next();
                    if (entry.getValue() == scope) {
                        RowGroupIo io = entry.getKey();
                        if (favoured == io) {
                            favoured = null;
                        }
                        if (pinnedLease == io) {
                            pinnedLease = null;
                            io.setPinned(false);
                        }
                        toCancel.add(io);
                        regIt.remove();
                    }
                }
                Iterator<Waiter> it = waiters.iterator();
                while (it.hasNext()) {
                    Waiter waiter = it.next();
                    if (waiter.scope == scope) {
                        it.remove();
                        failOrWakeWaiterLocked(waiter, new TimeoutException("Budget was closed while waiting for permit"));
                    }
                }
                completions = takePendingCompletions();
            } finally {
                lock.unlock();
            }
            try {
                if (syncCoreToClose != null) {
                    syncCoreToClose.closeAll();
                }
            } finally {
                try {
                    runCompletions(completions);
                } finally {
                    cancelLeases(toCancel);
                }
            }
        }

        void closeAll() {
            if (maxPermits <= 0) {
                return;
            }
            List<RowGroupIo> toCancel;
            List<Runnable> completions;
            lock.lock();
            try {
                if (closed) {
                    return;
                }
                closed = true;
                toCancel = new ArrayList<>(registry.keySet());
                registry.clear();
                favoured = null;
                if (pinnedLease != null) {
                    pinnedLease.setPinned(false);
                    pinnedLease = null;
                }
                Iterator<Waiter> it = waiters.iterator();
                while (it.hasNext()) {
                    Waiter waiter = it.next();
                    it.remove();
                    failOrWakeWaiterLocked(waiter, new TimeoutException("Budget was closed while waiting for permit"));
                }
                completions = takePendingCompletions();
            } finally {
                lock.unlock();
            }
            runCompletions(completions);
            cancelLeases(toCancel);
        }

        private static void cancelLeases(List<RowGroupIo> toCancel) {
            Exception first = null;
            for (RowGroupIo io : toCancel) {
                try {
                    io.cancel();
                } catch (Exception e) {
                    first = ExceptionsHelper.useOrSuppress(first, e);
                }
            }
            if (first != null) {
                throw ExceptionsHelper.convertToRuntime(first);
            }
        }

        @Override
        public boolean tryPinOvershoot(RowGroupIo io) {
            if (io == null || maxPermits <= 0) {
                return false;
            }
            lock.lock();
            try {
                QueryConcurrencyBudget owner = registry.get(io);
                if (io.isFinished() || closed || owner == null || owner.isClosed()) {
                    return false;
                }
                if (pinnedLease != null && pinnedLease != io && pinnedLease.isFinished() == false) {
                    return false;
                }
                favoured = io;
                pinnedLease = io;
                io.setPinned(true);
                return true;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void unpin(RowGroupIo io) {
            if (io == null || maxPermits <= 0) {
                return;
            }
            lock.lock();
            try {
                if (pinnedLease == io) {
                    pinnedLease = null;
                    io.setPinned(false);
                }
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void finish(RowGroupIo io) {
            if (io == null) {
                return;
            }
            if (maxPermits <= 0) {
                io.markFinished();
                return;
            }
            List<Runnable> completions;
            QueryConcurrencyBudget owner;
            lock.lock();
            try {
                if (favoured == io) {
                    favoured = null;
                }
                if (pinnedLease == io) {
                    pinnedLease = null;
                }
                owner = registry.remove(io);
                io.markFinished();
                failLeaseWaitersLocked(io);
                completions = takePendingCompletions();
            } finally {
                lock.unlock();
            }
            // Wake sync waiters before running external async completion callbacks.
            if (owner != null && owner.syncCore != this) {
                owner.syncCore.wakeFinishedLeaseWaiters(io);
            }
            runCompletions(completions);
        }

        void wakeFinishedLeaseWaiters(RowGroupIo io) {
            List<Runnable> completions;
            lock.lock();
            try {
                failLeaseWaitersLocked(io);
                completions = takePendingCompletions();
            } finally {
                lock.unlock();
            }
            runCompletions(completions);
        }

        private void failLeaseWaitersLocked(RowGroupIo io) {
            Iterator<Waiter> it = waiters.iterator();
            while (it.hasNext()) {
                Waiter waiter = it.next();
                if (waiter.lease == io) {
                    it.remove();
                    failOrWakeWaiterLocked(waiter, cancelled());
                }
            }
        }

        private static void failOrWakeWaiterLocked(Waiter waiter, Exception failure) {
            if (waiter.async != null) {
                waiter.fail(failure);
            } else {
                waiter.condition.signal();
            }
        }

        private String budgetWaiterLabel(RowGroupIo lease) {
            String rest = lease == null ? Thread.currentThread().getName() : "lease#" + lease.startSeq();
            return waiterLabel(queryId, rest);
        }

        private void takePermit(QueryConcurrencyBudget scope, RowGroupIo lease, boolean countGets) {
            inFlight++;
            if (this == scope.core) {
                scope.asyncHeld++;
            } else {
                scope.syncHeld++;
            }
            if (countGets && lease != null) {
                lease.onGetStart();
            }
        }

        private void grant(Waiter waiter) {
            if (waiter.async == null) {
                Runnable hook = beforeSyncGrantCommitForTest;
                if (hook != null) {
                    hook.run();
                }
            }
            waiters.remove(waiter);
            if (closed || waiter.scope.isClosed()) {
                failOrWakeWaiterLocked(waiter, new TimeoutException("Budget was closed while waiting for permit"));
                return;
            }
            if (waiter.lease != null && waiter.lease.isFinished()) {
                failOrWakeWaiterLocked(waiter, cancelled());
                return;
            }
            takePermit(waiter.scope, waiter.lease, waiter.countGets);
            waiter.granted = true;
            if (waiter.async != null) {
                waiter.completeGrant();
            } else {
                waiter.condition.signal();
                Runnable hook = afterSyncGrantCommitForTest;
                if (hook != null) {
                    hook.run();
                }
            }
        }

        private void grantIfSpare() {
            failCancelledWaitersLocked();
            while (closed == false && waiters.isEmpty() == false && inFlight < maxPermits) {
                Waiter chosen = choose(waiters);
                if (chosen == null) {
                    break;
                }
                grant(chosen);
            }
        }

        private void failCancelledWaitersLocked() {
            Iterator<Waiter> it = waiters.iterator();
            while (it.hasNext()) {
                Waiter waiter = it.next();
                if (waiter.scope.isClosed()) {
                    it.remove();
                    failOrWakeWaiterLocked(waiter, new TimeoutException("Budget was closed while waiting for permit"));
                    continue;
                }
                if (waiter.lease != null && waiter.lease.isFinished()) {
                    it.remove();
                    failOrWakeWaiterLocked(waiter, cancelled());
                    continue;
                }
                if (waiter.async == null) {
                    continue;
                }
                if (waiter.cancel.getAsBoolean() || waiter.lease != null && waiter.lease.isCancelled()) {
                    it.remove();
                    waiter.fail(cancelled());
                }
            }
        }

        private List<Runnable> takePendingCompletions() {
            if (pauseGrantDelivery || pendingCompletions.isEmpty()) { // test-only seam
                return List.of();
            }
            List<Runnable> batch = new ArrayList<>(pendingCompletions);
            pendingCompletions.clear();
            return batch;
        }

        static void runCompletions(List<Runnable> completions) {
            InlineCompletionDrain.run(completions);
        }

        /**
         * Picks the next waiter. Outstanding is read at grant time, not copied onto the waiter.
         * {@code acquire(null)} is FIFO among null leases and never becomes {@code favoured}, except a
         * null waiter that has waited {@link #NULL_LEASE_MAX_WAIT_MS} takes one grant.
         * A live favoured lease (unfinished, and either waiting, still holding outstanding GETs, or
         * pinned) is not replaced just because it is mid-GET and absent from {@code waiting}.
         */
        Waiter choose(Collection<Waiter> waiting) {
            Waiter nullDue = oldestNullLeaseWaitingAtLeast(waiting, NULL_LEASE_MAX_WAIT_MS);
            if (nullDue != null) {
                return nullDue;
            }

            Waiter incumbent = waiterFor(waiting, favoured);
            boolean favouredLive = favoured != null
                && favoured.isFinished() == false
                && (incumbent != null || favoured.outstanding() > 0 || favoured.isPinned());
            if (favouredLive) {
                if (favoured.isPinned() == false) {
                    Waiter challenger = closestOther(waiting, favoured);
                    if (challenger != null && favoured.outstanding() - challenger.outstanding() >= PREEMPT_GAP) {
                        favoured = challenger.lease;
                        return challenger;
                    }
                }
                if (incumbent != null) {
                    return incumbent;
                }
                return grantWithoutUnseating(waiting);
            }
            Waiter oldest = smallestStartSeq(waiting);
            Waiter closest = smallestOutstanding(waiting);
            if (oldest == null) {
                return oldestNull(waiting);
            }
            if (oldest != closest && closest != null && oldest.outstanding() - closest.outstanding() >= PREEMPT_GAP) {
                favoured = closest.lease;
                return closest;
            }
            favoured = oldest.lease;
            return oldest;
        }

        /** Grants a waiter without changing {@link #favoured}. */
        private Waiter grantWithoutUnseating(Collection<Waiter> waiting) {
            Waiter oldest = smallestStartSeq(waiting);
            if (oldest == null) {
                return oldestNull(waiting);
            }
            Waiter closest = smallestOutstanding(waiting);
            if (oldest != closest && closest != null && oldest.outstanding() - closest.outstanding() >= PREEMPT_GAP) {
                return closest;
            }
            return oldest;
        }

        private static Waiter waiterFor(Collection<Waiter> waiting, RowGroupIo lease) {
            if (lease == null) {
                return null;
            }
            for (Waiter waiter : waiting) {
                if (waiter.lease == lease) {
                    return waiter;
                }
            }
            return null;
        }

        private static Waiter closestOther(Collection<Waiter> waiting, RowGroupIo incumbent) {
            Waiter best = null;
            for (Waiter waiter : waiting) {
                if (waiter.lease == null || waiter.lease.isFinished() || waiter.lease == incumbent) {
                    continue;
                }
                best = closer(best, waiter);
            }
            return best;
        }

        private static Waiter smallestStartSeq(Collection<Waiter> waiting) {
            Waiter oldest = null;
            for (Waiter waiter : waiting) {
                if (waiter.lease == null || waiter.lease.isFinished()) {
                    continue;
                }
                if (oldest == null || waiter.lease.startSeq() < oldest.lease.startSeq()) {
                    oldest = waiter;
                }
            }
            return oldest;
        }

        private static Waiter smallestOutstanding(Collection<Waiter> waiting) {
            Waiter best = null;
            for (Waiter waiter : waiting) {
                if (waiter.lease == null || waiter.lease.isFinished()) {
                    continue;
                }
                best = closer(best, waiter);
            }
            return best;
        }

        private static Waiter closer(Waiter best, Waiter candidate) {
            if (best == null) {
                return candidate;
            }
            int byOutstanding = Integer.compare(candidate.outstanding(), best.outstanding());
            if (byOutstanding < 0) {
                return candidate;
            }
            if (byOutstanding == 0 && candidate.lease.startSeq() < best.lease.startSeq()) {
                return candidate;
            }
            return best;
        }

        private static Waiter oldestNull(Collection<Waiter> waiting) {
            Waiter oldest = null;
            for (Waiter waiter : waiting) {
                if (waiter.lease != null) {
                    continue;
                }
                if (oldest == null || waiter.enqueueNanos < oldest.enqueueNanos) {
                    oldest = waiter;
                }
            }
            return oldest;
        }

        private static Waiter oldestNullLeaseWaitingAtLeast(Collection<Waiter> waiting, long minWaitMs) {
            long minWaitNanos = TimeUnit.MILLISECONDS.toNanos(minWaitMs);
            long now = System.nanoTime();
            Waiter oldest = null;
            for (Waiter waiter : waiting) {
                if (waiter.lease != null) {
                    continue;
                }
                if (now - waiter.enqueueNanos < minWaitNanos) {
                    continue;
                }
                if (oldest == null || waiter.enqueueNanos < oldest.enqueueNanos) {
                    oldest = waiter;
                }
            }
            return oldest;
        }

        int waiterCount() {
            lock.lock();
            try {
                return waiters.size();
            } finally {
                lock.unlock();
            }
        }

        int boundLeaseCount() {
            lock.lock();
            try {
                return registry.size();
            } finally {
                lock.unlock();
            }
        }

        RowGroupIo favoured() {
            lock.lock();
            try {
                return favoured;
            } finally {
                lock.unlock();
            }
        }

        boolean isLockHeldByCurrentThread() {
            return lock.isHeldByCurrentThread();
        }

        void ageNullWaiters(long ms) {
            long delta = TimeUnit.MILLISECONDS.toNanos(ms);
            lock.lock();
            try {
                for (Waiter waiter : waiters) {
                    if (waiter.lease == null) {
                        waiter.enqueueNanos -= delta;
                    }
                }
            } finally {
                lock.unlock();
            }
        }

        final class Waiter {
            final QueryConcurrencyBudget scope;
            final RowGroupIo lease;
            final boolean countGets;
            long enqueueNanos = System.nanoTime();
            final Condition condition = lock.newCondition();
            boolean granted;
            final SubscribableListener<Void> async;
            final BooleanSupplier cancel;
            private final AtomicBoolean completed = new AtomicBoolean();
            private AdmissionTracker.Wait tracked = AdmissionTracker.NOOP_WAIT;

            Waiter(QueryConcurrencyBudget scope, RowGroupIo lease, boolean countGets) {
                this(scope, lease, countGets, null, () -> false);
            }

            Waiter(
                QueryConcurrencyBudget scope,
                RowGroupIo lease,
                boolean countGets,
                SubscribableListener<Void> async,
                BooleanSupplier cancel
            ) {
                this.scope = scope;
                this.lease = lease;
                this.countGets = countGets;
                this.async = async;
                this.cancel = cancel == null ? () -> false : cancel;
            }

            int outstanding() {
                return lease.outstanding();
            }

            void completeGrant() {
                undelivered.incrementAndGet();
                pendingCompletions.add(this::deliverGrant);
            }

            private void deliverGrant() {
                if (completed.compareAndSet(false, true) == false) {
                    return;
                }
                int left = undelivered.decrementAndGet();
                assert left >= 0 : "undelivered=" + left;
                if (scope.isClosed()) {
                    tracked.finished();
                    release(scope, lease, countGets);
                    async.onFailure(new TimeoutException("Budget was closed while waiting for permit"));
                    return;
                }
                if (cancel.getAsBoolean() || (lease != null && lease.isCancelled())) {
                    tracked.finished();
                    release(scope, lease, countGets);
                    async.onFailure(cancelled());
                    return;
                }
                tracked.granted();
                async.onResponse(null);
            }

            void fail(Exception e) {
                pendingCompletions.add(() -> {
                    if (completed.compareAndSet(false, true)) {
                        tracked.finished();
                        async.onFailure(e);
                    }
                });
            }
        }
    }
}
