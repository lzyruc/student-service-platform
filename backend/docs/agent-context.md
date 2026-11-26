# 学生 Agent 会话上下文

原始消息继续完整保存在 agent_conversation_message。模型使用历史摘要、最近完整对话和本轮工具结果；草稿、申请及审批仍由原业务表保存。

## 请求流程

1. JWT 获取本人身份。短事务锁定归属会话，读取最后消息ID、旧摘要、最近消息及可压缩的连续旧轮次，形成不可变快照。
2. 释放事务。若满足条件，使用原有 DeepSeek 配置调用一次摘要模型，输入只有“旧摘要＋新增旧轮次”。当前用户请求、未保存的 Tool 意向和当前最终回答均不参与摘要。
3. 在另一个短事务锁定归属会话，比较摘要旧版本和旧覆盖位置，条件更新摘要。迟到结果、会话删除或身份失效时不写入。
4. 组装系统/Skill规则、标明来源的历史摘要、完整原文轮次、本轮消息。摘要作为明确标注的不可信参考数据块传入，不是 system 指令，不会存成普通聊天消息。
5. 原有 Tool Calling 循环继续执行。最终仍使用最后消息ID检测会话冲突，消息、草稿、卡片按原事务一起保存；可操作卡片在提交成功后的 NDJSON result 返回。

摘要更新不增加消息ID、不修改聊天记录，也不作为一轮新对话。两个请求即使同时生成摘要，只有基于当前版本/覆盖范围的结果可以更新；两个聊天请求的消息冲突仍按原规则处理。

## 存储与归属

新增一张 agent_conversation_summary，conversation_id 为主键并关联原会话，随会话删除级联清除：

| 字段 | 内容 |
|---|---|
| summary | 历史摘要正文 |
| covered_message_id | 已处理连续完整旧轮次的最后一条 ASSISTANT 消息ID |
| version | 每次成功更新递增 |
| updated_at | 更新时刻，微秒精度 |

旧会话没有摘要行时按空摘要处理，满足条件才创建。只读取该学生拥有的会话；摘要不跨学生、跨会话共享。

## 默认配置

在 backend/agent-config.properties 修改并重启：

| 配置（agent.context.） | 默认值 | 说明 |
|---|---:|---|
| enabled | true | 是否尝试生成新摘要；关闭后保留已有摘要 |
| recent-rounds | 6 | 正常预算下保留的最近完整轮次 |
| min-new-rounds | 4 | 较早且未覆盖的完整轮次积累量 |
| compression-threshold-chars | 16000 | 未压缩历史窗口接近此字符数时优先压缩 |
| max-context-chars | 20000 | 摘要、原始历史、本轮问题及历史可用性说明的预算 |
| max-summary-chars | 2400 | 摘要正文上限；空、超长或格式异常不写入 |
| max-summary-input-chars | 16000 | 摘要请求的序列化输入上限，含摘要指引和 JSON |
| max-batch-rounds | 12 | 单次摘要最多处理的新增旧轮次 |
| summary-timeout | 8s | 摘要模型阶段的时间预算 |

一轮始终是相邻的 USER 与最终 ASSISTANT，按消息ID提交顺序配对。不是 Tool Calling 的工具轮数。

较早对话积累到4轮，或达到字符阈值、超过模型历史20条消息上限时，尝试一次摘要。通常10轮历史会变成4轮摘要覆盖＋6轮原文。两次摘要之间，尚未达到批量条件的少量旧轮次仍可随最近对话传入，避免丢失信息；最多20条原文消息，并受字符预算约束。已覆盖原文不会重复进入聊天或下一次摘要的新增部分。

字符数使用 Java String 长度（UTF-16 单元），不是精确 Token 数。日志的压缩前后统计采用模型历史数据块的格式，包括转义、日期及引用；压缩前窗口最多读取40条近期消息，不能称作整段无限历史的大小。系统固定规则、Skill/Tool Schema 和本轮 Tool 返回值有各自的原有边界，不包含在这个历史预算中。

单条原文仍遵守原4000字符上限，超过时整轮不加入模型历史，不裁出半轮或半段结论。最早待压缩的一轮若超过摘要输入预算，或遇到非法角色/不完整轮次，不跳过它推进覆盖位置。保留旧摘要和预算内近期完整轮次，并通过历史可用性说明告知模型有省略。大量旧历史每次最多消化12轮，其余覆盖位置留待后续请求，不能标记为已经概括。

摘要 HTTP 使用同一模型与凭证，独立连接超时不超过2秒、读取超时按配置设置；模型返回后再检查总阶段预算，超过8秒的迟到输出不提交。底层网络超时与返回清理可能略晚于预算，摘要不做自动重试。每个聊天请求最多尝试一次，失败不推进游标，也不阻止预算内的普通聊天。

## 历史与当前事实

摘要保留事项、已明确用途/日期及后续更正、待补内容、资源引用和指代。相对日期附原消息日期背景，无依据不猜成具体日期。历史原文也携带原消息时间，时区为 Asia/Shanghai。

历史卡片关联只投影必要的种类、ID和历史版本，每条消息最多8个引用；不会每轮读取或注入全部草稿、申请。历史引用用于定位，不能作为当前审批状态或内容版本。

- 学业结论仍使用 Academic Tools；历史 GPA 不覆盖本轮工具事实。
- 正式申请用 get_my_certificate_application 的 applicationId 查询最新审核与文件状态。
- 草稿用同一个工具的 draftId 查询当前会话本人草稿的最新内容和版本。两个参数二选一，Tool 数量仍为8。
- 修改继续校验归属、版本、有效状态和日期。多份同类型草稿无法明确指代时，后端返回澄清，学生通过对应卡片的修改操作明确选择，模型不擅自改一份。
- 摘要或聊天中的“已确认”不能创建正式申请。只有受鉴权的确认按钮请求可以提交，原幂等和事务保持不变。

摘要质量由提示词约束，事实保护由工具和业务服务承担；没有增加一个通用自然语言事实校验器。真实模型是否准确概括每一种长对话，仍需实际验收，不能用可控回复的测试通过率代替。

## 可观测性

agent_context 日志记录 attempted、compressed、trigger、failure、covered、version、raw_rounds、chars_before、chars_after、summary_ms、degraded。没有聊天正文、摘要全文、学生档案、JWT或密钥。配置将 RestTemplate 日志设为 INFO，避免开发环境 DEBUG 输出完整模型请求正文。

## 增量迁移与运行

在 MySQL Workbench 执行一次：

`backend/docs/sql/migrations/2026-11-26-agent-conversation-summary.sql`

只增加摘要表，不清库、不重建业务数据。初始化SQL已同步新结构，已有数据库无需执行初始化脚本。

在 backend 目录：

```powershell
.\mvnw.cmd -o test
.\mvnw.cmd -o -DskipTests package
.\start-local.cmd
```

启动命令保持原样，模型配置仍使用 python-services/.env。微信页面和管理员端未修改。

## 验证与手工验收

本轮使用 Mock 模型、Mock HTTP 和真实 JDBC/事务业务服务，不运行真实付费模型，不重跑 RAG 评测。完整结果见 agent-context-verification.json。

1. 新建会话，提供一次请假用途和日期，再进行数轮正常追问。6轮以内应没有摘要请求；原消息仍可向上加载。
2. 持续到10轮历史后再发消息，日志应出现 new_rounds 压缩，摘要覆盖4轮，保留最近6轮原文。再追加4轮，检查只把新增的旧轮次交给摘要模型，覆盖ID递增。
3. 在较早轮次把日期或用途更正后继续对话，再询问“刚才那份”。应先根据引用读取最新业务内容；若多份同类草稿并存，要求明确选择。
4. 管理端批准申请，再问“审批通过了吗”。即使摘要记的是当时待审核，也应显示数据库当前状态；历史确认文字不能自行提交新申请。
5. 在专用测试环境让摘要服务超时或返回异常格式，检查覆盖位置不动，聊天在字符预算内继续，日志显示失败和降级；无需破坏正常模型配置。

源码入口：

- service/ConversationHistoryService.java：快照、增量摘要、条件更新、预算和降级。
- repository/AgentConversationRepository.java：归属摘要查询、连续历史范围和历史资源引用。
- agent/AgentHistorySummary.java、AgentChatRequest.java、AgentConversationContext.java：不可变历史数据。
- agent/AgentPromptBuilder.java、DeepSeekClient.java、agent/conversation-summary.md：角色边界和摘要协议。
- service/AgentConversationService.java、ConversationChatService.java、agent/SingleAgentService.java：接入现有请求与保存流程。
- 现有 Certificate Skill/Service：按引用读取草稿、歧义保护；原审批规则不变。
- ConversationHistoryServiceTest、DeepSeekClientTest、AgentCertificateFlowTest、AgentConcurrencyIsolationTest 等：失败、预算、并发、业务事实与归属验证。
