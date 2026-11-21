# ADR 0005：在媒体发布前持久保存上传会话

状态：已采纳，2026-11-21。范围为 S2 发布前上传状态的归属；状态流转和运行参数见已冻结的 [C-U 1.0](../../.scratch/frameread-v1/s2/spec.md)。

分片尚未合并时，媒体记录和依赖媒体的 Checkpoint 都无法承载上传归属、在途操作及待回收资源；仅有 Redis 状态也无法在缓存丢失或服务重启后可靠协调续传和清理。

由媒体模块维护独立的持久 `upload_sessions`，记录发布前上传及恢复所需事实，Redis 作为缓存，MinIO 保存对象。沿用 [SPEC §6.3](../prototype/SPEC.md#spec-uploads)：最终 `uploadId → mediaId` 唯一绑定仍在 `media_files`，随媒体插入同事务提交，删除后保留绑定和墓碑。

这增加了一类持久记录及其恢复维护，但避免为未完成上传创建假媒体，也避免把会话缓存误作完成事实。具体表结构、操作保护和回收协议由 C-U 细化，决定追溯见 [S2 对齐记录](../../.scratch/frameread-v1/s2-alignment.md)，当前实现和验证见 [S2 执行记录](../../.scratch/frameread-v1/s2-execution.md)。
