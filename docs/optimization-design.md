# Ops-Agent 优化设计

更新日期：2026-11-21

## 目标

在现有日志接入、实时检测、Incident 关联和证据型 Agent 的基础上，提升系统的可观测性、数据安全、恢复能力和评测可信度。优化按阶段推进，每阶段都必须有代码、测试和可核对的验收结果。

## 当前判断

项目已经具备完整闭环，包括 HTTP 日志接入、Kafka 投递和幂等事件 ID，raw 日志解析、脱敏、规则检测、baseline 检测和告警抑制，core-service 的告警落库、拓扑关联、Incident 生命周期和 Agent 任务，Agent 的证据引用校验、对话式值班助手、操作确认和 SSE 轨迹，以及可注入故障的电商靶场和固定问题评测。

主要缺口集中在运行观测、隐私字段覆盖、Kafka 恢复演练、规则治理和 Agent 评测独立性。

## 阶段一：日志安全和检测观测

本阶段立即执行。

### 扩大脱敏覆盖

保留现有凭据脱敏，新增常见日志隐私字段，包括邮箱地址、手机号和国际手机号的常见格式、银行卡号、卡号字段、CVV 字段，以及 `email`、`phone`、`mobile`、`card_no`、`card_number`、`cvv` 等字段名。

JSON 和嵌套字段按字段名递归处理，自由文本按模式处理。service、host、trace ID、event type、订单故障类型继续保留。raw topic 仍可能包含采集原文，必须依靠 topic 权限、加密和保留策略保护。

验收标准是单元测试覆盖支付、登录、嵌套 ECS 字段、长文本和未闭合引号，normalized 和 unparsed 输出都不能泄露新增样例中的隐私值。

### 增加解析指标

新增 Micrometer 指标 `ops.stream.parse`，结果标签使用 `parsed`、`unparsed`、`error`。新增 `ops.stream.redaction`，结果标签使用 `parsed_fields`、`unparsed_message`。

指标只使用有限枚举标签，禁止把 service、host、event message 等高基数值放进标签。

验收标准是解析成功、解析失败和 parser exception 各有测试，指标可从 stream-processor 的 Prometheus endpoint 查询，并且不改变原有解析输出和规则检测行为。

## 阶段二：运行恢复和 Kafka 观测

本阶段在阶段一通过后执行。

### Kafka Streams 恢复演练

覆盖 stream-processor 重启、state store restore、repartition topic 积压、重复输入和迟到事件、规则全局表恢复，以及关闭旧实例后使用相同 application ID 启动新拓扑。

验收标准是同一事件不重复产生告警，状态恢复后窗口、去重和抑制继续工作，并记录 restore 时间、consumer lag 和告警延迟。

### 运行指标

补充 Kafka consumer lag、raw 到 parsed 的处理延迟、raw 到首条告警的端到端延迟、每条规则命中数和抑制数、解析失败原因、Incident 关联成功和重试次数、Agent 分析成功、超时、降级和补查次数。

所有标签使用低基数枚举。高基数对象写日志或 trace，不写指标标签。

## 阶段三：治理和评测

### 规则治理

增加规则版本、发布人、变更原因、审批状态、回滚记录和命中效果对比。

### 访问控制

为日志源、Incident、Agent 证据和操作卡片补充用户、团队和权限边界。raw 日志禁止 Agent 直接读取。

### Agent 评测

保留现有 20 问、120 次真实靶场评测，继续区分初始证据齐备、无额外取证且回答正确、语义正确、HTTP/SSE 首字延迟、降级、超时和供应商异常。

后续增加独立人工双评、冷缓存对照、并发压力和多模型对照。共享少量 Incident 的结果只能作为开发样本，不能写成生产 SLA。

## 迁移和发布

Kafka Streams 拓扑变更前记录各源和内部 topic 的消费位置，保留日志和 changelog，先在隔离环境验证状态恢复和告警。新旧实例的告警输出应隔离。恢复 baseline 源的特殊迁移边界见 [项目设计 §8.3](project-design.md#83-规则检测)。

不在本地优化中修改生产环境配置、删除历史数据或绕过鉴权。

## 阶段一验收结果

已实现：

- `services/stream-processor/.../Redactor.java` 新增邮箱、手机号、银行卡号、CVV 以及对应结构化字段名的脱敏。
- `ParserRegistry` 支持 Micrometer 解析指标，使用低基数 `result` 标签记录 parsed、unparsed、error，并记录脱敏输出分支。
- `StreamConfiguration` 将 MeterRegistry 注入解析器，stream-processor 继续暴露 Prometheus endpoint。
- `RedactorTest` 新增支付、登录、手机号和嵌套结构化字段测试，`ParsersTest` 新增解析指标测试。

验证命令：

```powershell
./.gradle/gradle-9.8.1/bin/gradle.bat -g .gradle/user-home :services:stream-processor:test --tests '*RedactorTest' --tests '*ParsersTest' --no-daemon
```

结果：57 个脱敏和解析测试通过。Docker 集成测试属于阶段二，当前没有在阶段一重复执行。

阶段一已完成并已提交。

## 阶段二当前进度

已实现检测处理器的低基数指标：

- `ops.stream.rule.events{result="matched|unmatched"}`。
- `ops.stream.dedup{result="accepted|duplicate"}`。
- `ops.stream.alerts{result="emitted|suppressed"}`。

这些指标通过 `MeterRegistry` 注入，生产拓扑使用，测试拓扑默认使用无指标构造函数，避免改变既有测试和状态行为。指标没有使用 rule ID、fingerprint、service 或 host 标签。

阶段二仍待在真实 Kafka 环境执行：consumer lag、state store restore 时间、repartition 积压、进程重启后的重复告警验证，以及 raw 到首条告警的端到端延迟观测。当前 Docker provider 不可用时不能把这些环境验证写成已完成。

阶段三的规则审批、访问控制、多模型评测和独立人工复核仍属于后续范围。

## 告警分区修复与精确查询

- Baseline 恢复从按服务分区的 `logs.normalized` 读取。源端时间提取驱动分钟结算。规则检测仍直接使用 raw 的解析结果，并按 fingerprint repartition。
- 对明确指定 Incident、服务及规则的告警计数，直接读取告警记录的 `count` 和样本。首末告警时间按实际告警记录计算。最近 1–24 小时服务范围查询由 core-service 对整个半开时间窗口聚合，按上报服务和依赖字段返回首末时间及告警 ID，覆盖前 50 条之外的记录。
- 固定语料回放覆盖 `bounded-alerts`、`payment-time` 和 `status-services`，均通过正常对话入口验证告警事实、可解析引用和零模型调用。原预取评测衡量的是当时的模型路径，结果作为历史记录保留。
- Baseline 状态包含未结算分钟。拓扑测试使用已有状态创建新的处理实例，分别验证恢复后继续计数，以及其他服务推进流时间后结算已沉寂的服务。真实 Kafka 的 offset 提交、changelog 恢复和已有状态迁移仍需集成验证。
- Agent 的日常上下文读取使用有上限的 SQL 查询，只取角色和正文。跨会话经验先匹配组件和审批状态，再应用条数上限。历史摘要策略保留原有语义。
- 本地通过 225 项 Agent 测试及 90 项流处理单元测试，core-service 集成测试已编译。跨 raw 分区和完整窗口汇总的容器集成验证需要可用的 Docker daemon。

## 乱序日志、Incident 活动查询与摘要积压

- Baseline 按事件所属分钟保存待结算计数。流时间越过分钟末尾和宽限期后才结算，超期记录计入 `ops.stream.baseline.late`。新版可以读取旧的单分钟状态。回退到旧版前要备份状态并确认新版的待结算桶已处理，因为旧版无法恢复这些桶。
- Agent 的近期 Incident 查询按最后告警时间筛选与分页，组件条件在翻页过程中应用。更新时先部署 core-service 和数据库索引迁移，再更新 Agent。
- 滚动摘要按消息序号每批读取最多 24 条旧消息，每条保留最多 800 字符。成功写入后用 CAS 推进摘要位置，失败的批次可在后续对话重试。
- 本地通过 227 项 Agent 测试与 91 项流处理单元测试。Core 的 Incident 分页集成用例已编译，真实 Kafka 与 PostgreSQL 集成验证需要可用的 Docker daemon。

当前 Agent 使用一个 SQLite 文件保存会话和运行状态，记忆分为四类。

## Agent 记忆结构评估

### 会话内短期记忆

- `focus` 保存当前讨论的 Incident、服务和时间范围，用于理解“它”和“这个故障”。
- `message` 保存用户和助手消息，默认把最近 3 轮原文带入下一次请求。
- `summary` 保存更早对话的摘要，`summarized_through` 记录摘要覆盖到的消息序号。
- `refs` 保存会话内证据编号到真实告警、日志和 Incident 的映射，保证同一会话中 `[I1]` 的含义稳定。

摘要使用 compare-and-set。慢完成的摘要不能覆盖已经包含更多消息的新摘要，这解决了并发请求造成的摘要回退问题。

### 会话内状态记忆

- `run` 保存一次请求的触发方式、状态、输入快照、摘要哈希和 token/阶段用量。
- `pause` 保存问卷暂停点和恢复所需的路由、实体及问题。
- `action` 保存操作卡片、版本、确认状态、过期时间和回执。

这些状态都使用状态和版本校验，避免重复确认、重复执行和过期恢复。

### 跨会话经验记忆

`memory` 表保存模型提出的运维经验，但默认状态是 `candidate`。只有人工审核通过后才进入后续会话，而且只注入与当前组件相关的 approved memory。经验必须引用当前会话证据，日志来源和指令式文本会被标记，防止日志内容变成长期系统指令。

### 当前优点

- 最近对话、摘要、当前焦点和证据引用职责分开。
- 运行快照能追溯模型实际拿到的上下文。
- 摘要、问卷、操作和跨会话经验都有 CAS 或版本保护。
- 候选经验不会自动进入模型上下文，降低日志提示注入风险。

### 后续记忆优化

下一步应增加摘要质量和生命周期观测，而不是直接扩大记忆量：记录摘要覆盖率、摘要失败次数、上下文 token 占用、最近历史截断次数和跨会话经验命中率。长期运行后再增加 memory 的过期、撤销和组件级权限。当前 SQLite 单文件适合单 Agent 或本地部署；多实例部署前需要明确数据库锁、备份和迁移策略。
