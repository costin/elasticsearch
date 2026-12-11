/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.datasources;

import org.elasticsearch.core.Nullable;
import org.elasticsearch.logging.LogManager;
import org.elasticsearch.logging.Logger;
import org.elasticsearch.tasks.TaskId;
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionGate;
import org.elasticsearch.xpack.esql.datasources.spi.AdmissionTracker;
import org.elasticsearch.xpack.esql.datasources.spi.QueryAdmission;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages concurrency budgets across active external-source operators for a storage scheme.
 * Async acquires share a single per-query {@link QueryConcurrencyBudget.Core} per distinct
 * {@link TaskId} ({@code max(MIN_PERMITS_PER_QUERY, totalBudget / activeQueries)}), while sync
 * acquires use per-source {@code syncCore} pools ({@code max(MIN_PERMITS_PER_QUERY,
 * totalBudget / activeSources)}) so sync I/O is never stricter than per-source admission at the
 * budget layer. When the total budget is 0 (concurrency limiting disabled), all registrations
 * return unlimited budgets.
 *
 * <p>Unset or {@code null} {@code queryId} registrations receive unique synthetic keys so each
 * behaves as an isolated single-source query.
 */
class ConcurrencyBudgetAllocator implements AdmissionGate {

    private static final Logger logger = LogManager.getLogger(ConcurrencyBudgetAllocator.class);

    static final int MIN_PERMITS_PER_QUERY = 2;

    private final int totalBudget;
    private final long acquireTimeoutMs;
    private final AdmissionTracker tracker;
    private final String scheme;
    private final ConcurrentHashMap<Object, QueryEntry> activeQueries = new ConcurrentHashMap<>();
    private final Set<QueryConcurrencyBudget> activeHandles = ConcurrentHashMap.newKeySet();
    private final Object rebalanceLock = new Object();

    private static final class QueryEntry {
        final QueryConcurrencyBudget.Core core;
        int refCount;

        QueryEntry(QueryConcurrencyBudget.Core core, int refCount) {
            this.core = core;
            this.refCount = refCount;
        }
    }

    ConcurrencyBudgetAllocator(int totalBudget, long acquireTimeoutMs) {
        this(totalBudget, acquireTimeoutMs, AdmissionTracker.NOOP);
    }

    ConcurrencyBudgetAllocator(int totalBudget, long acquireTimeoutMs, AdmissionTracker tracker) {
        this(totalBudget, acquireTimeoutMs, tracker, null);
    }

    ConcurrencyBudgetAllocator(int totalBudget, long acquireTimeoutMs, AdmissionTracker tracker, String scheme) {
        this.totalBudget = totalBudget;
        this.acquireTimeoutMs = acquireTimeoutMs;
        this.tracker = tracker == null ? AdmissionTracker.NOOP : tracker;
        this.scheme = scheme;
        this.tracker.register(this);
    }

    ConcurrencyBudgetAllocator(int totalBudget) {
        this(totalBudget, QueryAdmission.DEFAULT_ACQUIRE_TIMEOUT_MS);
    }

    /**
     * Registers a source operator and returns a per-source handle over the query's concurrency
     * budget. Existing queries are rebalanced when a new query enters.
     */
    QueryConcurrencyBudget register() {
        return register(null);
    }

    QueryConcurrencyBudget register(@Nullable TaskId queryId) {
        if (totalBudget <= 0) {
            return QueryConcurrencyBudget.UNLIMITED;
        }
        Object key = (queryId != null && queryId.isSet()) ? queryId : new Object();
        boolean[] added = new boolean[1];
        // Lambda stays pure (no rebalance/close/completion side effects inside CHM bin lock).
        QueryEntry entry = activeQueries.compute(key, (k, existing) -> {
            if (existing == null) {
                added[0] = true;
                int initialPermits = computePerQuery(Math.max(1, activeQueries.size() + 1));
                return new QueryEntry(new QueryConcurrencyBudget.Core(initialPermits, acquireTimeoutMs, this, tracker, queryId), 1);
            }
            existing.refCount++;
            return existing;
        });
        QueryConcurrencyBudget.Core syncCore = new QueryConcurrencyBudget.Core(
            computePerQuery(Math.max(1, activeHandles.size() + 1)),
            acquireTimeoutMs,
            this,
            tracker,
            queryId
        );
        QueryConcurrencyBudget budget = new QueryConcurrencyBudget(entry.core, syncCore, key);
        registerHandleAndRebalance(budget, added[0]);
        if (added[0]) {
            int count = activeQueries.size();
            logger.debug(
                "Registered query budget [{}], active queries [{}], per-query permits [{}]",
                queryId,
                count,
                computePerQuery(count)
            );
        }
        return budget;
    }

    /**
     * Decrements the ref-count for {@code key} when {@code entry.core == core}, closing the shared
     * core once its last source handle closes and rebalancing active sync handles (and active
     * queries when the query closes).
     */
    void deregister(Object key, QueryConcurrencyBudget.Core core, QueryConcurrencyBudget handle) {
        assert key != null;
        boolean[] removed = new boolean[1];
        // Lambda stays pure (no closeAll/rebalance/completion side effects inside CHM bin lock).
        activeQueries.computeIfPresent(key, (k, entry) -> {
            if (entry.core != core) {
                return entry;
            }
            entry.refCount--;
            if (entry.refCount <= 0) {
                removed[0] = true;
                return null;
            }
            return entry;
        });
        if (removed[0]) {
            try {
                core.closeAll();
            } finally {
                deregisterHandleAndRebalance(handle, true);
            }
            int count = activeQueries.size();
            logger.debug(
                "Deregistered query budget [{}], active queries [{}], per-query permits [{}]",
                core.queryId(),
                count,
                computePerQuery(count)
            );
        } else {
            deregisterHandleAndRebalance(handle, false);
        }
    }

    private void registerHandleAndRebalance(QueryConcurrencyBudget handle, boolean rebalanceAsync) {
        List<Runnable> completions;
        synchronized (rebalanceLock) {
            activeHandles.add(handle);
            completions = rebalanceLocked(rebalanceAsync);
        }
        QueryConcurrencyBudget.Core.runCompletions(completions);
    }

    private void deregisterHandleAndRebalance(QueryConcurrencyBudget handle, boolean rebalanceAsync) {
        List<Runnable> completions;
        synchronized (rebalanceLock) {
            activeHandles.remove(handle);
            completions = rebalanceLocked(rebalanceAsync);
        }
        QueryConcurrencyBudget.Core.runCompletions(completions);
    }

    /**
     * Rebalances sync handles across {@link #activeHandles} and, when {@code rebalanceAsync} is
     * {@code true}, async query cores across {@link #activeQueries} under {@link #rebalanceLock}
     * (strict lock order {@code rebalanceLock -> core.lock} / {@code rebalanceLock -> syncCore.lock}).
     * Collected async grant completions are returned so the caller drains them outside the lock.
     */
    private List<Runnable> rebalanceLocked(boolean rebalanceAsync) {
        assert Thread.holdsLock(rebalanceLock);
        int handleCount = activeHandles.size();
        if (handleCount > 0) {
            int perSource = computePerQuery(handleCount);
            for (QueryConcurrencyBudget handle : activeHandles) {
                QueryConcurrencyBudget.Core syncCore = handle.syncCore();
                if (syncCore.isClosed() == false) {
                    List<Runnable> syncCompletions = syncCore.updateMaxPermits(perSource);
                    assert syncCompletions.isEmpty() : "syncCore must not have async completions";
                }
            }
        }
        if (rebalanceAsync == false) {
            return List.of();
        }
        int queryCount = activeQueries.size();
        if (queryCount == 0) {
            return List.of();
        }
        List<Runnable> completions = List.of();
        int perQuery = computePerQuery(queryCount);
        for (QueryEntry entry : activeQueries.values()) {
            if (entry.core.isClosed() == false) {
                List<Runnable> coreCompletions = entry.core.updateMaxPermits(perQuery);
                if (coreCompletions.isEmpty() == false) {
                    if (completions.isEmpty()) {
                        completions = new ArrayList<>(coreCompletions);
                    } else {
                        completions.addAll(coreCompletions);
                    }
                }
            }
        }
        return completions;
    }

    private int computePerQuery(int activeCount) {
        if (activeCount <= 0) {
            return totalBudget;
        }
        return Math.max(MIN_PERMITS_PER_QUERY, totalBudget / activeCount);
    }

    int activeQueryCount() {
        return activeQueries.size();
    }

    int totalBudget() {
        return totalBudget;
    }

    @Override
    public String name() {
        return scheme == null ? AdmissionTracker.GATE_BUDGET : AdmissionTracker.budget(scheme);
    }

    @Override
    public int holders() {
        int held = 0;
        for (QueryEntry entry : activeQueries.values()) {
            held += entry.core.holders();
        }
        for (QueryConcurrencyBudget handle : activeHandles) {
            held += handle.syncHolders();
        }
        return held;
    }
}
