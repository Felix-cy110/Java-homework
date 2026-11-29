import com.campus.reservation.common.util.ThreadPoolUtil;
import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;

/** 继承测试的独立进程入口；断言失败也会关闭线程池，不遗留非守护线程。 */
public final class TestLauncher {
    private TestLauncher() { }
    /** 调用原测试 main，解包异常并保证后台任务收尾。 */
    public static void main(String[] args) throws Throwable {
        try {
            Class.forName(args[0]).getMethod("main", String[].class)
                    .invoke(null, (Object) Arrays.copyOfRange(args, 1, args.length));
        } catch (InvocationTargetException e) { throw e.getCause(); }
        finally {
            if (!ThreadPoolUtil.shutdown()) { throw new AssertionError("线程池未正常关闭"); }
        }
    }
}
