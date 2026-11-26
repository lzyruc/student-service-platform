# 政策混合检索

当前语料：15 份本地提供的政策材料、256 块。材料与 SHA256 见 [材料清单](MATERIALS.md) 和 `materials.json`；原文逐页文本在 `Pxx.pages.json`，校历为 OCR 文本。来源网址未核实，发文日期未自动填成生效日期。

## 检索方式

| 模式 | 召回与排序 | 外部重排请求 |
|---|---|---|
| legacy | Chroma 8 块 → 原手写规则 → 4 块 | 无 |
| hybrid | Chroma 20 + 中文 BM25 20 → RRF → 20 → 4 | 无 |
| rerank | hybrid 的 20 个候选 → 模型打分 → 4 | 通常一次，失败退回 RRF |

`policy_retrieval.py` 提供 BM25、RRF、Reranker 接口和现有 API 的实现。模型沿用 `.env` 的 `DEEPSEEK_API_KEY / DEEPSEEK_BASE_URL / DEEPSEEK_MODEL`，可用 `POLICY_RERANK_MODEL` 单独覆盖。按本轮要求使用同一个聊天 API 做受约束的相关性打分，**不是专用 cross-encoder**。部署设备是远端，无本地重排权重。显式关闭思考，只返回临时整数编号与 0～100 相关性分数，后端映射回原始块，不生成答案、不保存内部推理。分数不是政策正确率或适用资格。

自动分词使用 jieba，文本与问题都做 NFKC、大小写规范化，去除少量通用虚词。完整原文保留。采用 Okapi TF/长度归一化与正 IDF `log(1+(N-df+0.5)/(df+0.5))`，避免小范围语料中匹配项变成非正分。没有查询词交集的块不算 BM25 命中；未添加政策专属词典或条款加分。

RRF 为每路 `1/(60+rank)` 累加，同块每路只贡献一次，同分按 chunk_id 排序。保留两路排名、距离/分数、来源和融合分数。新链路不运行 legacy 的“第二十一条”加分。

## 范围与索引

Java 仍从数据库取得 `PUBLISHED + READY` 白名单，PolicySkill 只接受 question。Java 从已验证的 Agent 身份读取 `t_student.education_level`，传给内部 Python 接口；模型不能选择学生身份或政策 ID。

本人办理类问题没有显式学段时，使用可信学段与 ALL；缺少可信学段就澄清。本科/研究生公开政策的明确提问按问题学段处理，包括本科生查询研究生规定。跨学段比较可检索两者。这里是保守的显式词规则，省略身份或复杂指代仍应由 Agent 整理问题，不能把它当成完整语义识别器。ALL 只表示现有库不限定本研，教师规定等仍需根据原文判断对象。当前 Java 白名单不按生效/失效日期自动判断法规效力。

两路先用同一白名单与 audience 求交；向量查询在 Chroma filter 中限定，BM25 在允许语料中建索引/评分，不从全库取少量结果再过滤。Python 接口是 Java 的内部接口，保持绑定 127.0.0.1；学生端仍访问 Java。

Chroma 保存唯一一份受管理文本块。BM25 在服务启动时从 Chroma 建立一次快照，缓存最多 32 个范围索引；提问不重新解析 PDF、不重新向量化文档。新增、替换、删除都在同一把读写锁内刷新完整快照。Embedding 先计算，写入失败尝试恢复原政策；重建失败不发布旧缓存并记录异常，Java 标记 FAILED。此保证针对单进程；**同一目录只启动一个 Uvicorn worker**，不支持多个写进程共享缓存。

新块标识包含政策 ID、文件哈希、块序号和文本哈希。同一政策同一内容重新发布保持 ID；内容变化后旧块失效。接口保留原字段，并增加 chunkId、source、audience、version；前端入口不变。

## 启动与切换

项目根目录安装依赖：

```powershell
.\python-services\.venv\Scripts\python.exe -m pip install -r python-services/requirements.txt
```

原数据库配置、模型 Key 不用重新填写。新增参数在 `.env.example`。本地本轮已追加 `POLICY_RETRIEVAL_MODE=rerank` 与 `POLICY_RERANK_ENABLED=true`，没有覆盖原配置。

```powershell
cd python-services
# 可选：本终端覆盖模式；legacy / hybrid / rerank
$env:POLICY_RETRIEVAL_MODE="hybrid"
# rerank 模式还需启用开关。hybrid 不会调用远程重排。
$env:POLICY_RERANK_ENABLED="true"
.\.venv\Scripts\python.exe -m uvicorn AIAnalysis:app --host 127.0.0.1 --port 8000
```

其余参数：POLICY_VECTOR_K=20、POLICY_BM25_K=20、POLICY_RRF_CONSTANT=60、POLICY_FUSED_K=20、POLICY_FINAL_K=4（最多 4，兼容 Agent）、POLICY_RERANK_TIMEOUT=20 秒、POLICY_RERANK_BATCH_SIZE=20、POLICY_RERANK_MAX_CHARS=1200。多个批次共用总重排期限。不开启重排或任何批次超时、JSON 不合法、漏评分、重复/未知编号、非法分数，整轮退回 RRF，不拼接部分成功排序。日志记录具体编号及安全的错误原因，评测保存公开打分响应与 usage，缺失值为 null。

Java 按原方式 `backend/start-local.cmd` 启动。源码修改后需先在 backend 运行 `.\mvnw.cmd -o -DskipTests package`。

## 受管理重建

本轮先备份旧 Chroma 到工作区外层的 `tmp/policy-rag-20261126/chroma-before`，保存旧政策 JSON，再把旧发布记录转为草稿、通过既有删除接口清除旧块，之后通过 Java 上传、登记、发布与异步入库录入 15 份。没有重建 MySQL、没有删除旧上传文件。`ingestion.json` 保存 READY 状态、块数和文件哈希；Chroma 已核对仅包含这 15 个政策 ID。

以后重建这 15 份的索引，优先重新发布已有政策，保持 ID 和评测标注稳定。Java 与 Python 都要运行。设置当前管理员登录返回的 POLICY_ADMIN_TOKEN 后，在项目根目录执行：

```powershell
.\python-services\.venv\Scripts\python.exe python-services/evaluation/policy/manage.py --reingest
```

本机维护也可显式使用 `--local-maintenance --reingest`，脚本从既有 local-config.json 密钥签发短期管理员维护 JWT，仍经过 JWT、角色、活跃管理员与业务校验；不是一次真实密码登录，token 不落盘。

`--replace` 会将现有政策转为草稿后重新上传并创建这批政策，改变政策 ID。用于更换语料，不用于一般复测；执行后需要新版本 fixture/标注。入库中断时保留 import-state.json，管理端可重试发布。不要运行 DROP DATABASE 初始化脚本。

## 复现评测

使用本轮已入库的 Chroma、相同本地 Embedding。`chunks.json` 固定完整文本和 metadata，`tasks.json` 为 30 题：26 道有依据、2 道无答案、2 道缺少学段；8 道开发题，22 道验证题。本轮没有按验证题调检索参数。相关块按原文锚点标注，不按检索结果反向挑题；Codex 标注并程序核对页码/原文，不代表人工验收。

不调用外部模型的回归（在 python-services 目录）：

```powershell
.\.venv\Scripts\python.exe -m unittest discover -s tests -p "test_*.py"
```

项目根目录运行小批或完整对照：

```powershell
# 两路本地真实检索，无重排 API 调用
.\python-services\.venv\Scripts\python.exe python-services/evaluation/policy/run.py --modes legacy hybrid --limit 3
# 3 题真实重排
.\python-services\.venv\Scripts\python.exe python-services/evaluation/policy/run.py --modes rerank --real-rerank --limit 3
# 同一矩阵 A/B/C；--split validation 可只运行留出题
.\python-services\.venv\Scripts\python.exe python-services/evaluation/policy/run.py --real-rerank
```

每次新建 runs/时间戳目录，不覆盖旧结果。trials.jsonl 逐题立即保存，包括完整候选、原文、排名、耗时、打分公开响应、真实 token usage 和失败原因；单题异常不丢失整批。config.json 记录源码/数据哈希、模型及配置，summary.json 汇总。对比两个版本应保持 tasks.json、chunks.json、Embedding 与范围一致，比较各目录 summary.json。实际 API 输出会波动，不把两次模型采样差异全归因于代码。

统计只评价**检索依据**。必须命中标注原文块，不能只命中文件名。无答案题暂不自动 PASS，保留 PENDING 供检查；不将最近邻或模型低分当成已经可靠拒答。缺失 usage 不补 0，不按字符估算费用。指标分母、待审和异常行为都有测试。

[本轮结果、失败案例与开销](REPORT.md)。旧 16 题检索报告和学业 Agent 评测未修改，本轮不沿用其中数字。
当前重排使用 [candidate-scores-v2 短编号协议](protocol-v2/README.md)。旧实测报告与原始记录保持原样，其中分数范围和失败次数属于旧协议，不代表此次改动后的新一轮完整评测。
