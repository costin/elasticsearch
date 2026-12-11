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

        byte[] payload = "abcd".getBytes(StandardCharsets.UTF_8);
        StorageObject raw = new ByteArrayStorageObject(StoragePath.of("s3://bucket/part.parquet"), payload, 0, payload.length);
        AtomicBoolean gate = new AtomicBoolean(true);
        CountDownLatch heldStarted = new CountDownLatch(4);
        CountDownLatch releaseHeld = new CountDownLatch(1);
        StorageObject gatedDelegate = new AbstractTestStorageObject() {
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
            public int readBytes(long position, ByteBuffer target) throws IOException {
                if (gate.get()) {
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
        };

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
                    int n = obj.readBytes(0, ByteBuffer.allocate(4));
                    assertEquals(4, n);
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

            gate.set(false);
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
     * Option 1 limiter starvation reproducer: Q1 (Parquet async P) shares totalSlots=12 with Q2
     * (sync CSV streams X, Y, Z). With 5 async GETs and 7 sync streams saturating the node limiter
     * and P continuously queueing an async GET in limiter.asyncWaiters, a new sync stream open on
     * Z waits on limiter.acquire() while P's async GETs complete every 20ms. Without aged-sync-waiter
     * priority in ConcurrencyLimiter, Z starves past timeoutMs=150ms and throws
     * ExternalUnavailableException.
     */
    public void testAsyncShareDoesNotStarveSyncStreamOnLimiter() throws Exception {
        int totalSlots = 12;
        long timeoutMs = 150L;
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(
            "s3",
            new ExternalSourceSettings.BlobStoreConcurrency(totalSlots, false),
            timeoutMs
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

        byte[] payload = "abcd".getBytes(StandardCharsets.UTF_8);
        StorageObject raw = new ByteArrayStorageObject(StoragePath.of("s3://bucket/part.parquet"), payload, 0, payload.length);
        Queue<ActionListener<DirectReadBuffer>> heldAsyncReads = new ConcurrentLinkedQueue<>();
        CountDownLatch initialAsyncStarted = new CountDownLatch(5);
        AtomicBoolean keepHeld = new AtomicBoolean(true);
        StorageObject asyncDelegate = new AbstractTestStorageObject() {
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
            public Releasable startReadBytesAsync(
                long position,
                long length,
                DirectBufferFactory factory,
                Executor executor,
                ActionListener<DirectReadBuffer> listener
            ) {
                if (keepHeld.get()) {
                    heldAsyncReads.add(listener);
                    initialAsyncStarted.countDown();
                    return () -> {};
                }
                listener.onResponse(new DirectReadBuffer(ByteBuffer.wrap(payload.clone()), () -> {}));
                return () -> {};
            }
        };

        StorageObject objP = new QueryBudgetedStorageObject(new ConcurrencyLimitedStorageObject(asyncDelegate, limiter), budgetP);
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

            CountDownLatch zStarted = new CountDownLatch(1);
            AtomicReference<InputStream> zStream = new AtomicReference<>();
            AtomicReference<Throwable> zError = new AtomicReference<>();
            syncOpener = new Thread(() -> {
                zStarted.countDown();
                try {
                    zStream.set(objZ.newStream());
                } catch (Throwable t) {
                    zError.set(t);
                }
            }, "sync-stream-z-opener");
            syncOpener.start();
            assertTrue(zStarted.await(5, TimeUnit.SECONDS));
            // Give syncOpener a moment to enter semaphore.tryAcquire before pumping async completions.
            Thread.sleep(25);

            // Complete one held async GET every 20ms while syncOpener is waiting (exceeds timeoutMs=150ms).
            long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (syncOpener.isAlive() && System.nanoTime() < deadlineNs) {
                ActionListener<DirectReadBuffer> listener = heldAsyncReads.poll();
                if (listener != null) {
                    listener.onResponse(new DirectReadBuffer(ByteBuffer.wrap(payload.clone()), () -> {}));
                }
                Thread.sleep(20);
            }
            syncOpener.join(5_000);
            assertFalse("sync opener should finish within timeout", syncOpener.isAlive());
            if (zStream.get() != null) {
                openStreams.add(zStream.get());
            }
            assertNull("sync stream on Z starved behind async waiters: " + zError.get(), zError.get());
            assertNotNull(zStream.get());
            assertEquals(0, asyncFailures.get());
        } finally {
            keepRefilling.set(false);
            keepHeld.set(false);
            if (syncOpener != null) {
                syncOpener.join(5_000);
            }
            for (InputStream stream : openStreams) {
                stream.close();
            }
            ActionListener<DirectReadBuffer> listener;
            while ((listener = heldAsyncReads.poll()) != null) {
                listener.onResponse(new DirectReadBuffer(ByteBuffer.wrap(payload.clone()), () -> {}));
            }
            budgetP.close();
            budgetX.close();
            budgetY.close();
            budgetZ.close();
        }
        assertEquals(0, allocator.activeQueryCount());
        assertEquals(0, allocator.holders());
    }

    public void testSyncStreamsUseIndependentPerSourceBudgetThroughStorageObject() throws Exception {
        int totalSlots = 12;
        long timeoutMs = 100L;
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(totalSlots, timeoutMs);
        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);
        QueryConcurrencyBudget budgetP = allocator.register(q1);
        QueryConcurrencyBudget budgetS = allocator.register(q1);
        QueryConcurrencyBudget budgetQ2 = allocator.register(q2);

        // 2 queries -> async maxPermits=6; 3 handles -> syncMaxPermits=4.
        assertEquals(6, budgetP.maxPermits());
        assertEquals(4, budgetS.syncMaxPermits());

        byte[] payload = "abcd".getBytes(StandardCharsets.UTF_8);
        StorageObject raw = new ByteArrayStorageObject(StoragePath.of("s3://bucket/part.parquet"), payload, 0, payload.length);
        Queue<ActionListener<DirectReadBuffer>> heldAsync = new ConcurrentLinkedQueue<>();
        StorageObject asyncDelegate = new AbstractTestStorageObject() {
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
            public Releasable startReadBytesAsync(
                long position,
                long length,
                DirectBufferFactory factory,
                Executor executor,
                ActionListener<DirectReadBuffer> listener
            ) {
                heldAsync.add(listener);
                return () -> {};
            }
        };

        StorageObject objP = new QueryBudgetedStorageObject(asyncDelegate, budgetP);
        StorageObject objS = new QueryBudgetedStorageObject(raw, budgetS);

        List<InputStream> streams = new ArrayList<>();
        try {
            // Saturate Q1's async Core (6 in-flight).
            for (int i = 0; i < 6; i++) {
                objP.startReadBytesAsync(
                    0,
                    4,
                    len -> new DirectReadBuffer(ByteBuffer.allocate(len), () -> {}),
                    Runnable::run,
                    ActionListener.noop()
                );
            }
            assertEquals(6, budgetP.inFlight());
            assertEquals(0, budgetS.syncInFlight());

            // Sibling handle S on Q1 opens sync streams up to syncMaxPermits (4) without blocking on Q1's async Core.
            for (int i = 0; i < 4; i++) {
                streams.add(objS.newStream());
            }
            assertEquals(4, budgetS.syncInFlight());
            assertEquals(6, budgetP.inFlight());
            assertEquals(10, allocator.holders());

            // 5th sync stream on S hits S's own syncCore cap.
            expectThrows(EsRejectedExecutionException.class, objS::newStream);
        } finally {
            for (InputStream stream : streams) {
                stream.close();
            }
            ActionListener<DirectReadBuffer> listener;
            while ((listener = heldAsync.poll()) != null) {
                listener.onResponse(new DirectReadBuffer(ByteBuffer.wrap(payload.clone()), () -> {}));
            }
            budgetP.close();
            budgetS.close();
            budgetQ2.close();
        }
        assertEquals(0, allocator.activeQueryCount());
        assertEquals(0, allocator.holders());
    }

    public void testSiblingCloseRebalancesSyncPerSourceBudget() {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(12, 200L);
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        QueryConcurrencyBudget b1c = allocator.register(q1);

        assertEquals(1, allocator.activeQueryCount());
        assertEquals(12, b1a.maxPermits());
        assertEquals(4, b1a.syncMaxPermits());
        assertEquals(4, b1b.syncMaxPermits());
        assertEquals(4, b1c.syncMaxPermits());

        b1a.close();
        assertEquals(1, allocator.activeQueryCount());
        assertEquals(12, b1b.maxPermits());
        assertEquals(6, b1b.syncMaxPermits());
        assertEquals(6, b1c.syncMaxPermits());

        b1b.close();
        assertEquals(1, allocator.activeQueryCount());
        assertEquals(12, b1c.maxPermits());
        assertEquals(12, b1c.syncMaxPermits());

        b1c.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testMixedSyncAndAsyncPermitsAreIsolatedPerQuery() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(10, 200L);
        QueryConcurrencyBudget b1 = allocator.register(new TaskId("coord", 1));
        assertEquals(10, b1.maxPermits());
        assertEquals(10, b1.syncMaxPermits());

        for (int i = 0; i < 4; i++) {
            b1.acquire();
        }
        for (int i = 0; i < 3; i++) {
            acquireAsyncNow(b1);
        }
        assertEquals(3, b1.inFlight());
        assertEquals(4, b1.syncInFlight());
        assertEquals(7, allocator.holders());

        b1.releaseAsync();
        assertEquals(2, b1.inFlight());
        assertEquals(4, b1.syncInFlight());
        assertEquals(6, allocator.holders());

        b1.release();
        b1.release();
        assertEquals(2, b1.inFlight());
        assertEquals(2, b1.syncInFlight());
        assertEquals(4, allocator.holders());

        b1.releaseAsync();
        b1.releaseAsync();
        b1.release();
        b1.release();
        assertEquals(0, b1.inFlight());
        assertEquals(0, b1.syncInFlight());
        assertEquals(0, allocator.holders());

        b1.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testFinishWakesSyncCoreWaiterOnRegisteredHandle() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        AdmissionTracker tracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                syncWaitStarted.countDown();
                return NOOP_WAIT;
            }
        };
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 60_000L, tracker);
        QueryConcurrencyBudget b1 = allocator.register(new TaskId("coord", 1));
        RowGroupIo lease = new RowGroupIo();
        b1.bind(lease);

        b1.acquire(lease, true);
        b1.acquire(lease, true);

        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                b1.acquire(lease, true);
            } catch (Throwable t) {
                syncFailure.set(t);
            }
        }, "finish-sync-waiter");
        syncWaiter.start();
        try {
            assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));

            lease.finish();
            assertTrue(lease.isFinished());
            syncWaiter.join(5_000);
            assertFalse("finish() must wake syncCore waiter promptly without waiting 60s", syncWaiter.isAlive());
            assertThat(syncFailure.get(), instanceOf(TimeoutException.class));
        } finally {
            syncWaiter.join(5_000);
            b1.release(lease, true);
            b1.release(lease, true);
            b1.close();
        }
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testCloseWakesParkedSyncWaiterOnRegisteredHandle() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        AdmissionTracker tracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                if (waiter.endsWith("close-sync-waiter")) {
                    syncWaitStarted.countDown();
                }
                return NOOP_WAIT;
            }
        };
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 60_000L, tracker);
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);

        b1a.acquire();
        b1a.acquire();

        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                b1a.acquire();
            } catch (Throwable t) {
                syncFailure.set(t);
            }
        }, "close-sync-waiter");
        syncWaiter.start();
        assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));

        // Closing b1a leaves sibling b1b open (refCount 2 -> 1) so shared core is NOT closed,
        // yet b1a's syncCore must still close and wake b1a's parked sync waiter promptly.
        b1a.close();
        syncWaiter.join(5_000);
        assertFalse("close() must wake syncCore waiter promptly without waiting 60s", syncWaiter.isAlive());
        assertThat(syncFailure.get(), instanceOf(TimeoutException.class));
        assertFalse(b1b.isClosed());

        b1a.release();
        b1a.release();
        b1b.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    private static void acquireAsyncNow(QueryConcurrencyBudget budget) throws Exception {
        acquireAsyncFuture(budget).get(5, TimeUnit.SECONDS);
    }

    private static PlainActionFuture<Void> acquireAsyncFuture(QueryConcurrencyBudget budget) {
        PlainActionFuture<Void> future = new PlainActionFuture<>();
        budget.acquireAsync(null, false, () -> false, Runnable::run).addListener(future);
        return future;
    }
}
