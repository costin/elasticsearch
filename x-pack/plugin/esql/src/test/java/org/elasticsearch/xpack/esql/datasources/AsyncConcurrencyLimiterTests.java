/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.datasources;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.common.util.concurrent.EsRejectedExecutionException;
import org.elasticsearch.tasks.TaskCancelledException;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xpack.esql.datasources.spi.AbstractTestStorageObject;
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionTracker;
import org.elasticsearch.xpack.esql.datasources.spi.StoragePath;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.lessThan;

public class AsyncConcurrencyLimiterTests extends ESTestCase {

    public void testAcquireAsyncImmediate() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(2, false));
        CountDownLatch done = new CountDownLatch(1);
        limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> done.countDown(), e -> {
            throw new AssertionError(e);
        }));
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(1, limiter.availablePermits());
        limiter.release();
        assertEquals(2, limiter.availablePermits());
    }

    public void testThrowingExecutorStillDeliversGrantInline() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false));
        limiter.acquire();
        EsRejectedExecutionException rejected = new EsRejectedExecutionException("rejected");
        CountDownLatch granted = new CountDownLatch(1);
        limiter.acquireAsync(() -> false, r -> { throw rejected; }).addListener(ActionListener.wrap(unused -> granted.countDown(), e -> {
            throw new AssertionError(e);
        }));
        assertBusy(() -> assertEquals(1, limiter.asyncWaiterCount()));
        limiter.release();
        assertTrue(granted.await(5, TimeUnit.SECONDS));
        assertEquals(0, limiter.availablePermits());
        assertEquals(0, limiter.asyncWaiterCount());
        limiter.release();
        assertEquals(1, limiter.availablePermits());
    }

    public void testReleaseTransfersPermitToFifoWaiter() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false));
        limiter.acquire();
        assertEquals(0, limiter.availablePermits());
        List<Integer> order = new CopyOnWriteArrayList<>();
        CountDownLatch allGranted = new CountDownLatch(3);
        for (int i = 0; i < 3; i++) {
            int id = i;
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
                order.add(id);
                limiter.release();
                allGranted.countDown();
            }, e -> allGranted.countDown()));
        }
        assertBusy(() -> assertEquals(3, limiter.asyncWaiterCount()));
        limiter.release();
        assertTrue(allGranted.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(0, 1, 2), order);
        assertEquals(1, limiter.availablePermits());
        assertEquals(0, limiter.asyncWaiterCount());
    }

    public void testAcquireAsyncCancelDoesNotTakePermit() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false));
        limiter.acquire();
        AtomicBoolean cancel = new AtomicBoolean();
        CountDownLatch failed = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        limiter.acquireAsync(cancel::get, Runnable::run).addListener(ActionListener.wrap(unused -> fail("cancelled"), e -> {
            error.set(e);
            failed.countDown();
        }));
        assertBusy(() -> assertEquals(1, limiter.asyncWaiterCount()));
        cancel.set(true);
        limiter.wakeAsyncWaiters();
        assertTrue(failed.await(5, TimeUnit.SECONDS));
        assertThat(error.get(), instanceOf(TaskCancelledException.class));
        assertEquals(0, limiter.availablePermits());
        assertEquals(0, limiter.asyncWaiterCount());
        limiter.release();
        assertEquals(1, limiter.availablePermits());
    }

    public void testAcquireAsyncDeliversGrantInline() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false));
        limiter.acquire();
        CountDownLatch granted = new CountDownLatch(1);
        AtomicReference<String> grantThread = new AtomicReference<>();
        limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
            grantThread.set(Thread.currentThread().getName());
            granted.countDown();
        }, e -> granted.countDown()));
        assertBusy(() -> assertEquals(1, limiter.asyncWaiterCount()));
        String releaser = Thread.currentThread().getName();
        limiter.release();
        assertTrue(granted.await(5, TimeUnit.SECONDS));
        assertEquals(releaser, grantThread.get());
        limiter.release();
    }

    public void testGrantProgressWhenIoPoolBlockedInAcquire() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(2, false), 5_000L);
        limiter.acquire();
        limiter.acquire();
        ExecutorService pool = Executors.newFixedThreadPool(2, r -> new Thread(r, "io-pool"));
        try {
            CountDownLatch asyncGranted = new CountDownLatch(2);
            AtomicReference<Exception> asyncError = new AtomicReference<>();
            for (int i = 0; i < 2; i++) {
                limiter.acquireAsync(() -> false, pool).addListener(ActionListener.wrap(unused -> {
                    limiter.release();
                    asyncGranted.countDown();
                }, e -> {
                    asyncError.set(e);
                    asyncGranted.countDown();
                }));
            }
            assertBusy(() -> assertEquals(2, limiter.asyncWaiterCount()));

            CountDownLatch entered = new CountDownLatch(2);
            CountDownLatch syncDone = new CountDownLatch(2);
            AtomicReference<Exception> syncError = new AtomicReference<>();
            for (int i = 0; i < 2; i++) {
                pool.execute(() -> {
                    entered.countDown();
                    try {
                        limiter.acquire();
                        limiter.release();
                    } catch (Exception e) {
                        syncError.set(e);
                    } finally {
                        syncDone.countDown();
                    }
                });
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertBusy(() -> {
                Thread[] threads = new Thread[Thread.activeCount() + 8];
                int n = Thread.enumerate(threads);
                int parked = 0;
                for (int i = 0; i < n; i++) {
                    if (threads[i] != null
                        && threads[i].getName().startsWith("io-pool")
                        && (threads[i].getState() == Thread.State.WAITING || threads[i].getState() == Thread.State.TIMED_WAITING)) {
                        parked++;
                    }
                }
                assertEquals(2, parked);
            });

            limiter.release();
            limiter.release();
            assertTrue("inline grant must not wait for the blocked I/O pool", asyncGranted.await(1, TimeUnit.SECONDS));
            assertNull(asyncError.get());
            assertTrue(syncDone.await(5, TimeUnit.SECONDS));
            assertNull(syncError.get());
            assertEquals(2, limiter.availablePermits());
        } finally {
            terminate(pool);
        }
    }

    public void testHoldersIgnoresUndeliveredGrant() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false));
        limiter.acquire();
        assertEquals(1, limiter.holders());
        limiter.pauseGrantDelivery();
        CountDownLatch granted = new CountDownLatch(1);
        limiter.acquireAsync(() -> false, Runnable::run)
            .addListener(ActionListener.wrap(unused -> granted.countDown(), e -> granted.countDown()));
        assertBusy(() -> assertEquals(1, limiter.asyncWaiterCount()));
        limiter.release();
        assertEquals(0, limiter.asyncWaiterCount());
        assertEquals(0, limiter.availablePermits());
        assertEquals(0, limiter.holders());
        assertEquals(1, granted.getCount());
        limiter.resumeGrantDelivery();
        assertTrue(granted.await(5, TimeUnit.SECONDS));
        assertEquals(1, limiter.holders());
        limiter.release();
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    public void testInlineGrantChainDoesNotRecurse() throws Exception {
        int n = 256;
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false));
        limiter.acquire();
        CountDownLatch all = new CountDownLatch(n);
        AtomicInteger maxDepth = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
                maxDepth.accumulateAndGet(Thread.currentThread().getStackTrace().length, Math::max);
                limiter.release();
                all.countDown();
            }, e -> all.countDown()));
        }
        assertBusy(() -> assertEquals(n, limiter.asyncWaiterCount()));
        limiter.release();
        assertTrue(all.await(5, TimeUnit.SECONDS));
        assertEquals(1, limiter.availablePermits());
        assertEquals(0, limiter.holders());
        assertThat(maxDepth.get(), lessThan(200));
    }

    public void testCancelledGrantDoesNotLeakPermit() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false));
        limiter.acquire();
        AtomicBoolean cancel = new AtomicBoolean();
        CountDownLatch failed = new CountDownLatch(1);
        limiter.acquireAsync(cancel::get, Runnable::run)
            .addListener(ActionListener.wrap(unused -> fail("grant should have been cancelled"), e -> failed.countDown()));
        assertBusy(() -> assertEquals(1, limiter.asyncWaiterCount()));
        cancel.set(true);
        limiter.release();
        assertTrue(failed.await(5, TimeUnit.SECONDS));
        assertEquals(1, limiter.availablePermits());
        assertEquals(0, limiter.asyncWaiterCount());
    }

    public void testSyncAcquireFromGrantContinuationFailsImmediately() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false));
        limiter.acquire();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Exception> failed = new AtomicReference<>();
        limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
            try {
                limiter.acquire();
            } catch (Exception e) {
                failed.set(e);
            } finally {
                limiter.release();
                done.countDown();
            }
        }, e -> { throw new AssertionError(e); }));
        limiter.release();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertThat(failed.get(), instanceOf(java.util.concurrent.TimeoutException.class));
        assertThat(failed.get().getMessage(), containsString("grant continuation"));
    }

    public void testDrainIsolatesCompletionsAndDoesNotThrow() {
        AtomicInteger ran = new AtomicInteger();
        InlineCompletionDrain.run(List.of(() -> { throw new IllegalStateException("first boom"); }, ran::incrementAndGet));
        assertEquals(1, ran.get());
    }

    public void testFailProgressWhenIoPoolBlockedInAcquire() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(2, false), 5_000L);
        limiter.acquire();
        limiter.acquire();
        ExecutorService pool = Executors.newFixedThreadPool(2, r -> new Thread(r, "io-pool"));
        try {
            AtomicBoolean cancel = new AtomicBoolean();
            CountDownLatch failed = new CountDownLatch(2);
            AtomicReference<Exception> error = new AtomicReference<>();
            for (int i = 0; i < 2; i++) {
                limiter.acquireAsync(cancel::get, pool).addListener(ActionListener.wrap(unused -> fail("should have been cancelled"), e -> {
                    error.compareAndSet(null, e);
                    failed.countDown();
                }));
            }
            assertBusy(() -> assertEquals(2, limiter.asyncWaiterCount()));

            CountDownLatch entered = new CountDownLatch(2);
            CountDownLatch syncDone = new CountDownLatch(2);
            for (int i = 0; i < 2; i++) {
                pool.execute(() -> {
                    entered.countDown();
                    try {
                        limiter.acquire();
                        limiter.release();
                    } catch (Exception e) {
                        error.compareAndSet(null, e);
                    } finally {
                        syncDone.countDown();
                    }
                });
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            cancel.set(true);
            limiter.wakeAsyncWaiters();
            assertTrue("cancel must finish without the pool", failed.await(1, TimeUnit.SECONDS));
            assertThat(error.get(), instanceOf(TaskCancelledException.class));
            limiter.release();
            limiter.release();
            assertTrue(syncDone.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertEquals(2, limiter.availablePermits());
    }

    public void testUnlimitedAcquireAsyncCompletes() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        ConcurrencyLimiter.UNLIMITED.acquireAsync(() -> false, Runnable::run)
            .addListener(ActionListener.wrap(unused -> done.countDown(), e -> done.countDown()));
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    public void testBargeCannotStealPermitReservedForAgedSyncWaiter() throws Exception {
        CountDownLatch waitStarted = new CountDownLatch(1);
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            trackerOnWait(waitStarted)
        );
        limiter.acquire();

        CountDownLatch syncGranted = new CountDownLatch(1);
        CountDownLatch releaseSync = new CountDownLatch(1);
        AtomicReference<Throwable> syncError = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                limiter.acquire();
                syncGranted.countDown();
                assertTrue(releaseSync.await(5, TimeUnit.SECONDS));
                limiter.release();
            } catch (Throwable t) {
                syncError.set(t);
            }
        }, "aged-sync-waiter");
        try {
            syncWaiter.start();
            assertTrue(waitStarted.await(5, TimeUnit.SECONDS));
            assertEquals(1, limiter.syncWaiterCount());
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, syncWaiter.getState()));

            limiter.ageSyncWaiters(20_000L);
            assertFalse("barge must decline while aged sync waiter is due", limiter.tryAcquire());

            // Release transfers the permit directly to the aged sync waiter without opening a barge window.
            limiter.release();
            assertFalse("barge must not steal handed-off permit", limiter.tryAcquire());
            assertTrue(syncGranted.await(5, TimeUnit.SECONDS));
            assertFalse("barge must still decline while sync holder is active", limiter.tryAcquire());

            releaseSync.countDown();
            syncWaiter.join(5_000);
            assertFalse(syncWaiter.isAlive());
            assertNull(syncError.get());
        } finally {
            releaseSync.countDown();
            syncWaiter.interrupt();
            syncWaiter.join(5_000);
        }
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    public void testSustainedAgedSyncQueueDoesNotStarveAsyncWaiter() throws Exception {
        AtomicInteger waitCount = new AtomicInteger();
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            trackerOnWait(waitCount)
        );
        limiter.acquire();
        List<String> order = new CopyOnWriteArrayList<>();
        Thread[] syncWaiters = parkSyncWaiters(limiter, waitCount, 3, "S", order);
        try {
            limiter.ageSyncWaiters(20_000L);
            CountDownLatch asyncDone = queueAsyncWaiters(limiter, 1, order);
            assertEquals(1, limiter.asyncWaiterCount());

            limiter.release();
            assertTrue("async ticket must progress despite sustained aged sync backlog", asyncDone.await(5, TimeUnit.SECONDS));
            joinAll(syncWaiters);
            assertEquals(List.of("S1", "A1", "S2", "S3"), order);
        } finally {
            cleanupWaiters(syncWaiters);
        }
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    public void testAgedSyncAndAsyncAlternateOneForOneAndUnagedYields() throws Exception {
        // 1. Unaged sync waiter yields to queued async tickets.
        AtomicInteger yieldWaitCount = new AtomicInteger();
        ConcurrencyLimiter yieldLimiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            trackerOnWait(yieldWaitCount)
        );
        yieldLimiter.acquire();
        List<String> yieldOrder = new CopyOnWriteArrayList<>();
        Thread[] unagedWaiters = parkSyncWaiters(yieldLimiter, yieldWaitCount, 1, "U", yieldOrder);
        try {
            CountDownLatch asyncDone = queueAsyncWaiters(yieldLimiter, 2, yieldOrder);
            assertEquals(2, yieldLimiter.asyncWaiterCount());

            yieldLimiter.release();
            assertTrue(asyncDone.await(5, TimeUnit.SECONDS));
            joinAll(unagedWaiters);
            assertEquals(List.of("A1", "A2", "U1"), yieldOrder);
        } finally {
            cleanupWaiters(unagedWaiters);
        }
        assertEquals(0, yieldLimiter.holders());
        assertEquals(1, yieldLimiter.availablePermits());

        // 2. Once aged past half-timeout, sync and async alternate strictly 1-for-1.
        AtomicInteger altWaitCount = new AtomicInteger();
        ConcurrencyLimiter altLimiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            trackerOnWait(altWaitCount)
        );
        altLimiter.acquire();
        List<String> altOrder = new CopyOnWriteArrayList<>();
        Thread[] syncWaiters = parkSyncWaiters(altLimiter, altWaitCount, 3, "S", altOrder);
        try {
            altLimiter.ageSyncWaiters(20_000L);
            CountDownLatch asyncDone = queueAsyncWaiters(altLimiter, 3, altOrder);
            assertEquals(3, altLimiter.asyncWaiterCount());

            altLimiter.release();
            assertTrue(asyncDone.await(5, TimeUnit.SECONDS));
            joinAll(syncWaiters);
            assertEquals(List.of("S1", "A1", "S2", "A2", "S3", "A3"), altOrder);
        } finally {
            cleanupWaiters(syncWaiters);
        }
        assertEquals(0, altLimiter.holders());
        assertEquals(1, altLimiter.availablePermits());
    }

    public void testTimeoutAfterGrantRefundsPermitToQueuedAsyncWaiter() throws Exception {
        assertGrantRefundsOnTermination(true);
    }

    public void testInterruptAfterGrantRefundsPermitToQueuedAsyncWaiter() throws Exception {
        assertGrantRefundsOnTermination(false);
    }

    public void testPreInterruptedUncontendedAcquireReachesNoDelegateAndConsumesNoPermit() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false), 30_000L);
        AtomicInteger delegateCalls = new AtomicInteger();
        AbstractTestStorageObject delegate = new AbstractTestStorageObject() {
            @Override
            public InputStream newStream() {
                delegateCalls.incrementAndGet();
                return InputStream.nullInputStream();
            }

            @Override
            public InputStream newStream(long position, long length) {
                delegateCalls.incrementAndGet();
                return InputStream.nullInputStream();
            }

            @Override
            public long length() {
                return 0;
            }

            @Override
            public Instant lastModified() {
                return Instant.EPOCH;
            }

            @Override
            public boolean exists() {
                return true;
            }

            @Override
            public StoragePath path() {
                return StoragePath.of("s3://bucket/key");
            }

            @Override
            public int readBytes(long position, ByteBuffer target) {
                delegateCalls.incrementAndGet();
                return 0;
            }
        };
        ConcurrencyLimitedStorageObject limited = new ConcurrencyLimitedStorageObject(delegate, limiter);
        Thread.currentThread().interrupt();
        try {
            EsRejectedExecutionException ex = expectThrows(
                EsRejectedExecutionException.class,
                () -> limited.readBytes(0, ByteBuffer.allocate(4))
            );
            assertThat(ex.getCause(), instanceOf(InterruptedException.class));
        } finally {
            Thread.interrupted();
        }
        assertEquals(0, delegateCalls.get());
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    public void testInitialDispatchDeliversCancelledTicketBeforeSyncParks() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        AdmissionTracker syncTracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                if ("sync-parks-after-cancel".equals(waiter)) {
                    syncWaitStarted.countDown();
                }
                return AdmissionTracker.NOOP_WAIT;
            }
        };
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            syncTracker
        );
        limiter.acquire();

        AtomicBoolean cancel = new AtomicBoolean();
        CountDownLatch cancelledDelivered = new CountDownLatch(1);
        AtomicReference<Exception> asyncError = new AtomicReference<>();
        limiter.acquireAsync(cancel::get, Runnable::run).addListener(ActionListener.wrap(unused -> fail("expected cancel"), e -> {
            asyncError.set(e);
            cancelledDelivered.countDown();
        }));
        assertEquals(1, limiter.asyncWaiterCount());

        cancel.set(true);
        AtomicReference<Throwable> syncError = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                limiter.acquire();
                limiter.release();
            } catch (Throwable t) {
                syncError.set(t);
            }
        }, "sync-parks-after-cancel");
        try {
            syncWaiter.start();
            assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));
            assertEquals(1, limiter.syncWaiterCount());
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, syncWaiter.getState()));

            // Original permit stays held and sync remains parked, yet cancelled ticket was delivered.
            assertTrue("cancelled ticket must be delivered before sync parks", cancelledDelivered.await(5, TimeUnit.SECONDS));
            assertThat(asyncError.get(), instanceOf(TaskCancelledException.class));
            assertEquals(0, limiter.asyncWaiterCount());
            assertEquals(1, limiter.holders());

            limiter.release();
            syncWaiter.join(5_000);
            assertFalse(syncWaiter.isAlive());
            assertNull(syncError.get());
        } finally {
            syncWaiter.interrupt();
            syncWaiter.join(5_000);
        }
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    public void testExpiredSyncHeadSkippedOnReleaseAndGrantsAsyncWaiter() throws Exception {
        CountDownLatch waitStarted = new CountDownLatch(1);
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            trackerOnWait(waitStarted)
        );
        limiter.acquire();

        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                limiter.acquire();
                fail("expected TimeoutException for expired sync waiter");
            } catch (Throwable t) {
                syncFailure.set(t);
            }
        }, "expired-sync-head");
        try {
            syncWaiter.start();
            assertTrue(waitStarted.await(5, TimeUnit.SECONDS));
            assertEquals(1, limiter.syncWaiterCount());
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, syncWaiter.getState()));

            CountDownLatch asyncGranted = new CountDownLatch(1);
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> asyncGranted.countDown(), e -> {
                throw new AssertionError(e);
            }));
            assertEquals(1, limiter.asyncWaiterCount());

            limiter.ageSyncWaiters(20_000L);
            limiter.expireSyncWaiters();

            AtomicBoolean syncGrantedDuringRelease = new AtomicBoolean();
            limiter.onSyncGrantForTest = () -> syncGrantedDuringRelease.set(true);

            limiter.release();
            assertFalse("expired sync head must not reserve permit", syncGrantedDuringRelease.get());
            assertTrue("release must skip expired sync head and grant async waiter", asyncGranted.await(5, TimeUnit.SECONDS));
            assertEquals(1, limiter.holders());
            assertEquals(0, limiter.availablePermits());

            syncWaiter.join(5_000);
            assertFalse(syncWaiter.isAlive());
            assertThat(syncFailure.get(), instanceOf(TimeoutException.class));

            limiter.release();
        } finally {
            limiter.onSyncGrantForTest = null;
            syncWaiter.interrupt();
            syncWaiter.join(5_000);
        }
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    public void testExceptionInCancelSupplierAndTrackerDuringRefundDoesNotWedgeLimiter() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        AtomicInteger trackerCalls = new AtomicInteger();
        AdmissionTracker tracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                int call = trackerCalls.incrementAndGet();
                if ("throwing-tracker-sync".equals(waiter)) {
                    throw new IllegalStateException("tracker boom #" + call);
                }
                if ("refund-sync-waiter".equals(waiter)) {
                    syncWaitStarted.countDown();
                }
                return AdmissionTracker.NOOP_WAIT;
            }
        };
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            tracker
        );
        limiter.acquire();

        // 1. Throwing cancel supplier during sync timeout-after-grant refund still unlocks and dispatches healthy ticket.
        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                limiter.acquire();
                fail("expected TimeoutException");
            } catch (Throwable t) {
                syncFailure.set(t);
            }
        }, "refund-sync-waiter");
        try {
            syncWaiter.start();
            assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));
            assertEquals(1, limiter.syncWaiterCount());
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, syncWaiter.getState()));
            limiter.ageSyncWaiters(20_000L);

            AtomicBoolean armPoison = new AtomicBoolean();
            CountDownLatch poisonFailed = new CountDownLatch(1);
            AtomicReference<Exception> poisonError = new AtomicReference<>();
            limiter.acquireAsync(() -> {
                if (armPoison.get()) {
                    throw new IllegalStateException("cancel supplier boom");
                }
                return false;
            }, Runnable::run).addListener(ActionListener.wrap(unused -> fail("poison ticket should fail"), e -> {
                poisonError.set(e);
                poisonFailed.countDown();
            }));

            CountDownLatch healthyGranted = new CountDownLatch(1);
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
                healthyGranted.countDown();
                limiter.release();
            }, e -> { throw new AssertionError(e); }));

            limiter.onSyncGrantForTest = () -> {
                limiter.onSyncGrantForTest = null;
                armPoison.set(true);
                limiter.expireSyncWaiters();
            };

            limiter.release();
            syncWaiter.join(5_000);
            assertFalse(syncWaiter.isAlive());
            assertThat(syncFailure.get(), instanceOf(TimeoutException.class));
            assertTrue(armPoison.get());
            assertTrue(poisonFailed.await(5, TimeUnit.SECONDS));
            assertThat(poisonError.get(), instanceOf(IllegalStateException.class));
            assertTrue("healthy async ticket must still receive refunded permit", healthyGranted.await(5, TimeUnit.SECONDS));
        } finally {
            limiter.onSyncGrantForTest = null;
            syncWaiter.interrupt();
            syncWaiter.join(5_000);
        }

        // 2. Throwing waitStarted leaves lock unlocked; subsequent release/acquire from another thread succeeds.
        limiter.acquire();
        AtomicReference<Throwable> trackerErr = new AtomicReference<>();
        Thread badTrackerThread = new Thread(() -> {
            try {
                limiter.acquire();
            } catch (Throwable t) {
                trackerErr.set(t);
            }
        }, "throwing-tracker-sync");
        badTrackerThread.start();
        badTrackerThread.join(5_000);
        assertFalse(badTrackerThread.isAlive());
        assertThat(trackerErr.get(), instanceOf(IllegalStateException.class));

        CountDownLatch usable = new CountDownLatch(1);
        Thread probe = new Thread(() -> {
            try {
                limiter.release();
                limiter.acquire();
                limiter.release();
                usable.countDown();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }, "post-exception-probe");
        try {
            probe.start();
            assertTrue("limiter lock must not stay wedged after cleanup exceptions", usable.await(5, TimeUnit.SECONDS));
            probe.join(5_000);
            assertFalse(probe.isAlive());
        } finally {
            probe.interrupt();
            probe.join(5_000);
        }
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    public void testRepeatedCancelBatchesDoNotBypassSyncDeadlineOrStarveHandoff() throws Exception {
        // 1. Pre-existing cancelled ticket triggers replenishment on initial drain while holder stays active:
        // the sync waiter is already queued, ages, and wins aged handoff ahead of a live async ticket.
        ConcurrencyLimiter handoffLimiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L
        );
        handoffLimiter.acquire();

        AtomicBoolean cancel1 = new AtomicBoolean();
        AtomicBoolean cancel2 = new AtomicBoolean();
        AtomicInteger syncCountDuringDrain = new AtomicInteger(-1);
        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch replenishmentRan = new CountDownLatch(1);

        handoffLimiter.acquireAsync(cancel1::get, Runnable::run).addListener(ActionListener.wrap(unused -> fail("expected cancel"), e -> {
            syncCountDuringDrain.set(handoffLimiter.syncWaiterCount());
            handoffLimiter.acquireAsync(cancel2::get, Runnable::run)
                .addListener(ActionListener.wrap(unused2 -> fail("expected cancel2"), e2 -> {}));
            cancel2.set(true);
            handoffLimiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused2 -> {
                order.add("async");
                handoffLimiter.release();
            }, err -> { throw new AssertionError(err); }));
            handoffLimiter.ageSyncWaiters(20_000L);
            replenishmentRan.countDown();
            handoffLimiter.release();
        }));
        cancel1.set(true);

        handoffLimiter.acquire();
        order.add("sync");
        handoffLimiter.release();
        assertTrue(replenishmentRan.await(5, TimeUnit.SECONDS));
        assertBusy(() -> assertEquals(2, order.size()));
        assertEquals("sync waiter must be registered before draining initial cancellations", 1, syncCountDuringDrain.get());
        assertEquals(List.of("sync", "async"), order);
        assertEquals(0, handoffLimiter.holders());
        assertEquals(1, handoffLimiter.availablePermits());

        // 2. Repeated cancellation replenishment past sync deadline must still time out rather than take a late free slot.
        ConcurrencyLimiter deadlineLimiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false), 50L);
        deadlineLimiter.acquire();

        AtomicBoolean dCancel1 = new AtomicBoolean();
        AtomicBoolean dCancel2 = new AtomicBoolean();
        deadlineLimiter.acquireAsync(dCancel1::get, Runnable::run).addListener(ActionListener.wrap(unused -> fail("expected cancel"), e -> {
            deadlineLimiter.acquireAsync(dCancel2::get, Runnable::run)
                .addListener(ActionListener.wrap(unused2 -> fail("expected cancel2"), e2 -> {}));
            dCancel2.set(true);
            try {
                Thread.sleep(70L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            deadlineLimiter.release();
        }));
        dCancel1.set(true);

        expectThrows(TimeoutException.class, deadlineLimiter::acquire);
        assertEquals(0, deadlineLimiter.holders());
        assertEquals(1, deadlineLimiter.availablePermits());
    }

    public void testAsyncTrackerFailureDoesNotStrandPermitOrListener() throws Exception {
        // 1. Throwing Wait.finished() on cancelled grant delivery refunds permit once and notifies both listeners.
        AtomicBoolean failFinish = new AtomicBoolean(true);
        AdmissionTracker failingFinishTracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                return new Wait() {
                    @Override
                    public void granted() {}

                    @Override
                    public void finished() {
                        if (failFinish.get()) {
                            throw new IllegalStateException("tracker finish boom");
                        }
                    }
                };
            }
        };
        ConcurrencyLimiter cancelLimiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            failingFinishTracker
        );
        cancelLimiter.acquire();

        AtomicBoolean cancel = new AtomicBoolean();
        CountDownLatch t1Failed = new CountDownLatch(1);
        AtomicReference<Exception> t1Error = new AtomicReference<>();
        cancelLimiter.acquireAsync(cancel::get, Runnable::run).addListener(ActionListener.wrap(unused -> fail("expected cancel"), e -> {
            t1Error.set(e);
            t1Failed.countDown();
        }));
        CountDownLatch t2Granted = new CountDownLatch(1);
        cancelLimiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
            t2Granted.countDown();
            cancelLimiter.release();
        }, e -> { throw new AssertionError(e); }));

        cancel.set(true);
        cancelLimiter.release();
        assertTrue("cancelled ticket must still fail listener", t1Failed.await(5, TimeUnit.SECONDS));
        assertThat(t1Error.get(), instanceOf(TaskCancelledException.class));
        assertTrue("next ticket must take refunded slot", t2Granted.await(5, TimeUnit.SECONDS));
        assertEquals(0, cancelLimiter.holders());
        assertEquals(1, cancelLimiter.availablePermits());

        // 2. Throwing Wait.finished() on ungranted failure path still delivers cancellation failure.
        cancelLimiter.acquire();
        AtomicBoolean wakeCancel = new AtomicBoolean();
        CountDownLatch wakeFailed = new CountDownLatch(1);
        cancelLimiter.acquireAsync(wakeCancel::get, Runnable::run)
            .addListener(ActionListener.wrap(unused -> fail("expected cancel"), e -> wakeFailed.countDown()));
        wakeCancel.set(true);
        cancelLimiter.wakeAsyncWaiters();
        assertTrue("ungranted cancelled ticket must still notify listener", wakeFailed.await(5, TimeUnit.SECONDS));
        cancelLimiter.release();

        // 3. Throwing Wait.granted() on grant delivery still delivers grant and lets next ticket acquire after release.
        AdmissionTracker failingGrantTracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                return new Wait() {
                    @Override
                    public void granted() {
                        throw new IllegalStateException("tracker grant boom");
                    }

                    @Override
                    public void finished() {}
                };
            }
        };
        ConcurrencyLimiter grantLimiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            failingGrantTracker
        );
        grantLimiter.acquire();

        CountDownLatch g1 = new CountDownLatch(1);
        grantLimiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
            g1.countDown();
            grantLimiter.release();
        }, e -> { throw new AssertionError(e); }));
        CountDownLatch g2 = new CountDownLatch(1);
        grantLimiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
            g2.countDown();
            grantLimiter.release();
        }, e -> { throw new AssertionError(e); }));

        grantLimiter.release();
        assertTrue("first ticket must receive grant despite tracker failure", g1.await(5, TimeUnit.SECONDS));
        assertTrue("second ticket must receive slot after first releases", g2.await(5, TimeUnit.SECONDS));
        assertEquals(0, grantLimiter.holders());
        assertEquals(1, grantLimiter.availablePermits());
    }

    public void testParkSyncWaitersCleanupJoinsStartedWorkersOnFailure() throws Exception {
        AtomicInteger waitCount = new AtomicInteger();
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            new AdmissionTracker() {
                @Override
                public Wait waitStarted(String gate, String waiter) {
                    if (waitCount.incrementAndGet() >= 2) {
                        throw new IllegalStateException("forced park failure");
                    }
                    return AdmissionTracker.NOOP_WAIT;
                }
            }
        );
        limiter.acquire();
        Thread[] started = new Thread[2];
        expectThrows(AssertionError.class, () -> parkSyncWaiters(limiter, waitCount, 2, "P", new CopyOnWriteArrayList<>(), started));
        assertNotNull("first worker should have started before second failed", started[0]);
        for (Thread t : started) {
            if (t != null) {
                assertFalse("started worker must be joined on setup failure", t.isAlive());
            }
        }
        limiter.release();
    }

    private static Thread[] parkSyncWaiters(
        ConcurrencyLimiter limiter,
        AtomicInteger waitCount,
        int count,
        String prefix,
        List<String> order
    ) throws Exception {
        return parkSyncWaiters(limiter, waitCount, count, prefix, order, new Thread[count]);
    }

    private static Thread[] parkSyncWaiters(
        ConcurrencyLimiter limiter,
        AtomicInteger waitCount,
        int count,
        String prefix,
        List<String> order,
        Thread[] threads
    ) throws Exception {
        boolean handoff = false;
        try {
            for (int i = 0; i < count; i++) {
                String label = prefix + (i + 1);
                int expected = waitCount.get() + 1;
                Thread t = new Thread(() -> {
                    try {
                        limiter.acquire();
                        order.add(label);
                        limiter.release();
                    } catch (Throwable ex) {
                        order.add(label + ":" + ex.getClass().getSimpleName());
                    }
                }, "sync-waiter-" + label);
                threads[i] = t;
                t.start();
                assertBusy(() -> assertEquals(expected, waitCount.get()));
                assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, t.getState()));
            }
            handoff = true;
            return threads;
        } finally {
            if (handoff == false) {
                cleanupWaiters(threads);
            }
        }
    }

    private static CountDownLatch queueAsyncWaiters(ConcurrencyLimiter limiter, int count, List<String> order) {
        CountDownLatch done = new CountDownLatch(count);
        for (int i = 1; i <= count; i++) {
            String label = "A" + i;
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
                order.add(label);
                done.countDown();
                limiter.release();
            }, e -> done.countDown()));
        }
        return done;
    }

    private static void joinAll(Thread[] threads) throws InterruptedException {
        for (Thread t : threads) {
            t.join(5_000);
            assertFalse(t.isAlive());
        }
    }

    private static void cleanupWaiters(Thread[] threads) throws InterruptedException {
        for (Thread t : threads) {
            if (t != null && t.isAlive()) {
                t.interrupt();
                t.join(5_000);
            }
        }
    }

    private static void assertGrantRefundsOnTermination(boolean timeout) throws Exception {
        CountDownLatch waitStarted = new CountDownLatch(1);
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            trackerOnWait(waitStarted)
        );
        limiter.acquire();

        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                limiter.acquire();
                fail("expected termination failure");
            } catch (Throwable t) {
                syncFailure.set(t);
            }
        }, timeout ? "timeout-after-grant" : "interrupt-after-grant");
        try {
            syncWaiter.start();
            assertTrue(waitStarted.await(5, TimeUnit.SECONDS));
            assertEquals(1, limiter.syncWaiterCount());
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, syncWaiter.getState()));
            limiter.ageSyncWaiters(20_000L);

            CountDownLatch asyncGranted = new CountDownLatch(1);
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
                asyncGranted.countDown();
                limiter.release();
            }, e -> { throw new AssertionError(e); }));
            assertEquals(1, limiter.asyncWaiterCount());

            Consumer<Thread> trigger = timeout ? t -> limiter.expireSyncWaiters() : Thread::interrupt;
            limiter.onSyncGrantForTest = () -> {
                limiter.onSyncGrantForTest = null;
                trigger.accept(syncWaiter);
            };

            limiter.release();
            syncWaiter.join(5_000);
            assertFalse(syncWaiter.isAlive());
            assertThat(syncFailure.get(), instanceOf(timeout ? TimeoutException.class : InterruptedException.class));
            assertTrue("refunded permit must be dispatched to queued async waiter", asyncGranted.await(5, TimeUnit.SECONDS));
        } finally {
            limiter.onSyncGrantForTest = null;
            syncWaiter.interrupt();
            syncWaiter.join(5_000);
        }
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    private static AdmissionTracker trackerOnWait(CountDownLatch waitStarted) {
        return new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                waitStarted.countDown();
                return AdmissionTracker.NOOP_WAIT;
            }
        };
    }

    private static AdmissionTracker trackerOnWait(AtomicInteger waitCount) {
        return new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                waitCount.incrementAndGet();
                return AdmissionTracker.NOOP_WAIT;
            }
        };
    }
}
