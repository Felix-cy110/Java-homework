import com.campus.reservation.common.*;
import com.campus.reservation.common.util.*;
import com.campus.reservation.controller.*;
import com.campus.reservation.dao.*;
import com.campus.reservation.entity.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

/** 使用锁和闩锁人为阻塞后台任务，确定性验证主流程及时返回和结果完整。 */
public final class AsyncTaskTest {
    private static int checks;

    /** 不把真实业务文件或慢机器上的偶然时间差当测试依据。 */
    public static void main(String[] args) throws Exception {
        UserController users = new UserController(); users.initializeDefaultAdministrator();
        ResourceController resources = new ResourceController();
        ReserveController reserves = new ReserveController();
        OperationLogDao dao = DaoFactory.getOperationLogDao();
        User admin;
        synchronized (dao) {
            FutureTask<User> business = new FutureTask<>(() -> {
                User actor = users.loginUser("admin", "123456").getData();
                if (!resources.addResource(actor, "后台写入被阻塞", "教室", "A").isSuccess()) { throw new AssertionError("业务失败"); }
                return actor;
            });
            Thread caller = new Thread(business, "business-caller"); caller.start();
            // 后台线程被日志DAO监视器阻塞，调用线程仍完成两次真实业务。
            admin = business.get(3, TimeUnit.SECONDS); caller.join(1000);
            check(admin != null, "慢日志不阻塞登录和新增资源");
            check(dao.findAll().getData().isEmpty(), "日志等待写入时不伪称已落盘");
            check(new OperationLogController().queryAllLogs(admin).getMsg().contains("后台日志"), "日志查询提示后台尚未完成");
        }
        AsyncTestSupport.drain();
        check(dao.findAll().getData().size() == 2, "解除阻塞后两条日志完整保存");
        check(Files.readAllLines(Paths.get("operation_log.txt")).size() == 2, "磁盘与内存一致");

        List<Boolean> logins = ConcurrencyTest.race(80, i -> users.loginUser("admin", "123456").isSuccess());
        check(logins.stream().allMatch(Boolean::booleanValue), "并发登录均成功");
        AsyncTestSupport.drain();
        List<OperationLogRecord> records = dao.findAll().getData();
        check(records.size() == 82, "并发异步日志无丢失");
        check(records.stream().map(OperationLogRecord::getLogId).distinct().count() == 82, "日志ID不重复");
        List<String> lines = Files.readAllLines(Paths.get("operation_log.txt"), StandardCharsets.UTF_8);
        check(lines.size() == 82 && lines.stream().allMatch(line -> line.split("\t", -1).length == 8), "日志不覆盖不粘连");
        check(lines.stream().noneMatch(line -> line.contains("123456")), "并发日志脱敏");

        CountDownLatch workers = new CountDownLatch(2), release = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) {
            ThreadPoolUtil.submit(() -> { workers.countDown(); release.await(); return null; });
        }
        check(workers.await(3, TimeUnit.SECONDS), "后台工作线程已被占用");
        Future<Result<List<ResourceStatDTO>>> report;
        Future<Result<List<StatusStatDTO>>> denied;
        try {
            report = reserves.queryResourceStatisticsAsync(admin);
            User student = new User("student", "demo", "student", LocalDateTime.now());
            denied = reserves.queryStatusStatisticsAsync(student);
            student.setRole("admin");
            check(!report.isDone(), "报表排队时立即返回Future");
            check(resources.queryResources(admin, "").isSuccess(), "后台繁忙仍可继续查询业务");
            check(resources.addResource(admin, "后台计算期间操作", "教室", "A").isSuccess(), "核心业务没有被改为异步排队");
        } finally { release.countDown(); }
        check(report.get(5, TimeUnit.SECONDS).isSuccess(), "资源报表后台完成");
        check(!denied.get(5, TimeUnit.SECONDS).isSuccess(), "异步身份快照不能被改角色绕过");
        check(reserves.queryHotResourcesAsync(admin, 0).get(5, TimeUnit.SECONDS).getMsg().contains("正整数"), "后台保留非法TOP校验");
        check(reserves.queryUserStatisticsAsync(admin).get(5, TimeUnit.SECONDS).isSuccess(), "异步用户统计");
        check(reserves.queryStatusStatisticsAsync(admin).get(5, TimeUnit.SECONDS).getData().size() == 4, "异步状态零值完整");
        check(!reserves.queryResourceStatisticsAsync(null).get(5, TimeUnit.SECONDS).isSuccess(), "空身份报表拒绝");
        Future<String> failed = ThreadPoolUtil.submit(() -> { throw new IllegalStateException("演示异常"); });
        try { failed.get(5, TimeUnit.SECONDS); throw new AssertionError("异常任务应失败"); }
        catch (ExecutionException expected) { check(expected.getCause() instanceof IllegalStateException, "Future保留后台异常"); }
        check(ThreadPoolUtil.submit(() -> Thread.currentThread().getName()).get(5, TimeUnit.SECONDS).startsWith("campus-worker-"),
                "任务异常后线程池仍工作且不在调用线程执行");
        AsyncTestSupport.drain();
        System.out.println("PASS AsyncTaskTest: " + checks + " checks; logs=" + dao.findAll().getData().size());
    }

    /** 仅输出约束名称。 */
    private static void check(boolean value, String name) { if (!value) { throw new AssertionError(name); } checks++; }
}
