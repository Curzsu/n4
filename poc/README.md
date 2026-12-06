# NL2SQL 双方案 POC

这个 POC 使用同一次检索得到的术语和种子表，比较 Baseline 与 JGraphT 补全后的 SQL。两组共用 MySQL、Chat Completions 模型、温度 `0` 和提示词。Graph 只在相同上下文后追加桥接表结构与路径上的 JOIN 条件。命令行入口复用现有 Spring Boot 数据源配置，可以独立运行，无需启动业务服务或登录。

## Stage 1 核对 JOIN 和标准答案

从仓库根目录运行，使用 Java 21、Maven 和项目现有的 MySQL 配置。

```powershell
mvn -pl monitor-backend -am package
java '-Dloader.main=com.n4monitor.poc.nl2sql.Nl2SqlPoc' -cp monitor-backend/target/monitor-backend.jar org.springframework.boot.loader.launch.PropertiesLauncher review
java '-Dloader.main=com.n4monitor.poc.nl2sql.Nl2SqlPoc' -cp monitor-backend/target/monitor-backend.jar org.springframework.boot.loader.launch.PropertiesLauncher validate
```

- `n4-mysql-ontology.json` 是本体源文件的原样副本。
- `join-edges-review.csv` 按本体 Relation 逐项记录依据。`candidate` 表示条件可由本体、映射和实时 Schema 核验，仍待人工确认。`pending_review` 表示字段或关联条件缺少依据，图中排除该边。`skipped` 表示同表关系、分类、派生或本体适用范围排除的连接。
- `eval-dataset.json` 提供 36 道业务回归评测题（`single` 4 题、`constraint` 4 题、`direct` 4 题、`multi_hop` 24 题）、Ground Truth SQL 与多跳判定需要的 `required_joins`，覆盖隐式桥接多跳、L1/L2 树形自连接、明细查询、告警覆盖率、模板告警覆写审计与反连接等场景。`validate` 逐题用 `JdbcTemplate` 在 MySQL 只读事务内执行标准 SQL，输出行数并校验题集中标注的 JOIN 与候选边一致。两条 Stage 1 命令均无需模型配置。

以最高排名且有映射的 Term 的首个映射表为锚点。多个等长路径按 Relation ID 和连接条件的字典序选取。路径只用已确认字段存在的候选边。设备级 `alarm_code` 只连枚举通信规则。点位级 `alarm_code` 可分别连数值规则和枚举规则。枚举规则的一个 `alarm_name` 可对应多行状态。

等长路径可能代表不同业务口径。例如 Q23 按设备模板统计所定义的点位模板，等长路径也可以走实例测点，后者会漏掉未实例化的模板。固定选路保留这个要实测的差异。

Baseline 的 Relation 两端都必须在召回结果中。种子表之外的物理表名会从提供给 Baseline 的文本中移除。显式提及其他物理表的 Relation 整条排除。

## Stage 2 配置模型并评测

人工确认 JOIN 边和标准答案后再进入本阶段。把仓库根目录 `.env.example` 中的 NL2SQL 设置补到现有 `.env`。`BASE_URL` 指向 OpenAI 兼容 API 根路径，例如 `https://api.openai.com/v1`。`EMBEDDING_MODEL` 使用支持中文的模型。使用独立 Embedding 服务时，设置 `EMBEDDING_BASE_URL` 和对应的 `EMBEDDING_API_KEY`。

```powershell
java '-Dloader.main=com.n4monitor.poc.nl2sql.Nl2SqlPoc' -cp monitor-backend/target/monitor-backend.jar org.springframework.boot.loader.launch.PropertiesLauncher query baseline "How many monitoring points are under each level 3 deployment node?" 3
java '-Dloader.main=com.n4monitor.poc.nl2sql.Nl2SqlPoc' -cp monitor-backend/target/monitor-backend.jar org.springframework.boot.loader.launch.PropertiesLauncher query graph "How many monitoring points are under each level 3 deployment node?" 3
java '-Dloader.main=com.n4monitor.poc.nl2sql.Nl2SqlPoc' -cp monitor-backend/target/monitor-backend.jar org.springframework.boot.loader.launch.PropertiesLauncher evaluate --confirmed 3
```

省略 TopK 时读取 `NL2SQL_FINAL_TOP_K`，默认 3。缓存 `term-embeddings-cache.json` 按术语文档、Embedding 地址与模型校验。两路检索各取至多 `max(10 × topK, 50)` 个候选（术语总数小于该上限时全量参与融合），使用 `k=60` 的 RRF 融合后取 TopK。

- 两组 SQL 生成后均走同一套校验与自修正闭环：先用 JSqlParser 做 AST 级校验（仅允许单条只读 `SELECT` / `WITH` 查询，强制核验 7 张核心表白名单、`n4_monitor` Schema 限制，拦截 `SLEEP`/`BENCHMARK`/`LOAD_FILE`/锁函数以及 `INTO`/`FOR UPDATE`/`FOR SHARE` 等危险子句），再在只读事务中执行 MySQL `EXPLAIN` 预检字段与语法。若 AST 校验或 `EXPLAIN` 失败，将精简报错回灌模型最多修正 2 轮；每次校验前对 SQL 做归一化（去注释与尾部分号、合并空白、保留字符串字面量大小写并小写化其余 token），若归一化后的 SQL 与之前已失败的 SQL 重复则立即熔断退出，不再重复请求数据库或消耗剩余重试次数。
- 通过校验与 `EXPLAIN` 预检的两组 SQL，与标准 SQL 在同一个 MySQL 只读快照中执行。每条查询限 10 秒和 200 行。达到上限的结果标为待复核，以免截断后的结果误判为相同。
- 结果按列位置比较，列别名忽略。对数值、日期和 NULL 标准化。Ground Truth 的外层有 `ORDER BY` 时按行序比对，否则比较包含重复行的无序多重集。
- SQL 的多跳路径指标检查成功执行的单层查询是否在 `ON` 或 `WHERE` 中包含全部标注的显式等值条件。使用 `USING`、CTE 或子查询的等价写法标为待复核。执行结果正确率独立计算。
- 桥接表补全率的分母是标准 JOIN 路径中检索未召回的中间表。两组耗时和 Token 统计包含各自的 Chat 调用。共享的检索和标准 SQL 执行耗时不计入组间比较。
- 两组共用串行聊天队列。上一次聊天请求结束后默认等待 5000 毫秒再发下一次，可通过 `NL2SQL_CHAT_MIN_INTERVAL_MS` 或 `evaluate --confirmed 3 8000` 的最后一个参数 `delayMs` 修改，命令行参数优先。HTTP 429 最多重试三次，退避下限依次为 15、30、60 秒。服务器提供更长的秒数格式 `Retry-After` 时按服务器要求等待。HTTP 503 保留两次短退避。平均耗时计入实际请求和 SQL 执行时间，排除请求间隔与退避等待。
- `eval-report.csv` 和 `eval-report.json` 由实际评测生成。JSON 含汇总指标，CSV 每题一行。错误、结果不一致及触及行数上限的题目标为待复核。
