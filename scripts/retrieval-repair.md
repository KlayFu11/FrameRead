# 定向修复检索派生

使用应用相同的本地环境配置和 Java 21，在仓库根目录用 PowerShell 7 执行：

```powershell
pwsh -File ./scripts/retrieval-repair.ps1 -MediaId 123 -JavaHome <Java-21-directory>
```

先按既有 Maven 流程生成 `server/target/server-0.0.1-SNAPSHOT.jar`。可用 `-EnvFile`、`-Jar` 指定本地配置和构建产物。凭据只保存在本地环境，不放入命令、日志或 Git。

命令不启动 Web、MQ 消费者或定时任务。它读取该媒体固定材料或仍有效的历史 context，以媒体级领取恢复缺失/不兼容的派生，分别报告 `localReady`、`vectorReady` 和状态。已确认的匹配摘要/向量阶段可复用，不重跑报告或修改采用事实。数据库的索引就绪标记仍须与 Qdrant 的完整点集核对，设施丢点时可以修复。

向量设施不可用时保留本地检索快照；`vectorReady=false` 不表示整个报告不可读。预算耗尽和无效/已删除媒体以失败退出，不将未知远端写入标为完成。未结算候选和旧代次按资源台账恢复或回收，不能清空全库。

参数及语义见 [C-R](../.scratch/frameread-v1/s5/spec.md)，实际测试和运行限制见 [S5 执行记录](../.scratch/frameread-v1/s5-execution.md)。
