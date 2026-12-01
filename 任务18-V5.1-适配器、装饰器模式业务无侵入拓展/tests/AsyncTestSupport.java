import com.campus.reservation.common.util.ThreadPoolUtil;
import com.campus.reservation.common.Result;
import com.campus.reservation.dao.OperationLogDao;
import com.campus.reservation.entity.OperationLogRecord;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 测试侧显式等待异步边界，正式菜单不调用该辅助类。 */
public final class AsyncTestSupport {
    private AsyncTestSupport() { }
    /** 超时直接失败，不把尚未完成误判为日志内容错误。 */
    public static void drain() {
        try {
            if (!ThreadPoolUtil.awaitIdle(15, TimeUnit.SECONDS)) { throw new AssertionError("后台任务超时"); }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    /** 迁移测试在日志完成后核对内容。 */
    public static Result<List<OperationLogRecord>> logs(OperationLogDao dao) { drain(); return dao.findAll(); }
}
