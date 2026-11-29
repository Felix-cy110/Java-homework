package com.campus.reservation.common.util;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 全局有界线程池：只调度日志和统计，饱和时明确拒绝，不借调用线程执行耗时任务。 */
public final class ThreadPoolUtil {
    public static final int CORE_SIZE = 2;
    public static final int MAX_SIZE = 4;
    public static final int QUEUE_CAPACITY = 256;
    private static final AtomicInteger THREAD_NUMBER = new AtomicInteger();
    private static final Object COMPLETION = new Object();
    private static int pending;
    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(
            CORE_SIZE, MAX_SIZE, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(QUEUE_CAPACITY), task -> {
                Thread thread = new Thread(task, "campus-worker-" + THREAD_NUMBER.incrementAndGet());
                thread.setDaemon(false);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    /** 工具类不可实例化。 */
    private ThreadPoolUtil() { }

    /** 启动时显式触发一次初始化，工作线程仍按需创建。 */
    public static void initialize() { }

    /** 返回 Future 供调用方观察结果或失败；提交后不等待执行。 */
    public static <T> Future<T> submit(Callable<T> action) {
        if (action == null) { throw new IllegalArgumentException("后台任务不能为空。"); }
        FutureTask<T> task = new FutureTask<T>(action) {
            /** 成功、失败或取消都释放待完成计数，唤醒隔离验证的等待者。 */
            @Override protected void done() {
                synchronized (COMPLETION) { pending--; COMPLETION.notifyAll(); }
            }
        };
        synchronized (COMPLETION) { pending++; }
        try {
            POOL.execute(task);
        } catch (RejectedExecutionException e) {
            task.cancel(false);
            throw e;
        }
        return task;
    }

    /** 无返回值任务也保留 Future，避免把后台异常打印到输入提示中。 */
    public static Future<?> execute(Runnable action) {
        return submit(() -> { action.run(); return null; });
    }

    /** 在截止时间内等待已提交任务完成；交互请求不调用它，测试与维护可使用。 */
    public static boolean awaitIdle(long timeout, TimeUnit unit) throws InterruptedException {
        long remaining = unit.toNanos(timeout);
        long deadline = System.nanoTime() + remaining;
        synchronized (COMPLETION) {
            while (pending > 0) {
                if (remaining <= 0) { return false; }
                TimeUnit.NANOSECONDS.timedWait(COMPLETION, remaining);
                remaining = deadline - System.nanoTime();
            }
            return true;
        }
    }

    /** 正常等待30秒，超时取消排队任务并中断执行者再等5秒；不会无限挂住退出。 */
    public static boolean shutdown() {
        POOL.shutdown();
        boolean interrupted = false;
        try {
            try {
                if (POOL.awaitTermination(30, TimeUnit.SECONDS)) { return true; }
            } catch (InterruptedException e) { interrupted = true; }
            List<Runnable> abandoned = POOL.shutdownNow();
            for (Runnable task : abandoned) {
                if (task instanceof Future<?>) { ((Future<?>) task).cancel(false); }
            }
            try { POOL.awaitTermination(5, TimeUnit.SECONDS); }
            catch (InterruptedException e) { interrupted = true; }
            // 即使最终退出，只要触发强制关闭就不能宣称全部任务已完成。
            return false;
        } finally {
            if (interrupted) { Thread.currentThread().interrupt(); }
        }
    }
}
