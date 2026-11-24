package com.example.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.server.entity.MediaFile;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Param;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface MediaFileMapper extends BaseMapper<MediaFile> {
    @Select("SELECT * FROM media_files WHERE upload_id = #{uploadId}")
    MediaFile selectByUploadId(@Param("uploadId") String uploadId);

    @Select("SELECT * FROM media_files WHERE id = #{id} FOR UPDATE")
    MediaFile lockById(@Param("id") Long id);

    @Select("SELECT * FROM media_files WHERE id = #{id}")
    MediaFile selectTombstone(@Param("id") Long id);

    @Select("SELECT id FROM media_files WHERE deleted=0 "
            + "AND analysis_summary_pending_sequence IS NOT NULL "
            + "AND analysis_summary_next_attempt_at IS NOT NULL "
            + "AND analysis_summary_next_attempt_at <= #{now} "
            + "ORDER BY analysis_summary_next_attempt_at,id LIMIT #{limit}")
    List<Long> findSummaryDue(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Update("UPDATE media_files SET "
            + "analysis_summary_sequence=#{sequence}, "
            + "analysis_summary_pending_sequence=#{sequence}, "
            + "analysis_summary_pending_payload=NULL, "
            + "analysis_summary_pending_scope=#{scope}, "
            + "analysis_summary_next_attempt_at=#{nextAttemptAt}, "
            + "analysis_summary_attempts=0, analysis_summary_last_error=NULL "
            + "WHERE id=#{id} AND deleted=0")
    int recordSummaryPending(@Param("id") Long id, @Param("sequence") long sequence,
                             @Param("scope") String scope,
                             @Param("nextAttemptAt") LocalDateTime nextAttemptAt);

    @Update("UPDATE media_files SET ai_summary=#{payload}, "
            + "analysis_summary_applied_sequence=#{sequence}, "
            + "analysis_summary_pending_sequence=NULL, "
            + "analysis_summary_pending_payload=NULL, analysis_summary_pending_scope=NULL, "
            + "analysis_summary_next_attempt_at=NULL, analysis_summary_attempts=0, "
            + "analysis_summary_last_error=NULL "
            + "WHERE id=#{id} AND deleted=0 AND analysis_summary_pending_sequence=#{sequence}")
    int applySummary(@Param("id") Long id, @Param("sequence") long sequence,
                     @Param("payload") String payload);

    @Update("UPDATE media_files SET analysis_summary_attempts=LEAST(COALESCE(analysis_summary_attempts,0)+1, #{maxAttempts}), "
            + "analysis_summary_next_attempt_at=#{nextAttemptAt}, analysis_summary_last_error=#{error} "
            + "WHERE id=#{id} AND deleted=0 AND analysis_summary_pending_sequence=#{sequence}")
    int markSummaryRetry(@Param("id") Long id, @Param("sequence") long sequence,
                         @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                         @Param("error") String error, @Param("maxAttempts") int maxAttempts);

    @Update("UPDATE media_files SET analysis_summary_pending_sequence=NULL, "
            + "analysis_summary_pending_payload=NULL, analysis_summary_pending_scope=NULL, "
            + "analysis_summary_next_attempt_at=NULL, analysis_summary_attempts=0, "
            + "analysis_summary_last_error=#{reason} "
            + "WHERE id=#{id} AND deleted=0 AND analysis_summary_pending_scope=#{scope}")
    int invalidateSummaryPending(@Param("id") Long id, @Param("scope") String scope,
                                 @Param("reason") String reason);

    @Update("UPDATE media_files SET deleted=#{row.deleted}, deleted_at=#{row.deletedAt}, " +
            "cleanup_manifest=#{row.cleanupManifest}, cleanup_status=#{row.cleanupStatus}, " +
            "cleanup_next_at=#{row.cleanupNextAt}, lifecycle_version=lifecycle_version+1 " +
            "WHERE id=#{row.id} AND lifecycle_version=#{version}")
    int saveLifecycle(@Param("row") MediaFile row, @Param("version") long version);

    @Update("UPDATE media_files SET fixed_materials_fingerprint=#{fingerprint}, " +
            "fixed_materials_attempt_id=#{attempt}, fixed_materials_adoption=#{adoption}, " +
            "fixed_materials_at=CURRENT_TIMESTAMP(3) WHERE id=#{id} AND deleted=0 " +
            "AND fixed_materials_fingerprint IS NULL")
    int adoptMaterials(@Param("id") Long id, @Param("attempt") String attempt,
                       @Param("fingerprint") String fingerprint, @Param("adoption") String adoption);

    @Update("UPDATE media_files SET filename='', file_path='', content_hash=NULL, ai_summary=NULL, " +
            "transcript_text=NULL, cover_url=NULL, source_identity=NULL, source_sha256=NULL, " +
            "fixed_materials_fingerprint=NULL, fixed_materials_attempt_id=NULL, " +
            "fixed_materials_adoption=NULL, fixed_materials_at=NULL, " +
            "analysis_summary_pending_sequence=NULL, analysis_summary_pending_payload=NULL, " +
            "analysis_summary_pending_scope=NULL, analysis_summary_next_attempt_at=NULL, " +
            "analysis_summary_attempts=0, analysis_summary_last_error=NULL WHERE id=#{id} AND deleted=1")
    int clearDeletedPayload(@Param("id") Long id);

    @Select("SELECT id FROM media_files WHERE cleanup_status='PENDING' " +
            "AND cleanup_next_at <= #{now} ORDER BY cleanup_next_at,id LIMIT #{limit}")
    List<Long> findCleanupDue(@Param("now") LocalDateTime now, @Param("limit") int limit);
}
