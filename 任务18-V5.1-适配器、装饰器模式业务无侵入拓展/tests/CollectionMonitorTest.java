import com.campus.reservation.dao.DaoFactory;
import com.campus.reservation.dao.OperationLogDao;
import com.campus.reservation.dao.ReserveRecordDao;
import com.campus.reservation.dao.ResourceDao;
import com.campus.reservation.dao.UserDao;
import com.campus.reservation.entity.CampusResource;
import com.campus.reservation.entity.OperationLogRecord;
import com.campus.reservation.entity.ReserveRecord;
import com.campus.reservation.entity.User;
import com.campus.reservation.enums.ReserveStatus;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** 在隔离目录验证集合监视器真实生效、写盘后锁身份稳定及失败不清空缓存。 */
public final class CollectionMonitorTest {
    private static int checks;

    /** 测试允许受检异常，失败由Future传回测试线程，不吞掉后台错误。 */
    @FunctionalInterface
    private interface Action { void run() throws Exception; }

    /** 覆盖三个业务DAO全部公开读写入口，以及日志查重、追加和快照读取。 */
    public static void main(String[] args) throws Exception {
        UserDao users = DaoFactory.getUserDao();
        ResourceDao resources = DaoFactory.getResourceDao();
        ReserveRecordDao reservations = DaoFactory.getReserveRecordDao();
        LocalDateTime now = LocalDateTime.now();
        User user = new User("monitor-demo", "Demo123456", "student", now);
        CampusResource resource = new CampusResource("monitor-room", "测试教室", "教室", "AVAILABLE", "A1");
        ReserveRecord reservation = new ReserveRecord("monitor-reservation", resource.getId(),
                user.getUsername(), now, now.plusDays(10), now.plusDays(10).plusHours(1), ReserveStatus.PENDING, "测试");
        verifyBusinessDao(users, "user.txt", Arrays.asList(
                () -> users.findAll(), () -> users.findByUsername(user.getUsername()),
                () -> users.insert(user), () -> users.update(user),
                () -> users.saveAll(users.findAll()), () -> users.delete(user.getUsername())),
                () -> users.saveAll(new ArrayList<User>()), () -> users.insert(user));
        verifyBusinessDao(resources, "resource.txt", Arrays.asList(
                () -> resources.findAll(), () -> resources.findById(resource.getId()),
                () -> resources.insert(resource), () -> resources.update(resource),
                () -> resources.saveAll(resources.findAll()), () -> resources.delete(resource.getId())),
                () -> resources.saveAll(new ArrayList<CampusResource>()), () -> resources.insert(resource));
        verifyBusinessDao(reservations, "reserve.txt", Arrays.asList(
                () -> reservations.findAll(), () -> reservations.findByRecordId(reservation.getRecordId()),
                () -> reservations.insert(reservation), () -> reservations.update(reservation),
                () -> reservations.saveAll(reservations.findAll()), () -> reservations.delete(reservation.getRecordId())),
                () -> reservations.saveAll(new ArrayList<ReserveRecord>()), () -> reservations.insert(reservation));

        OperationLogDao logs = DaoFactory.getOperationLogDao();
        Object monitor = monitor(logs);
        OperationLogRecord record = new OperationLogRecord("monitor-log", "demo", now,
                "demo.method", "测试日志", "无敏感参数", "成功", "");
        blockedByCollection(monitor, () -> check(logs.save(record).isSuccess(), "日志保存成功"));
        byte[] before = Files.readAllBytes(Paths.get("operation_log.txt"));
        blockedByCollection(monitor, () -> check(!logs.save(record).isSuccess(), "重复日志拒绝"));
        check(Arrays.equals(before, Files.readAllBytes(Paths.get("operation_log.txt"))), "重复日志不修改文件");
        blockedByCollection(monitor, () -> check(logs.findAll().getData().size() == 1, "日志快照完整"));
        check(monitor == monitor(logs), "日志集合身份稳定");
        System.out.println("PASS CollectionMonitorTest: " + checks + " checks; all four DAO collection monitors verified");
    }

    /** 每次修改后继续检查旧监视器仍能保护下一操作，防止替换List使锁失效。 */
    private static void verifyBusinessDao(Object dao, String filename, List<Action> actions,
            Action failingSave, Action restore) throws Exception {
        Object monitor = monitor(dao);
        for (Action action : actions) {
            blockedByCollection(monitor, action);
            check(monitor == monitor(dao), "业务DAO集合身份稳定");
        }
        restore.run();
        List<?> before = new ArrayList<>((List<?>) monitor);
        byte[] fileBefore = Files.readAllBytes(Paths.get(filename));
        Path file = Paths.get(filename), backup = Paths.get(filename + ".monitor-backup");
        // 仅测试工作目录制造写入故障，随后恢复原文件；正式数据从不参与此测试。
        Files.move(file, backup);
        Files.createDirectory(file);
        Path occupied = file.resolve("occupied");
        Files.write(occupied, new byte[] {1});
        try {
            try {
                failingSave.run();
                throw new AssertionError("故障文件应保存失败");
            } catch (IOException expected) {
                check(monitor == monitor(dao), "保存失败不更换锁");
                check(before.equals(monitor), "保存失败保留原缓存");
            }
        } finally {
            Files.delete(occupied);
            Files.delete(file);
            Files.move(backup, file);
        }
        check(Arrays.equals(fileBefore, Files.readAllBytes(file)), "故障测试恢复原文件");
        blockedByCollection(monitor, actions.get(0));
        check(monitor == monitor(dao), "异常后集合锁仍可用");
    }

    /** 反射只用于测试锁身份，不向生产代码添加测试接口或打印实体字段。 */
    private static Object monitor(Object dao) throws Exception {
        Field field = dao.getClass().getDeclaredField("items");
        check(Modifier.isFinal(field.getModifiers()), "集合引用必须固定");
        field.setAccessible(true);
        return field.get(dao);
    }

    /** 用JVM阻塞信息确认操作实际等待集合锁，不以短暂未完成来猜测线程安全。 */
    private static void blockedByCollection(Object monitor, Action action) throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> { action.run(); return null; });
        Thread worker = new Thread(task, "collection-monitor-test");
        try {
            synchronized (monitor) {
                worker.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                boolean blocked = false;
                while (System.nanoTime() < deadline && !task.isDone()) {
                    ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(worker.getId());
                    if (info != null && info.getThreadState() == Thread.State.BLOCKED
                            && info.getLockInfo() != null
                            && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor)) {
                        blocked = true;
                        break;
                    }
                    Thread.sleep(1);
                }
                check(blocked, "DAO操作必须等待集合本身的监视器");
            }
            task.get(5, TimeUnit.SECONDS);
            check(task.isDone(), "释放集合锁后操作完成");
        } finally {
            worker.interrupt();
            worker.join(5000);
            check(!worker.isAlive(), "测试线程已退出无死锁");
        }
    }

    /** 仅输出约束名称，避免把账号凭据或记录内容写入测试日志。 */
    private static synchronized void check(boolean condition, String message) {
        if (!condition) { throw new AssertionError(message); }
        checks++;
    }
}
