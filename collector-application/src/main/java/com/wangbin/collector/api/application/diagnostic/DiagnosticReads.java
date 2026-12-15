package com.wangbin.collector.api.application.diagnostic;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** 仅隔离诊断读取，绝不异步派发审计或设备动作。超时后仍在阻塞的读取继续占用名额。 */
@Component
public final class DiagnosticReads {
    private final ExecutorService workers;
    private final Semaphore slots = new Semaphore(4);

    public DiagnosticReads(@Qualifier("ioIntensiveExecutor") ExecutorService workers) {
        this.workers = workers;
    }

    /** 拒绝线程池饱和时在 HTTP 线程执行；排队也计入调用方的等待预算。 */
    public <T> T read(long millis, Supplier<T> source) {
        if (millis <= 0 || !slots.tryAcquire()) throw new IllegalStateException("诊断读取额度不足");
        Thread caller = Thread.currentThread();
        FutureTask<T> task = new FutureTask<>(() -> {
            if (Thread.currentThread() == caller) throw new IllegalStateException("诊断线程池繁忙");
            return source.get();
        });
        try {
            if (workers.isShutdown()) throw new IllegalStateException("诊断读取已关闭");
            workers.execute(() -> {
                try {
                    task.run();
                } finally {
                    slots.release();
                }
            });
        } catch (RuntimeException rejected) {
            slots.release();
            throw rejected;
        }
        try {
            return task.get(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("诊断读取超时");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof IllegalArgumentException invalid) throw invalid;
            throw new IllegalStateException("诊断读取不可用");
        } finally {
            task.cancel(true);
        }
    }
}
