package com.campus.reservation.controller;

import com.campus.reservation.common.util.ThreadPoolUtil;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Callable;
import com.campus.reservation.entity.ReserveRecord;
import com.campus.reservation.enums.ReserveStatus;
import com.campus.reservation.common.Result;
import com.campus.reservation.entity.User;
import com.campus.reservation.entity.ResourceStatDTO;
import com.campus.reservation.entity.UserStatDTO;
import com.campus.reservation.entity.StatusStatDTO;
import com.campus.reservation.service.ReserveRecordService;
import com.campus.reservation.service.ReserveRecordServiceImpl;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;

/** 预约控制器：经反射切面调用服务，转发预约请求，保持原状态机和持久化事务边界。 */
public class ReserveController extends ControllerSupport {
    private final ReserveRecordService reserveService;

    /** 获取预约服务单例，不直接获取 DAO。 */
    public ReserveController() throws IOException {
        reserveService = ReserveRecordServiceImpl.getInstance();
    }

    /** 转发申请，时间冲突和申请人权限由服务判断。 */
    public Result<ReserveRecord> submitReservation(User user, String resourceId,
            LocalDateTime start, LocalDateTime end, String remark) {
        return invoke(reserveService, "submitReservation", new Class<?>[] {User.class, String.class, LocalDateTime.class, LocalDateTime.class, String.class}, user, user, resourceId, start, end, remark);
    }

    /** 转发当前学生的预约查询。 */
    public Result<List<ReserveRecord>> queryMyReservations(User user) {
        return invoke(reserveService, "queryMyReservations", new Class<?>[] {User.class}, user, user);
    }

    /** 转发管理员的全部预约查询。 */
    public Result<List<ReserveRecord>> queryAllReservations(User user) {
        return invoke(reserveService, "queryAllReservations", new Class<?>[] {User.class}, user, user);
    }

    /** 转发待审核查询，不在控制器中筛选集合。 */
    public Result<List<ReserveRecord>> queryPendingReservations(User user) {
        return invoke(reserveService, "queryPendingReservations", new Class<?>[] {User.class}, user, user);
    }

    /** 转发可选筛选条件，空条件的含义由服务保留。 */
    public Result<List<ReserveRecord>> filterReservations(User user, String resourceId,
            String applicant, ReserveStatus status) {
        return invoke(reserveService, "filterReservations", new Class<?>[] {User.class, String.class, String.class, ReserveStatus.class}, user, user, resourceId, applicant, status);
    }

    /** 转发审核，不在控制器中更新状态或审核时间。 */
    public Result<ReserveRecord> auditReservation(User user, String recordId,
            ReserveStatus decision, String rejectReason) {
        return invoke(reserveService, "auditReservation", new Class<?>[] {User.class, String.class, ReserveStatus.class, String.class}, user, user, recordId, decision, rejectReason);
    }

    /** 转发取消，保留用户确认的按状态判断规则。 */
    public Result<ReserveRecord> cancelReservation(User user, String recordId) {
        return invoke(reserveService, "cancelReservation", new Class<?>[] {User.class, String.class}, user, user, recordId);
    }

    /** 转发统计请求：按资源汇总预约数量与通过率。权限和聚合由服务处理。 */
    public Result<List<ResourceStatDTO>> queryResourceStatistics(User user) {
        return invoke(reserveService, "queryResourceStatistics", new Class<?>[] {User.class}, user, user);
    }

    /** 转发统计请求：按通过数量降序查询前 N 个资源。权限和聚合由服务处理。 */
    public Result<List<ResourceStatDTO>> queryHotResources(User user, int topN) {
        return invoke(reserveService, "queryHotResources", new Class<?>[] {User.class, int.class}, user, user, topN);
    }

    /** 转发统计请求：按申请人汇总总提交、通过和驳回数量。权限和聚合由服务处理。 */
    public Result<List<UserStatDTO>> queryUserStatistics(User user) {
        return invoke(reserveService, "queryUserStatistics", new Class<?>[] {User.class}, user, user);
    }

    /** 转发统计请求：查询全部四种状态的实时总数。权限和聚合由服务处理。 */
    public Result<List<StatusStatDTO>> queryStatusStatistics(User user) {
        return invoke(reserveService, "queryStatusStatistics", new Class<?>[] {User.class}, user, user);
    }
    /** 后台资源报表；提交前复制调用身份，防止排队期间外部修改角色。 */
    public Future<Result<List<ResourceStatDTO>>> queryResourceStatisticsAsync(User user) {
        User actor = copyActor(user);
        return submitReport(() -> queryResourceStatistics(actor));
    }

    /** 后台热度报表，TOP数和权限仍由原服务校验。 */
    public Future<Result<List<ResourceStatDTO>>> queryHotResourcesAsync(User user, int topN) {
        User actor = copyActor(user);
        return submitReport(() -> queryHotResources(actor, topN));
    }

    /** 后台用户统计，不新增业务规则。 */
    public Future<Result<List<UserStatDTO>>> queryUserStatisticsAsync(User user) {
        User actor = copyActor(user);
        return submitReport(() -> queryUserStatistics(actor));
    }

    /** 后台状态统计，快照时点为任务实际执行时。 */
    public Future<Result<List<StatusStatDTO>>> queryStatusStatisticsAsync(User user) {
        User actor = copyActor(user);
        return submitReport(() -> queryStatusStatistics(actor));
    }

    /** 饱和或关闭时返回已经完成的失败结果，不在调用线程退回执行统计。 */
    private <T> Future<Result<T>> submitReport(Callable<Result<T>> action) {
        try {
            return ThreadPoolUtil.submit(action);
        } catch (RejectedExecutionException e) {
            FutureTask<Result<T>> failed = new FutureTask<>(
                    () -> Result.fail("统计失败：后台任务繁忙或已关闭，请稍后重试。"));
            failed.run();
            return failed;
        }
    }

    /** 身份对象只包含不可变字段，复制后交后台独立使用。 */
    private User copyActor(User user) {
        return user == null ? null : new User(user.getUsername(), user.getPassword(),
                user.getRole(), user.getRegisterTime());
    }

}
