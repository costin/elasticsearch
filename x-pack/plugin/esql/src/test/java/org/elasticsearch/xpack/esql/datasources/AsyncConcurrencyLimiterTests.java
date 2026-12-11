/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.datasources;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.common.util.concurrent.EsRejectedExecutionException;
import org.elasticsearch.core.Releasable;
import org.elasticsearch.tasks.TaskCancelledException;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xpack.esql.datasources.spi.AbstractTestStorageObject;
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionTracker;
import org.elasticsearch.xpack.esql.datasources.spi.DirectBufferFactory;
import org.elasticsearch.xpack.esql.datasources.spi.DirectReadBuffer;
import org.elasticsearch.xpack.esql.datasources.spi.StorageObject;
import org.elasticsearch.xpack.esql.datasources.spi.StoragePath;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
        assertEquals(1, limiter.asyncInFlight());
        limiter.releaseAsync();
        assertEquals(2, limiter.availablePermits());
        assertEquals(0, limiter.asyncInFlight());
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
        limiter.releaseAsync();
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
                limiter.releaseAsync();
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
        limiter.releaseAsync();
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
                    limiter.releaseAsync();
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
        limiter.releaseAsync();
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
                limiter.releaseAsync();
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
                limiter.releaseAsync();
                done.countDown();
            }
        }, e -> { throw new AssertionError(e); }));
        limiter.release();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertThat(failed.get(), instanceOf(TimeoutException.class));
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

    public void testThrowingTrackerWaitStartedDoesNotWedgeLimiter() throws Exception {
        AtomicInteger trackerCalls = new AtomicInteger();
        AdmissionTracker tracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                int call = trackerCalls.incrementAndGet();
                if ("throwing-tracker-sync".equals(waiter)) {
                    throw new IllegalStateException("tracker boom #" + call);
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
            cancelLimiter.releaseAsync();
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
            grantLimiter.releaseAsync();
        }, e -> { throw new AssertionError(e); }));
        CountDownLatch g2 = new CountDownLatch(1);
        grantLimiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
            g2.countDown();
            grantLimiter.releaseAsync();
        }, e -> { throw new AssertionError(e); }));

        grantLimiter.release();
        assertTrue("first ticket must receive grant despite tracker failure", g1.await(5, TimeUnit.SECONDS));
        assertTrue("second ticket must receive slot after first releases", g2.await(5, TimeUnit.SECONDS));
        assertEquals(0, grantLimiter.holders());
        assertEquals(1, grantLimiter.availablePermits());
    }

    /**
     * Stage 6 V2 pure-async parity and dynamic cap flip: async alone can take all T slots, drops
     * to A = max(1, T/2) while a sync waiter is queued (yielding on releaseAsync), and recovers
     * back to T once sync drains.
     */
    public void testAsyncContendedCapAndLivenessUnderSyncWaiter() throws Exception {
        int totalPermits = 4;
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(totalPermits, false),
            10_000L,
            trackerOnWait(syncWaitStarted)
        );
        assertEquals(2, limiter.asyncContendedCap());

        // 1. Pure-async parity: all T=4 permits can be held concurrently when idle.
        CountDownLatch fourGranted = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> fourGranted.countDown(), e -> {
                throw new AssertionError(e);
            }));
        }
        assertTrue(fourGranted.await(5, TimeUnit.SECONDS));
        assertEquals(4, limiter.asyncInFlight());
        assertEquals(0, limiter.availablePermits());
        for (int i = 0; i < 4; i++) {
            limiter.releaseAsync();
        }
        assertEquals(0, limiter.asyncInFlight());
        assertEquals(4, limiter.availablePermits());

        // 2. Cap flip & liveness: 3 async active -> sync parks -> 4th async stops at A=2 ->
        // first releaseAsync grants sync even with async waiting -> once sync leaves, 4th async
        // unblocks and drains.
        CountDownLatch threeGranted = new CountDownLatch(3);
        for (int i = 0; i < 3; i++) {
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> threeGranted.countDown(), e -> {
                throw new AssertionError(e);
            }));
        }
        assertTrue(threeGranted.await(5, TimeUnit.SECONDS));
        assertEquals(3, limiter.asyncInFlight());
        assertEquals(1, limiter.availablePermits());

        // Sync parks on the 4th permit? First take the 4th permit synchronously, then park a 2nd sync waiter.
        limiter.acquire();
        assertEquals(0, limiter.availablePermits());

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
        }, "v2-parked-sync");

        try {
            syncWaiter.start();
            assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, syncWaiter.getState()));

            // 4th async queues while sync is parked (asyncInFlight == 3 >= A == 2).
            CountDownLatch blockedAsyncGranted = new CountDownLatch(1);
            limiter.acquireAsync(() -> false, Runnable::run)
                .addListener(ActionListener.wrap(unused -> blockedAsyncGranted.countDown(), e -> {
                    throw new AssertionError(e);
                }));
            assertEquals(1, limiter.asyncWaiterCount());

            // 1st releaseAsync yields directly to the parked sync waiter instead of granting the queued async waiter.
            limiter.releaseAsync();
            assertTrue("first releaseAsync must wake parked sync waiter", syncGranted.await(1, TimeUnit.SECONDS));
            assertEquals(1, limiter.asyncWaiterCount());
            assertEquals(2, limiter.asyncInFlight());
            assertEquals(1, blockedAsyncGranted.getCount());

            // Now no sync waiter is queued (hasQueuedThreads == false), so the next releaseAsync
            // transfers the slot to the waiting async ticket (asyncInFlight 2 -> 1 -> 2), keeping
            // async <= T while sync holds 2 slots.
            limiter.releaseAsync();
            assertTrue("queued async waiter must grant once sync queue clears", blockedAsyncGranted.await(5, TimeUnit.SECONDS));
            assertEquals(0, limiter.asyncWaiterCount());
            assertEquals(2, limiter.asyncInFlight());

            releaseSync.countDown();
            syncWaiter.join(5_000);
            assertFalse(syncWaiter.isAlive());
            assertNull(syncError.get());

            limiter.release(); // initial sync holder
            // Drain remaining async holders (1 still active from step 2 + blockedAsyncGranted).
            limiter.releaseAsync();
            limiter.releaseAsync();
        } finally {
            releaseSync.countDown();
            syncWaiter.interrupt();
            syncWaiter.join(5_000);
        }
        assertEquals(0, limiter.asyncInFlight());
        assertEquals(0, limiter.holders());
        assertEquals(totalPermits, limiter.availablePermits());
    }

    /**
     * Stage 6 V2 12-slot test: full T=12 async GETs when idle, queued async while sync is parked,
     * and immediate sync wake on the first async release without waiting half the timeout.
     */
    public void testTwelveSlotAsyncSaturatesAndBoundedSyncWaitWakesOnFirstAsyncRelease() throws Exception {
        int totalPermits = 12;
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(totalPermits, false),
            10_000L,
            trackerOnWait(syncWaitStarted)
        );
        assertEquals(6, limiter.asyncContendedCap());

        CountDownLatch twelveGranted = new CountDownLatch(12);
        for (int i = 0; i < 12; i++) {
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> twelveGranted.countDown(), e -> {
                throw new AssertionError(e);
            }));
        }
        assertTrue(twelveGranted.await(5, TimeUnit.SECONDS));
        assertEquals(12, limiter.asyncInFlight());
        assertEquals(0, limiter.availablePermits());

        CountDownLatch thirteenthGranted = new CountDownLatch(1);
        limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> thirteenthGranted.countDown(), e -> {
            throw new AssertionError(e);
        }));
        assertEquals(1, limiter.asyncWaiterCount());

        CountDownLatch syncGranted = new CountDownLatch(1);
        AtomicReference<Throwable> syncError = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                limiter.acquire();
                syncGranted.countDown();
                limiter.release();
            } catch (Throwable t) {
                syncError.set(t);
            }
        }, "v2-12slot-sync");

        try {
            syncWaiter.start();
            assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, syncWaiter.getState()));

            // First async release immediately wakes parked sync (<1s on a 10s timeout).
            limiter.releaseAsync();
            assertTrue("sync waiter must wake on first async release", syncGranted.await(1, TimeUnit.SECONDS));
            syncWaiter.join(5_000);
            assertFalse(syncWaiter.isAlive());
            assertNull(syncError.get());

            // Drain remaining 11 async holders; 13th ticket gets granted as soon as asyncInFlight drops below 12.
            for (int i = 0; i < 11; i++) {
                limiter.releaseAsync();
            }
            assertTrue(thirteenthGranted.await(5, TimeUnit.SECONDS));
            limiter.releaseAsync();
        } finally {
            syncWaiter.interrupt();
            syncWaiter.join(5_000);
        }
        assertEquals(0, limiter.asyncInFlight());
        assertEquals(0, limiter.holders());
        assertEquals(totalPermits, limiter.availablePermits());
    }

    /**
     * Stage 6 V2 barge vs parked sync: {@link ConcurrencyLimiter#tryAcquireAsync()} refuses when
     * a sync waiter is parked or when {@code asyncInFlight >= asyncCapLocked()}, and
     * {@link ConcurrencyLimitedStorageObject#startReadBytesAsync} with {@code barge=true}
     * acquires and releases via {@code asyncInFlight}/{@code releaseAsync()}.
     */
    public void testAsyncBargeDoesNotStealPermitFromParkedSyncAndReleasesViaAsync() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(4, false),
            10_000L,
            trackerOnWait(syncWaitStarted)
        );
        // Occupy all 4 permits via sync acquire, then park a sync waiter.
        for (int i = 0; i < 4; i++) {
            limiter.acquire();
        }
        CountDownLatch syncGranted = new CountDownLatch(1);
        AtomicReference<Throwable> syncError = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                limiter.acquire();
                syncGranted.countDown();
                limiter.release();
            } catch (Throwable t) {
                syncError.set(t);
            }
        }, "v2-barge-sync");

        try {
            syncWaiter.start();
            assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, syncWaiter.getState()));

            // Even with a permit returned directly to the semaphore? No, release() gives it to asyncWaiters
            // only if queued; here asyncWaiters is empty so semaphore gets it and wakes syncWaiter.
            // Before release, tryAcquireAsync refuses because semaphore is full and hasQueuedThreads() is true.
            assertFalse(limiter.tryAcquireAsync());

            // StorageObject barge also rejects with PermitMissException while sync is parked and leaves asyncInFlight=0.
            StorageObject noopDelegate = new AbstractTestStorageObject() {
                @Override
                public InputStream newStream() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public InputStream newStream(long position, long length) {
                    throw new UnsupportedOperationException();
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
                    return StoragePath.of("s3://bucket/barge");
                }

                @Override
                public Releasable startReadBytesAsync(
                    long position,
                    long length,
                    DirectBufferFactory factory,
                    Executor executor,
                    ActionListener<DirectReadBuffer> listener
                ) {
                    assertEquals("async barge must increment asyncInFlight", 1, limiter.asyncInFlight());
                    listener.onResponse(new DirectReadBuffer(ByteBuffer.allocate(4), () -> {}));
                    return () -> {};
                }
            };
            ConcurrencyLimitedStorageObject limited = new ConcurrencyLimitedStorageObject(noopDelegate, limiter);
            AtomicReference<Exception> bargeMiss = new AtomicReference<>();
            limited.startReadBytesAsync(
                0,
                4,
                len -> new DirectReadBuffer(ByteBuffer.allocate(len), () -> {}),
                Runnable::run,
                ActionListener.wrap(buf -> fail("expected PermitMissException"), bargeMiss::set),
                true
            );
            assertThat(bargeMiss.get(), instanceOf(ConcurrencyLimiter.PermitMissException.class));
            assertEquals(0, limiter.asyncInFlight());

            for (int i = 0; i < 4; i++) {
                limiter.release();
            }
            assertTrue(syncGranted.await(5, TimeUnit.SECONDS));
            syncWaiter.join(5_000);
            assertNull(syncError.get());

            // Once idle, barge succeeds via tryAcquireAsync and returns via releaseAsync().
            CountDownLatch bargeOk = new CountDownLatch(1);
            limited.startReadBytesAsync(
                0,
                4,
                len -> new DirectReadBuffer(ByteBuffer.allocate(len), () -> {}),
                Runnable::run,
                ActionListener.wrap(buf -> {
                    buf.close();
                    bargeOk.countDown();
                }, e -> { throw new AssertionError(e); }),
                true
            );
            assertTrue(bargeOk.await(5, TimeUnit.SECONDS));
        } finally {
            syncWaiter.interrupt();
            syncWaiter.join(5_000);
        }
        assertEquals(0, limiter.asyncInFlight());
        assertEquals(0, limiter.holders());
        assertEquals(4, limiter.availablePermits());
    }

    /**
     * Stage 6 V2 pure-sync parity: 2 sync sources × 2 streams on T=4 are admitted immediately.
     */
    public void testPureSyncParityAdmitsFullCapacityPromptly() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(4, false), 10_000L);
        StorageObject raw = new ByteArrayStorageObject(StoragePath.of("s3://bucket/sync"), new byte[8], 0, 8);
        StorageObject s1 = new ConcurrencyLimitedStorageObject(raw, limiter);
        StorageObject s2 = new ConcurrencyLimitedStorageObject(raw, limiter);
        List<InputStream> streams = new ArrayList<>();
        try {
            streams.add(s1.newStream());
            streams.add(s1.newStream());
            streams.add(s2.newStream());
            streams.add(s2.newStream());
            assertEquals(0, limiter.availablePermits());
            assertEquals(4, limiter.holders());
            assertEquals(0, limiter.asyncInFlight());
        } finally {
            for (InputStream in : streams) {
                in.close();
            }
        }
        assertEquals(4, limiter.availablePermits());
        assertEquals(0, limiter.holders());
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
}
