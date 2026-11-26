# 短编号重排协议 v2

模型只接收临时整数编号、标题和政策片段，不再接收长 chunk_id。编号在本次请求内为 1～N；分批时继续编号，不从 1 重置。后端保留编号到原始块的映射，排序后原始 ID、原文、来源、页码和版本保持对应。

只接受以下 JSON 结构，分数为 0～100 的有限数字：

```json
{"scores":[{"id":1,"score":25},{"id":2,"score":90},{"id":3,"score":60}]}
```

每个输入编号必须出现一次。拒绝无法解析的 JSON、重复 JSON 字段、额外解释字段、漏编号、重复/未知编号，以及字符串、布尔值、非有限值或超出范围的分数。模型返回顺序可以不同。编号或分数不合法时，整轮保留原 RRF 顺序，不使用部分评分，也不补零。

降级原因包含稳定 reason 与具体 detail，例如：

```text
reason=missing_scores detail=漏评分：缺少候选14
reason=duplicate_id detail=重复编号：候选8出现两次
reason=unknown_id detail=未知编号：候选21不在本批范围
reason=invalid_score detail=非法分数：候选5的分数不是数字
```

日志不输出原始政策文本或服务商错误正文。评测仍保留公开评分响应、请求内编号映射、实际 usage 和执行状态。同分按 RRF 分数、原始块 ID 稳定排序。模型接口、候选数量、超时和回退方式沿用现有配置。

## 验证

- 完整 Python 回归：69 项通过；新增 12 项协议/映射测试覆盖正反例、多批失败回退及来源保留。
- 定向真实复测：Q14、Q27 各调用一次现有 DeepSeek API，都返回完整的 20 个编号，分数合法，两次均采用模型排序，零降级。
- 本轮两次实际 usage：prompt 28,254、completion 332、total 28,586 tokens。
- Q14 检索依据检查通过；Q27 仍是无答案题 PENDING，不能把协议完整当成回答正确。
- 原始记录：../runs/20261126T062323Z-18500/。旧主评测、任务、fixture、报告和哈希清单保留原样，没有用本次两题复测替换旧 30 题结论。

这两次样本说明新协议已经真实执行，不保证模型以后永远不漏评分；异常时仍由严格校验和 RRF 回退处理。

项目根目录复现：

```powershell
# 完整离线回归需在 python-services 中执行
cd python-services
.\.venv\Scripts\python.exe -m unittest discover -s tests -p "test_*.py"
cd ..
# 仅定向两题；会产生两次真实重排请求
.\python-services\.venv\Scripts\python.exe python-services/evaluation/policy/run.py --modes rerank --real-rerank --case-id Q14 Q27
```

修改 policy_retrieval.py 后重启 8000 政策服务即可，Java 和数据库无需变更。
