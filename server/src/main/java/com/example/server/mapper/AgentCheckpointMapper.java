package com.example.server.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface AgentCheckpointMapper {

    @Select("SELECT payload FROM agent_checkpoints WHERE media_id = #{mediaId} AND checkpoint_key = #{checkpointKey}")
    String findPayload(@Param("mediaId") Long mediaId,
                       @Param("checkpointKey") String checkpointKey);

    @Select("SELECT stage FROM agent_checkpoints WHERE media_id = #{mediaId} AND checkpoint_key = #{checkpointKey}")
    String findStage(@Param("mediaId") Long mediaId,
                     @Param("checkpointKey") String checkpointKey);

    @Select("""
            SELECT checkpoint_key AS checkpointKey, payload
            FROM agent_checkpoints
            WHERE media_id = #{mediaId}
              AND checkpoint_key IN (#{currentKey}, #{legacyKey}, #{suppressedKey})
            """)
    List<ResultPayload> findScopedResult(@Param("mediaId") Long mediaId,
                                         @Param("currentKey") String currentKey,
                                         @Param("legacyKey") String legacyKey,
                                         @Param("suppressedKey") String suppressedKey);

    record ResultPayload(String checkpointKey, String payload) { }

    @Insert("""
            INSERT INTO agent_checkpoints(media_id, checkpoint_key, stage, payload)
            VALUES(#{mediaId}, #{checkpointKey}, #{stage}, #{payload})
            ON DUPLICATE KEY UPDATE stage = VALUES(stage), payload = VALUES(payload),
                updated_at = CURRENT_TIMESTAMP(3), version = version + 1
            """)
    void upsert(@Param("mediaId") Long mediaId,
                @Param("checkpointKey") String checkpointKey,
                @Param("stage") String stage,
                @Param("payload") String payload);

    @Insert("""
            INSERT INTO agent_checkpoints(media_id, checkpoint_key, stage, payload, due_at)
            VALUES(#{mediaId}, #{checkpointKey}, #{stage}, #{payload}, #{dueAt})
            ON DUPLICATE KEY UPDATE stage = VALUES(stage), payload = VALUES(payload),
                due_at = VALUES(due_at), updated_at = CURRENT_TIMESTAMP(3), version = version + 1
            """)
    void upsertDue(@Param("mediaId") Long mediaId,
                   @Param("checkpointKey") String checkpointKey,
                   @Param("stage") String stage,
                   @Param("payload") String payload,
                   @Param("dueAt") LocalDateTime dueAt);

    @Update("UPDATE agent_checkpoints SET due_at = NULL WHERE media_id = #{mediaId} AND checkpoint_key = #{checkpointKey}")
    int clearDue(@Param("mediaId") Long mediaId, @Param("checkpointKey") String checkpointKey);

    @Select("""
            SELECT media_id AS mediaId, checkpoint_key AS checkpointKey
            FROM agent_checkpoints
            WHERE due_at IS NOT NULL AND due_at <= #{now}
            ORDER BY due_at, media_id, checkpoint_key LIMIT #{limit}
            """)
    List<WorkDue> findWorkDue(@Param("now") LocalDateTime now, @Param("limit") int limit);

    record WorkDue(Long mediaId, String checkpointKey) { }

    @Delete("DELETE FROM agent_checkpoints WHERE media_id = #{mediaId} AND checkpoint_key LIKE CONCAT(#{prefix}, '%')")
    void deleteByPrefix(@Param("mediaId") Long mediaId, @Param("prefix") String prefix);

    @Delete("DELETE FROM agent_checkpoints WHERE media_id = #{mediaId} AND checkpoint_key = #{checkpointKey}")
    void delete(@Param("mediaId") Long mediaId, @Param("checkpointKey") String checkpointKey);

    @Delete("DELETE FROM agent_checkpoints WHERE media_id = #{mediaId}")
    void deleteByMediaId(@Param("mediaId") Long mediaId);
}
