"""按真实提示逐步输入；仅测试侧刷新并等待异步结果，不在正式程序插入等待。"""
import re
import subprocess
import threading
import time
from pathlib import Path

PROMPT = re.compile(r'请选择：|请输入[^\n：]*：')


def run_console(command, cwd, lines, reports=False, logs=False):
    """对报表轮询回车直到显示完成；对日志等待隔离文件追加后验证查询。"""
    process = subprocess.Popen(command, cwd=cwd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True, encoding='utf-8', bufsize=1)
    output = []
    changed = threading.Condition()

    def read():
        while True:
            ch = process.stdout.read(1)
            with changed:
                if not ch:
                    changed.notify_all()
                    return
                output.append(ch)
                changed.notify_all()

    reader = threading.Thread(target=read, daemon=True)
    reader.start()

    def wait_prompt(start):
        deadline = time.monotonic() + 10
        with changed:
            while not PROMPT.search(''.join(output[start:])) and process.poll() is None:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise AssertionError('等待输入提示超时')
                changed.wait(min(remaining, .1))
        return ''.join(output[start:])

    def send(line):
        start = len(output)
        process.stdin.write(line + '\n')
        process.stdin.flush()
        return wait_prompt(start)

    def count_logs():
        path = Path(cwd) / 'operation_log.txt'
        return len(path.read_text(encoding='utf-8').splitlines()) if path.is_file() else 0

    try:
        wait_prompt(0)
        for line in lines:
            if process.poll() is not None:
                break
            entering_password = ''.join(output).endswith('请输入密码：')
            old_logs = count_logs() if logs else 0
            new_output = send(line)
            if logs and entering_password and '登录成功' in new_output:
                deadline = time.monotonic() + 5
                # 损坏文件的错误也属于合法输出，不等待其产生新行。
                log_path = Path(cwd) / 'operation_log.txt'
                broken = log_path.exists() and any(len(row.split('\t')) != 8
                        for row in log_path.read_text().splitlines() if row)
                while not broken and count_logs() <= old_logs:
                    if time.monotonic() >= deadline:
                        raise AssertionError('异步登录日志未落盘')
                    time.sleep(.01)
            if logs and line == '13':
                deadline = time.monotonic() + 5
                while '后台日志尚在写入' in new_output:
                    if time.monotonic() >= deadline:
                        raise AssertionError('日志查询一直未完成')
                    time.sleep(.01)
                    new_output = send('13')
            if reports and '统计任务已提交' in new_output:
                deadline = time.monotonic() + 5
                while not any(marker in new_output for marker in
                              ['资源预约统计报表：', '热门资源 TOP ', '用户预约统计报表：',
                               '全局预约状态汇总：', '统计失败：']):
                    if time.monotonic() >= deadline:
                        raise AssertionError('异步报表刷新超时')
                    time.sleep(.01)
                    new_output = send('')
        process.stdin.close()
        process.wait(timeout=20)
        reader.join(timeout=2)
        return subprocess.CompletedProcess(command, process.returncode, ''.join(output), '')
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()
        process.stdout.close()
