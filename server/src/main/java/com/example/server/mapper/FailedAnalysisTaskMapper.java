package com.example.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.server.entity.FailedAnalysisTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface FailedAnalysisTaskMapper extends BaseMapper<FailedAnalysisTask> {

    @Update("""
            UPDATE failed_analysis_tasks SET replay_admission_id = #{admissionId},
                replay_requested_at = #{requestedAt}, updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND status = 'FAILED' AND replay_admission_id IS NULL
            """)
    int bindReplay(@Param("id") Long id, @Param("admissionId") String admissionId,
                   @Param("requestedAt") LocalDateTime requestedAt);

    @Update("""
            UPDATE failed_analysis_tasks SET replay_admission_id = NULL, replay_requested_at = NULL,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND status = 'FAILED' AND replay_admission_id = #{admissionId}
            """)
    int resetReplayBinding(@Param("id") Long id, @Param("admissionId") String admissionId);

    @Update("""
            UPDATE failed_analysis_tasks SET status = 'REQUEUED', updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND status = 'FAILED' AND replay_admission_id = #{admissionId}
            """)
    int markRequeuedByGeneration(@Param("id") Long id, @Param("admissionId") String admissionId);

    @Select("""
            SELECT COUNT(*) FROM failed_analysis_tasks
            WHERE id = #{id} AND replay_admission_id = #{admissionId}
            """)
    int countReplayBinding(@Param("id") Long id, @Param("admissionId") String admissionId);

    @Select("""
            SELECT * FROM failed_analysis_tasks
            WHERE media_id = #{mediaId} AND admission_id = #{admissionId}
            ORDER BY id DESC LIMIT 1
            """)
    FailedAnalysisTask findLatestForAdmission(@Param("mediaId") Long mediaId,
                                              @Param("admissionId") String admissionId);

    @Select("""
            SELECT * FROM failed_analysis_tasks
            WHERE notify_status = 'PENDING' AND notify_next_at IS NOT NULL AND notify_next_at <= #{now}
            ORDER BY notify_next_at, id LIMIT #{limit}
            """)
    List<FailedAnalysisTask> findNotifyDue(@Param("now") LocalDateTime now,
                                           @Param("limit") int limit);

    @Update("""
            UPDATE failed_analysis_tasks
            SET notify_attempts = notify_attempts + 1, notify_next_at = #{claimUntil},
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND notify_status = 'PENDING' AND notify_next_at IS NOT NULL
              AND notify_next_at <= #{now}
            """)
    int claimNotify(@Param("id") Long id, @Param("now") LocalDateTime now,
                    @Param("claimUntil") LocalDateTime claimUntil);

    @Update("""
            UPDATE failed_analysis_tasks
            SET notify_status = 'SENT', notified_at = #{now}, notify_next_at = NULL,
                notify_last_error = NULL, updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND notify_status = 'PENDING' AND notify_next_at = #{claimUntil}
            """)
    int markNotified(@Param("id") Long id, @Param("claimUntil") LocalDateTime claimUntil,
                     @Param("now") LocalDateTime now);

    @Update("""
            UPDATE failed_analysis_tasks
            SET notify_next_at = #{nextAttemptAt}, notify_last_error = #{error},
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND notify_status = 'PENDING' AND notify_next_at = #{claimUntil}
            """)
    int markNotifyRetry(@Param("id") Long id, @Param("claimUntil") LocalDateTime claimUntil,
                        @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                        @Param("error") String error);

    @Update("""
            UPDATE failed_analysis_tasks
            SET notify_status = #{status}, notify_next_at = NULL, notify_last_error = #{reason},
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND notify_status = 'PENDING'
            """)
    int endNotifyPending(@Param("id") Long id, @Param("status") String status,
                         @Param("reason") String reason);
}
