# S4 消息授权及来源事实集成

Type: task
Status: resolved
Slice: S4
Blocked by: 01, 02
Contract: C-V1.0、C-A 构建授权1.0、C-S1.1，见 ../spec.md
Requirements: R3-04、R3-05、R3-06；A3-03、A3-04；G-V

真实投递消息带持久受理身份，消费者领取/续租/结束，再传递构建授权。过期/旧消息不绕过；争用重投不计内容失败。三个旧跨媒体 contentHash 入口均按 miss；有效同媒体 legacy 兼容。来源查询只读采用且遵守归属，不暴露私有引用。实际 API/消息链/依赖运行后再判定 G-V。

## Answer

设计确认、契约冻结、实现、自动化测试及本机 G-V 完成。真实 HTTP→MQ→Consumer→材料发布运行；新媒体 491 的两个目标经三次材料争用重投均完成，只调用一次 ASR。来源按归属返回采用事实，越权 403、匿名 401、删除后 404；媒体 439/491 的对象和 Checkpoint 已清理。旧跨媒体入口按 miss，同文件副本实际独立构建。详见[执行记录](../../s4-execution.md)；Bilibili 字幕正例和完整报告/追问仍按所属阶段留待验收。
