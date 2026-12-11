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
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionTracker;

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
        Thread[] syncWaiters = new Thread[3];
        try {
            for (int i = 0; i < 3; i++) {
                String label = "S" + (i + 1);
                int expectedSync = i + 1;
                int expectedWaits = i + 1;
                Thread t = new Thread(() -> {
                    try {
                        limiter.acquire();
                        order.add(label);
                        limiter.release();
                    } catch (Throwable ex) {
                        order.add(label + ":" + ex.getClass().getSimpleName());
                    }
                }, "sustained-sync-" + label);
                syncWaiters[i] = t;
                t.start();
                assertBusy(() -> assertEquals(expectedWaits, waitCount.get()));
                assertEquals(expectedSync, limiter.syncWaiterCount());
                assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, t.getState()));
            }
            limiter.ageSyncWaiters(20_000L);

            CountDownLatch asyncGranted = new CountDownLatch(1);
            limiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
                order.add("A1");
                asyncGranted.countDown();
                limiter.release();
            }, e -> order.add("A1:" + e.getClass().getSimpleName())));
            assertEquals(1, limiter.asyncWaiterCount());

            limiter.release();
            assertTrue("async ticket must progress despite sustained aged sync backlog", asyncGranted.await(5, TimeUnit.SECONDS));
            for (Thread t : syncWaiters) {
                t.join(5_000);
                assertFalse(t.isAlive());
            }
            assertEquals(List.of("S1", "A1", "S2", "S3"), order);
        } finally {
            for (Thread t : syncWaiters) {
                if (t != null && t.isAlive()) {
                    t.interrupt();
                    t.join(5_000);
                }
            }
        }
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    public void testAgedSyncAndAsyncAlternateOneForOneAndUnagedYields() throws Exception {
        // 1. Unaged sync waiter yields to queued async tickets.
        ConcurrencyLimiter yieldLimiter = new ConcurrencyLimiter("s3", new ExternalSourceSettings.BlobStoreConcurrency(1, false), 30_000L);
        yieldLimiter.acquire();
        List<String> yieldOrder = new CopyOnWriteArrayList<>();
        Thread unagedSync = new Thread(() -> {
            try {
                yieldLimiter.acquire();
                yieldOrder.add("U1");
                yieldLimiter.release();
            } catch (Throwable t) {
                yieldOrder.add("U1:" + t.getClass().getSimpleName());
            }
        }, "unaged-sync");
        try {
            unagedSync.start();
            assertBusy(() -> assertEquals(1, yieldLimiter.syncWaiterCount()));
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, unagedSync.getState()));

            CountDownLatch asyncDone = new CountDownLatch(2);
            for (int i = 1; i <= 2; i++) {
                String label = "A" + i;
                yieldLimiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
                    yieldOrder.add(label);
                    asyncDone.countDown();
                    yieldLimiter.release();
                }, e -> asyncDone.countDown()));
            }
            assertEquals(2, yieldLimiter.asyncWaiterCount());

            yieldLimiter.release();
            assertTrue(asyncDone.await(5, TimeUnit.SECONDS));
            unagedSync.join(5_000);
            assertFalse(unagedSync.isAlive());
            assertEquals(List.of("A1", "A2", "U1"), yieldOrder);
        } finally {
            unagedSync.interrupt();
            unagedSync.join(5_000);
        }
        assertEquals(0, yieldLimiter.holders());
        assertEquals(1, yieldLimiter.availablePermits());

        // 2. Once aged past half-timeout, sync and async alternate strictly 1-for-1.
        AtomicInteger waitCount = new AtomicInteger();
        ConcurrencyLimiter altLimiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(1, false),
            30_000L,
            trackerOnWait(waitCount)
        );
        altLimiter.acquire();
        List<String> altOrder = new CopyOnWriteArrayList<>();
        Thread[] syncWaiters = new Thread[3];
        try {
            for (int i = 0; i < 3; i++) {
                String label = "S" + (i + 1);
                int expected = i + 1;
                Thread t = new Thread(() -> {
                    try {
                        altLimiter.acquire();
                        altOrder.add(label);
                        altLimiter.release();
                    } catch (Throwable ex) {
                        altOrder.add(label + ":" + ex.getClass().getSimpleName());
                    }
                }, "alt-sync-" + label);
                syncWaiters[i] = t;
                t.start();
                assertBusy(() -> assertEquals(expected, waitCount.get()));
                assertEquals(expected, altLimiter.syncWaiterCount());
                assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, t.getState()));
            }
            altLimiter.ageSyncWaiters(20_000L);

            CountDownLatch asyncDone = new CountDownLatch(3);
            for (int i = 1; i <= 3; i++) {
                String label = "A" + i;
                altLimiter.acquireAsync(() -> false, Runnable::run).addListener(ActionListener.wrap(unused -> {
                    altOrder.add(label);
                    asyncDone.countDown();
                    altLimiter.release();
                }, e -> asyncDone.countDown()));
            }
            assertEquals(3, altLimiter.asyncWaiterCount());

            altLimiter.release();
            assertTrue(asyncDone.await(5, TimeUnit.SECONDS));
            for (Thread t : syncWaiters) {
                t.join(5_000);
                assertFalse(t.isAlive());
            }
            assertEquals(List.of("S1", "A1", "S2", "A2", "S3", "A3"), altOrder);
        } finally {
            for (Thread t : syncWaiters) {
                if (t != null && t.isAlive()) {
                    t.interrupt();
                    t.join(5_000);
                }
            }
        }
        assertEquals(0, altLimiter.holders());
        assertEquals(1, altLimiter.availablePermits());
    }

    public void testTimeoutAfterGrantRefundsPermitToQueuedAsyncWaiter() throws Exception {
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
                fail("expected TimeoutException after deadline expired");
            } catch (Throwable t) {
                syncFailure.set(t);
            }
        }, "timeout-after-grant");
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

            // Expire the sync waiter inside dispatch right after it is marked granted.
            limiter.onSyncGrantForTest = () -> {
                limiter.onSyncGrantForTest = null;
                limiter.expireSyncWaiters();
            };

            limiter.release();
            syncWaiter.join(5_000);
            assertFalse(syncWaiter.isAlive());
            assertThat(syncFailure.get(), instanceOf(TimeoutException.class));
            assertTrue("refunded permit must be dispatched to queued async waiter", asyncGranted.await(5, TimeUnit.SECONDS));
        } finally {
            limiter.onSyncGrantForTest = null;
            syncWaiter.interrupt();
            syncWaiter.join(5_000);
        }
        assertEquals(0, limiter.holders());
        assertEquals(1, limiter.availablePermits());
    }

    public void testInterruptAfterGrantRefundsPermitToQueuedAsyncWaiter() throws Exception {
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
                fail("expected InterruptedException after interrupt-on-grant");
            } catch (Throwable t) {
                syncFailure.set(t);
            }
        }, "interrupt-after-grant");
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

            limiter.onSyncGrantForTest = () -> {
                limiter.onSyncGrantForTest = null;
                syncWaiter.interrupt();
            };

            limiter.release();
            syncWaiter.join(5_000);
            assertFalse(syncWaiter.isAlive());
            assertThat(syncFailure.get(), instanceOf(InterruptedException.class));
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
