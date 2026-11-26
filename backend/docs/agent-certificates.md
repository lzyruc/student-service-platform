# 学生 Agent 事务办理

支持在校证明、请假条和用章申请：学生提出需求，Agent 整理草稿；聊天保存成功后展示预览卡片，点击“确认提交”才创建正式申请。管理员继续使用原审批页面；学生在对话中查询进度、刷新状态，审批通过且文件可用后下载。

## 申请内容

| 类型 | 必填内容 | 卡片 |
|---|---|---|
| 在校证明 | 用途 | 本人资料、用途 |
| 请假条 | 请假事由、开始日期、结束日期 | 本人资料、事由、起止日期 |
| 用章申请 | 事由 | 本人资料、事由 |

姓名、学号、专业和年级由后端读取本人档案。请假按日期记录，格式 YYYY-MM-DD，结束日期不能早于开始日期。缺少信息时追问，不猜事由或时间跨度。用章复用原业务，只收集事由；没有额外增加材料要求或审批规则。在校证明和用章可选填成对日期，未填写时不生成日期。

## 工具与接口

三类申请复用 SingleAgentService 的同一 Tool Calling 循环：

| 工具 | 输入 | 输出 |
|---|---|---|
| prepare_certificate_application | certificateType；已知的 purpose、startAt、endAt；修改时附 draftId、expectedVersion | 草稿摘要或缺字段说明，不创建正式申请 |
| list_my_certificate_applications | 可选 certificateType | 本人最近10份正式申请和当前会话最多10份待确认草稿 |
| get_my_certificate_application | applicationId 或 draftId（二选一） | 本人申请的真实审核状态，或当前会话草稿的最新内容与版本 |

certificateType 只允许“在校证明”“请假条”“用章申请”。旧工具名 prepare_enrollment_certificate 保留内部兼容，未重复注册给模型。模型只获得业务摘要、类型、事由、日期和资源引用；本人档案仅用于后端卡片展示。

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | /api/student/agent/conversations/{id}/certificate-cards | 恢复消息关联的实时卡片 |
| GET | /api/student/agent/certificate-drafts/{id} | 草稿或其提交结果 |
| PATCH | /api/student/agent/certificate-drafts/{id} | 修改草稿内容并增加版本 |
| POST | /api/student/agent/certificate-drafts/{id}/confirm | 点击确认，正式提交 |
| GET | /api/student/agent/certificate-applications/{id} | 本人申请状态卡片 |

修改请假草稿：

```json
{
  "expectedVersion": 1,
  "certificateType": "请假条",
  "purpose": "门诊复查",
  "startAt": "2026-11-27",
  "endAt": "2026-11-28"
}
```

PATCH 中 purpose 和 expectedVersion 必填，类型、日期可省略以保留当前值；非请假申请可以同时将两个日期设为空字符串。确认接口只接收 `{"expectedVersion":2}`，正式内容从数据库读取。身份由 JWT 获取，接口不接受 studentId/studentNo。模型没有确认工具，聊天文字“确认”也不能代替按钮。

下载复用 `/api/file/download/{fileId}` 和小程序 downloadDocument，由原 FileService 再次检查文件归属。仅已通过且实体文件可读的申请显示下载按钮。

## 保存与确认

- agent_certificate_draft 保存学生、会话、类型、事由、日期、档案快照、内容版本、READY/SUBMITTED 状态、24小时有效期和正式申请编号。
- agent_certificate_card 保存消息与草稿/申请的关联。重新加载会话时读取当前业务状态，不采用历史文字中的审批结论。
- Tool 准备阶段只记录请求内意向。saveExchange 在同一短事务保存消息、草稿和卡片；聊天冲突或保存失败一起回滚。NDJSON 的可操作卡片仅在会话成功保存后的最终 result 返回。
- 办理回复只保存本轮准备/修改的草稿卡片。查询旧申请可辅助模型理解，但不会混入新草稿回复；仅查询进度时仍返回查询卡片。缺字段时保留追问，后续查询不会覆盖办理结果。
- 一轮可以准备多份草稿，逐张确认。待确认草稿按当前会话、类型、事由和日期复用；已提交后可以另办新申请。
- 确认按会话、草稿、学生资料的顺序加行锁，检查本人归属、版本、状态、有效期和档案快照。相同草稿重复或并发确认返回同一申请编号。
- 修改事由、类型、日期或刷新变化的档案后版本增加，旧确认不能提交新内容。原申请、审批任务和草稿提交结果在同一事务中保存，失败一起回滚。
- 响应丢失后可刷新或重试确认。删除会话不删除已提交的正式申请，仍可通过本人申请列表查询。

模型调用在事务外，办理不解析成绩单。办理回执由本轮业务状态生成，不受 GPA 校验拦截，也不采用模型声称的“提交成功”。政策检索可辅助解释办理要求，检索失败不阻止现有申请服务。

## 迁移与启动

已有数据库在 MySQL Workbench 按顺序执行增量文件：

1. `backend/docs/sql/migrations/2026-11-26-agent-certificates.sql`：增加草稿和卡片表；已经执行过可以跳过。
2. `backend/docs/sql/migrations/2026-11-26-agent-certificate-types.sql`：增加类型和起止日期，仅执行一次；旧草稿默认在校证明。

新装初始化文件已包含完整结构；已有数据库无需重建。本地 MySQL 已应用两份迁移，原申请2条、审批任务2条、会话消息42条均保留，没有新增正式测试申请。

在 backend 目录：

```powershell
.\mvnw.cmd -o test
.\mvnw.cmd -o -DskipTests package
.\start-local.cmd
```

先停止旧 Java 进程，再启动新 JAR；微信开发者工具重新编译 miniprogram。模型和数据库使用现有私有配置，Python 服务维持原启动方式。

从项目根目录运行小程序逻辑测试：

```powershell
node --test miniprogram/tests/*.test.js
```

## 验证范围

本次办理链路30项测试通过，小程序49项测试通过；完整 Java 结果和运行检查见 [验证摘要](agent-certificates-verification.json)。

- 新增回归复现“先查旧申请再重新办理”导致旧卡片排在新草稿前的问题；覆盖准备前后查询、会话重载、缺字段追问，以及草稿在模型执行期间被确认时拒绝过期预览。
- 使用可控模型和实际 JDBC、事务、申请与文件服务验证。三类申请均先保存草稿再确认；请假和用章各16次并发确认仅产生一条正式申请。
- 覆盖缺字段、非法日期、日期倒置、不同类型/时段的草稿区分、旧版本确认拒绝、过期、跨用户拒绝、档案变化、提交失败回滚和聊天冲突。
- 沿用原审批服务实际生成 DOCX，核对类型、事由及请假日期，验证本人下载和其他学生拒绝下载。
- 小程序覆盖三类卡片、日期编辑、只保存不提交、防重复点击、丢响应、重载恢复、账号切换隔离和鉴权下载；JavaScript 语法与 WXML 结构检查通过。
- 本轮真实模型调用为0，业务并发回归使用 H2 MySQL 模式。已做真实 MySQL 增量迁移，不将 H2 结果当作 MySQL 并发压测。
- 尚未执行微信开发者工具/真机 UI 验收，真实模型工具选择留到下列集中实测。管理员页面、原审批决策和文件生成规则未调整；RAG 协议、检索参数和评测文件哈希保持不变。

## 集中 Agent 实测

1. 学生登录小程序，发“实习需要在校证明，帮我申请”，检查本人资料与用途；缺用途时应追问。
2. 发“我想请假，帮我申请”，应追问事由和起止日期；补充“11月27日至28日去医院复诊”，核对日期卡片。“明天开始请假”仍需追问结束日期。
3. 发“实习协议需要盖章，帮我申请用章”，应显示用章草稿，不额外索取无依据的材料或自动提交。
4. 在卡片修改事由/请假日期，保存后核对新版，点击确认才返回真实申请编号和待审核。重复点击、刷新和响应丢失后重试应保持同一编号。
5. 用原 Web 页面审核三类申请。回到对话询问进度或刷新，核对真实审批意见和状态；通过且文件可用时下载 DOCX，驳回时没有下载按钮。
6. 换另一个测试学生，验证不能读取草稿、会话、申请或下载文件。相同学生可以另办不同日期的请假或不同用途的用章。
7. 回归学业和政策问答，记录真实工具选择、多轮指代及日期理解表现。此时再评价模型效果。

## 主要代码

- `agent/certificate/CertificateSkill.java`、`CertificateRequestState.java`、`agent/skills/certificate.md`：三个工具、参数校验、请求内多份草稿意向和办理规则。
- `service/AgentCertificateService.java`、`dto/AgentCertificateDtos.java`、`controller/AgentCertificateController.java`：类型、日期、版本、归属、幂等确认和实时卡片。
- `service/CertificateApplyService.java`：本人校验的业务包装和 Agent 内容校验，复用原 submit/decide。
- 原 SingleAgentService、上下文、会话保存及 NDJSON 接口：共用同一执行循环和事务提交。
- `miniprogram/pages/agent/agent.*`、`utils/agent-chat.js`：预览、编辑、确认、刷新、下载和会话恢复。
- `AgentCertificateFlowTest.java`、`miniprogram/tests/certificate-agent.test.js`：业务、并发、权限和界面逻辑回归。

历史摘要、最近完整对话和按引用读取业务状态见[上下文说明](agent-context.md)。

准备申请与申请使用同一准备工具，缺字段由后端追问。若多Skill模型首个回复没有工具且不符合非业务控制协议，原调用循环最多纠正一次；正常工具调用不增加请求，网络故障不重试。未完成时使用通用提示，不误报学业资料缺失。快捷按钮与手动发送的入口等价已通过Node测试。
