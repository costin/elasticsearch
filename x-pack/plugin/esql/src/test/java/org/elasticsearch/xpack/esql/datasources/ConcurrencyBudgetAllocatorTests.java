/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.datasources;

import org.apache.logging.log4j.Level;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.support.PlainActionFuture;
import org.elasticsearch.common.util.concurrent.EsRejectedExecutionException;
import org.elasticsearch.core.Releasable;
import org.elasticsearch.tasks.TaskId;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.test.MockLog;
import org.elasticsearch.test.junit.annotations.TestLogging;
import org.elasticsearch.xpack.esql.datasources.spi.AbstractTestStorageObject;
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionTracker;
import org.elasticsearch.xpack.esql.datasources.spi.DirectBufferFactory;
import org.elasticsearch.xpack.esql.datasources.spi.DirectReadBuffer;
import org.elasticsearch.xpack.esql.datasources.spi.RowGroupIo;
import org.elasticsearch.xpack.esql.datasources.spi.StorageIoAffinity;
import org.elasticsearch.xpack.esql.datasources.spi.StorageObject;
import org.elasticsearch.xpack.esql.datasources.spi.StoragePath;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;

public class ConcurrencyBudgetAllocatorTests extends ESTestCase {

    public void testSingleQueryGetsFullBudget() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(50);
        QueryConcurrencyBudget budget = allocator.register();
        assertEquals(50, budget.maxPermits());
        assertEquals(1, allocator.activeQueryCount());
        budget.close();
    }

    public void testTwoQueriesGetHalf() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(50);
        QueryConcurrencyBudget b1 = allocator.register();
        QueryConcurrencyBudget b2 = allocator.register();

        assertEquals(2, allocator.activeQueryCount());
        assertEquals(25, b1.maxPermits());
        assertEquals(25, b2.maxPermits());

        b1.close();
        b2.close();
    }

    public void testFiveQueriesGetTenEach() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(50);
        QueryConcurrencyBudget[] budgets = new QueryConcurrencyBudget[5];
        for (int i = 0; i < 5; i++) {
            budgets[i] = allocator.register();
        }
        assertEquals(5, allocator.activeQueryCount());
        for (QueryConcurrencyBudget b : budgets) {
            assertEquals(10, b.maxPermits());
        }
        for (QueryConcurrencyBudget b : budgets) {
            b.close();
        }
    }

    public void testMinPermitsFloor() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(10);
        QueryConcurrencyBudget[] budgets = new QueryConcurrencyBudget[50];
        for (int i = 0; i < 50; i++) {
            budgets[i] = allocator.register();
        }
        assertEquals(50, allocator.activeQueryCount());
        for (QueryConcurrencyBudget b : budgets) {
            assertEquals(ConcurrencyBudgetAllocator.MIN_PERMITS_PER_QUERY, b.maxPermits());
        }
        for (QueryConcurrencyBudget b : budgets) {
            b.close();
        }
    }

    public void testRebalanceOnDeregister() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(50);
        QueryConcurrencyBudget b1 = allocator.register();
        QueryConcurrencyBudget b2 = allocator.register();
        assertEquals(25, b1.maxPermits());
        assertEquals(25, b2.maxPermits());

        b1.close();
        assertEquals(1, allocator.activeQueryCount());
        assertEquals(50, b2.maxPermits());

        b2.close();
    }

    public void testDisabledWithZeroBudget() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(0);
        QueryConcurrencyBudget budget = allocator.register();
        assertSame(QueryConcurrencyBudget.UNLIMITED, budget);
        assertFalse(budget.isEnabled());
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testRegisterDeregisterCycle() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(50);

        QueryConcurrencyBudget b1 = allocator.register();
        assertEquals(50, b1.maxPermits());
        assertEquals(1, allocator.activeQueryCount());

        QueryConcurrencyBudget b2 = allocator.register();
        assertEquals(25, b1.maxPermits());
        assertEquals(25, b2.maxPermits());

        QueryConcurrencyBudget b3 = allocator.register();
        assertEquals(16, b1.maxPermits());
        assertEquals(16, b2.maxPermits());
        assertEquals(16, b3.maxPermits());

        b2.close();
        assertEquals(25, b1.maxPermits());
        assertEquals(25, b3.maxPermits());

        b1.close();
        assertEquals(50, b3.maxPermits());

        b3.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testDoubleDeregister() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(50);
        QueryConcurrencyBudget budget = allocator.register();
        assertEquals(1, allocator.activeQueryCount());

        budget.close();
        assertEquals(0, allocator.activeQueryCount());

        // Double close should be safe
        budget.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testTotalBudget() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(42);
        assertEquals(42, allocator.totalBudget());
    }

    public void testSchemeScopedGateName() {
        ConcurrencyBudgetAllocator unnamed = new ConcurrencyBudgetAllocator(10);
        assertEquals("budget", unnamed.name());
        ConcurrencyBudgetAllocator s3 = new ConcurrencyBudgetAllocator(10, 50L, null, "s3");
        assertEquals("budget/s3", s3.name());
    }

    @TestLogging(
        value = "org.elasticsearch.xpack.esql.datasources.ConcurrencyBudgetAllocator:DEBUG",
        reason = "register/deregister DEBUG names the query id"
    )
    public void testRegisterLogsDistinctQueryIdsThenDeregisters() {
        TaskId first = new TaskId("coord", 11);
        TaskId second = new TaskId("coord", 22);
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(50);
        QueryConcurrencyBudget b1;
        QueryConcurrencyBudget b2;
        try (MockLog mockLog = MockLog.capture(ConcurrencyBudgetAllocator.class)) {
            mockLog.addExpectation(
                new MockLog.SeenEventExpectation(
                    "register first",
                    ConcurrencyBudgetAllocator.class.getCanonicalName(),
                    Level.DEBUG,
                    "*Registered query budget [coord:11]*"
                )
            );
            mockLog.addExpectation(
                new MockLog.SeenEventExpectation(
                    "register second",
                    ConcurrencyBudgetAllocator.class.getCanonicalName(),
                    Level.DEBUG,
                    "*Registered query budget [coord:22]*"
                )
            );
            b1 = allocator.register(first);
            b2 = allocator.register(second);
            mockLog.assertAllExpectationsMatched();
        }
        assertEquals(first, b1.queryId());
        assertEquals(second, b2.queryId());
        assertEquals(2, allocator.activeQueryCount());

        try (MockLog mockLog = MockLog.capture(ConcurrencyBudgetAllocator.class)) {
            mockLog.addExpectation(
                new MockLog.SeenEventExpectation(
                    "deregister first",
                    ConcurrencyBudgetAllocator.class.getCanonicalName(),
                    Level.DEBUG,
                    "*Deregistered query budget [coord:11]*"
                )
            );
            mockLog.addExpectation(
                new MockLog.SeenEventExpectation(
                    "deregister second",
                    ConcurrencyBudgetAllocator.class.getCanonicalName(),
                    Level.DEBUG,
                    "*Deregistered query budget [coord:22]*"
                )
            );
            b1.close();
            b2.close();
            mockLog.assertAllExpectationsMatched();
        }
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testBudgetWaiterLabelIncludesQueryId() throws Exception {
        List<String> waiters = new ArrayList<>();
        AdmissionTracker tracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                waiters.add(waiter);
                return NOOP_WAIT;
            }
        };
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 50L, tracker, "s3");
        QueryConcurrencyBudget budget = allocator.register(new TaskId("coord", 7));
        budget.acquire();
        budget.acquire();
        expectThrows(TimeoutException.class, budget::acquire);
        assertEquals(1, waiters.size());
        assertEquals("coord:7/" + Thread.currentThread().getName(), waiters.get(0));
        budget.release();
        budget.release();
        budget.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testBindStampsQueryIdOnLease() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(10);
        QueryConcurrencyBudget budget = allocator.register(new TaskId("coord", 9));
        RowGroupIo lease = new RowGroupIo();
        budget.bind(lease);
        assertEquals(new TaskId("coord", 9), lease.queryId());
        budget.bind(lease);
        assertEquals(new TaskId("coord", 9), lease.queryId());
        budget.close();
    }

    public void testWaiterLabelOmitsUnsetAndCapsLength() {
        assertEquals("lease#1", QueryConcurrencyBudget.waiterLabel(null, "lease#1"));
        assertEquals("lease#1", QueryConcurrencyBudget.waiterLabel(TaskId.EMPTY_TASK_ID, "lease#1"));
        String id = QueryConcurrencyBudget.waiterLabel(new TaskId("coord", 3), "lease#1");
        assertEquals("coord:3/lease#1", id);
        TaskId longId = new TaskId("n".repeat(60), 1L);
        String capped = QueryConcurrencyBudget.waiterLabel(longId, "lease#1");
        assertEquals(QueryConcurrencyBudget.QUERY_ID_LABEL_MAX + "/lease#1".length(), capped.length());
        assertTrue(capped.contains(":1/lease#1"));
        assertFalse(capped.contains(longId.toString()));
    }

    public void testMultiSourceQuerySharesSinglePerQueryBudget() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(20, 200L);
        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);

        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        QueryConcurrencyBudget b1c = allocator.register(q1);
        QueryConcurrencyBudget b1d = allocator.register(q1);
        QueryConcurrencyBudget b2 = allocator.register(q2);

        assertEquals(2, allocator.activeQueryCount());
        assertEquals(10, b1a.maxPermits());
        assertEquals(10, b1b.maxPermits());
        assertEquals(10, b1c.maxPermits());
        assertEquals(10, b1d.maxPermits());
        assertEquals(10, b2.maxPermits());

        for (int i = 0; i < 4; i++) {
            acquireAsyncNow(b1a);
        }
        for (int i = 0; i < 3; i++) {
            acquireAsyncNow(b1b);
        }
        for (int i = 0; i < 2; i++) {
            acquireAsyncNow(b1c);
        }
        acquireAsyncNow(b1d);
        assertEquals(10, b1d.inFlight());
        assertEquals(10, allocator.holders());

        PlainActionFuture<Void> q1Blocked = acquireAsyncFuture(b1d);
        assertFalse(q1Blocked.isDone());

        for (int i = 0; i < 10; i++) {
            acquireAsyncNow(b2);
        }
        assertEquals(20, allocator.holders());

        // Releasing from sibling b1a immediately grants b1d's waiter (work-conserving shared pool).
        b1a.releaseAsync();
        assertTrue(q1Blocked.isDone());
        q1Blocked.get();

        for (int i = 0; i < 3; i++) {
            b1a.releaseAsync();
        }
        for (int i = 0; i < 3; i++) {
            b1b.releaseAsync();
        }
        for (int i = 0; i < 2; i++) {
            b1c.releaseAsync();
        }
        b1d.releaseAsync();
        b1d.releaseAsync();
        for (int i = 0; i < 10; i++) {
            b2.releaseAsync();
        }
        b1a.close();
        b1b.close();
        b1c.close();
        b1d.close();
        b2.close();
        assertEquals(0, allocator.activeQueryCount());
        assertEquals(0, allocator.holders());
    }

    public void testClosingOneSourceDoesNotKillSiblingSourcesOrRebalanceOtherQueries() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(20, 60_000L);
        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);

        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        QueryConcurrencyBudget b2 = allocator.register(q2);
        assertEquals(2, allocator.activeQueryCount());
        assertEquals(10, b1a.maxPermits());
        assertEquals(10, b1b.maxPermits());
        assertEquals(10, b2.maxPermits());

        RowGroupIo leaseA = new RowGroupIo();
        RowGroupIo leaseB = new RowGroupIo();
        b1a.bind(leaseA);
        b1b.bind(leaseB);

        acquireAsyncNow(b1a);
        for (int i = 0; i < 9; i++) {
            acquireAsyncNow(b1b);
        }

        // Park async waiters in FIFO order on shared core: b1a first, then b1b.
        PlainActionFuture<Void> asyncA = acquireAsyncFuture(b1a);
        PlainActionFuture<Void> asyncB = acquireAsyncFuture(b1b);

        b1a.close();
        assertTrue(b1a.isClosed());
        assertFalse(b1b.isClosed());
        assertTrue(leaseA.isCancelled());
        assertFalse(leaseB.isCancelled());

        assertTrue(asyncA.isDone());
        ExecutionException asyncAEx = expectThrows(ExecutionException.class, asyncA::get);
        assertThat(asyncAEx.getCause(), instanceOf(TimeoutException.class));
        assertFalse(asyncB.isDone());

        assertEquals(2, allocator.activeQueryCount());
        assertEquals(10, b2.maxPermits());

        // Double-close on b1a is a no-op and does not drop refCount below 1.
        b1a.close();
        assertEquals(2, allocator.activeQueryCount());
        assertEquals(10, b2.maxPermits());

        b1b.releaseAsync();
        assertTrue(asyncB.isDone());
        asyncB.get(5, TimeUnit.SECONDS);

        b1a.releaseAsync();
        for (int i = 0; i < 9; i++) {
            b1b.releaseAsync();
        }
        b1b.close();
        assertEquals(1, allocator.activeQueryCount());
        assertEquals(20, b2.maxPermits());
        b2.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testReleaseAfterHandleCloseWakesSiblingWaiter() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 200L);
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);

        acquireAsyncNow(b1a);
        acquireAsyncNow(b1b);
        assertEquals(2, b1a.inFlight());

        PlainActionFuture<Void> waiter = acquireAsyncFuture(b1b);
        assertFalse(waiter.isDone());

        b1a.close();
        b1a.releaseAsync();

        assertTrue(waiter.isDone());
        waiter.get();

        b1b.releaseAsync();
        b1b.releaseAsync();
        b1b.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testReregisterSameQueryIdAfterLastCloseGetsFreshBudget() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(10, 200L);
        TaskId q1 = new TaskId("coord", 1);

        QueryConcurrencyBudget b1 = allocator.register(q1);
        b1.close();
        assertEquals(0, allocator.activeQueryCount());

        QueryConcurrencyBudget b2 = allocator.register(q1);
        assertFalse(b2.isClosed());
        assertEquals(1, allocator.activeQueryCount());
        b2.acquire();
        b2.release();
        acquireAsyncNow(b2);
        b2.releaseAsync();
        b2.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testUnsetQueryIdAndCrossSchemeAndZeroBudgetExclusions() throws Exception {
        // 1. null queryId uses distinct synthetic keys (no aliasing).
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(10, 200L);
        QueryConcurrencyBudget n1 = allocator.register(null);
        QueryConcurrencyBudget n2 = allocator.register(null);
        assertEquals(2, allocator.activeQueryCount());
        assertEquals(5, n1.maxPermits());
        assertEquals(5, n2.maxPermits());
        n1.close();
        assertEquals(1, allocator.activeQueryCount());
        assertEquals(10, n2.maxPermits());
        assertFalse(n2.isClosed());
        n2.acquire();
        n2.release();
        n2.close();
        assertEquals(0, allocator.activeQueryCount());

        // 2. TaskId.EMPTY_TASK_ID uses distinct synthetic keys (no aliasing).
        QueryConcurrencyBudget e1 = allocator.register(TaskId.EMPTY_TASK_ID);
        QueryConcurrencyBudget e2 = allocator.register(TaskId.EMPTY_TASK_ID);
        assertEquals(2, allocator.activeQueryCount());
        assertEquals(5, e1.maxPermits());
        assertEquals(5, e2.maxPermits());
        e1.close();
        assertEquals(1, allocator.activeQueryCount());
        assertEquals(10, e2.maxPermits());
        assertFalse(e2.isClosed());
        e2.acquire();
        e2.release();
        e2.close();
        assertEquals(0, allocator.activeQueryCount());

        // 3. Cross-scheme: same TaskId gets full independent budget on each scheme's allocator concurrently.
        TaskId sharedQueryId = new TaskId("coord", 1);
        ConcurrencyBudgetAllocator s3 = new ConcurrencyBudgetAllocator(4, 200L, AdmissionTracker.NOOP, "s3");
        ConcurrencyBudgetAllocator gs = new ConcurrencyBudgetAllocator(4, 200L, AdmissionTracker.NOOP, "gs");
        QueryConcurrencyBudget s3Budget = s3.register(sharedQueryId);
        QueryConcurrencyBudget gsBudget = gs.register(sharedQueryId);
        for (int i = 0; i < 4; i++) {
            acquireAsyncNow(s3Budget);
            acquireAsyncNow(gsBudget);
        }
        assertEquals(4, s3Budget.inFlight());
        assertEquals(4, gsBudget.inFlight());
        for (int i = 0; i < 4; i++) {
            s3Budget.releaseAsync();
            gsBudget.releaseAsync();
        }
        s3Budget.close();
        gsBudget.close();

        // 4. totalBudget == 0 with a set queryId returns UNLIMITED and does not track active queries.
        ConcurrencyBudgetAllocator disabled = new ConcurrencyBudgetAllocator(0, 200L);
        QueryConcurrencyBudget unlimited = disabled.register(sharedQueryId);
        assertSame(QueryConcurrencyBudget.UNLIMITED, unlimited);
        assertEquals(0, disabled.activeQueryCount());
        unlimited.close();
    }

    public void testDeferredGrantDeliveryReleasesAndFailsWhenScopeClosed() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(3, 200L);
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);

        acquireAsyncNow(b1a);
        acquireAsyncNow(b1b);
        acquireAsyncNow(b1b);

        // Pause delivery so b1a's async grant is queued in pendingCompletions before b1a closes.
        b1a.pauseGrantDelivery();
        PlainActionFuture<Void> aWaiter = acquireAsyncFuture(b1a);
        PlainActionFuture<Void> bWaiter = acquireAsyncFuture(b1b);
        assertFalse(aWaiter.isDone());
        assertFalse(bWaiter.isDone());

        // Releasing one permit from b1b grants b1a (FIFO), parked in pendingCompletions.
        b1b.releaseAsync();
        assertFalse(aWaiter.isDone());
        assertFalse(bWaiter.isDone());
        assertEquals(3, b1a.inFlight());

        // Close b1a before delivery resumes; deferred deliverGrant must detect closed scope,
        // release the permit back to b1b's waiter, and fail aWaiter with TimeoutException.
        b1a.close();
        b1a.resumeGrantDelivery();

        assertTrue(aWaiter.isDone());
        ExecutionException aEx = expectThrows(ExecutionException.class, aWaiter::get);
        assertThat(aEx.getCause(), instanceOf(TimeoutException.class));
        assertTrue(bWaiter.isDone());
        bWaiter.get();

        b1a.releaseAsync();
        b1b.releaseAsync();
        b1b.releaseAsync();
        b1b.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testRebalanceDeliversCompletionsOutsideLockNoStaleShare() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(24, 200L);
        QueryConcurrencyBudget a = allocator.register(new TaskId("coord", 1));
        QueryConcurrencyBudget b = allocator.register(new TaskId("coord", 2));
        QueryConcurrencyBudget c = allocator.register(new TaskId("coord", 3));
        QueryConcurrencyBudget d = allocator.register(new TaskId("coord", 4));
        assertEquals(6, a.maxPermits());
        assertEquals(6, b.maxPermits());

        for (int i = 0; i < 6; i++) {
            acquireAsyncNow(a);
            acquireAsyncNow(b);
        }
        AtomicBoolean closedC = new AtomicBoolean();
        PlainActionFuture<Void> aWaiter = new PlainActionFuture<>();
        PlainActionFuture<Void> bWaiter = new PlainActionFuture<>();
        a.acquireAsync(null, false, () -> false, Runnable::run).addListener(ActionListener.wrap(v -> {
            if (closedC.compareAndSet(false, true)) {
                c.close();
            }
            aWaiter.onResponse(v);
        }, aWaiter::onFailure));
        b.acquireAsync(null, false, () -> false, Runnable::run).addListener(ActionListener.wrap(v -> {
            if (closedC.compareAndSet(false, true)) {
                c.close();
            }
            bWaiter.onResponse(v);
        }, bWaiter::onFailure));

        try {
            d.close();
            aWaiter.get(5, TimeUnit.SECONDS);
            bWaiter.get(5, TimeUnit.SECONDS);
            assertEquals(2, allocator.activeQueryCount());
            assertEquals(12, a.maxPermits());
            assertEquals(12, b.maxPermits());
        } finally {
            for (int i = 0; i < 7; i++) {
                a.releaseAsync();
                b.releaseAsync();
            }
            c.close();
            a.close();
            b.close();
        }
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testRebalanceCallbackDoesNotBlockConcurrentRegister() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(4, 200L);
        QueryConcurrencyBudget q1 = allocator.register(new TaskId("coord", 1));
        QueryConcurrencyBudget q2 = allocator.register(new TaskId("coord", 2));
        acquireAsyncNow(q1);
        acquireAsyncNow(q1);

        CountDownLatch inCallback = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        PlainActionFuture<Void> waiter = new PlainActionFuture<>();
        q1.acquireAsync(null, false, () -> false, Runnable::run).addListener(ActionListener.wrap(v -> {
            inCallback.countDown();
            try {
                releaseCallback.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            waiter.onResponse(v);
        }, waiter::onFailure));

        Thread closeThread = new Thread(q2::close, "rebalance-close-thread");
        AtomicReference<QueryConcurrencyBudget> q3Ref = new AtomicReference<>();
        AtomicReference<Throwable> regError = new AtomicReference<>();
        Thread registerThread = new Thread(() -> {
            try {
                q3Ref.set(allocator.register(new TaskId("coord", 3)));
            } catch (Throwable t) {
                regError.set(t);
            }
        }, "concurrent-register-thread");

        closeThread.start();
        try {
            assertTrue(inCallback.await(5, TimeUnit.SECONDS));
            registerThread.start();
            registerThread.join(2_000);
            assertFalse("register(q3) must not block while inline rebalance callback runs", registerThread.isAlive());
            assertNull(regError.get());
            assertNotNull(q3Ref.get());
        } finally {
            releaseCallback.countDown();
            closeThread.join(5_000);
            registerThread.join(5_000);
        }

        waiter.get(5, TimeUnit.SECONDS);
        assertEquals(2, allocator.activeQueryCount());
        assertEquals(2, q1.maxPermits());
        assertEquals(2, q3Ref.get().maxPermits());

        for (int i = 0; i < 3; i++) {
            q1.releaseAsync();
        }
        q1.close();
        q3Ref.get().close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testCloseCannotRaceWithAsyncGrant() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 5_000L);
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        acquireAsyncNow(b1a);
        acquireAsyncNow(b1b);

        PlainActionFuture<Void> aQueued = acquireAsyncFuture(b1a);
        assertFalse(aQueued.isDone());

        CountDownLatch closeStarted = new CountDownLatch(1);
        Thread closeThread = new Thread(() -> {
            closeStarted.countDown();
            b1a.close();
        }, "close-race-close-thread");
        AtomicBoolean armCancel = new AtomicBoolean();
        AtomicBoolean triggered = new AtomicBoolean();
        AtomicBoolean observedClosedWhileLocked = new AtomicBoolean(true);

        PlainActionFuture<Void> asyncWaiter = new PlainActionFuture<>();
        b1b.acquireAsync(null, false, () -> {
            if (armCancel.get() && triggered.compareAndSet(false, true)) {
                closeThread.start();
                try {
                    assertTrue(closeStarted.await(5, TimeUnit.SECONDS));
                    assertBusy(() -> assertEquals(Thread.State.WAITING, closeThread.getState()));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                observedClosedWhileLocked.set(b1a.isClosed());
            }
            return false;
        }, Runnable::run).addListener(asyncWaiter);

        try {
            armCancel.set(true);
            b1b.releaseAsync();
            closeThread.join(5_000);
            assertFalse(closeThread.isAlive());
            assertFalse("scope.closed must not become visible before acquiring core.lock", observedClosedWhileLocked.get());
        } finally {
            closeThread.join(5_000);
            if (aQueued.isDone()) {
                try {
                    aQueued.get();
                    b1a.releaseAsync();
                } catch (ExecutionException ignored) {}
            }
            b1a.releaseAsync();
            if (asyncWaiter.isDone()) {
                try {
                    asyncWaiter.get();
                    b1b.releaseAsync();
                } catch (ExecutionException ignored) {}
            }
            b1a.close();
            b1b.close();
        }
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testTryPinOvershootRejectsLeaseRemovedByScopeClose() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(4, 200L);
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);

        RowGroupIo leaseA = new RowGroupIo();
        RowGroupIo leaseB = new RowGroupIo();
        b1a.bind(leaseA);
        b1b.bind(leaseB);

        AtomicBoolean pinnedInWake = new AtomicBoolean(true);
        leaseA.setWake("pin-check", () -> pinnedInWake.set(leaseA.tryPinOvershoot()));

        b1a.close();
        assertFalse("removed lease must not pin inside its cancel wake", pinnedInWake.get());
        assertFalse("removed lease must not pin after close", leaseA.tryPinOvershoot());
        assertFalse(leaseA.isPinned());
        assertTrue("sibling live lease must still be able to pin", leaseB.tryPinOvershoot());

        b1b.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testThrowingLeaseWakeCancelsRemainingLeasesAndDeregisters() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(20, 200L);
        QueryConcurrencyBudget b1 = allocator.register(new TaskId("coord", 1));
        QueryConcurrencyBudget b2 = allocator.register(new TaskId("coord", 2));
        assertEquals(10, b1.maxPermits());
        assertEquals(10, b2.maxPermits());

        RowGroupIo lease1 = new RowGroupIo();
        RowGroupIo lease2 = new RowGroupIo();
        RowGroupIo lease3 = new RowGroupIo();
        b1.bind(lease1);
        b1.bind(lease2);
        b1.bind(lease3);

        AtomicBoolean lease2Woken = new AtomicBoolean();
        lease1.setWake("boom", () -> { throw new RuntimeException("boom"); });
        lease2.setWake("ok", () -> lease2Woken.set(true));
        lease3.setWake("boom3", () -> { throw new RuntimeException("boom3"); });

        RuntimeException ex = expectThrows(RuntimeException.class, b1::close);
        assertEquals("boom", ex.getMessage());
        assertEquals(1, ex.getSuppressed().length);
        assertEquals("boom3", ex.getSuppressed()[0].getMessage());
        assertTrue(lease1.isCancelled());
        assertTrue(lease2.isCancelled());
        assertTrue(lease3.isCancelled());
        assertTrue(lease2Woken.get());
        assertEquals(1, allocator.activeQueryCount());
        assertEquals(20, b2.maxPermits());

        b2.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    // Stress guard (concurrent register/deregister convergence).
    public void testConcurrentRegisterAndDeregisterRebalanceConverges() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(24, 200L);
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        assertEquals(24, b1a.maxPermits());
        assertEquals(12, b1a.syncMaxPermits());
        assertEquals(12, b1b.syncMaxPermits());

        CyclicBarrier regBarrier = new CyclicBarrier(2);
        AtomicReference<QueryConcurrencyBudget> b2Ref = new AtomicReference<>();
        AtomicReference<QueryConcurrencyBudget> b3Ref = new AtomicReference<>();
        Thread t2 = new Thread(() -> {
            try {
                regBarrier.await(5, TimeUnit.SECONDS);
                b2Ref.set(allocator.register(new TaskId("coord", 2)));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        Thread t3 = new Thread(() -> {
            try {
                regBarrier.await(5, TimeUnit.SECONDS);
                b3Ref.set(allocator.register(new TaskId("coord", 3)));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        t2.start();
        t3.start();
        t2.join(5_000);
        t3.join(5_000);

        assertEquals(3, allocator.activeQueryCount());
        assertEquals(8, b1a.maxPermits());
        assertEquals(8, b2Ref.get().maxPermits());
        assertEquals(8, b3Ref.get().maxPermits());
        // 4 handles (b1a, b1b, b2, b3) -> syncMaxPermits = 24 / 4 = 6.
        assertEquals(6, b1a.syncMaxPermits());
        assertEquals(6, b1b.syncMaxPermits());
        assertEquals(6, b2Ref.get().syncMaxPermits());
        assertEquals(6, b3Ref.get().syncMaxPermits());

        CyclicBarrier swapBarrier = new CyclicBarrier(2);
        AtomicReference<QueryConcurrencyBudget> b4Ref = new AtomicReference<>();
        Thread t4 = new Thread(() -> {
            try {
                swapBarrier.await(5, TimeUnit.SECONDS);
                b4Ref.set(allocator.register(new TaskId("coord", 4)));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        Thread tClose = new Thread(() -> {
            try {
                swapBarrier.await(5, TimeUnit.SECONDS);
                b2Ref.get().close();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        t4.start();
        tClose.start();
        t4.join(5_000);
        tClose.join(5_000);

        assertEquals(3, allocator.activeQueryCount());
        assertEquals(8, b1a.maxPermits());
        assertEquals(8, b3Ref.get().maxPermits());
        assertEquals(8, b4Ref.get().maxPermits());
        assertEquals(6, b1a.syncMaxPermits());
        assertEquals(6, b1b.syncMaxPermits());
        assertEquals(6, b3Ref.get().syncMaxPermits());
        assertEquals(6, b4Ref.get().syncMaxPermits());

        b1a.close();
        assertEquals(3, allocator.activeQueryCount());
        assertEquals(8, b1b.syncMaxPermits());
        assertEquals(8, b3Ref.get().syncMaxPermits());
        assertEquals(8, b4Ref.get().syncMaxPermits());

        b1b.close();
        b3Ref.get().close();
        b4Ref.get().close();
        assertEquals(0, allocator.activeQueryCount());
    }

    /**
     * Tiebreaker test for Sol's P2 #2: with totalSlots=9, A/B on Q1 and C on Q2, holding 3 leased
     * GETs on A and 1 on B leaves 5 physical slots idle while B's 2nd sync positional GET attempts
     * to acquire through the real QueryBudgetedStorageObject -> ConcurrencyLimitedStorageObject
     * -> ConcurrencyLimiter chain.
     */
    public void testTiebreakerGetOnlySyncAcquireWithIdleNodeSlots() throws Exception {
        int totalSlots = 9;
        long timeoutMs = 150L;
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(totalSlots, false),
            timeoutMs
        );
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(totalSlots, timeoutMs);

        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);
        QueryConcurrencyBudget budgetA = allocator.register(q1);
        QueryConcurrencyBudget budgetB = allocator.register(q1);
        QueryConcurrencyBudget budgetC = allocator.register(q2);

        RowGroupIo leaseA = new RowGroupIo();
        RowGroupIo leaseB = new RowGroupIo();
        budgetA.bind(leaseA);
        budgetB.bind(leaseB);

        CountDownLatch heldStarted = new CountDownLatch(4);
        CountDownLatch releaseHeld = new CountDownLatch(1);
        GatedStorageObject gatedDelegate = new GatedStorageObject(true, heldStarted, releaseHeld);

        StorageObject objA = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(gatedDelegate, limiter), budgetA);
        StorageObject objB = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(gatedDelegate, limiter), budgetB);

        List<Thread> holders = new ArrayList<>(4);
        AtomicReference<Throwable> holderFailure = new AtomicReference<>();
        for (int i = 0; i < 4; i++) {
            final boolean isA = i < 3;
            Thread t = new Thread(() -> {
                RowGroupIo lease = isA ? leaseA : leaseB;
                StorageObject obj = isA ? objA : objB;
                try (StorageIoAffinity.Scope ignored = StorageIoAffinity.open(lease, true)) {
                    assertEquals(4, obj.readBytes(0, ByteBuffer.allocate(4)));
                } catch (Throwable err) {
                    holderFailure.compareAndSet(null, err);
                }
            }, "held-get-" + i);
            t.start();
            holders.add(t);
        }

        EsRejectedExecutionException rejected = null;
        int bytesRead = 0;
        int syncMaxPermits;
        int syncInFlight;
        int nodeInFlight;
        int idleNodeSlots;
        try {
            assertTrue("expected 4 held GETs inside delegate", heldStarted.await(5, TimeUnit.SECONDS));
            syncMaxPermits = budgetB.syncMaxPermits();
            syncInFlight = budgetB.syncInFlight();
            nodeInFlight = limiter.holders();
            idleNodeSlots = limiter.availablePermits();
            assertEquals(4, nodeInFlight);
            assertEquals(5, idleNodeSlots);

            gatedDelegate.gateReads.set(false);
            try (StorageIoAffinity.Scope ignored = StorageIoAffinity.open(leaseB, true)) {
                bytesRead = objB.readBytes(0, ByteBuffer.allocate(4));
            } catch (EsRejectedExecutionException e) {
                rejected = e;
            }
        } finally {
            releaseHeld.countDown();
            for (Thread t : holders) {
                t.join(5_000);
                assertFalse("holder thread still alive", t.isAlive());
            }
            budgetA.close();
            budgetB.close();
            budgetC.close();
        }
        assertNull("holder thread failed", holderFailure.get());
        assertNull(
            "GET-only sync acquire rejected while node had idle slots: totalSlots="
                + totalSlots
                + ", syncMaxPermits="
                + syncMaxPermits
                + ", syncInFlight="
                + syncInFlight
                + ", nodeInFlight="
                + nodeInFlight
                + ", idleNodeSlots="
                + idleNodeSlots
                + ", timeoutMs="
                + timeoutMs
                + ", error="
                + (rejected == null ? "none" : rejected.getMessage()),
            rejected
        );
        assertEquals(4, bytesRead);
    }

    /**
     * Stage 5 limiter-policy test for the 12-slot mixed-query scenario: P holds 5 async GETs
     * (admitted by Stage 5's 6-slot per-query async share vs main's 3-slot per-source cap)
     * while Q2's streams X, Y, Z hold 7 sync slots. A 6th async GET on P queues in
     * ConcurrencyLimiter alongside Z's 2nd stream. While Z is unaged, P's queued async ticket
     * gets released permits; once Z ages past half of acquireTimeoutMs, barging is blocked and
     * the next async completion grants Z directly even as P continuously refills asyncWaiters.
     */
    public void testAsyncShareDoesNotStarveSyncStreamOnLimiter() throws Exception {
        int totalSlots = 12;
        long timeoutMs = 30_000L;
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        AdmissionTracker syncWaitTracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                if ("sync-stream-z-opener".equals(waiter)) {
                    syncWaitStarted.countDown();
                }
                return AdmissionTracker.NOOP_WAIT;
            }
        };
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(totalSlots, false),
            timeoutMs,
            syncWaitTracker
        );
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(totalSlots, timeoutMs);

        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);
        QueryConcurrencyBudget budgetP = allocator.register(q1);
        QueryConcurrencyBudget budgetX = allocator.register(q2);
        QueryConcurrencyBudget budgetY = allocator.register(q2);
        QueryConcurrencyBudget budgetZ = allocator.register(q2);

        assertEquals(6, budgetP.maxPermits());
        assertEquals(3, budgetZ.syncMaxPermits());

        CountDownLatch initialAsyncStarted = new CountDownLatch(5);
        GatedStorageObject gatedP = new GatedStorageObject(true, initialAsyncStarted, new CountDownLatch(1));
        StorageObject raw = new ByteArrayStorageObject(
            StoragePath.of("s3://bucket/part.parquet"),
            gatedP.payload,
            0,
            gatedP.payload.length
        );

        StorageObject objP = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(gatedP, limiter), budgetP);
        StorageObject objX = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(raw, limiter), budgetX);
        StorageObject objY = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(raw, limiter), budgetY);
        StorageObject objZ = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(raw, limiter), budgetZ);

        List<InputStream> openStreams = new ArrayList<>();
        AtomicBoolean keepRefilling = new AtomicBoolean(true);
        AtomicInteger asyncFailures = new AtomicInteger();
        Runnable[] refill = new Runnable[1];
        refill[0] = () -> objP.startReadBytesAsync(
            0,
            4,
            len -> new DirectReadBuffer(ByteBuffer.allocate(len), () -> {}),
            Runnable::run,
            ActionListener.wrap(buf -> {
                buf.close();
                if (keepRefilling.get()) {
                    refill[0].run();
                }
            }, e -> asyncFailures.incrementAndGet())
        );

        Thread syncOpener = null;
        try {
            // 7 sync streams (3 on X, 3 on Y, 1 on Z) + 5 async GETs on P = 12 limiter slots.
            for (int i = 0; i < 3; i++) {
                openStreams.add(objX.newStream());
                openStreams.add(objY.newStream());
            }
            openStreams.add(objZ.newStream());
            for (int i = 0; i < 5; i++) {
                refill[0].run();
            }
            assertTrue(initialAsyncStarted.await(5, TimeUnit.SECONDS));
            assertEquals(0, limiter.availablePermits());

            // 6th async GET passes budgetP (5 < 6) and queues in limiter.asyncWaiters.
            refill[0].run();
            assertEquals(1, limiter.asyncWaiterCount());

            AtomicReference<InputStream> zStream = new AtomicReference<>();
            AtomicReference<Throwable> zError = new AtomicReference<>();
            syncOpener = new Thread(() -> {
                try {
                    zStream.set(objZ.newStream());
                } catch (Throwable t) {
                    zError.set(t);
                }
            }, "sync-stream-z-opener");
            syncOpener.start();
            assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));
            assertEquals(1, limiter.syncWaiterCount());
            Thread zThread = syncOpener;
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, zThread.getState()));

            // Unaged sync yields to P's queued async ticket; Z stays parked.
            gatedP.completeOneHeldAsync();
            assertEquals(1, limiter.syncWaiterCount());
            assertEquals(1, limiter.asyncWaiterCount());
            assertNull(zStream.get());

            // Once Z ages past half of acquireTimeoutMs, barging is blocked and the next
            // completion grants Z even while P continuously refills limiter.asyncWaiters.
            limiter.ageSyncWaiters(20_000L);
            assertFalse(limiter.tryAcquire());
            gatedP.completeOneHeldAsync();

            syncOpener.join(5_000);
            assertFalse("sync opener should finish once aged", syncOpener.isAlive());
            if (zStream.get() != null) {
                openStreams.add(zStream.get());
            }
            assertNull("sync stream on Z starved behind async waiters: " + zError.get(), zError.get());
            assertNotNull(zStream.get());
            assertEquals(0, asyncFailures.get());
        } finally {
            keepRefilling.set(false);
            gatedP.holdAsync.set(false);
            if (syncOpener != null) {
                syncOpener.interrupt();
                syncOpener.join(5_000);
            }
            for (InputStream stream : openStreams) {
                stream.close();
            }
            gatedP.completeAllHeldAsync();
            budgetP.close();
            budgetX.close();
            budgetY.close();
            budgetZ.close();
        }
        assertEquals(0, allocator.activeQueryCount());
        assertEquals(0, allocator.holders());
        assertEquals(0, limiter.holders());
        assertEquals(totalSlots, limiter.availablePermits());
    }

    /**
     * Upstream-main control on the same 12-slot physical fixture: when P starts only the 3 async
     * GETs main's 4-source split admits alongside 7 sync streams (3 X, 3 Y, 1 Z), 2 physical
     * node slots remain free and Z's 2nd stream opens immediately before any GET completes.
     */
    public void testTwelveSlotMixedControlThreeAsyncGetsLeaveSyncHeadroom() throws Exception {
        int totalSlots = 12;
        long timeoutMs = 30_000L;
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(totalSlots, false),
            timeoutMs
        );
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(totalSlots, timeoutMs);

        QueryConcurrencyBudget budgetP = allocator.register(new TaskId("coord", 1));
        TaskId q2 = new TaskId("coord", 2);
        QueryConcurrencyBudget budgetX = allocator.register(q2);
        QueryConcurrencyBudget budgetY = allocator.register(q2);
        QueryConcurrencyBudget budgetZ = allocator.register(q2);

        CountDownLatch threeStarted = new CountDownLatch(3);
        GatedStorageObject gatedP = new GatedStorageObject(true, threeStarted, new CountDownLatch(1));
        StorageObject raw = new ByteArrayStorageObject(
            StoragePath.of("s3://bucket/part.parquet"),
            gatedP.payload,
            0,
            gatedP.payload.length
        );
        StorageObject objP = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(gatedP, limiter), budgetP);
        StorageObject objX = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(raw, limiter), budgetX);
        StorageObject objY = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(raw, limiter), budgetY);
        StorageObject objZ = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(raw, limiter), budgetZ);

        List<InputStream> openStreams = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                openStreams.add(objX.newStream());
                openStreams.add(objY.newStream());
            }
            openStreams.add(objZ.newStream());
            for (int i = 0; i < 3; i++) {
                objP.startReadBytesAsync(
                    0,
                    4,
                    len -> new DirectReadBuffer(ByteBuffer.allocate(len), () -> {}),
                    Runnable::run,
                    ActionListener.wrap(DirectReadBuffer::close, e -> {
                        throw new AssertionError(e);
                    })
                );
            }
            assertTrue(threeStarted.await(5, TimeUnit.SECONDS));
            assertEquals(2, limiter.availablePermits());

            // Z's 2nd stream opens immediately without waiting for any held GET to complete.
            openStreams.add(objZ.newStream());
            assertEquals(1, limiter.availablePermits());
        } finally {
            for (InputStream stream : openStreams) {
                stream.close();
            }
            gatedP.completeAllHeldAsync();
            budgetP.close();
            budgetX.close();
            budgetY.close();
            budgetZ.close();
        }
        assertEquals(0, allocator.activeQueryCount());
        assertEquals(0, allocator.holders());
        assertEquals(0, limiter.holders());
        assertEquals(totalSlots, limiter.availablePermits());
    }

    public void testColdSiblingAsyncQueuesWithoutProgressGrant() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(4, 200L);
        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        QueryConcurrencyBudget b2 = allocator.register(q2);

        assertEquals(2, b1a.maxPermits());
        assertEquals(2, b2.maxPermits());

        // Saturate Q1's async share (2 permits) via b1a; cold sibling b1b must still queue (no progress grant).
        acquireAsyncNow(b1a);
        acquireAsyncNow(b1a);
        PlainActionFuture<Void> sibling1 = acquireAsyncFuture(b1b);
        PlainActionFuture<Void> sibling2 = acquireAsyncFuture(b1b);
        assertFalse("cold sibling must queue at exact async cap", sibling1.isDone());
        assertFalse(sibling2.isDone());

        // Q2 retains independent async capacity.
        acquireAsyncNow(b2);

        b1a.releaseAsync();
        assertTrue(sibling1.isDone());
        sibling1.get(5, TimeUnit.SECONDS);
        assertFalse("exactly one sibling ticket must be granted per release", sibling2.isDone());

        b1a.releaseAsync();
        assertTrue(sibling2.isDone());
        sibling2.get(5, TimeUnit.SECONDS);

        b1b.releaseAsync();
        b1b.releaseAsync();
        b2.releaseAsync();
        b1a.close();
        b1b.close();
        b2.close();
        assertEquals(0, allocator.activeQueryCount());
        assertEquals(0, allocator.holders());
    }

    public void testSyncStreamsUseIndependentPerSourceBudgetThroughStorageObject() throws Exception {
        int totalSlots = 12;
        long timeoutMs = 100L;
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(totalSlots, false),
            timeoutMs
        );
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(totalSlots, timeoutMs);
        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);
        QueryConcurrencyBudget budgetP = allocator.register(q1);
        QueryConcurrencyBudget budgetS = allocator.register(q1);
        QueryConcurrencyBudget budgetQ2 = allocator.register(q2);

        // 2 queries -> async maxPermits=6; 3 handles -> syncMaxPermits=4.
        assertEquals(6, budgetP.maxPermits());
        assertEquals(4, budgetS.syncMaxPermits());

        GatedStorageObject delegate = new GatedStorageObject(false, null, null);
        StorageObject objP = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(delegate, limiter), budgetP);
        StorageObject objS = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(delegate, limiter), budgetS);

        List<InputStream> streams = new ArrayList<>();
        try {
            // Saturate Q1's async Core (6 held async GETs) AND queue a 7th async ticket on Q1's Core.
            for (int i = 0; i < 6; i++) {
                objP.startReadBytesAsync(
                    0,
                    4,
                    len -> new DirectReadBuffer(ByteBuffer.allocate(len), () -> {}),
                    Runnable::run,
                    ActionListener.noop()
                );
            }
            PlainActionFuture<DirectReadBuffer> queuedAsync = new PlainActionFuture<>();
            objP.startReadBytesAsync(0, 4, len -> new DirectReadBuffer(ByteBuffer.allocate(len), () -> {}), Runnable::run, queuedAsync);
            assertEquals(6, budgetP.inFlight());
            assertEquals(1, budgetP.waiterCount());
            assertFalse(queuedAsync.isDone());

            // With Q1 async Core saturated and backlogged, sibling S opens 4 sync streams immediately.
            for (int i = 0; i < 4; i++) {
                streams.add(objS.newStream());
            }
            assertEquals(4, budgetS.syncInFlight());
            assertEquals(6, budgetP.inFlight());
            assertEquals(10, allocator.holders());
            assertEquals(10, limiter.holders());

            // 5th sync stream on S hits S's own syncCore cap.
            expectThrows(EsRejectedExecutionException.class, objS::newStream);

            // With S's syncCore full, completing 1 async GET on P hands off immediately to the 7th async ticket,
            // which enters the delegate (queue size returns to 6, budgetP waiterCount drops to 0).
            delegate.completeOneHeldAsync();
            assertEquals(0, budgetP.waiterCount());
            assertEquals(6, budgetP.inFlight());
            assertEquals(6, delegate.heldAsync.size());
            assertEquals(4, budgetS.syncInFlight());
            assertEquals(10, allocator.holders());

            // Drain held async GETs so the 7th async read completes with its buffer.
            delegate.completeAllHeldAsync();
            try (DirectReadBuffer buf = queuedAsync.get(5, TimeUnit.SECONDS)) {
                assertEquals(4, buf.buffer().remaining());
            }
        } finally {
            for (InputStream stream : streams) {
                stream.close();
            }
            delegate.completeAllHeldAsync();
            budgetP.close();
            budgetS.close();
            budgetQ2.close();
        }
        assertEquals(0, allocator.activeQueryCount());
        assertEquals(0, allocator.holders());
        assertEquals(0, limiter.holders());
    }

    public void testSiblingCloseRebalancesSyncPerSourceBudget() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(6, 60_000L, trackerOnWait(syncWaitStarted));
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);

        assertEquals(1, allocator.activeQueryCount());
        assertEquals(6, b1a.maxPermits());
        assertEquals(3, b1a.syncMaxPermits());
        assertEquals(3, b1b.syncMaxPermits());

        for (int i = 0; i < 3; i++) {
            b1a.acquire();
        }
        AtomicBoolean fourthAcquired = new AtomicBoolean();
        AtomicReference<Throwable> fourthFailure = new AtomicReference<>();
        Thread syncWaiter = parkSyncWaiter(b1a, null, false, syncWaitStarted, () -> fourthAcquired.set(true), fourthFailure);
        try {
            assertFalse(fourthAcquired.get());

            // Closing sibling b1b rebalances b1a.syncMaxPermits 3 -> 6 and wakes the parked 4th acquire immediately.
            b1b.close();
            syncWaiter.join(5_000);
            assertFalse("rebalanced sibling must wake parked 4th acquire promptly", syncWaiter.isAlive());
            assertNull(fourthFailure.get());
            assertTrue(fourthAcquired.get());
            assertEquals(6, b1a.syncMaxPermits());
            assertEquals(4, b1a.syncInFlight());
        } finally {
            if (syncWaiter.isAlive()) {
                syncWaiter.interrupt();
                syncWaiter.join(5_000);
            }
            int held = fourthAcquired.get() ? 4 : 3;
            for (int i = 0; i < held; i++) {
                b1a.release();
            }
            b1b.close();
            b1a.close();
        }
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testFinishWakesSyncCoreWaiterOnRegisteredHandle() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 60_000L, trackerOnWait(syncWaitStarted));
        QueryConcurrencyBudget b1 = allocator.register(new TaskId("coord", 1));
        RowGroupIo lease = new RowGroupIo();
        b1.bind(lease);

        b1.acquire(lease, true);
        b1.acquire(lease, true);

        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncWaiter = parkSyncWaiter(b1, lease, true, syncWaitStarted, () -> {}, syncFailure);
        try {
            lease.finish();
            assertTrue(lease.isFinished());
            syncWaiter.join(5_000);
            assertFalse("finish() must wake syncCore waiter promptly without waiting 60s", syncWaiter.isAlive());
            assertThat(syncFailure.get(), instanceOf(TimeoutException.class));
        } finally {
            if (syncWaiter.isAlive()) {
                syncWaiter.interrupt();
                syncWaiter.join(5_000);
            }
            b1.release(lease, true);
            b1.release(lease, true);
            b1.close();
        }
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testCloseWakesParkedSyncWaiterOnRegisteredHandle() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 60_000L, trackerOnWait(syncWaitStarted));
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);

        b1a.acquire();
        b1a.acquire();

        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncWaiter = parkSyncWaiter(b1a, null, false, syncWaitStarted, () -> {}, syncFailure);
        try {
            // Closing b1a leaves sibling b1b open (refCount 2 -> 1) so shared core is NOT closed,
            // yet b1a's syncCore must still close and wake b1a's parked sync waiter promptly.
            b1a.close();
            syncWaiter.join(5_000);
            assertFalse("close() must wake syncCore waiter promptly without waiting 60s", syncWaiter.isAlive());
            assertThat(syncFailure.get(), instanceOf(TimeoutException.class));
            assertFalse(b1b.isClosed());
        } finally {
            if (syncWaiter.isAlive()) {
                syncWaiter.interrupt();
                syncWaiter.join(5_000);
            }
            b1a.release();
            b1a.release();
            b1a.close();
            b1b.close();
        }
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testSyncGrantRejectsClosedHandleUnderSelectionRace() throws Exception {
        assertSyncGrantRejectsTerminalTransitionUnderSelectionRace(true);
    }

    public void testSyncGrantRejectsFinishedLeaseUnderSelectionRace() throws Exception {
        assertSyncGrantRejectsTerminalTransitionUnderSelectionRace(false);
    }

    private void assertSyncGrantRejectsTerminalTransitionUnderSelectionRace(boolean closeScope) throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 60_000L, trackerOnWait(syncWaitStarted));
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        RowGroupIo lease = new RowGroupIo();
        b1a.bind(lease);

        b1a.acquire(lease, true);
        b1a.acquire(lease, true);

        GatedStorageObject gatedDelegate = new GatedStorageObject(false, null, null);
        StorageObject budgetedObj = new QueryBudgetedStorageObject(gatedDelegate, b1a);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        AtomicInteger bytesRead = new AtomicInteger();
        Thread syncWaiter = new Thread(() -> {
            try (StorageIoAffinity.Scope ignored = StorageIoAffinity.open(lease, true)) {
                bytesRead.set(budgetedObj.readBytes(0, ByteBuffer.allocate(4)));
            } catch (Throwable t) {
                workerFailure.set(t);
            }
        }, "sync-grant-race-waiter");
        syncWaiter.start();

        Thread terminator = new Thread(() -> {
            if (closeScope) {
                b1a.close();
            } else {
                lease.finish();
            }
        }, "sync-grant-race-terminator");

        try {
            assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));
            b1a.syncInFlight();
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, syncWaiter.getState()));

            b1a.syncCore().beforeSyncGrantCommitForTest = () -> {
                b1a.syncCore().beforeSyncGrantCommitForTest = null;
                terminator.start();
                try {
                    // Wait for terminator to publish scope.closed / lease.finished under core.lock and
                    // block trying to acquire syncCore.lock (held by this releaser).
                    assertBusy(() -> assertEquals(Thread.State.WAITING, terminator.getState()));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };

            b1a.release(lease, true);
            terminator.join(5_000);
            assertFalse("terminator thread should finish", terminator.isAlive());
            syncWaiter.join(5_000);
            assertFalse("syncWaiter should exit promptly", syncWaiter.isAlive());

            assertEquals(0, bytesRead.get());
            assertEquals(0, gatedDelegate.readBytesCalls.get());
            assertThat(workerFailure.get(), instanceOf(EsRejectedExecutionException.class));
            assertThat(workerFailure.get().getMessage(), containsString("waiting for permit"));

            b1a.release(lease, true);
            assertEquals(0, b1a.syncInFlight());
            assertEquals(0, allocator.holders());
        } finally {
            b1a.syncCore().beforeSyncGrantCommitForTest = null;
            if (syncWaiter.isAlive()) {
                syncWaiter.interrupt();
                syncWaiter.join(5_000);
            }
            if (terminator.isAlive()) {
                terminator.interrupt();
                terminator.join(5_000);
            }
            while (b1a.syncInFlight() > 0) {
                b1a.release(lease, true);
            }
            b1a.close();
            b1b.close();
        }
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testFinishWakesSyncCoreWaiterBeforeSlowAsyncCallback() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 60_000L, trackerOnWait(syncWaitStarted));
        QueryConcurrencyBudget b1 = allocator.register(new TaskId("coord", 1));
        RowGroupIo lease = new RowGroupIo();
        b1.bind(lease);

        acquireAsyncNow(b1);
        acquireAsyncNow(b1);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        PlainActionFuture<Void> asyncWaiter = new PlainActionFuture<>();
        b1.acquireAsync(lease, false, () -> false, Runnable::run).addListener(ActionListener.wrap(v -> asyncWaiter.onResponse(v), e -> {
            callbackEntered.countDown();
            try {
                releaseCallback.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            asyncWaiter.onFailure(e);
        }));

        b1.acquire(lease, true);
        b1.acquire(lease, true);
        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncWaiter = parkSyncWaiter(b1, lease, true, syncWaitStarted, () -> {}, syncFailure);

        Thread finishThread = new Thread(lease::finish, "slow-async-finish");
        try {
            finishThread.start();
            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS));

            // Sync waiter must exit promptly while the external async callback is still blocked.
            syncWaiter.join(5_000);
            assertFalse("syncCore wake must not wait behind slow async callback", syncWaiter.isAlive());
            assertThat(syncFailure.get(), instanceOf(TimeoutException.class));
        } finally {
            releaseCallback.countDown();
            finishThread.join(5_000);
            if (syncWaiter.isAlive()) {
                syncWaiter.interrupt();
                syncWaiter.join(5_000);
            }
            b1.releaseAsync();
            b1.releaseAsync();
            b1.release(lease, true);
            b1.release(lease, true);
            b1.close();
        }
        assertThat(expectThrows(ExecutionException.class, asyncWaiter::get).getCause(), instanceOf(Exception.class));
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testSyncGrantRefundsWhenFinishedAfterCommitRace() throws Exception {
        AtomicInteger waitCount = new AtomicInteger();
        AdmissionTracker countingTracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                waitCount.incrementAndGet();
                return NOOP_WAIT;
            }
        };
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 60_000L, countingTracker);
        QueryConcurrencyBudget b1 = allocator.register(new TaskId("coord", 1));
        assertEquals(2, b1.syncMaxPermits());
        RowGroupIo lease0 = new RowGroupIo();
        RowGroupIo lease1 = new RowGroupIo();
        RowGroupIo lease2 = new RowGroupIo();
        b1.bind(lease0);
        b1.bind(lease1);
        b1.bind(lease2);

        b1.acquire(lease0, true);
        b1.acquire(lease0, true);
        GatedStorageObject gatedDelegate = new GatedStorageObject(false, null, null);
        QueryBudgetedStorageObject budgeted = new QueryBudgetedStorageObject(gatedDelegate, b1);

        AtomicReference<Throwable> waiter1Failure = new AtomicReference<>();
        Thread waiter1 = new Thread(() -> {
            try (StorageIoAffinity.Scope ignored = StorageIoAffinity.open(lease1, true)) {
                budgeted.readBytes(0, ByteBuffer.allocate(4));
                fail("expected waiter1 to fail when lease1 finished after commit");
            } catch (Throwable t) {
                waiter1Failure.set(t);
            }
        }, "post-commit-waiter1");

        CountDownLatch waiter2Acquired = new CountDownLatch(1);
        AtomicReference<Throwable> waiter2Failure = new AtomicReference<>();
        Thread waiter2 = new Thread(() -> {
            try {
                b1.acquire(lease2, true);
                waiter2Acquired.countDown();
            } catch (Throwable t) {
                waiter2Failure.set(t);
            }
        }, "post-commit-waiter2");

        Thread terminator = new Thread(lease1::finish, "post-commit-finish");
        try {
            waiter1.start();
            assertBusy(() -> assertEquals(1, waitCount.get()));
            b1.syncInFlight();
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, waiter1.getState()));

            waiter2.start();
            assertBusy(() -> assertEquals(2, waitCount.get()));
            b1.syncInFlight();
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, waiter2.getState()));

            // Commit waiter1's sync grant first, then finish lease1 before waiter1 accepts it.
            b1.syncCore().afterSyncGrantCommitForTest = () -> {
                b1.syncCore().afterSyncGrantCommitForTest = null;
                terminator.start();
                try {
                    assertBusy(() -> assertTrue(lease1.isFinished()));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };

            b1.release(lease0, true);
            terminator.join(5_000);
            waiter1.join(5_000);
            waiter2.join(5_000);

            assertFalse(waiter1.isAlive());
            assertFalse(waiter2.isAlive());
            assertThat(waiter1Failure.get(), instanceOf(EsRejectedExecutionException.class));
            assertThat(waiter1Failure.get().getMessage(), containsString("finished"));
            assertEquals("rejected waiter must not reach delegate", 0, gatedDelegate.readBytesCalls.get());
            assertNull(waiter2Failure.get());
            assertTrue("single refunded permit must grant waiter2", waiter2Acquired.await(5, TimeUnit.SECONDS));
            assertEquals(2, b1.syncInFlight());
            assertEquals(2, allocator.holders());

            b1.release(lease0, true);
            b1.release(lease2, true);
            assertEquals(0, b1.syncInFlight());
            assertEquals(0, allocator.holders());
        } finally {
            b1.syncCore().afterSyncGrantCommitForTest = null;
            if (waiter1.isAlive()) {
                waiter1.interrupt();
                waiter1.join(5_000);
            }
            if (waiter2.isAlive()) {
                waiter2.interrupt();
                waiter2.join(5_000);
            }
            if (terminator.isAlive()) {
                terminator.interrupt();
                terminator.join(5_000);
            }
            while (b1.syncInFlight() > 0) {
                b1.release(null, false);
            }
            b1.close();
        }
        assertEquals(0, allocator.activeQueryCount());
    }

    private static AdmissionTracker trackerOnWait(CountDownLatch syncWaitStarted) {
        return new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                syncWaitStarted.countDown();
                return NOOP_WAIT;
            }
        };
    }

    private static Thread parkSyncWaiter(
        QueryConcurrencyBudget budget,
        RowGroupIo lease,
        boolean countGets,
        CountDownLatch syncWaitStarted,
        Runnable onSuccess,
        AtomicReference<Throwable> failure
    ) throws Exception {
        Thread worker = new Thread(() -> {
            try {
                budget.acquire(lease, countGets);
                onSuccess.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "parked-sync-waiter");
        boolean handoff = false;
        try {
            worker.start();
            assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));
            // Acquire and release syncCore.lock to prove worker has entered condition.awaitNanos.
            budget.syncInFlight();
            assertBusy(() -> assertEquals(Thread.State.TIMED_WAITING, worker.getState()));
            handoff = true;
            return worker;
        } finally {
            if (handoff == false) {
                worker.interrupt();
                worker.join(5_000);
            }
        }
    }

    private static void acquireAsyncNow(QueryConcurrencyBudget budget) throws Exception {
        acquireAsyncFuture(budget).get(5, TimeUnit.SECONDS);
    }

    private static PlainActionFuture<Void> acquireAsyncFuture(QueryConcurrencyBudget budget) {
        PlainActionFuture<Void> future = new PlainActionFuture<>();
        budget.acquireAsync(null, false, () -> false, Runnable::run).addListener(future);
        return future;
    }

    private static final class GatedStorageObject extends AbstractTestStorageObject {
        private final byte[] payload = "abcd".getBytes(StandardCharsets.UTF_8);
        private final StorageObject raw = new ByteArrayStorageObject(
            StoragePath.of("s3://bucket/part.parquet"),
            payload,
            0,
            payload.length
        );
        private final AtomicBoolean gateReads;
        private final AtomicBoolean holdAsync = new AtomicBoolean(true);
        private final CountDownLatch heldStarted;
        private final CountDownLatch releaseHeld;
        private final AtomicInteger readBytesCalls = new AtomicInteger();
        private final Queue<ActionListener<DirectReadBuffer>> heldAsync = new ConcurrentLinkedQueue<>();

        private GatedStorageObject(boolean gateReads, CountDownLatch heldStarted, CountDownLatch releaseHeld) {
            this.gateReads = new AtomicBoolean(gateReads);
            this.heldStarted = heldStarted;
            this.releaseHeld = releaseHeld;
        }

        @Override
        public InputStream newStream() throws IOException {
            return raw.newStream();
        }

        @Override
        public InputStream newStream(long position, long length) throws IOException {
            return raw.newStream(position, length);
        }

        @Override
        public long length() throws IOException {
            return raw.length();
        }

        @Override
        public Instant lastModified() throws IOException {
            return raw.lastModified();
        }

        @Override
        public boolean exists() throws IOException {
            return raw.exists();
        }

        @Override
        public StoragePath path() {
            return raw.path();
        }

        @Override
        public boolean supportsNativeAsync() {
            return true;
        }

        @Override
        public int readBytes(long position, ByteBuffer target) throws IOException {
            readBytesCalls.incrementAndGet();
            if (gateReads.get()) {
                heldStarted.countDown();
                try {
                    if (releaseHeld.await(10, TimeUnit.SECONDS) == false) {
                        throw new IOException("timed out waiting to release held GET");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            return raw.readBytes(position, target);
        }

        @Override
        public Releasable startReadBytesAsync(
            long position,
            long length,
            DirectBufferFactory factory,
            Executor executor,
            ActionListener<DirectReadBuffer> listener
        ) {
            if (holdAsync.get()) {
                heldAsync.add(listener);
                if (heldStarted != null && gateReads.get()) {
                    heldStarted.countDown();
                }
                return () -> {};
            }
            listener.onResponse(new DirectReadBuffer(ByteBuffer.wrap(payload.clone()), () -> {}));
            return () -> {};
        }

        private void completeOneHeldAsync() {
            ActionListener<DirectReadBuffer> listener = heldAsync.poll();
            if (listener != null) {
                listener.onResponse(new DirectReadBuffer(ByteBuffer.wrap(payload.clone()), () -> {}));
            }
        }

        private void completeAllHeldAsync() {
            ActionListener<DirectReadBuffer> listener;
            while ((listener = heldAsync.poll()) != null) {
                listener.onResponse(new DirectReadBuffer(ByteBuffer.wrap(payload.clone()), () -> {}));
            }
        }
    }
}
