<div align="center">
  <h1>🎬 DoVideo AI — 高并发异步长视频解析平台</h1>
  <p>
    <strong>把 GB 级视频上传、长耗时音视频转写、高并发防重与第三方 AI 抖动收敛为一条可恢复、可观测的分布式异步链路</strong>
  </p>
  <p>
    <a href="https://github.com/lusheng3/ai-video/stargazers"><img src="https://img.shields.io/github/stars/lusheng3/ai-video?style=flat-square&amp;color=4f8cff" alt="GitHub Stars"></a>
    <img src="https://img.shields.io/badge/Java-21-E76F00?style=flat-square&amp;logo=openjdk&amp;logoColor=white" alt="Java 21">
    <img src="https://img.shields.io/badge/Spring%20Boot-3.5.9-6DB33F?style=flat-square&amp;logo=springboot&amp;logoColor=white" alt="Spring Boot 3.5.9">
    <img src="https://img.shields.io/badge/Vue-3.5-42B883?style=flat-square&amp;logo=vuedotjs&amp;logoColor=white" alt="Vue 3">
    <img src="https://img.shields.io/badge/RocketMQ-5.3.4-D77310?style=flat-square&amp;logo=apacherocketmq&amp;logoColor=white" alt="RocketMQ 5.3.4">
    <img src="https://img.shields.io/badge/Redis-7.4%20%2B%20Redisson-DC382D?style=flat-square&amp;logo=redis&amp;logoColor=white" alt="Redis 7.4">
    <img src="https://img.shields.io/badge/MinIO-S3%20Private-C72E49?style=flat-square&amp;logo=minio&amp;logoColor=white" alt="MinIO">
    <img src="https://img.shields.io/badge/MySQL-8%20%2B%20Flyway-4479A1?style=flat-square&amp;logo=mysql&amp;logoColor=white" alt="MySQL 8">
    <img src="https://img.shields.io/badge/Tests-74%20Passed-2ecc71?style=flat-square" alt="74 Unit Tests Passed">
  </p>
</div>

---

## 📌 项目简介

在课程回放、技术讲座与长访谈场景中，核心工程瓶颈往往不在调用一次大模型本身，而在于**弱网下 GB 级大文件传输易中断、音视频分离与语音转写耗时长达数分钟阻塞 Web 线程、用户重复点击或消息重投导致成倍烧掉算力与 Token 预算、以及数据库/第三方接口瞬时抖动引发的数据不一致**。

**DoVideo AI** 围绕上述真实痛点构建全栈闭环，重点打磨高可靠 Java 后端架构：

- **稳健接入与安全归档**：前端 Web Worker 增量指纹 + 5 MB 分片 3 并发断点续传；服务端 64 KB 流式校验单片 MD5（零堆内存膨胀），先按用户隔离落盘 `temp_chunks/{userId}/{md5}/`、合成至暂存区 `staging/{taskId}/` 流式对拍完整文件 MD5，通过后才转正归档或跨用户复用底层对象，彻底杜绝伪造 MD5 越权秒传与并发覆盖误删。
- **极速异步削峰**：通过 **RocketMQ** 剥离重算力解析链路，同步阻塞 `3s ~ 60s+` 的任务提交接口压缩至平均 **`15.46 ms`**（JMeter 实测）。
- **四层防重、CAS 状态机与双粒度锁**：入口 `SET NX` 携带唯一 `ownerToken` 抢占活动锁并通过 Lua 脚本原子比对释放 → 消费者 Redisson WatchDog **目标锁 + 内容锁**（ASR 转写完立即提前释放内容锁，多目标 LLM 总结并行执行）→ **阶段/分段级 Redis Checkpoint** → 全链路 **CAS 条件状态更新 + MySQL 复合唯一索引与软删记录复活兜底**，杜绝迟到死信或旧目标重试覆盖新状态。
- **长视频无损总结与实时观测**：Java 21 虚拟线程异步排流 + FFmpeg 硬超时抽音分段转写；超长逐字稿（`> 2.4 万字`）自动切换 **Map-Reduce 分层归纳**保留全片时间轴章节；前端基于 **`fetch` SSE + Redis Pub/Sub 跨实例广播**实时展示细粒度进度，断线自动降级 3 秒短轮询。

---

## 🏗️ 一、系统整体架构与全链路时序

<p align="center">
  <img src="docs/images/banner-architecture.svg" alt="DoVideo AI 系统架构全景图" width="100%">
</p>

### 端到端异步提交与断点恢复交互时序

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户 / Vue 3 工作台
    participant API as Spring Boot API
    participant Redis as Redis 7 / Redisson
    participant MinIO as MinIO 私有存储
    participant MQ as RocketMQ 5.3
    participant Worker as VideoAnalysisConsumer
    participant AI as FFmpeg + ASR + LLM
    participant DB as MySQL 8 (垂直分表)

    User->>API: 1. 分片预检 /check & 3并发上传 /chunk
    API->>MinIO: 64KB流式验MD5 → 写入 temp_chunks/{uid}/{md5}/{idx}
    API->>Redis: SADD upload:task:{uid}:{md5} (24h TTL)
    User->>API: 2. 触发合并 POST /api/upload/merge
    API->>MinIO: composeObject 至 staging/{taskId} → 流式复算完整 MD5 对拍
    API->>MinIO: 校验通过转正 videos/{md5}/ (或跨用户零拷贝复用)
    API->>DB: 更新状态 UPLOADED(0)

    User->>API: 3. 提交目标分析 POST /api/analysis/submit
    API->>Redis: Lua 令牌桶限流 (Redis TIME / 本地降级) + SET NX activeKey
    API->>MQ: SyncSend 投递任务消息 (RT ≈ 15.5ms)
    API-->>User: HTTP 202 Accepted (前端建立 Fetch SSE 订阅)

    MQ->>Worker: 4. 异步拉取消息
    Worker->>Redis: 获取目标锁 lock:analysis:{md5}:{goal} & 内容锁 lock:analysis-content:{md5}
    alt 首次解析该视频内容
        Worker->>AI: 虚拟线程排流抽音 + 300s 切片 ASR (每段写 Redis Checkpoint)
        Worker->>DB: 落库 video_transcription (UNIQUE md5)
    end
    Worker->>Redis: 提前释放内容锁 (允许其他 userGoal 并行总结)
    alt 未命中 Summary Checkpoint
        Worker->>AI: 短稿单轮 / 超长稿 Map-Reduce 分层总结 (1s→2s→4s+Jitter)
        Worker->>Redis: 预写 checkpoint:summary:{md5}:{goal} (防写库失败重烧 Token)
    end
    Worker->>DB: 事务写入 ai_summary_result + 标记 SUCCESS(3)
    Worker->>Redis: Pub/Sub 广播 COMPLETED 事件 & 释放锁
    Redis-->>User: SSE 实时推送 100% 终态与结构化报告
```

---

## 🖥️ 二、前端可视化工作台预览

启动前端后，选择「免登录体验工作台」或访问 [本地演示](http://127.0.0.1:5173/?demo)，即可浏览三个摄影示例。体验模式只在浏览器中读取本地视频，分析使用预设笔记，刷新后会清空本次体验数据。

### 1. 登录与注册

注册时浏览器会比对两次输入的密码，确认密码只参与本地校验。登录后，上传的视频会保存到服务端。即使开启了 Mock，文件上传和任务记录也是真实的，只有转写和总结使用模拟结果。

<p align="center">
  <img src="docs/images/client-login.jpg" alt="登录、注册与免登录体验入口" width="100%">
</p>

### 2. 视频库

可以按文件名搜索、筛选任务状态、上传视频并设置分析目标。上传中断后重新选择同一文件，只需传输尚未完成的分片。

<p align="center">
  <img src="docs/images/client-library.jpg" alt="视频搜索与任务状态筛选" width="100%">
</p>

### 3. 视频笔记

同一页可查看摘要、章节和逐字稿，复制当前内容或导出完整笔记。存在时间戳且视频可播放时，点击章节即可跳转到对应片段。

<p align="center">
  <img src="docs/images/client-notes.jpg" alt="章节定位、摘要、要点与逐字稿" width="100%">
</p>

---

## 🔍 三、六大核心模块架构细节深解

### 1. 大文件分片续传、Staging 暂存隔离合并与防哈希欺骗归档

<p align="center">
  <img src="docs/images/upload-staging-flow.svg" alt="大文件分片断点续传与Staging安全合并流程图" width="100%">
</p>

- **为什么跨用户不能仅凭 MD5 直接秒传？** 若客户端仅提交一个他人视频的 32 位 MD5 就直接返回 `fileUrl`，攻击者可构造已知哈希越权读取他人私有视频。因此系统严格限制：**仅同用户已归档视频直接秒传；跨用户必须真实上传分片，经服务端完整流式 MD5 对拍一致后，才在底层静默复用已有对象并清理暂存副本**。
- **为什么合并必须先写 `staging/{taskId}/` 而非直写 `videos/{md5}/`？** 防止并发上传同名文件或伪造分片合并失败回滚时覆盖、误删其他用户已归档的正常视频；`temp_chunks/` 与 `staging/` 均挂载 MinIO 1 天自动过期 Lifecycle 规则兜底物理清理。

---

### 2. 四层幂等防重体系与 JMeter 高并发压测实证

<p align="center">
  <img src="docs/images/idempotency-benchmark.svg" alt="四层幂等防重与JMeter压测结果看板" width="100%">
</p>

| 防线层级 | 核心机制与 Redis / DB Key | 拦截场景与确定性行为 |
| :--- | :--- | :--- |
| **L1 入口活动锁** | `analysis:active:task:{taskId}` (`SET NX`, 6h TTL) | 拦截前端弱网重复点击或恶意刷单：50 并发线程同时提交，**仅 1 个返回 `202` 投递 MQ，49 个毫秒级返回 `409`**；MQ 发送失败立即回滚。 |
| **L2 双粒度分布式锁** | `lock:analysis:{md5}:{goal}` + `lock:analysis-content:{md5}` | 拦截 MQ At-Least-Once 重复投递与跨任务同内容并发，保证同目标只算一次、同内容 ASR 只跑一次。 |
| **L3 阶段/分段 Checkpoint** | `checkpoint:asr-segments:{md5}` + `checkpoint:summary:{md5}:{goal}` | 拦截写库瞬时故障或末段转写抖动导致的重试放大，直接从 Redis 恢复中间产物，**0 重复 Token 计费**。 |
| **L4 唯一约束兜底** | `uk_transcription_md5` + `uk_summary_video_goal(md5, goal)` | 极端缓存与锁同时失效时，由 InnoDB B+ 树拒绝重复插入，捕获 `DuplicateKeyException` 幂等收敛。 |

---

### 3. 双粒度 WatchDog 锁并行协同 & 三级故障容错链路

<p align="center">
  <img src="docs/images/dual-lock-checkpoint-flow.svg" alt="双粒度分布式锁并行时序与阶段级Checkpoint恢复图" width="100%">
</p>

- **细粒度提前释放锁（缩短多目标尾延迟）**：当同一课程视频被并发提问“提炼期末考点”与“梳理公式推导”两个不同目标时，`contentLock` 保证耗时的 FFmpeg + ASR 只跑一遍；**逐字稿落库瞬间立即释放 `contentLock`**，使两个目标的大模型总结得以完全并行执行。
- **彻底解决“抢锁失败直接 `return` 导致丢单卡死”隐患**：若等待 120 秒仍未抢到目标锁且尚无结果，消费者主动抛出异常交由 RocketMQ 阶梯延迟重投（最多 3 次），绝不静默吞掉消息留下永久 `QUEUED` 任务。

---

### 4. Redis Hash + Lua 单点时钟惰性令牌桶 & 本地内存容灾降级

<p align="center">
  <img src="docs/images/token-bucket-lua-flow.svg" alt="Redis Lua单点时钟令牌桶与本地内存降级图" width="100%">
</p>

- **消除多节点时钟漂移**：Lua 脚本内部调用 `redis.call('TIME')` 获取 Redis 单点微秒时钟换算毫秒，避免多台 Spring Boot 应用服务器因 NTP 时钟偏差导致令牌透支或停滞。
- **VIP 差异化配额与故障自动降级**：切面自动识别 `account_type`（普通用户 `1 req/s, cap=5`；VIP `5 req/s, cap=20`）；当 Redis 发生网络抖动或宕机时，`RateLimitAspect` 自动捕获异常并无缝切换至进程内 `ConcurrentHashMap<Key, LocalTokenBucket>`，兼顾核心链路高可用与下游算力成本底线。

---

### 5. 多实例水平扩容下的 Fetch SSE 跨节点广播 & 3 秒轮询自动降级

<p align="center">
  <img src="docs/images/sse-pubsub-fallback.svg" alt="多实例Fetch SSE跨节点广播与3秒轮询降级图" width="100%">
</p>

- **跨实例无状态推送**：在多节点部署下，浏览器 SSE 连接可能落在实例 B，而 MQ 任务由实例 A 消费。`TaskEventService` 先写入 `video:stage:{taskId}` 快照，再通过 Redis Pub/Sub `dovideo:task-events` 广播至全集群实例，无需网关配置粘性会话（Sticky Session）。
- **建连防竞态与弱网降级**：订阅时严格遵循“先注册本地订阅表，后补发首帧快照”，杜绝建连瞬间刚好完成导致的终态丢失；前端采用 `fetch` 流式读取携带 `Authorization` 头，连续 5 次退避重连失败后自动降级为 3 秒轮询。

---

### 6. 长视频安全抽音切段 & 超长逐字稿 Map-Reduce 分层总结流水线

<p align="center">
  <img src="docs/images/map-reduce-llm-pipeline.svg" alt="长视频安全抽音与Map-Reduce分层总结流水线图" width="100%">
</p>

- **根治子进程流阻塞导致的 WatchDog 无限续期死锁**：`AudioExtractionService` 使用 **Java 21 虚拟线程（`Thread.ofVirtual()`）** 异步吸干 FFmpeg 标准输出流（64 KB 截断缓冲），主线程执行严格超时 `waitFor` 并在超时后立即 `destroyForcibly()` 强杀子进程。
- **超长逐字稿无损总结**：常规视频（`≤ 24,000` 字）单轮直出；2 小时以上高密度课程（`> 24,000` 字）自动按自然段落切分 `18,000` 字窗口执行 **Map-Reduce 二阶段归纳**，完整保留后半节课重点与全局章节时间戳。

---

### 7. MySQL 4 表垂直拆分索引设计 & 任务全生命周期自愈状态机

<p align="center">
  <img src="docs/images/db-vertical-sharding-state.svg" alt="MySQL垂直分表设计与任务状态机自愈闭环图" width="100%">
</p>

---

## 🚀 四、本地快速启动

### 1. 环境要求

- **JDK 21**、**Maven 3.9+**、**Node.js 20+**、**Docker Desktop**
- 可选：**FFmpeg / FFprobe**（仅在关闭 Mock 模式调用真实音频提取与 ASR 时需要）

### 2. 启动中间件

```powershell
docker compose up -d
```

| 组件 | 默认本地地址 | 说明 |
| :--- | :--- | :--- |
| **MySQL 8** | `127.0.0.1:13306` | 数据库 `dovideo_ai`（Flyway 启动自动创建基表并执行增量迁移） |
| **Redis 7** | `127.0.0.1:16379` | 开启 AOF `everysec` 持久化 |
| **MinIO API / Console** | `http://127.0.0.1:9000` / `:9001` | 自动创建私有桶并挂载 `temp_chunks/`、`staging/` 1 天过期清理规则 |
| **RocketMQ 5.3.4** | `127.0.0.1:9876` | NameServer + Broker（挂载 `rmq-store` 数据卷持久化 CommitLog） |

### 3. 启动后端服务

默认开启零成本开发压测模式（`APP_MOCK_ENABLED=true`），无需配置第三方付费密钥即可跑通完整链路：

```powershell
cd server
mvn spring-boot:run
```

如需对接真实硅基流动 SenseVoice ASR 与 DeepSeek 官方 / OpenAI 兼容大模型，复制 `server/config/application-local.yml.example` 为 `server/config/application-local.yml` 填入密钥后使用 `-Dspring-boot.run.profiles=local` 启动即可。

### 4. 启动前端工作台

```powershell
cd client
npm install
npm run dev
```

访问 `http://127.0.0.1:5173`（或访问 `http://127.0.0.1:5173/?demo` 免后端直接预览）。

开发和预览服务默认将 API 请求发往 `http://127.0.0.1:8080`。如果通过本地隧道连接服务端，可在启动 Vite 前将环境变量 `DOVIDEO_PROXY_TARGET` 设为隧道的本地 HTTP 地址。生产部署时仍由反向代理转发 API 和视频请求。

---

## 📊 五、核心接口与可观测指标

### REST / SSE 接口速览（完整契约见 [`docs/api-contract.md`](docs/api-contract.md)）

```text
POST /api/user/register              # 注册（固定普通用户权限，PBKDF2 随机盐哈希）
POST /api/user/login                 # 登录签发 Redis 会话凭证

GET  /api/upload/check               # 同用户秒传预检 + 返回当前用户已上传分片集合
POST /api/upload/chunk               # 用户隔离流式分片上传（64KB 流式 MD5 校验）
POST /api/upload/merge               # Staging 隔离合并 + 全量 MD5 对拍 + 归档/复用

POST /api/analysis/submit            # 令牌桶限流 + SET NX 活动锁 + RocketMQ 同步投递
GET  /api/analysis/events/{taskId}   # Fetch SSE 实时阶段流（首帧快照 + Redis Pub/Sub）
GET  /api/analysis/status/{taskId}   # 状态与结果查询（兼作 SSE 断线后的 3s 轮询降级）

GET  /api/media/list                 # 当前用户视频任务列表
GET  /api/media/play-url/{taskId}    # 签发 5 分钟有效期的 MinIO Pre-signed 播放链接
```

### Prometheus 业务监控指标（`/actuator/prometheus`）

- `dovideo_analysis_submit_total{result="accepted|duplicate|reused|failed"}`：分析提交分流计数
- `dovideo_analysis_mq_send_failure_total`：RocketMQ 投递异常告警计数
- `dovideo_analysis_lock_total{result="acquired|wait_failed|content_wait_failed"}`：双粒度分布式锁争抢结果
- `dovideo_analysis_lock_wait_seconds{stage="analysis|content"}`：分布式锁等待耗时分布
- `dovideo_analysis_processing_seconds{result="completed|reused|retry|failed"}`：端到端消费耗时 Timer
- `dovideo_analysis_stale_recovered_total`：失联僵尸任务自动恢复计数
- `dovideo_rate_limited_total{scope}`：接口令牌桶限流拦截计数

---

## 🧪 六、单元测试与基准压测

项目包含 **16 个测试套件、共 74 个自动化单元测试**，全面覆盖限流配额与按 IP/本地降级、用户隔离分片连续性校验与 `staging/` 安全合并、24 并发提交互斥、全链路 `CAS` 状态防护与软删行原子复活、双粒度锁协同、阶段级 Checkpoint 故障恢复、静音段流式 ASR、超长稿 Map-Reduce 总结及 Java 21 虚拟线程子进程挂死强杀超时：

```powershell
# 运行后端全量单元测试（74/74 Passed）
cd server
mvn test

# 验证前端生产构建
cd ../client
npm run build
```

JMeter 压测脚本与实测报告详见 [`jmeter/README.md`](jmeter/README.md) 与 [`jmeter/RESULTS.md`](jmeter/RESULTS.md)。

---

## 📂 目录结构

```text
ai-video/
├── docs/
│   ├── api-contract.md               # 前后端 REST & SSE 接口契约
│   └── images/                       # 架构示意图、核心模块细节与工作台截图
├── client/                           # Vue 3 + Vite 可视化工作台（支持 ?demo 免后端预览）
├── server/                           # Spring Boot 3.5 后端服务（63 源码文件 + 74 单元测试）
├── jmeter/                           # JMeter 性能对比与 50 并发幂等压测脚本及实测报告
├── memory-bank/                      # 详细系统设计文档、架构演进说明与实现记录
├── rocketmq/                         # RocketMQ Broker 延迟等级与刷盘配置
└── docker-compose.yml                # MySQL 8 + Redis 7.4 + MinIO + RocketMQ 一键容器编排
```
