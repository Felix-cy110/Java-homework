import com.campus.reservation.dao.*;
import com.campus.reservation.entity.*;
import com.campus.reservation.enums.ReserveStatus;
import java.nio.file.*;
import java.util.*;

/** 新JVM重载上次并发场景的真实输出，检查内存/磁盘数量和资源预约关联。 */
public final class ConcurrencyRestartTest {
    /** 参数为 business 或 logs，每次由调度器提供对应隔离目录。 */
    public static void main(String[] args) throws Exception {
        if ("logs".equals(args[0])) {
            List<OperationLogRecord> logs = DaoFactory.getOperationLogDao().findAll().getData();
            if (logs == null || logs.size() != 83) { throw new AssertionError("重启异步日志不完整"); }
            System.out.println("PASS concurrent log restart: 83 records");
        } else {
            List<ReserveRecord> records = DaoFactory.getReserveRecordDao().findAll();
            if (records.size() != 41 || records.size() != Files.readAllLines(Paths.get("reserve.txt")).size()) {
                throw new AssertionError("重启预约数量不一致");
            }
            for (ReserveRecord record : records) {
                if (record.getStatus() == ReserveStatus.PASS && !DaoFactory.getResourceDao().findById(record.getResourceId())
                        .filter(r -> "OCCUPIED".equals(r.getStatus())).isPresent()) { throw new AssertionError("重启关联错误"); }
                if (!DaoFactory.getUserDao().findByUsername(record.getApplicantUsername()).isPresent()) { throw new AssertionError("申请人丢失"); }
            }
            System.out.println("PASS concurrent business restart: " + records.size() + " records");
        }
    }
}
