package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static com.example.server.config.DatabaseClockConfig.DEFAULT_CLOCK;

@Service
public class FailedAnalysisTaskService {

    private static final long REPLAY_CONFIRM_WINDOW_MS =
            Duration.ofMinutes(5).toMillis();

    private final FailedAnalysisTaskLedger ledger;
    private final AnalysisDispatchService dispatch;
    private final MediaLifecycleService lifecycle;
    private final AnalysisWorkService work;
    private final Clock clock;

    public FailedAnalysisTaskService(FailedAnalysisTaskLedger ledger,
                                     AnalysisDispatchService dispatch,
                                     MediaLifecycleService lifecycle,
                                     AnalysisWorkService work) {
        this(ledger, dispatch, lifecycle, work, DEFAULT_CLOCK);
    }

    @Autowired
    public FailedAnalysisTaskService(FailedAnalysisTaskLedger ledger,
                                     AnalysisDispatchService dispatch,
                                     MediaLifecycleService lifecycle,
                                     AnalysisWorkService work, Clock clock) {
        this.clock = clock;
        this.ledger = ledger;
        this.dispatch = dispatch;
        this.lifecycle = lifecycle;
        this.work = work;
    }

    public Long record(AnalysisTaskMsg message, long attempts, Throwable error, String brokerMessageId) {
        return ledger.record(message, (int) attempts, error, brokerMessageId);
    }

    public Long recordDiagnostic(AnalysisTaskMsg message, String brokerMessageId,
                                 String errorType, String errorMessage) {
        return ledger.recordDiagnostic(message, brokerMessageId, errorType, errorMessage);
    }

    public List<FailedAnalysisTask> latest() {
        return ledger.latest();
    }

    /**
     * 管理员重放只表示受理。已确认重放复用原回执；待确认沿现有派发未知合同；
     * 只有从未领取且确认窗口届满的旧绑定才可在媒体仍有效时换代。
     */
    public void replay(Long id) {
        FailedAnalysisTask task = ledger.require(id);
        if (FailedAnalysisTaskLedger.STATUS_REQUEUED.equals(task.getStatus())) {
            lifecycle.requireActive(task.getMediaId());
            return;
        }
        if (!FailedAnalysisTaskLedger.STATUS_FAILED.equals(task.getStatus())) {
            throw new IllegalArgumentException("该失败任务已经重放");
        }
        if (task.getMediaId() == null || task.getMediaId() == FailedAnalysisTaskLedger.UNKNOWN_MEDIA_ID
                || !AnalysisTaskMsg.isSupportedAction(task.getAction())) {
            throw new IllegalArgumentException("该记录来自非法任务消息，缺少可重放的原始参数");
        }
        var media = lifecycle.requireActive(task.getMediaId());
        if (task.getAdmissionId() == null || task.getMode() == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "无法核实原任务受理记录，该失败记录仅供诊断");
        }
        AnalysisMode mode = AnalysisMode.valueOf(task.getMode());
        if (task.getReplayAdmissionId() != null && !keepOrReplaceOldReplay(task, mode)) {
            return;
        }
        var result = dispatch.dispatchReplay(media, task.getUserGoal(), mode, task.getAction(), id,
                task.getAdmissionId());
        switch (result) {
            case ACCEPTED, RESULT -> { }
            case DUPLICATE -> throw new BusinessException(ErrorCode.CONFLICT, "相同任务正在处理中");
            case RATE_LIMITED -> throw new BusinessException(ErrorCode.RATE_LIMITED, "任务发起频率过高，请稍后重试");
            case UNKNOWN -> throw new BusinessException(ErrorCode.INTERNAL_ERROR,
                    "派发待确认，请回查任务状态", "ANALYSIS_DISPATCH_UNKNOWN");
            default -> throw new BusinessException(ErrorCode.INTERNAL_ERROR, "失败任务重放派发失败");
        }
    }

    /** @return true 表示已清理旧绑定并需要重新派发；false 表示复用原受理回执。 */
    private boolean keepOrReplaceOldReplay(FailedAnalysisTask task, AnalysisMode mode) {
        // 与消费者领取共用媒体行锁，避免确认窗口边界上的重置/领取竞争。
        return work.underMediaLock(task.getMediaId(), () -> {
            AnalysisWorkService.Work current = work.current(task.getMediaId(), task.getUserGoal(), mode);
            long now = work.now();
            if (current != null && task.getReplayAdmissionId().equals(current.admissionId)) {
                if (current.stage == TaskStage.COMPLETED) return false;
                // 重放自身失败后由新的失败行记录；原台账只保留已确认回执。
                if (current.stage != TaskStage.DEAD_LETTERED) {
                    if (current.claimed) {
                        // 已持久领取即已确认；旧台账只复用回执，不替换其执行代次。
                        return false;
                    } else if (current.pending()) {
                        if (now < current.firstClaimUntil) throw dispatchUnknown();
                    } else {
                        // 已确认但尚未领取：复用原受理回执，等待消费者接管。
                        return false;
                    }
                }
            } else {
                // 工作已被后续受理替换：只有越过原确认窗口且台账仍未确认时才允许清理旧绑定。
                if (task.getReplayRequestedAt() != null
                        && now < task.getReplayRequestedAt().atZone(clock.getZone())
                        .toInstant().toEpochMilli() + REPLAY_CONFIRM_WINDOW_MS) {
                    throw dispatchUnknown();
                }
            }
            // 条件重置失败说明另一个请求已推进该台账，复用其回执而不是启动第二次执行。
            return ledger.resetReplayBinding(task.getId(), task.getReplayAdmissionId());
        });
    }

    private static BusinessException dispatchUnknown() {
        return new BusinessException(ErrorCode.INTERNAL_ERROR,
                "派发待确认，请回查任务状态", "ANALYSIS_DISPATCH_UNKNOWN");
    }
}
