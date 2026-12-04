package com.example.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.server.entity.AnalysisModelCall;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface AnalysisModelCallMapper extends BaseMapper<AnalysisModelCall> {

    @Select("SELECT * FROM analysis_model_calls WHERE call_id = #{callId} AND deleted = 0")
    AnalysisModelCall findByCallId(@Param("callId") String callId);

    @Update("""
            UPDATE analysis_model_calls
            SET state = #{state}, tokens = #{tokens}, cost = #{cost},
                diagnostic = COALESCE(diagnostic, #{diagnostic}), settled_at = #{settledAt},
                version = version + 1, updated_at = CURRENT_TIMESTAMP(3)
            WHERE call_id = #{callId} AND deleted = 0 AND state IN ('REGISTERED', 'UNKNOWN')
            """)
    int settleIfOpen(@Param("callId") String callId, @Param("state") String state,
                     @Param("tokens") long tokens, @Param("cost") double cost,
                     @Param("diagnostic") String diagnostic,
                     @Param("settledAt") LocalDateTime settledAt);

    @Update("""
            UPDATE analysis_model_calls
            SET state = 'UNKNOWN', diagnostic = #{diagnostic}, version = version + 1,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE media_id = #{mediaId} AND operation = #{operation}
              AND state = 'REGISTERED' AND deleted = 0
            """)
    int markLost(@Param("mediaId") Long mediaId, @Param("operation") String operation,
                 @Param("diagnostic") String diagnostic);

    @Update("""
            UPDATE analysis_model_calls
            SET state = 'UNKNOWN', diagnostic = #{diagnostic}, version = version + 1,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE media_id = #{mediaId} AND admission_id = #{admissionId}
              AND state = 'REGISTERED' AND deleted = 0
            """)
    int markLostByAdmission(@Param("mediaId") Long mediaId, @Param("admissionId") String admissionId,
                            @Param("diagnostic") String diagnostic);
}
