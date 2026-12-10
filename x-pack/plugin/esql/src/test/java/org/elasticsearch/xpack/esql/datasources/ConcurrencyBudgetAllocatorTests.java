/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.datasources;

import org.apache.logging.log4j.Level;
import org.elasticsearch.action.support.PlainActionFuture;
import org.elasticsearch.tasks.TaskId;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.test.MockLog;
import org.elasticsearch.test.junit.annotations.TestLogging;
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionTracker;
import org.elasticsearch.xpack.esql.datasources.spi.RowGroupIo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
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

        // Every Q1 scope holds >= 1 permit so no progress grant applies.
        for (int i = 0; i < 4; i++) {
            b1a.acquire();
        }
        for (int i = 0; i < 3; i++) {
            b1b.acquire();
        }
        for (int i = 0; i < 2; i++) {
            b1c.acquire();
        }
        b1d.acquire();
        assertEquals(10, b1d.inFlight());
        assertEquals(10, allocator.holders());

        PlainActionFuture<Void> q1Blocked = acquireAsyncFuture(b1d);
        assertFalse(q1Blocked.isDone());

        for (int i = 0; i < 10; i++) {
            b2.acquire();
        }
        assertEquals(20, allocator.holders());

        // Releasing from sibling b1a immediately grants b1d's waiter (work-conserving shared pool).
        b1a.release();
        assertTrue(q1Blocked.isDone());
        q1Blocked.get();

        for (int i = 0; i < 3; i++) {
            b1a.release();
        }
        for (int i = 0; i < 3; i++) {
            b1b.release();
        }
        for (int i = 0; i < 2; i++) {
            b1c.release();
        }
        b1d.release();
        b1d.release();
        for (int i = 0; i < 10; i++) {
            b2.release();
        }
        b1a.close();
        b1b.close();
        b1c.close();
        b1d.close();
        b2.close();
        assertEquals(0, allocator.activeQueryCount());
        assertEquals(0, allocator.holders());
    }

    public void testMinPermitsFloorAppliesPerQueryNotPerSource() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(4, 200L);
        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);

        int k = 10;
        QueryConcurrencyBudget[] q1Sources = new QueryConcurrencyBudget[k];
        for (int i = 0; i < k; i++) {
            q1Sources[i] = allocator.register(q1);
        }
        QueryConcurrencyBudget b2 = allocator.register(q2);

        assertEquals(2, allocator.activeQueryCount());
        for (QueryConcurrencyBudget b : q1Sources) {
            assertEquals(ConcurrencyBudgetAllocator.MIN_PERMITS_PER_QUERY, b.maxPermits());
        }
        assertEquals(ConcurrencyBudgetAllocator.MIN_PERMITS_PER_QUERY, b2.maxPermits());

        q1Sources[0].acquire();
        q1Sources[0].acquire();
        PlainActionFuture<Void> l0 = acquireAsyncFuture(q1Sources[0]);
        assertFalse(l0.isDone());

        // Each sibling at scopeInFlight == 0 gets 1 progress permit: total maxPermits + (k - 1) = 11.
        for (int i = 1; i < k; i++) {
            q1Sources[i].acquire();
        }
        assertEquals(ConcurrencyBudgetAllocator.MIN_PERMITS_PER_QUERY + (k - 1), q1Sources[0].inFlight());

        PlainActionFuture<Void> l1 = acquireAsyncFuture(q1Sources[1]);
        assertFalse(l1.isDone());

        try {
            // Close before releasing so l0/l1 fail with TimeoutException rather than being granted on release.
            for (QueryConcurrencyBudget b : q1Sources) {
                b.close();
            }
            q1Sources[0].release();
            q1Sources[0].release();
            for (int i = 1; i < k; i++) {
                q1Sources[i].release();
            }
            assertEquals(0, q1Sources[0].inFlight());
        } finally {
            for (QueryConcurrencyBudget b : q1Sources) {
                b.close();
            }
            b2.close();
        }
        assertTrue(l0.isDone());
        assertThat(expectThrows(ExecutionException.class, l0::get).getCause(), instanceOf(TimeoutException.class));
        assertTrue(l1.isDone());
        assertThat(expectThrows(ExecutionException.class, l1::get).getCause(), instanceOf(TimeoutException.class));
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testClosingOneSourceDoesNotKillSiblingSourcesOrRebalanceOtherQueries() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        AdmissionTracker tracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                if (waiter.endsWith("b1a-sync-waiter")) {
                    syncWaitStarted.countDown();
                }
                return NOOP_WAIT;
            }
        };
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(20, 60_000L, tracker);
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

        // Both scopes hold >= 1 permit so no progress grant applies.
        b1a.acquire();
        for (int i = 0; i < 9; i++) {
            b1b.acquire();
        }

        // Park waiters in strict FIFO order (all null-lease): sync on b1a first, then async on b1a, then async on b1b.
        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncWaiter = new Thread(() -> {
            try {
                b1a.acquire();
            } catch (Throwable t) {
                syncFailure.set(t);
            }
        }, "b1a-sync-waiter");
        syncWaiter.start();
        assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));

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

        // Release before joining syncWaiter so a broken closeScope that leaves b1a's sync waiter in the queue
        // would steal this permit instead of granting b1b's async waiter.
        b1b.release();
        assertTrue(asyncB.isDone());
        asyncB.get(5, TimeUnit.SECONDS);

        syncWaiter.join(5_000);
        assertFalse("closed handle sync waiter must exit promptly without waiting 60s", syncWaiter.isAlive());
        assertThat(syncFailure.get(), instanceOf(TimeoutException.class));

        // Release remaining permits: 1 from b1a (acquired before close), 8 from b1b, plus 1 granted to asyncB.
        b1a.release();
        for (int i = 0; i < 9; i++) {
            b1b.release();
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

        b1a.acquire();
        b1b.acquire();
        assertEquals(2, b1a.inFlight());

        PlainActionFuture<Void> waiter = acquireAsyncFuture(b1b);
        assertFalse(waiter.isDone());

        b1a.close();
        b1a.release();

        assertTrue(waiter.isDone());
        waiter.get();

        b1b.release();
        b1b.release();
        b1b.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testStarvedSiblingScopeGetsProgressGrantUnderLongStream() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(4, 200L);
        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);

        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        QueryConcurrencyBudget b1c = allocator.register(q1);
        QueryConcurrencyBudget b2 = allocator.register(q2);

        assertEquals(2, allocator.activeQueryCount());
        assertEquals(2, b1a.maxPermits());

        // b1a holds 2 long-lived stream permits and never releases during sibling opens.
        b1a.acquire();
        b1a.acquire();

        // Each starved sibling (scopeInFlight == 0) gets 1 progress permit immediately.
        b1b.acquire();
        assertEquals(3, b1a.inFlight());
        b1c.acquire();
        assertEquals(4, b1a.inFlight());

        // A second permit on b1b is NOT a progress grant (scopeInFlight == 1) and must time out.
        expectThrows(TimeoutException.class, b1b::acquire);

        b1a.release();
        b1a.release();
        b1b.release();
        b1c.release();
        assertEquals(0, b1a.inFlight());

        b1a.close();
        b1b.close();
        b1c.close();
        b2.close();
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
            s3Budget.acquire();
            gsBudget.acquire();
        }
        assertEquals(4, s3Budget.inFlight());
        assertEquals(4, gsBudget.inFlight());
        for (int i = 0; i < 4; i++) {
            s3Budget.release();
            gsBudget.release();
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

        b1a.acquire();
        b1b.acquire();
        b1b.acquire();

        // Pause delivery so b1a's async grant is queued in pendingCompletions before b1a closes.
        b1a.pauseGrantDelivery();
        PlainActionFuture<Void> aWaiter = acquireAsyncFuture(b1a);
        PlainActionFuture<Void> bWaiter = acquireAsyncFuture(b1b);
        assertFalse(aWaiter.isDone());
        assertFalse(bWaiter.isDone());

        // Releasing one permit from b1b leaves b1b at scopeInFlight == 1 (no progress grant) and
        // grants b1a (FIFO), parked in pendingCompletions.
        b1b.release();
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

        b1a.release();
        b1b.release();
        b1b.release();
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
            a.acquire();
            b.acquire();
        }
        AtomicBoolean closedC = new AtomicBoolean();
        PlainActionFuture<Void> aWaiter = new PlainActionFuture<>();
        PlainActionFuture<Void> bWaiter = new PlainActionFuture<>();
        a.acquireAsync(null, false, () -> false, Runnable::run).addListener(org.elasticsearch.action.ActionListener.wrap(v -> {
            if (closedC.compareAndSet(false, true)) {
                c.close();
            }
            aWaiter.onResponse(v);
        }, aWaiter::onFailure));
        b.acquireAsync(null, false, () -> false, Runnable::run).addListener(org.elasticsearch.action.ActionListener.wrap(v -> {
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
                a.release();
                b.release();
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
        q1.acquire();
        q1.acquire();

        CountDownLatch inCallback = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        PlainActionFuture<Void> waiter = new PlainActionFuture<>();
        q1.acquireAsync(null, false, () -> false, Runnable::run).addListener(org.elasticsearch.action.ActionListener.wrap(v -> {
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
            q1.release();
        }
        q1.close();
        q3Ref.get().close();
        assertEquals(0, allocator.activeQueryCount());
    }

    public void testCloseCannotRaceWithSyncGrant() throws Exception {
        CountDownLatch syncWaitStarted = new CountDownLatch(1);
        AdmissionTracker tracker = new AdmissionTracker() {
            @Override
            public Wait waitStarted(String gate, String waiter) {
                if (waiter.endsWith("close-race-sync-waiter")) {
                    syncWaitStarted.countDown();
                }
                return NOOP_WAIT;
            }
        };
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(2, 5_000L, tracker);
        TaskId q1 = new TaskId("coord", 1);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        b1a.acquire();
        b1b.acquire();

        AtomicReference<Throwable> syncFailure = new AtomicReference<>();
        Thread syncThread = new Thread(() -> {
            try {
                b1a.acquire();
            } catch (Throwable t) {
                syncFailure.set(t);
            }
        }, "close-race-sync-waiter");
        syncThread.start();
        assertTrue(syncWaitStarted.await(5, TimeUnit.SECONDS));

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
            b1b.release();
            closeThread.join(5_000);
            syncThread.join(5_000);
            assertFalse(closeThread.isAlive());
            assertFalse(syncThread.isAlive());
            assertFalse("scope.closed must not become visible before acquiring core.lock", observedClosedWhileLocked.get());
        } finally {
            closeThread.join(5_000);
            syncThread.join(5_000);
            if (syncFailure.get() == null) {
                b1a.release();
            }
            b1a.release();
            if (asyncWaiter.isDone()) {
                try {
                    asyncWaiter.get();
                    b1b.release();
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

    public void testReleasePathProgressGrantWakesQueuedSiblingWhenScopeDropsToZero() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(4, 200L);
        TaskId q1 = new TaskId("coord", 1);
        TaskId q2 = new TaskId("coord", 2);
        QueryConcurrencyBudget b1a = allocator.register(q1);
        QueryConcurrencyBudget b1b = allocator.register(q1);
        QueryConcurrencyBudget b2 = allocator.register(q2);
        assertEquals(2, b1a.maxPermits());

        b1a.acquire();
        b1a.acquire();
        b1b.acquire();
        assertEquals(3, b1a.inFlight());

        PlainActionFuture<Void> ticket = acquireAsyncFuture(b1b);
        assertFalse(ticket.isDone());

        // Dropping b1b from 1 -> 0 while b1a saturates maxPermits must grant b1b's queued ticket
        // via the release-path progress loop (normal loop cannot grant because inFlight == 2).
        b1b.release();
        assertTrue(ticket.isDone());
        ticket.get(5, TimeUnit.SECONDS);
        assertEquals(3, b1a.inFlight());

        b1b.release();
        b1a.release();
        b1a.release();
        assertEquals(0, b1a.inFlight());

        b1a.close();
        b1b.close();
        b2.close();
        assertEquals(0, allocator.activeQueryCount());
    }

    // Stress guard (concurrent register/deregister convergence).
    public void testConcurrentRegisterAndDeregisterRebalanceConverges() throws Exception {
        ConcurrencyBudgetAllocator allocator = new ConcurrencyBudgetAllocator(24, 200L);
        QueryConcurrencyBudget b1 = allocator.register(new TaskId("coord", 1));
        assertEquals(24, b1.maxPermits());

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
        assertEquals(8, b1.maxPermits());
        assertEquals(8, b2Ref.get().maxPermits());
        assertEquals(8, b3Ref.get().maxPermits());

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
        assertEquals(8, b1.maxPermits());
        assertEquals(8, b3Ref.get().maxPermits());
        assertEquals(8, b4Ref.get().maxPermits());

        b1.close();
        b3Ref.get().close();
        b4Ref.get().close();
        assertEquals(0, allocator.activeQueryCount());
    }

    private static PlainActionFuture<Void> acquireAsyncFuture(QueryConcurrencyBudget budget) {
        PlainActionFuture<Void> future = new PlainActionFuture<>();
        budget.acquireAsync(null, false, () -> false, Runnable::run).addListener(future);
        return future;
    }
}
