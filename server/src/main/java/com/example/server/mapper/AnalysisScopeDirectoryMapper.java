package com.example.server.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface AnalysisScopeDirectoryMapper {
    // 旧报告只投影目标和保存时刻。先验证键归属，再按工作所属作用域合并分页。
    @Select("""
            WITH legacy_payloads AS (
                SELECT checkpoint_key, updated_at,
                       CASE WHEN JSON_VALID(payload) THEN JSON_UNQUOTE(JSON_EXTRACT(payload, '$.goal')) END AS goal,
                       CASE WHEN JSON_VALID(payload) THEN JSON_TYPE(JSON_EXTRACT(payload, '$.result')) END AS result_type
                FROM agent_checkpoints
                WHERE media_id = #{mediaId} AND checkpoint_key > 'goal:' AND checkpoint_key < 'goal:g'
                  AND REGEXP_LIKE(checkpoint_key, '^goal:[0-9a-f]{64}:result$', 'c')
            ), modes AS (
                SELECT 'GENERAL' AS actual_mode UNION ALL SELECT 'LEARNING'
                UNION ALL SELECT 'REVIEW' UNION ALL SELECT 'CREATION'
            ), verified_legacy AS (
                SELECT legacy.checkpoint_key, legacy.goal, MIN(modes.actual_mode) AS actual_mode,
                       CAST(UNIX_TIMESTAMP(legacy.updated_at) * 1000 AS UNSIGNED) AS observed_at
                FROM legacy_payloads legacy
                CROSS JOIN modes
                WHERE legacy.result_type = 'OBJECT' AND legacy.goal IS NOT NULL AND legacy.goal <> ''
                  AND SUBSTRING(legacy.checkpoint_key, 6, 64) = SHA2(
                      CASE WHEN modes.actual_mode = 'GENERAL' THEN legacy.goal
                           ELSE CONCAT(modes.actual_mode, CONVERT(0xE2909F USING utf8mb4), legacy.goal) END,
                      256)
                GROUP BY legacy.checkpoint_key, legacy.goal, legacy.updated_at
                HAVING COUNT(*) = 1
            ), readable_legacy AS (
                SELECT goal, actual_mode, observed_at,
                       CONCAT('v2:', actual_mode, ':', SHA2(goal, 256)) AS scope_namespace
                FROM verified_legacy legacy
                WHERE NOT EXISTS (
                    SELECT 1 FROM agent_checkpoints suppressed
                    WHERE suppressed.media_id = #{mediaId}
                      AND suppressed.checkpoint_key = CONCAT('legacy-suppressed:v2:', legacy.actual_mode, ':', SHA2(legacy.goal, 256))
                )
            ), work_heads AS (
                SELECT SUBSTRING(checkpoint_key, 6) AS scope_namespace, stage,
                       JSON_UNQUOTE(JSON_EXTRACT(payload, '$.goal')) AS goal,
                       JSON_UNQUOTE(JSON_EXTRACT(payload, '$.mode')) AS actual_mode,
                       JSON_UNQUOTE(JSON_EXTRACT(payload, '$.claimed')) = 'true' AS claimed,
                       CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.firstClaimUntil')) AS UNSIGNED) AS first_claim_until,
                       CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.recoverUntil')) AS UNSIGNED) AS recover_until,
                       CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.leaseUntil')) AS UNSIGNED) AS lease_until,
                       CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.updatedAt')) AS UNSIGNED) AS observed_at
                FROM agent_checkpoints
                WHERE media_id = #{mediaId} AND checkpoint_key LIKE 'work:v2:%' AND JSON_VALID(payload)
            ), work_projections AS (
                SELECT head.goal, head.actual_mode, head.observed_at, head.scope_namespace, head.claimed,
                       head.lease_until,
                       (head.stage NOT IN ('COMPLETED', 'BUDGET_EXHAUSTED', 'DEAD_LETTERED', 'FAILED')
                        AND #{now} < IF(head.claimed, head.recover_until, head.first_claim_until)) AS active,
                       (saved.checkpoint_key IS NOT NULL OR legacy.scope_namespace IS NOT NULL) AS readable,
                       CASE WHEN head.stage = 'COMPLETED' AND saved.checkpoint_key IS NOT NULL THEN head.observed_at
                            WHEN saved.checkpoint_key IS NOT NULL THEN CAST(UNIX_TIMESTAMP(saved.updated_at) * 1000 AS UNSIGNED)
                            ELSE legacy.observed_at END AS result_observed_at
                FROM work_heads head
                LEFT JOIN readable_legacy legacy ON head.scope_namespace = legacy.scope_namespace
                LEFT JOIN agent_checkpoints saved ON saved.media_id = #{mediaId}
                   AND saved.checkpoint_key = CONCAT('goal:', head.scope_namespace, ':result')
                   AND saved.stage IN ('ANALYSIS_COMPLETED', 'ANALYSIS_COMPLETED_WITH_WARNINGS')
                WHERE head.scope_namespace = CONCAT('v2:', head.actual_mode, ':', SHA2(head.goal, 256))
                  AND head.actual_mode IN (SELECT actual_mode FROM modes)
            ), directory AS (
                SELECT goal, actual_mode, IF(NOT active AND readable, result_observed_at, observed_at) AS observed_at,
                       scope_namespace, readable,
                       CASE WHEN active THEN IF(claimed AND lease_until > #{now}, 'PROCESSING', 'QUEUED')
                            WHEN readable THEN 'COMPLETED' ELSE 'FAILED' END AS projected_state,
                       CASE WHEN active THEN 0 WHEN readable THEN 1 ELSE 2 END AS priority
                FROM work_projections
                UNION ALL
                SELECT legacy.goal, legacy.actual_mode, legacy.observed_at, legacy.scope_namespace,
                       TRUE, 'COMPLETED', 1
                FROM readable_legacy legacy
                WHERE NOT EXISTS (
                    SELECT 1 FROM work_projections current_work WHERE current_work.scope_namespace = legacy.scope_namespace
                )
            )
            SELECT goal, actual_mode AS actualMode, projected_state AS projectedState, readable AS resultReadable
            FROM directory
            ORDER BY priority, observed_at DESC, scope_namespace
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<ScopeMetadata> list(@Param("mediaId") Long mediaId, @Param("now") long now,
                             @Param("limit") int limit, @Param("offset") long offset);

    record ScopeMetadata(String goal, String actualMode, String projectedState, boolean resultReadable) { }
}
