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
            "fixed_materials_adoption=NULL, fixed_materials_at=NULL WHERE id=#{id} AND deleted=1")
    int clearDeletedPayload(@Param("id") Long id);

    @Select("SELECT id FROM media_files WHERE cleanup_status='PENDING' " +
            "AND cleanup_next_at <= #{now} ORDER BY cleanup_next_at,id LIMIT #{limit}")
    List<Long> findCleanupDue(@Param("now") LocalDateTime now, @Param("limit") int limit);
}
