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
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages per-query concurrency budgets across active external-source operators for a storage
 * scheme. Each distinct query ({@link TaskId}) receives a fair share of the total concurrency
 * budget ({@code max(MIN_PERMITS_PER_QUERY, totalBudget / activeQueries)}), dynamically rebalanced
 * as queries register and deregister. When the total budget is 0 (concurrency limiting disabled),
 * all registrations return unlimited budgets.
 *
 * <p>All external-source operators belonging to the same set {@code queryId} on a scheme share a
 * single {@link QueryConcurrencyBudget.Core} pool via per-source {@link QueryConcurrencyBudget}
 * handles; closing a handle cancels only that source's leases/waiters and deregisters the query
 * only when its last source handle closes. Unset or {@code null} {@code queryId} registrations
 * receive unique synthetic keys so each behaves as an isolated single-source query.
 */
class ConcurrencyBudgetAllocator implements AdmissionGate {

    private static final Logger logger = LogManager.getLogger(ConcurrencyBudgetAllocator.class);

    static final int MIN_PERMITS_PER_QUERY = 2;

    private final int totalBudget;
    private final long acquireTimeoutMs;
    private final AdmissionTracker tracker;
    private final String scheme;
    private final ConcurrentHashMap<Object, QueryEntry> activeQueries = new ConcurrentHashMap<>();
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
        QueryConcurrencyBudget budget = new QueryConcurrencyBudget(entry.core, key);
        if (added[0]) {
            rebalance();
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
     * core and rebalancing remaining active queries once its last source handle closes.
     */
    void deregister(Object key, QueryConcurrencyBudget.Core core) {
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
                rebalance();
            }
            int count = activeQueries.size();
            logger.debug(
                "Deregistered query budget [{}], active queries [{}], per-query permits [{}]",
                core.queryId(),
                count,
                computePerQuery(count)
            );
        }
    }

    /**
     * Rebalances permits across all active query budgets under {@link #rebalanceLock} (strict lock
     * order {@code rebalanceLock -> core.lock}). Collected grant completions are delivered after
     * exiting {@link #rebalanceLock} so inline listeners cannot observe or hold the monitor.
     */
    private void rebalance() {
        List<Runnable> completions = List.of();
        synchronized (rebalanceLock) {
            int count = activeQueries.size();
            if (count == 0) {
                return;
            }
            int perQuery = computePerQuery(count);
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
        }
        QueryConcurrencyBudget.Core.runCompletions(completions);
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
        return held;
    }
}
