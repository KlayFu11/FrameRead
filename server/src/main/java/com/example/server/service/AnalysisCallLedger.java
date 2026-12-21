package com.example.server.service;

import com.example.server.entity.AnalysisModelCall;
import com.example.server.mapper.AnalysisModelCallMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;

import static com.example.server.config.DatabaseClockConfig.DEFAULT_CLOCK;

/**
 * 外发调用的持久身份与结算事实。
 *
 * <p>登记发生在实际外发之前，结算按调用身份幂等。失联调用保留 UNKNOWN，
 * 可信迟到回执在媒体仍有效且记录存在时补记可确认用量。</p>
 */
@Service
public class AnalysisCallLedger {

    public static final String REGISTERED = "REGISTERED";
    public static final String SETTLED = "SETTLED";
    public static final String SETTLED_LATE = "SETTLED_LATE";
    public static final String UNKNOWN = "UNKNOWN";
    public static final String NOT_SENT = "NOT_SENT";

    private final AnalysisModelCallMapper mapper;
    private final MediaLifecycleService lifecycle;
    private final Clock clock;

    public AnalysisCallLedger(AnalysisModelCallMapper mapper, MediaLifecycleService lifecycle) {
        this(mapper, lifecycle, DEFAULT_CLOCK);
    }

    @Autowired
    public AnalysisCallLedger(AnalysisModelCallMapper mapper, MediaLifecycleService lifecycle, Clock clock) {
        this.clock = clock;
        this.mapper = mapper;
        this.lifecycle = lifecycle;
    }

    public void register(Long mediaId, String admissionId, String operation, String category, String callId) {
        AnalysisModelCall call = new AnalysisModelCall();
        call.setCallId(callId);
        call.setMediaId(mediaId);
        call.setAdmissionId(admissionId);
        call.setOperation(operation);
        call.setCategory(category);
        call.setState(REGISTERED);
        call.setTokens(0L);
        call.setCost(0D);
        LocalDateTime now = LocalDateTime.now(clock);
        call.setCreatedAt(now);
        call.setUpdatedAt(now);
        call.setDeleted(0);
        call.setVersion(0L);
        mapper.insert(call);
    }

    /** 按调用身份结算；重复结算不会覆盖已有终态。 */
    public boolean settle(String callId, String state, long tokens, double cost, String diagnostic) {
        if (callId == null) return false;
        return mapper.settleIfOpen(callId, state, tokens, cost, diagnostic, LocalDateTime.now(clock)) == 1;
    }

    /** 上一执行代次登记后失联的调用转为未知，并返回需要从 pending 移出的数量。 */
    public int markLost(Long mediaId, String operation) {
        return mapper.markLost(mediaId, operation, "CALL_LOST");
    }

    /** 受理收敛为终态时，把该受理仍处于登记中的调用保留为未知。 */
    public int markLostForAdmission(Long mediaId, String admissionId) {
        if (mediaId == null || admissionId == null) return 0;
        return mapper.markLostByAdmission(mediaId, admissionId, "CALL_LOST");
    }

    /**
     * 可信迟到回执按原调用身份补记可确认用量；媒体已删除或调用记录不存在时不写。
     * 原超时/失联诊断保留。
     */
    public boolean settleLate(String callId, long tokens, double cost) {
        if (callId == null || tokens < 0 || cost < 0 || !Double.isFinite(cost)) {
            throw new IllegalArgumentException("迟到回执用量必须为有限非负数");
        }
        AnalysisModelCall call = mapper.findByCallId(callId);
        if (call == null) return false;
        lifecycle.requireActive(call.getMediaId());
        return mapper.settleIfOpen(callId, SETTLED_LATE, tokens, cost, "LATE_RECEIPT",
                LocalDateTime.now(clock)) == 1;
    }
}
