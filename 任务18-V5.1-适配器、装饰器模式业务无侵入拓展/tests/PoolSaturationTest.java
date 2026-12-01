import com.campus.reservation.common.*;
import com.campus.reservation.common.util.ThreadPoolUtil;
import com.campus.reservation.controller.*;
import com.campus.reservation.dao.DaoFactory;
import com.campus.reservation.entity.User;
import java.util.concurrent.*;
import java.nio.file.*;

/** 在独立JVM填满有界队列，验证拒绝策略、业务透明性及丢日志提示不会被后续成功隐藏。 */
public final class PoolSaturationTest {
    private static int checks;
    /** 闩锁保证任务一直占用线程，无需猜测调度时机。 */
    public static void main(String[] args) throws Exception {
        UserController users = new UserController(); users.initializeDefaultAdministrator();
        DaoFactory.getOperationLogDao();
        CountDownLatch started = new CountDownLatch(ThreadPoolUtil.MAX_SIZE);
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < ThreadPoolUtil.MAX_SIZE + ThreadPoolUtil.QUEUE_CAPACITY; i++) {
                ThreadPoolUtil.submit(() -> { started.countDown(); release.await(); return null; });
            }
            check(started.await(3, TimeUnit.SECONDS), "已扩展到最大线程数");
            try { ThreadPoolUtil.submit(() -> "不能执行"); throw new AssertionError("应明确拒绝"); }
            catch (RejectedExecutionException expected) { checks++; }
            User admin = users.loginUser("admin", "123456").getData();
            check(admin != null, "日志拒绝不替换原业务结果");
            check(!new OperationLogController().queryAllLogs(admin).isSuccess(), "管理员能看到日志丢失提示");
            Future<?> report = new ReserveController().queryResourceStatisticsAsync(admin);
            check(report.isDone() && !((Result<?>) report.get()).isSuccess(), "报表拒绝立即返回友好失败");
            check(!ThreadPoolUtil.awaitIdle(1, TimeUnit.MILLISECONDS), "后台未完成时等待会超时");
        } finally { release.countDown(); }
        AsyncTestSupport.drain();
        User admin = users.loginUser("admin", "123456").getData(); AsyncTestSupport.drain();
        check(Files.readAllLines(Paths.get("operation_log.txt")).size() == 1, "恢复后新日志可保存");
        check(!new OperationLogController().queryAllLogs(admin).isSuccess(), "后续成功不掩盖本进程已丢失日志");
        check(ThreadPoolUtil.shutdown(), "关闭等待全部任务");
        check(ThreadPoolUtil.shutdown(), "关闭可重复调用");
        try { ThreadPoolUtil.execute(() -> { }); throw new AssertionError("关闭后应拒绝"); }
        catch (RejectedExecutionException expected) { checks++; }
        System.out.println("PASS PoolSaturationTest: " + checks + " checks");
    }
    /** 不打印业务字段。 */
    private static void check(boolean value, String name) { if (!value) { throw new AssertionError(name); } checks++; }
}
