/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.datasources;

import org.elasticsearch.action.support.SubscribableListener;
import org.elasticsearch.common.Strings;
import org.elasticsearch.common.util.concurrent.EsRejectedExecutionException;
import org.elasticsearch.logging.LogManager;
import org.elasticsearch.logging.Logger;
import org.elasticsearch.tasks.TaskCancelledException;
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionGate;
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionTracker;
import org.elasticsearch.xpack.esql.datasources.spi.ExternalException.Condition;
import org.elasticsearch.xpack.esql.datasources.spi.ExternalUnavailableException;
import org.elasticsearch.xpack.esql.datasources.spi.QueryAdmission;
import org.elasticsearch.xpack.esql.datasources.spi.StoragePath;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Limits the number of concurrent in-flight cloud storage API requests per node.
 * Coordinates synchronous {@link #acquire()}, untimed barging {@link #tryAcquire()}, and
 * asynchronous {@link #acquireAsync} permits under a single lock so sustained async traffic
 * cannot starve sync streams and a sustained sync queue cannot starve async tickets.
 * <p>
 * Thread-safe and designed to be shared across all queries targeting the same storage scheme.
 * A permits value of 0 disables limiting entirely (all operations pass through).
 */
class ConcurrencyLimiter implements AdmissionGate {

    private static final Logger logger = LogManager.getLogger(ConcurrencyLimiter.class);

    static final ConcurrencyLimiter UNLIMITED = new ConcurrencyLimiter(QueryAdmission.DEFAULT_ACQUIRE_TIMEOUT_MS);

    private static TaskCancelledException cancelled() {
        return new TaskCancelledException("Cancelled while waiting for a concurrency permit");
    }

    private final String scheme;
    private final ExternalSourceSettings.BlobStoreConcurrency concurrency;
    private final int maxPermits;
    private final long acquireTimeoutMs;
    private final AdmissionTracker tracker;
    private final AtomicLong lastWarnLogTime = new AtomicLong(0);
    private final ReentrantLock asyncLock = new ReentrantLock();
    private int inFlight;
    private boolean preferAsyncNext;
    private final ArrayDeque<AsyncWaiter> asyncWaiters = new ArrayDeque<>();
    private final ArrayDeque<SyncWaiter> syncWaiters = new ArrayDeque<>();
    private final ArrayList<Runnable> pendingCompletions = new ArrayList<>();
    private final AtomicInteger undelivered = new AtomicInteger();
    private boolean pauseGrantDelivery;
    volatile Runnable onSyncGrantForTest;

    private static final long WARN_LOG_INTERVAL_MS = 30_000;
    private static final long WARN_WAIT_THRESHOLD_MS = 5_000;

    private ConcurrencyLimiter(long acquireTimeoutMs) {
        this.scheme = null;
        this.concurrency = null;
        this.maxPermits = 0;
        this.acquireTimeoutMs = acquireTimeoutMs;
        this.tracker = AdmissionTracker.NOOP;
    }

    ConcurrencyLimiter(String scheme, ExternalSourceSettings.BlobStoreConcurrency concurrency) {
        this(scheme, concurrency, QueryAdmission.DEFAULT_ACQUIRE_TIMEOUT_MS);
    }

    ConcurrencyLimiter(String scheme, ExternalSourceSettings.BlobStoreConcurrency concurrency, long acquireTimeoutMs) {
        this(scheme, concurrency, acquireTimeoutMs, AdmissionTracker.NOOP);
    }

    ConcurrencyLimiter(
        String scheme,
        ExternalSourceSettings.BlobStoreConcurrency concurrency,
        long acquireTimeoutMs,
        AdmissionTracker tracker
    ) {
        if (Strings.isNullOrEmpty(scheme)) {
            throw new IllegalArgumentException("Scheme cannot be null or empty");
        }
        Objects.requireNonNull(concurrency, "concurrency");
        if (concurrency.permits() <= 0) {
            throw new IllegalArgumentException("permits must be positive");
        }
        this.scheme = scheme;
        this.concurrency = concurrency;
        this.maxPermits = concurrency.permits();
        this.acquireTimeoutMs = acquireTimeoutMs;
        this.tracker = tracker == null ? AdmissionTracker.NOOP : tracker;
        this.tracker.register(this);
    }

    /**
     * Acquires a permit, mapping limiter failures onto the exception types the storage retry
     * layer understands. Timeout is node-local admission back-pressure, raised as a retryable
     * {@link ExternalUnavailableException} ({@code RetryPolicy.execute} retries that type) with the
     * {@link Condition#LOCAL_CAPACITY} condition, so telemetry reports it as a local resource limit rather than as a store outage.
     * {@code throttling=false}: this is a local semaphore, not a remote-store 429/503, so it
     * must not feed the per-bucket adaptive backoff or the throttle budget. Interrupt is a
     * shutdown/cancellation signal, not back-pressure: throw non-retryable so the retry layer
     * does not loop on an interrupt flag that will fire again immediately. The interrupt is
     * preserved as the cause ({@link EsRejectedExecutionException} has no cause constructor).
     */
    void acquireChecked() {
        try {
            acquire();
        } catch (TimeoutException e) {
            ExternalUnavailableException ex = new ExternalUnavailableException(
                Condition.LOCAL_CAPACITY,
                StoragePath.NONE,
                "",
                "",
                false,
                0L,
                e
            );
            ex.setDetail(e.getMessage());
            throw ex;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            EsRejectedExecutionException rejected = new EsRejectedExecutionException("Interrupted while acquiring a concurrency permit");
            rejected.initCause(e);
            throw rejected;
        }
    }

    /**
     * Acquires a synchronous permit, yielding to async tickets until the oldest live sync waiter
     * has waited at least half of {@link #acquireTimeoutMs} and then alternating 1-for-1 between
     * aged sync waiters and queued async tickets. Acquires the lock interruptibly so a pre-existing
     * interrupt aborts before taking an idle slot. Initial dispatch completions are drained outside
     * the lock before parking, and permits granted right as a waiter times out or is interrupted
     * are refunded in {@code finally}.
     */
    void acquire() throws TimeoutException, InterruptedException {
        if (maxPermits <= 0) {
            return;
        }
        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(acquireTimeoutMs);
        List<Runnable> completions = List.of();
        asyncLock.lockInterruptibly();
        boolean lockHeld = true;
        try {
            dispatchLocked();
            List<Runnable> initialBatch = takePendingCompletions();
            if (syncWaiters.isEmpty() && asyncWaiters.isEmpty() && inFlight < maxPermits) {
                inFlight++;
                completions = initialBatch;
            } else {
                completions = initialBatch;
                if (InlineCompletionDrain.draining()) {
                    throw new TimeoutException("sync acquire from a grant continuation; wait on the ticket instead");
                }
                AdmissionTracker.Wait tracked = tracker.waitStarted(name(), Thread.currentThread().getName());
                SyncWaiter waiter = new SyncWaiter(startNanos, deadlineNanos, asyncLock.newCondition());
                syncWaiters.addLast(waiter);
                boolean acquired = false;
                try {
                    if (initialBatch.isEmpty() == false) {
                        if (Thread.interrupted()) {
                            throw new InterruptedException();
                        }
                        if (waiter.deadlineNanos - System.nanoTime() <= 0 || waiter.expired) {
                            throw new TimeoutException(timeoutMessage());
                        }
                        if (waiter.granted == false) {
                            completions = List.of();
                            asyncLock.unlock();
                            lockHeld = false;
                            try {
                                runCompletions(initialBatch);
                            } finally {
                                asyncLock.lock();
                                lockHeld = true;
                            }
                        }
                    }
                    while (true) {
                        if (Thread.interrupted()) {
                            throw new InterruptedException();
                        }
                        long waitNanos = waiter.deadlineNanos - System.nanoTime();
                        if (waitNanos <= 0 || waiter.expired) {
                            throw new TimeoutException(timeoutMessage());
                        }
                        if (waiter.granted) {
                            break;
                        }
                        waiter.condition.awaitNanos(waitNanos);
                    }
                    tracked.granted();
                    acquired = true;
                } finally {
                    syncWaiters.remove(waiter);
                    if (acquired == false) {
                        if (waiter.granted) {
                            assert inFlight > 0 : "inFlight=" + inFlight;
                            if (inFlight > 0) {
                                inFlight--;
                            }
                            dispatchLocked();
                            completions = takePendingCompletions();
                        }
                        tracked.finished();
                    }
                }
            }
        } finally {
            try {
                if (lockHeld) {
                    asyncLock.unlock();
                }
            } finally {
                runCompletions(completions);
            }
        }
        long waitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (waitMs > WARN_WAIT_THRESHOLD_MS) {
            long lastWarn = lastWarnLogTime.get();
            long now = System.currentTimeMillis();
            if (now - lastWarn > WARN_LOG_INTERVAL_MS && lastWarnLogTime.compareAndSet(lastWarn, now)) {
                logger.warn("[{}] request waited [{}]ms for a concurrency permit (max permits [{}])", scheme, waitMs, maxPermits);
            }
        }
    }

    /**
     * Untimed barge: returns immediately. Declines when full or while an aged sync waiter has
     * priority. Used by async retries and text-stream resumes so a continuation never parks.
     */
    boolean tryAcquire() {
        if (maxPermits <= 0) {
            return true;
        }
        asyncLock.lock();
        try {
            if (inFlight >= maxPermits || hasDueSyncWaiterLocked()) {
                return false;
            }
            inFlight++;
            return true;
        } finally {
            asyncLock.unlock();
        }
    }

    /**
     * {@link #tryAcquire()} mapped onto {@link PermitMissException} so the retry layer can wait on
     * the admission clock without consuming a storage attempt. throttling=false: local semaphore.
     */
    void acquireBargeChecked() {
        if (tryAcquire() == false) {
            throw new PermitMissException(scheme, maxPermits());
        }
    }

    long acquireTimeoutMs() {
        return acquireTimeoutMs;
    }

    /**
     * Untimed barge missed the node semaphore. Not a store fault: {@link RetryableStorageObject}
     * reschedules on {@link #acquireTimeoutMs()} and does not burn a storage retry or record
     * retry/error metrics. Terminal admission timeout is converted to the same
     * {@link ExternalUnavailableException} as {@link #acquireChecked()}.
     */
    static final class PermitMissException extends RuntimeException {
        PermitMissException(String scheme, int maxPermits) {
            super("No concurrency permit available for [" + scheme + "] (max permits [" + maxPermits + "])");
        }

        ExternalUnavailableException toUnavailable() {
            ExternalUnavailableException ex = new ExternalUnavailableException(
                Condition.LOCAL_CAPACITY,
                StoragePath.NONE,
                "",
                "",
                false,
                0L
            );
            ex.setDetail(getMessage());
            return ex;
        }
    }

    void release() {
        if (maxPermits <= 0) {
            return;
        }
        List<Runnable> completions;
        asyncLock.lock();
        try {
            assert inFlight > 0 : "release() called without a matching acquire(), inFlight=" + inFlight;
            if (inFlight > 0) {
                inFlight--;
            }
            dispatchLocked();
            completions = takePendingCompletions();
        } finally {
            asyncLock.unlock();
        }
        runCompletions(completions);
    }

    /**
     * Async permit ticket. Completes on grant; fails on cancel. Grants and failures complete
     * inline on the releaser so delivery cannot queue behind synchronous {@link #acquire}
     * waiters on {@code esql_external_io}. {@code executor} is required by callers that start
     * a GET after the grant; it is not used to deliver the ticket. Fair FIFO among ticket
     * waiters. Unaged sync {@link #acquire} yields to tickets; once the head sync waiter reaches
     * half of {@link #acquireTimeoutMs}, {@link #release()} alternates 1-for-1 between aged sync
     * waiters and queued async tickets so neither class starves.
     * <p>
     * When called from a grant continuation, an uncontended grant may complete after this
     * method returns ({@link InlineCompletionDrain} defers nested deliveries). Do not block
     * on the ticket from a grant callback.
     */
    SubscribableListener<Void> acquireAsync(BooleanSupplier cancelSignal, Executor executor) {
        SubscribableListener<Void> listener = new SubscribableListener<>();
        if (maxPermits <= 0) {
            listener.onResponse(null);
            return listener;
        }
        if (executor == null) {
            throw new IllegalArgumentException("executor is required");
        }
        BooleanSupplier cancel = cancelSignal == null ? () -> false : cancelSignal;
        if (cancel.getAsBoolean()) {
            listener.onFailure(cancelled());
            return listener;
        }
        List<Runnable> completions = List.of();
        Exception failNow = null;
        asyncLock.lock();
        try {
            if (cancel.getAsBoolean()) {
                failNow = cancelled();
            } else if (hasDueSyncWaiterLocked() == false && asyncWaiters.isEmpty() && inFlight < maxPermits) {
                inFlight++;
                AsyncWaiter waiter = new AsyncWaiter(listener, cancel);
                waiter.completeGrant();
                completions = takePendingCompletions();
            } else {
                AsyncWaiter waiter = new AsyncWaiter(listener, cancel);
                waiter.tracked = tracker.waitStarted(name(), Thread.currentThread().getName());
                asyncWaiters.addLast(waiter);
                dispatchLocked();
                completions = takePendingCompletions();
            }
        } finally {
            asyncLock.unlock();
        }
        if (failNow != null) {
            listener.onFailure(failNow);
            return listener;
        }
        runCompletions(completions);
        return listener;
    }

    int asyncWaiterCount() {
        asyncLock.lock();
        try {
            return asyncWaiters.size();
        } finally {
            asyncLock.unlock();
        }
    }

    int syncWaiterCount() {
        asyncLock.lock();
        try {
            return syncWaiters.size();
        } finally {
            asyncLock.unlock();
        }
    }

    /** Test-only: ages queued sync waiters past half-timeout without sleeping. */
    void ageSyncWaiters(long ms) {
        long deltaNanos = TimeUnit.MILLISECONDS.toNanos(ms);
        asyncLock.lock();
        try {
            for (SyncWaiter waiter : syncWaiters) {
                waiter.startNanos -= deltaNanos;
            }
        } finally {
            asyncLock.unlock();
        }
    }

    /** Test-only: forces queued sync waiters past their deadline so timeout-after-grant can be tested. */
    void expireSyncWaiters() {
        long expired = System.nanoTime() - 1;
        asyncLock.lock();
        try {
            for (SyncWaiter waiter : syncWaiters) {
                waiter.deadlineNanos = expired;
            }
        } finally {
            asyncLock.unlock();
        }
    }

    void wakeAsyncWaiters() {
        List<Runnable> completions;
        asyncLock.lock();
        try {
            failCancelledLocked();
            completions = takePendingCompletions();
        } finally {
            asyncLock.unlock();
        }
        runCompletions(completions);
    }

    boolean isEnabled() {
        return maxPermits > 0;
    }

    int maxPermits() {
        return maxPermits;
    }

    String scheme() {
        return scheme;
    }

    boolean settingCanRaiseLimit() {
        return concurrency != null && concurrency.settingCanRaiseLimit();
    }

    int availablePermits() {
        if (maxPermits <= 0) {
            return Integer.MAX_VALUE;
        }
        asyncLock.lock();
        try {
            return Math.max(0, maxPermits - inFlight);
        } finally {
            asyncLock.unlock();
        }
    }

    @Override
    public String name() {
        return scheme == null ? AdmissionTracker.permits("none") : AdmissionTracker.permits(scheme);
    }

    @Override
    public int holders() {
        if (maxPermits <= 0) {
            return 0;
        }
        asyncLock.lock();
        try {
            // Permits assigned to an async waiter but not yet delivered do not count: the watchdog
            // must still see a queued grant with no GET in flight. Admission already incremented
            // inFlight so we do not over-grant.
            return Math.max(0, inFlight - undelivered.get());
        } finally {
            asyncLock.unlock();
        }
    }

    /** Test-only: hold {@code deliverGrant} so tests can observe undelivered permits. */
    void pauseGrantDelivery() {
        asyncLock.lock();
        try {
            pauseGrantDelivery = true;
        } finally {
            asyncLock.unlock();
        }
    }

    /** Test-only: pair with {@link #pauseGrantDelivery()}. */
    void resumeGrantDelivery() {
        List<Runnable> completions;
        asyncLock.lock();
        try {
            pauseGrantDelivery = false;
            completions = takePendingCompletions();
        } finally {
            asyncLock.unlock();
        }
        runCompletions(completions);
    }

    private String timeoutMessage() {
        String key = ExternalSourceSettings.MAX_CONCURRENT_REQUESTS.getKey();
        if (concurrency.settingCanRaiseLimit()) {
            return Strings.format(
                "Timed out waiting for a concurrency permit for [%s] after [%s]ms (max permits [%s]). "
                    + "Raise [%s] in the node's configuration and restart the node to increase the limit.",
                scheme,
                acquireTimeoutMs,
                maxPermits(),
                key
            );
        }
        if (concurrency.parseFloorBinds()) {
            return Strings.format(
                "Timed out waiting for a concurrency permit for [%s] after [%s]ms (max permits [%s]). "
                    + "[%s] cannot raise this node's limit: the parse-floor of [%s] is the binding constraint.",
                scheme,
                acquireTimeoutMs,
                maxPermits(),
                key,
                ExternalSourceSettings.BLOB_STORE_CONCURRENCY_FLOOR
            );
        }
        return Strings.format(
            "Timed out waiting for a concurrency permit for [%s] after [%s]ms (max permits [%s]). "
                + "[%s] cannot raise this node's limit.",
            scheme,
            acquireTimeoutMs,
            maxPermits(),
            key
        );
    }

    private void failCancelledLocked() {
        Iterator<AsyncWaiter> it = asyncWaiters.iterator();
        while (it.hasNext()) {
            AsyncWaiter waiter = it.next();
            boolean isCancelled;
            Exception cancelError = null;
            try {
                isCancelled = waiter.cancel.getAsBoolean();
            } catch (Exception e) {
                isCancelled = true;
                cancelError = e;
            }
            if (isCancelled) {
                it.remove();
                waiter.fail(cancelError != null ? cancelError : cancelled());
            }
        }
    }

    private void pruneExpiredSyncWaitersLocked(long nowNanos) {
        assert asyncLock.isHeldByCurrentThread();
        SyncWaiter head = syncWaiters.peekFirst();
        while (head != null && head.deadlineNanos - nowNanos <= 0) {
            syncWaiters.removeFirst();
            head.expired = true;
            head.condition.signal();
            head = syncWaiters.peekFirst();
        }
    }

    /**
     * Transfers available permits to queued waiters while {@code inFlight < maxPermits}.
     * Unaged sync waiters yield to async tickets; once the head live sync waiter reaches half of
     * {@link #acquireTimeoutMs} and async tickets are also queued, grants alternate 1-for-1.
     */
    private void dispatchLocked() {
        assert asyncLock.isHeldByCurrentThread();
        failCancelledLocked();
        long nowNanos = System.nanoTime();
        while (inFlight < maxPermits) {
            pruneExpiredSyncWaitersLocked(nowNanos);
            SyncWaiter syncHead = syncWaiters.peekFirst();
            AsyncWaiter asyncHead = asyncWaiters.peekFirst();
            if (syncHead == null && asyncHead == null) {
                break;
            }
            boolean pickAsync;
            if (asyncHead != null && syncHead != null) {
                if (syncHead.isDue(nowNanos, acquireTimeoutMs)) {
                    pickAsync = preferAsyncNext;
                    preferAsyncNext = !preferAsyncNext;
                } else {
                    pickAsync = true;
                    preferAsyncNext = false;
                }
            } else if (asyncHead != null) {
                pickAsync = true;
                preferAsyncNext = false;
            } else {
                pickAsync = false;
                preferAsyncNext = true;
            }
            if (pickAsync) {
                asyncWaiters.removeFirst();
                inFlight++;
                asyncHead.completeGrant();
            } else {
                syncHead.granted = true;
                Runnable hook = onSyncGrantForTest;
                if (hook != null) {
                    hook.run();
                }
                syncWaiters.removeFirst();
                inFlight++;
                syncHead.condition.signal();
            }
        }
    }

    private boolean hasDueSyncWaiterLocked() {
        assert asyncLock.isHeldByCurrentThread();
        long nowNanos = System.nanoTime();
        pruneExpiredSyncWaitersLocked(nowNanos);
        SyncWaiter head = syncWaiters.peekFirst();
        return head != null && head.isDue(nowNanos, acquireTimeoutMs);
    }

    private static final class SyncWaiter {
        private long startNanos;
        private long deadlineNanos;
        private final java.util.concurrent.locks.Condition condition;
        private boolean granted;
        private boolean expired;

        private SyncWaiter(long startNanos, long deadlineNanos, java.util.concurrent.locks.Condition condition) {
            this.startNanos = startNanos;
            this.deadlineNanos = deadlineNanos;
            this.condition = condition;
        }

        private boolean isDue(long nowNanos, long acquireTimeoutMs) {
            return nowNanos - startNanos >= TimeUnit.MILLISECONDS.toNanos(acquireTimeoutMs / 2);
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

    private static void runCompletions(List<Runnable> completions) {
        InlineCompletionDrain.run(completions);
    }

    private final class AsyncWaiter {
        private final SubscribableListener<Void> listener;
        private final BooleanSupplier cancel;
        private final AtomicBoolean completed = new AtomicBoolean();
        private AdmissionTracker.Wait tracked = AdmissionTracker.NOOP_WAIT;

        private AsyncWaiter(SubscribableListener<Void> listener, BooleanSupplier cancel) {
            this.listener = listener;
            this.cancel = cancel;
        }

        private void completeGrant() {
            undelivered.incrementAndGet();
            pendingCompletions.add(this::deliverGrant);
        }

        private void deliverGrant() {
            if (completed.compareAndSet(false, true) == false) {
                return;
            }
            int left = undelivered.decrementAndGet();
            assert left >= 0 : "undelivered=" + left;
            boolean isCancelled;
            Exception cancelError = null;
            try {
                isCancelled = cancel.getAsBoolean();
            } catch (Exception e) {
                isCancelled = true;
                cancelError = e;
            }
            if (isCancelled) {
                try {
                    tracked.finished();
                } catch (Exception e) {
                    logger.warn("admission tracker finished callback failed", e);
                } finally {
                    release();
                    listener.onFailure(cancelError != null ? cancelError : cancelled());
                }
                return;
            }
            try {
                tracked.granted();
            } catch (Exception e) {
                logger.warn("admission tracker granted callback failed", e);
            }
            listener.onResponse(null);
        }

        private void fail(Exception e) {
            pendingCompletions.add(() -> {
                if (completed.compareAndSet(false, true)) {
                    try {
                        tracked.finished();
                    } catch (Exception trackerError) {
                        logger.warn("admission tracker finished callback failed", trackerError);
                    } finally {
                        listener.onFailure(e);
                    }
                }
            });
        }
    }
}
