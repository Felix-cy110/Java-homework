package com.campus.reservation.common.util;

/** 业务数据共同的可重入监视器，覆盖跨DAO校验、保存和补偿，避免多个锁的顺序死锁。 */
public final class BusinessLock {
    public static final Object MONITOR = new Object();

    /** 锁工具不可实例化；日志使用独立锁，不占用业务事务锁。 */
    private BusinessLock() { }
}
