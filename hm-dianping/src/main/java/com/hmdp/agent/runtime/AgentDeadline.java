package com.hmdp.agent.runtime;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class AgentDeadline {
    private final long endNanos;

    public AgentDeadline(Duration total) {
        endNanos = System.nanoTime() + total.toNanos();
    }

    public void check() throws TimeoutException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
        if (endNanos - System.nanoTime() <= 0) {
            throw new TimeoutException();
        }
    }

    public <T> T invoke(ExecutorService executor, Duration limit, Callable<T> task)
            throws TimeoutException, InterruptedException, ExecutionException {
        check();
        Future<T> future = executor.submit(task);
        try {
            long remaining = Math.min(limit.toNanos(), endNanos - System.nanoTime());
            if (remaining <= 0) {
                throw new TimeoutException();
            }
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } finally {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }
}
