# AGENTS.md —— AI长视频解析平台开发规范

本项目聚焦高并发、可恢复、可观测的 Java 后端分布式异步架构。

## MQ 消费者开发规范（Skill）

### 背景
本项目所有视频处理任务（音频提取、分段 ASR 语音转写、短稿单轮 / 超长稿 Map-Reduce 结构化总结）统一通过 RocketMQ 异步消费。
消费者 `VideoAnalysisConsumer` 严格遵循以下**六步标准流程**：

1. **解析与校验消息体**：提取 `taskId`、`videoMd5`、`minioPath` 与标准化 `userGoal` / `goalDigest`。
2. **争抢双粒度 WatchDog 分布式锁**：
   - 先获取目标锁 `lock:analysis:{videoMd5}:{goalDigest}`（防同一视频同一分析目标并发重复烧钱）；
   - 若等锁超时且仍无同目标结果，**抛出异常交回 RocketMQ 阶梯延迟重试**（严禁静默 `return` 吞掉消息导致后到任务永久卡在 `QUEUED`）。
3. **二次幂等与目标复用校验**：抢到目标锁后核查任务最新 `goalDigest` 与 `ai_summary_result(video_md5, goal_digest)`，若前序消费者已完成同目标分析，直接复用结果标记 `SUCCESS` 并返回。
4. **内容锁保护下的分段 ASR 与提前解锁**：
   - 获取内容锁 `lock:analysis-content:{videoMd5}` 确保同一视频多目标并发时 ASR 只执行一次；
   - Java 21 虚拟线程排空 FFmpeg 输出流并施加硬超时保护，按 300 秒切段转写并逐段写入 `checkpoint:asr-segments:{videoMd5}`；
   - **逐字稿落库后立即提前释放 `contentLock`**，让不同 `userGoal` 的下游大模型总结并行执行。
5. **阶段级 Checkpoint 保护下的 LLM 总结**：
   - 先读 `checkpoint:summary:{videoMd5}:{goalDigest}`；未命中时调用大模型（包裹 `1s -> 2s -> 4s + Jitter` 指数退避重试，超 2.4 万字自动切换 Map-Reduce 分层归纳），拿到结果后**先写入 Redis Summary Checkpoint** 再执行数据库持久化。
6. **事务落盘、唯一索引兜底与锁释放**：
   - 在本地事务中写入 `video_transcription`（`uk_transcription_md5`）与 `ai_summary_result`（`uk_summary_video_goal`），捕获 `DuplicateKeyException` 作为底层物理防重底线；
   - 清理阶段 Checkpoint，通过 Redis Pub/Sub 广播 `COMPLETED` 事件，并在 `finally` 块中校验 `isHeldByCurrentThread()` 安全释放全部锁。

### 异常处理铁律
- 区分瞬时故障（网络超时、HTTP `429`、`5xx`）与永久故障（HTTP `400/401/403`）：永久故障立即标记 `FAILED` 快速失败，不空耗 MQ 重试次数。
- 可恢复异常向上抛出触发 RocketMQ 阶梯延迟重投（`maxReconsumeTimes = 3`），耗尽后进入 `DeadLetterConsumer` 标记失败并保留 Checkpoint 审计日志。
- 禁止在消费者中使用本地锁（`synchronized` / `ReentrantLock`），禁止硬编码分布式锁 `leaseTime`。

## 重要提示

- 修改架构或核心状态机前请同步阅读并维护 `memory-bank/architecture.md` 与 `memory-bank/design-document.md`。
