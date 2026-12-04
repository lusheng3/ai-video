# 系统架构映射（Architecture Map）

本文档记录 `DOVideo-AI-v2`（AI长视频解析平台）的目录结构、核心文件职责及模块边界。每次完成实施计划中的一个步骤后必须同步更新。

## 1. 整体架构分层（IDEA 视图）

```text
DOVideo-AI-v2/
├── README.md                         # 项目总览、启动、幂等设计、指标与压测结果
├── AGENTS.md                         # AI 协作与开发铁律（含 MQ 消费者六步规范与 memory-bank 规则）
├── CLAUDE.md                         # 与 AGENTS.md 保持同步的指令文件
├── docker-compose.yml                # MySQL 8 (13306) + Redis 7 (16379) + MinIO (9000/9001) + RocketMQ 5.3.4 一键编排
├── rocketmq/
│   └── broker.conf                   # RocketMQ Broker 配置文件（含 18 级延迟消息与刷盘说明）
├── memory-bank/                      # 项目长期记忆真源（Source of Truth）
├── docs/
│   ├── api-contract.md               # 前后端接口契约（请求/响应/错误码/状态机）
│   └── images/                       # 系统架构全景图、工作台界面预览图与四层幂等压测看板 (SVG)
├── client/                           # Vue 3 + Vite 可视化工作台
│   ├── package.json
│   ├── vite.config.js                # /api 代理到 http://127.0.0.1:8080
│   └── src/
│       ├── main.js
│       ├── App.vue                   # 会话、任务列表、SSE 订阅 + 轮询降级、结果面板编排
│       ├── api.js                    # fetch 封装 + Bearer Token
│       ├── taskEvents.js             # SSE fetch 客户端：断线指数退避重连 + 降级通知
│       ├── style.css
│       ├── components/
│       │   ├── LoginPanel.vue        # 登录/注册
│       │   ├── UploadPanel.vue       # 5MB 切片 + Web Worker MD5 + 3 并发 + 秒传/续传
│       │   ├── TaskList.vue          # 任务列表与状态徽标
│       │   └── ResultPanel.vue       # 摘要/要点/章节/逐字稿/预签名视频
│       └── workers/
│           └── md5.worker.js         # 大文件 MD5 增量计算 Worker
├── jmeter/
│   ├── dovideo-benchmark.jmx         # 异步RT/轮询/限流/同步对照 四组压测
│   ├── dovideo-idempotency.jmx       # 50 并发同任务幂等压测
│   ├── README.md                     # 压测运行说明
│   └── RESULTS.md                    # 本机实测结果
└── server/                           # Spring Boot 3 后端工程（在 IDEA 中打开此目录）
    ├── pom.xml                       # Maven 依赖配置（含 spring-boot-starter-aop）
    └── src/
        ├── main/
        │   ├── java/com/dovideo/
        │   │   ├── ServerApplication.java               # 启动类（@MapperScan("com.dovideo.mapper")）
        │   │   ├── annotation/                          # 【自定义注解层】
        │   │   │   └── RateLimit.java                   # 令牌桶限流注解 (@RateLimit，支持 rate/capacity 接口级覆盖)
        │   │   ├── aspect/                              # 【AOP 切面层】
        │   │   │   └── RateLimitAspect.java             # Redis Hash + Lua 惰性令牌桶限流切面（区分免费/VIP配额）
        │   │   ├── client/                              # 【第三方 AI 客户端层（接口 + 多实现，可插拔）】
        │   │   │   ├── AsrClient.java                   # 语音转写接口（可换硅基/阿里/本地whisper）
        │   │   │   ├── LlmClient.java                   # 结构化总结接口（可换 DeepSeek 官方/硅基）
        │   │   │   ├── AiClientException.java           # 带 retryable 标记的第三方调用异常
        │   │   │   ├── dto/
        │   │   │   │   ├── Chapter.java                 # 章节时间轴
        │   │   │   │   └── SummaryResult.java           # 结构化总结结果
        │   │   │   ├── prompt/
        │   │   │   │   └── SummaryPromptBuilder.java    # 四段式 Prompt + Few-Shot
        │   │   │   └── impl/
        │   │   │       ├── OpenAiCompatibleAsrClient.java  # OpenAI 兼容 /audio/transcriptions
        │   │   │       ├── OpenAiCompatibleLlmClient.java  # OpenAI 兼容 /chat/completions
        │   │   │       ├── MockAsrClient.java           # 压测 Mock ASR
        │   │   │       └── MockLlmClient.java           # 压测 Mock LLM
        │   │   ├── common/                              # 【公共层】统一返回体与错误码
        │   │   │   ├── ErrorCode.java
        │   │   │   └── Result.java
        │   │   ├── config/                              # 【配置与拦截器层】
        │   │   │   ├── AppProperties.java               # 外部化业务参数（ASR/LLM 独立配置）
        │   │   │   ├── AuthInterceptor.java             # Redis Token 登录鉴权拦截器
        │   │   │   ├── MinioConfig.java                 # MinioClient Bean 初始化配置
        │   │   │   ├── AiClientConfig.java              # OkHttpClient（AI 调用专用超时配置）
        │   │   │   ├── TaskEventRedisConfig.java        # 订阅 dovideo:task-events，向本实例 SseEmitter 转发
        │   │   │   └── WebMvcConfig.java                # 拦截器注册与跨域配置
        │   │   ├── controller/                          # 【控制层 Controller】
        │   │   │   ├── HealthController.java            # 健康检查接口 (/api/health)
        │   │   │   ├── UserController.java              # 用户注册/登录/退出接口 (/api/user/*)
        │   │   │   ├── UploadController.java            # 分片预检/上传/合并/预签名播放/列表 (/api/upload/*, /api/media/*)
        │   │   │   └── AnalysisController.java          # 异步分析提交/SSE 事件流/3s降级轮询/同步对照组
        │   │   ├── consumer/                            # 【RocketMQ 消费者层】
        │   │   │   ├── VideoAnalysisConsumer.java       # 标准六步流程 + WatchDog 锁 + 唯一索引兜底
        │   │   │   └── DeadLetterConsumer.java          # 死信队列兜底：置 FAILED 并写 Redis 失败原因
        │   │   ├── service/                             # 【业务逻辑层 Service】
        │   │   │   ├── AuthService.java                 # 用户注册、登录、Redis 会话管理
        │   │   │   ├── MinioService.java                # MinIO 私有桶、Lifecycle、composeObject、完整对象 MD5 流式计算、预签名URL
        │   │   │   ├── UploadService.java               # 秒传预检、Redis Set 续传、合并锁、composeObject 与完整 MD5 对拍
        │   │   │   ├── UploadReconciliationJob.java     # 后台校准“合并中”任务，并复核完整 MD5 后才推进成功
        │   │   │   ├── AudioExtractionService.java      # MinIO 下载 + FFmpeg 分段 + 逐段 ASR（可回调进度）
        │   │   │   ├── AnalysisService.java             # SET NX 活动任务 + MQ 投递 + 状态聚合
        │   │   │   ├── AnalysisStateService.java        # 活动 Key、状态快照、完成 Key 的统一 Redis 边界
        │   │   │   ├── AnalysisMetrics.java             # Micrometer 业务计数器、锁等待与处理耗时
        │   │   │   ├── AnalysisRecoveryJob.java         # 活动 Key 失联的卡死任务恢复
        │   │   │   ├── TaskEventService.java            # SSE 订阅表 + Redis Pub/Sub 广播 + video:stage 快照读写
        │   │   │   └── AnalysisResultWriter.java        # 转录按视频复用、总结按目标隔离、事务落库
        │   │   ├── mapper/                              # 【持久层 DAO / Mapper】
        │   │   │   ├── UserInfoMapper.java              # 用户主表 Mapper
        │   │   │   ├── VideoTaskRecordMapper.java       # 视频任务主表 Mapper
        │   │   │   ├── VideoTranscriptionMapper.java    # 转录长文本明细表 Mapper
        │   │   │   └── AiSummaryResultMapper.java       # AI 结构化总结明细表 Mapper
        │   │   ├── entity/                              # 【实体层 Entity（对应 4 张垂直分表）】
        │   │   │   ├── UserInfo.java                    # 表1: user_info
        │   │   │   ├── VideoTaskRecord.java             # 表2: video_task_record
        │   │   │   ├── VideoTranscription.java          # 表3: video_transcription (LONGTEXT)
        │   │   │   └── AiSummaryResult.java             # 表4: ai_summary_result (JSON)
        │   │   ├── dto/                                 # 【数据传输对象层 DTO】
        │   │   │   ├── AuthRequest.java
        │   │   │   ├── AuthResponse.java
        │   │   │   ├── UploadCheckResponse.java         # /upload/check 响应（秒传标记 + 已传分片集合）
        │   │   │   ├── UploadMergeRequest.java          # /upload/merge 请求体
        │   │   │   ├── UploadMergeResponse.java         # /upload/merge 响应体
        │   │   │   ├── AnalysisSubmitRequest.java       # /analysis/submit 请求体
        │   │   │   ├── AnalysisSubmitResponse.java      # /analysis/submit 响应体
        │   │   │   ├── AnalysisStatusResponse.java      # /analysis/status 响应体（阶段/进度 + 逐字稿 + 结构化总结）
        │   │   │   ├── AnalysisEvent.java               # SSE 与降级轮询共用的事件载荷（含 terminal() 终态判断）
        │   │   │   └── AnalysisTaskMessage.java         # 投递到 RocketMQ 的轻量消息体
        │   │   ├── util/
        │   │   │   └── AnalysisTaskKeys.java            # active/status/analysis/content/completed Key 规范
        │   │   ├── enums/                               # 【业务状态机枚举层】
        │   │   │   ├── AccountTypeEnum.java             # 0-免费用户，1-付费VIP
        │   │   │   ├── AnalysisStageEnum.java           # 细粒度阶段：QUEUED/ASR/LLM/PERSISTING/COMPLETED/FAILED...
        │   │   │   └── TaskStatusEnum.java              # 0-待分析，1-排队中，2-处理中，3-已完成，4-失败，5-合并中
        │   │   └── exception/                           # 【异常处理层】
        │   │       ├── BusinessException.java
        │   │       └── GlobalExceptionHandler.java
        │   └── resources/
        │       ├── application.yml                      # 应用主配置
        │       ├── db/
        │       │   ├── schema.sql                       # 4 张核心业务表建表 SQL
        │       │   └── migration/                       # Flyway 幂等、目标摘要、复合唯一键迁移
        │       └── lua/
        │           └── token_bucket.lua                 # Redis Hash 惰性计算令牌桶 Lua 脚本
        └── test/
            └── java/com/dovideo/
                ├── aspect/
                │   └── RateLimitAspectTest.java         # 令牌桶 Lua 切面单元测试
                ├── client/impl/
                │   └── OpenAiCompatibleLlmClientTest.java # MockWebServer 模拟 429重试/401不重试/JSON围栏
                ├── enums/
                │   └── AnalysisStageEnumTest.java       # 阶段→状态码/进度映射 与终态判定
                ├── exception/
                │   └── GlobalExceptionHandlerTest.java
                ├── util/
                │   ├── ExponentialBackoffRetryTest.java # 1s->2s->4s 指数退避与永久异常快速失败
                │   └── AnalysisTaskKeysTest.java        # 目标摘要稳定性和隔离
                └── service/
                    ├── AuthServiceTest.java             # 注册/登录/唯一键冲突单元测试
                    ├── MinioServiceTest.java            # MinIO Lifecycle/composeObject/完整对象MD5/预签名URL单测
                    ├── AnalysisServiceTest.java         # 24 并发提交/活动 Key/MQ 回滚
                    ├── AnalysisRecoveryJobTest.java     # 卡死任务恢复
                    └── UploadServiceTest.java           # 秒传/续传/完整MD5/跨用户内容复用/校准
```
