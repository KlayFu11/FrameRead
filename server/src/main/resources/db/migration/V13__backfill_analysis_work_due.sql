-- 升级时已领取的工作没有 due_at；按当前尝试与期限回填，避免无后续投递时永不收敛。
UPDATE agent_checkpoints
SET due_at = FROM_UNIXTIME(
    (CASE
        WHEN CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.attempts')) AS UNSIGNED) >= 3
             AND CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.leaseUntil')) AS UNSIGNED) > 0
            THEN LEAST(
                CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.leaseUntil')) AS UNSIGNED),
                CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.recoverUntil')) AS UNSIGNED))
        ELSE CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.recoverUntil')) AS UNSIGNED)
    END) / 1000)
WHERE checkpoint_key LIKE 'work:v2:%'
  AND JSON_VALID(payload)
  AND stage NOT IN ('COMPLETED', 'DEAD_LETTERED', 'BUDGET_EXHAUSTED', 'FAILED')
  AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.claimed')) = 'true'
  AND CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.recoverUntil')) AS UNSIGNED) > 0;
