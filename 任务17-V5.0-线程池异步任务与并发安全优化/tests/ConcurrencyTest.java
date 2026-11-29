import com.campus.reservation.common.Result;
import com.campus.reservation.common.util.BusinessLock;
import com.campus.reservation.dao.*;
import com.campus.reservation.entity.*;
import com.campus.reservation.enums.*;
import com.campus.reservation.service.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntFunction;

/** 多用户同时进入真实服务，验证校验—保存事务、DAO副本和失败补偿；只在隔离目录执行。 */
public final class ConcurrencyTest {
    private static int checks;
    private static final int USERS = 20;

    /** 同步起跑的真实线程，Future异常会让测试失败，不使用概率性的 sleep 碰撞。 */
    static <T> List<T> race(int count, IntFunction<T> action) throws Exception {
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        List<FutureTask<T>> jobs = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) {
                final int index = i;
                FutureTask<T> job = new FutureTask<>(() -> { ready.countDown(); start.await(); return action.apply(index); });
                Thread thread = new Thread(job, "simulated-user-" + i);
                jobs.add(job); threads.add(thread); thread.start();
            }
            if (!ready.await(10, TimeUnit.SECONDS)) { throw new AssertionError("并发用户未就绪"); }
            start.countDown();
            List<T> values = new ArrayList<>();
            for (FutureTask<T> job : jobs) { values.add(job.get(20, TimeUnit.SECONDS)); }
            return values;
        } finally {
            start.countDown();
            for (Thread thread : threads) { thread.interrupt(); thread.join(1000); }
        }
    }

    /** 保留原规则：允许多个 PENDING 申请，但同一可用资源只能审核通过一次。 */
    public static void main(String[] args) throws Exception {
        UserService users = UserServiceImpl.getInstance();
        ResourceService resources = ResourceServiceImpl.getInstance();
        ReserveRecordService reserves = ReserveRecordServiceImpl.getInstance();
        users.initializeDefaultAdministrator();
        User admin = users.loginUser("admin", "123456").getData();
        List<User> students = new ArrayList<>();
        for (int i = 0; i < USERS; i++) { students.add(users.registerUser("concurrent_" + i, "Demo-123456").getData()); }
        List<Result<User>> duplicate = race(USERS, i -> users.registerUser("same_account", "Demo-123456"));
        check(duplicate.stream().filter(Result::isSuccess).count() == 1, "同名注册仅一次成功");
        List<Result<CampusResource>> additions = race(USERS, i -> resources.addResource(admin, "教室" + i, "教室", "A"));
        check(additions.stream().allMatch(Result::isSuccess), "并发新增资源均保存");
        check(DaoFactory.getResourceDao().findAll().size() == USERS, "资源无丢失更新");
        CampusResource room = additions.get(0).getData();
        LocalDateTime start = LocalDateTime.now().plusDays(20), end = start.plusHours(1);
        List<Result<ReserveRecord>> applications = race(USERS,
                i -> reserves.submitReservation(students.get(i), room.getId(), start, end, "并发演示"));
        check(applications.stream().allMatch(Result::isSuccess), "原规则允许多个待审申请");
        check(DaoFactory.getReserveRecordDao().findAll().size() == USERS, "并发申请全部保存");
        List<Result<ReserveRecord>> decisions = race(USERS,
                i -> reserves.auditReservation(admin, applications.get(i).getData().getRecordId(), ReserveStatus.PASS, ""));
        check(decisions.stream().filter(Result::isSuccess).count() == 1, "同资源并发审核仅一次通过");
        List<ReserveRecord> rows = DaoFactory.getReserveRecordDao().findAll();
        check(rows.stream().filter(r -> r.getStatus() == ReserveStatus.PASS).count() == 1, "无冲突PASS记录");
        check(rows.stream().filter(r -> r.getStatus() == ReserveStatus.PENDING).count() == USERS - 1, "失败审核保持原待审状态");
        check("OCCUPIED".equals(DaoFactory.getResourceDao().findById(room.getId()).get().getStatus()), "资源占用与PASS一致");
        ReserveRecord winner = rows.stream().filter(r -> r.getStatus() == ReserveStatus.PASS).findFirst().get();
        User owner = users.findUserByUsername(winner.getApplicantUsername()).getData();
        List<Result<ReserveRecord>> cancellations = race(USERS, i -> reserves.cancelReservation(owner, winner.getRecordId()));
        check(cancellations.stream().filter(Result::isSuccess).count() == 1, "同一记录取消只流转一次");
        check("AVAILABLE".equals(DaoFactory.getResourceDao().findById(room.getId()).get().getStatus()), "取消后释放资源");

        // 不同资源的事务共享同一边界，不会由旧集合覆盖另一事务新增的记录。
        List<ReserveRecord> independent = new ArrayList<>();
        for (int i = 1; i < USERS; i++) {
            independent.add(reserves.submitReservation(students.get(i), additions.get(i).getData().getId(), start, end, "独立").getData());
        }
        List<Result<ReserveRecord>> independentAudits = race(independent.size(),
                i -> reserves.auditReservation(admin, independent.get(i).getRecordId(), ReserveStatus.PASS, ""));
        check(independentAudits.stream().allMatch(Result::isSuccess), "不同资源并发审核均成功");
        check(DaoFactory.getReserveRecordDao().findAll().stream().filter(r -> r.getStatus() == ReserveStatus.PASS).count() == USERS - 1,
                "不同事务无丢失更新");

        // 返回实体及传入实体都不能成为绕过DAO同步的共享写入口。
        CampusResource leaked = DaoFactory.getResourceDao().findById(room.getId()).get();
        leaked.setStatus("DISABLED"); leaked.setName("外部修改");
        check(!"DISABLED".equals(DaoFactory.getResourceDao().findById(room.getId()).get().getStatus()), "查询资源深拷贝");
        User userCopy = DaoFactory.getUserDao().findByUsername(students.get(0).getUsername()).get();
        userCopy.setRole("admin");
        check("student".equals(DaoFactory.getUserDao().findByUsername(students.get(0).getUsername()).get().getRole()), "查询账号深拷贝");
        ReserveRecord reserveCopy = DaoFactory.getReserveRecordDao().findByRecordId(winner.getRecordId()).get();
        reserveCopy.setStatus(ReserveStatus.PASS);
        check(DaoFactory.getReserveRecordDao().findByRecordId(winner.getRecordId()).get().getStatus() == ReserveStatus.CANCEL, "查询预约深拷贝");
        CampusResource input = new CampusResource("manual-copy", "副本资源", "教室", "AVAILABLE", "A");
        DaoFactory.getResourceDao().insert(input); input.setName("外部修改");
        check("副本资源".equals(DaoFactory.getResourceDao().findById("manual-copy").get().getName()), "保存隔离传入实体");

        // 资源删除与审核竞态只能形成一个合法终态，不能留下指向已删资源的 PASS。
        CampusResource contested = resources.addResource(admin, "删除竞态", "教室", "A").getData();
        ReserveRecord contestedRecord = reserves.submitReservation(students.get(0), contested.getId(), start, end, "").getData();
        List<Boolean> raceResults = race(2, i -> i == 0
                ? resources.deleteResource(admin, contested.getId()).isSuccess()
                : reserves.auditReservation(admin, contestedRecord.getRecordId(), ReserveStatus.PASS, "").isSuccess());
        check(raceResults.stream().filter(Boolean::booleanValue).count() == 1, "删除与通过仅一方成功");
        verifyLinks();

        // 故障发生在跨文件保存的第二步，资源文件必须恢复；失败后锁仍可使用。
        CampusResource rollback = resources.addResource(admin, "补偿", "教室", "A").getData();
        ReserveRecord pending = reserves.submitReservation(students.get(0), rollback.getId(), start, end, "").getData();
        byte[] beforeResources = Files.readAllBytes(Paths.get("resource.txt"));
        Path recordFile = Paths.get("reserve.txt"), saved = Paths.get("reserve-before-test.txt");
        Files.move(recordFile, saved); Files.createDirectory(recordFile); Files.write(recordFile.resolve("occupied"), new byte[] {1});
        try {
            check(!reserves.auditReservation(admin, pending.getRecordId(), ReserveStatus.PASS, "").isSuccess(), "写盘失败返回失败");
            check(Arrays.equals(beforeResources, Files.readAllBytes(Paths.get("resource.txt"))), "第二步失败补偿资源文件");
            check(DaoFactory.getReserveRecordDao().findByRecordId(pending.getRecordId()).get().getStatus() == ReserveStatus.PENDING,
                    "失败不发布预约状态");
        } finally { Files.delete(recordFile.resolve("occupied")); Files.delete(recordFile); Files.move(saved, recordFile); }
        check(reserves.auditReservation(admin, pending.getRecordId(), ReserveStatus.PASS, "").isSuccess(), "恢复后正常保存");

        // 聚合和多种DAO读写同时执行，所有快照必须可遍历，不发生并发修改异常。
        List<Boolean> mixed = race(12, i -> {
            if (i % 3 == 0) { return resources.addResource(admin, "混合" + i, "教室", "A").isSuccess(); }
            for (int n = 0; n < 30; n++) {
                if (!reserves.queryResourceStatistics(admin).isSuccess()
                        || !reserves.queryStatusStatistics(admin).isSuccess()
                        || !reserves.queryUserStatistics(admin).isSuccess()
                        || !reserves.queryHotResources(admin, 5).isSuccess()) { return false; }
            }
            return true;
        });
        check(mixed.stream().allMatch(Boolean::booleanValue), "并发报表与写入稳定");
        verifyLinks();
        for (String file : new String[] {"user.txt", "resource.txt", "reserve.txt"}) {
            List<String> fileRows = Files.readAllLines(Paths.get(file), StandardCharsets.UTF_8);
            check(fileRows.stream().map(line -> line.split("\t", -1)[0]).distinct().count() == fileRows.size(), "持久化主键唯一");
        }
        System.out.println("PASS ConcurrencyTest: " + checks + " checks; users=" + USERS + "; reservations=" + DaoFactory.getReserveRecordDao().findAll().size());
    }

    /** 在同一快照边界核对真实业务关联，而不是只检查集合条数。 */
    private static void verifyLinks() throws Exception {
        synchronized (BusinessLock.MONITOR) {
            for (ReserveRecord record : DaoFactory.getReserveRecordDao().findAll()) {
                if (record.getStatus() == ReserveStatus.PASS) {
                    check(DaoFactory.getResourceDao().findById(record.getResourceId())
                            .filter(r -> "OCCUPIED".equals(r.getStatus())).isPresent(), "PASS关联存在且资源占用");
                }
            }
        }
    }

    /** 不输出业务字段及密码，失败只显示约束名。 */
    private static void check(boolean condition, String message) { if (!condition) { throw new AssertionError(message); } checks++; }
}
