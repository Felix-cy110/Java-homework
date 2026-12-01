import com.campus.reservation.SystemMain;
import com.campus.reservation.common.util.ThreadPoolUtil;
import com.campus.reservation.dao.DaoFactory;
import com.campus.reservation.entity.OperationLogRecord;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

/** 正常退出、EOF、启动失败、进程关闭钩子及中断关闭分别在新JVM执行。 */
public final class ShutdownTest {
    /** 模式由测试调度器提供；写入标记用于退出后的另一进程核对。 */
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        if ("interrupt".equals(mode)) { interruptedShutdown(); return; }
        DaoFactory.getOperationLogDao();
        // 先占住核心线程，确保退出时仍有尚未开始的日志任务；无忙等和无限等待。
        CountDownLatch release = new CountDownLatch(1), started = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) {
            ThreadPoolUtil.submit(() -> { started.countDown(); release.await(); return null; });
        }
        if (!started.await(3, TimeUnit.SECONDS)) { throw new AssertionError("工作线程未启动"); }
        for (int i = 0; i < 60; i++) {
            DaoFactory.getOperationLogDao().saveAsync(new OperationLogRecord("shutdown-" + i, "demo",
                    LocalDateTime.now(), "test.shutdown", "退出前日志", "", "ok", ""));
        }
        if (Files.size(Paths.get("operation_log.txt")) != 0) { throw new AssertionError("任务应仍在排队"); }
        if ("hook".equals(mode)) {
            // 先运行首页使正式入口安装关闭钩子；杀进程测试由Python发送TERM。
            Thread releaser = new Thread(() -> {
                try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                release.countDown();
            }, "test-release");
            releaser.start();
            SystemMain.main(new String[0]);
            return;
        }
        Thread releaser = new Thread(() -> {
            try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            release.countDown();
        }, "test-release");
        releaser.start();
        if ("failure".equals(mode)) { Files.write(Paths.get("user.txt"), "broken\n".getBytes(StandardCharsets.UTF_8)); }
        System.setIn(new ByteArrayInputStream(("normal".equals(mode) ? "0\n" : "").getBytes(StandardCharsets.UTF_8)));
        SystemMain.main(new String[0]);
        if (Files.readAllLines(Paths.get("operation_log.txt")).size() != 60) { throw new AssertionError("退出未等待日志完成"); }
        System.out.println("PASS ShutdownTest: " + mode + "; logs=60");
    }

    /** 预先中断调用线程会走强制关闭路径，排队Future必须结束且保留中断标志。 */
    private static void interruptedShutdown() throws Exception {
        CountDownLatch started = new CountDownLatch(2), block = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            jobs.add(ThreadPoolUtil.submit(() -> { started.countDown(); block.await(); return null; }));
        }
        if (!started.await(3, TimeUnit.SECONDS)) { throw new AssertionError("任务未启动"); }
        Thread.currentThread().interrupt();
        boolean clean = ThreadPoolUtil.shutdown();
        boolean preserved = Thread.interrupted();
        if (clean || !preserved || jobs.stream().anyMatch(job -> !job.isDone())) { throw new AssertionError("中断关闭状态错误"); }
        System.out.println("PASS ShutdownTest: interrupt; futures completed; interrupt preserved");
    }
}
