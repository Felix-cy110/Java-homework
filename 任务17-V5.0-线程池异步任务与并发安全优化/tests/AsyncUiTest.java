import com.campus.reservation.SystemMain;
import com.campus.reservation.common.util.ThreadPoolUtil;
import com.campus.reservation.service.UserServiceImpl;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** 用管道操作真实控制台，在后台被阻塞时验证菜单响应及退出登录后的结果隔离。 */
public final class AsyncUiTest {
    private static final ByteArrayOutputStream OUTPUT = new ByteArrayOutputStream();
    private static PipedOutputStream input;
    private static int checks;

    /** 不依赖人工键入速度，逐次等待下一条提示；超时判为主流程被阻塞。 */
    public static void main(String[] args) throws Exception {
        UserServiceImpl.getInstance().initializeDefaultAdministrator();
        UserServiceImpl.getInstance().registerUser("ui_student", "Demo-123456");
        CountDownLatch busy = new CountDownLatch(2), release = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) { ThreadPoolUtil.submit(() -> { busy.countDown(); release.await(); return null; }); }
        if (!busy.await(3, TimeUnit.SECONDS)) { throw new AssertionError("后台未就绪"); }
        InputStream originalIn = System.in; PrintStream originalOut = System.out;
        PipedInputStream pipe = new PipedInputStream(); input = new PipedOutputStream(pipe);
        System.setIn(pipe); System.setOut(new PrintStream(OUTPUT, true, "UTF-8"));
        FutureTask<Void> main = new FutureTask<>(() -> { SystemMain.main(new String[0]); return null; });
        Thread ui = new Thread(main, "console-main-test"); ui.start();
        try {
            waitFor(0, "请选择：");
            send("1", "请输入账号："); send("admin", "请输入密码："); send("123456", "请选择：");
            for (int i = 0; i < 8; i++) { check(send("9", "请选择：").contains("统计任务已提交"), "后台忙时仍可提交报表"); }
            check(send("9", "请选择：").contains("待查看报表过多"), "报表积压有界并友好提示");
            send("2", "请输入资源名称关键词（可留空）：");
            check(send("", "请选择：").contains("暂无符合条件"), "后台阻塞时主菜单仍能查询");
            check(send("back", "请选择：").contains("已退出登录"), "后台阻塞时能退出登录");
            send("1", "请输入账号："); send("ui_student", "请输入密码："); send("Demo-123456", "请选择：");
            int studentStart = text().length();
            release.countDown(); AsyncTestSupport.drain();
            send("1", "请选择：");
            check(!text().substring(studentStart).contains("资源预约统计报表"), "旧管理员结果不泄露到学生会话");
            send("back", "请选择：");
            send("0", "程序已退出。"); main.get(5, TimeUnit.SECONDS);
            check(!ui.isAlive(), "主程序及后台完整收尾");
        } finally {
            release.countDown(); input.close();
            ui.join(6000); System.setIn(originalIn); System.setOut(originalOut);
        }
        System.out.println("PASS AsyncUiTest: " + checks + " checks");
    }

    /** 发送一行并只匹配本次输入后的输出，避免误用旧菜单提示。 */
    private static String send(String line, String expected) throws Exception {
        int start = text().length();
        input.write((line + "\n").getBytes(StandardCharsets.UTF_8)); input.flush();
        waitFor(start, expected); return text().substring(start);
    }
    /** 用明确的输出条件等待，绝不将超过时限当作通过。 */
    private static void waitFor(int start, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!text().substring(start).contains(expected)) {
            if (System.nanoTime() >= deadline) { throw new AssertionError("界面未及时返回提示：" + expected); }
            Thread.sleep(5);
        }
    }
    /** ByteArrayOutputStream 的同步副本用于安全读取测试输出。 */
    private static String text() throws UnsupportedEncodingException { return OUTPUT.toString("UTF-8"); }
    /** 断言仅包含场景名。 */
    private static void check(boolean value, String name) { if (!value) { throw new AssertionError(name); } checks++; }
}
