# inventory-reconcile · 库存三源对账长任务

把"系统账 / 实物账 / 渠道账"三本账的对账做成可恢复的长任务：采集可延迟可失败、差异自动分级、阈值内自动平账、超阈值转人工，裁决结果落库重启不丢。

## 一、这个项目想解决什么

库存对账看起来只是"两个数字对不上"，真跑起来是长任务：

1. **三源数据到齐的时间不一样**：ERP 账面凌晨出、盘点表人工上传、渠道账可能当天缺文件。任务必须能停在"采集中"，而不是一句 `if 数据不全 return`。
2. **差异不能一刀切**：差 1 件是录入误差，差 25 件可能是盘亏，缺单号可能是漏记，重复扣减可能是渠道重复扣款。级别不同，处理方式完全不同。
3. **裁决要留痕**：财务调完账必须能回答"谁在什么时候把哪条差异改成了什么"，而且重启后不能丢。

## 二、核心工程点

### 1. 五态状态机：采集未齐不许识别差异

`ReconcileState` 白名单：`INIT → COLLECTING → DIFFING → RESOLVING → CLOSED`，并允许 `COLLECTING → INIT`（重采）与 `RESOLVING → DIFFING`（复核）。`INIT` 只能进 `COLLECTING`，想直接关账会抛：

```
非法状态流转: INIT -> CLOSED，允许的下一个状态: [COLLECTING]
```

`diff()` 还会二次校验三源是否都 `DONE`，否则报"三源数据未全部采集完成，缺失: CHANNEL"。

### 2. 采集可配置延迟/失败，失败停住可重采

任务带 `delayMs` 与 `failedSource` 两个参数：前者模拟日终文件下载耗时（每个源都 `Thread.sleep`），后者让指定的源直接 `FAILED`。失败时任务停在 `COLLECTING` 并写 `collect-fail` 检查点，修好后重采会把已采数据覆盖重来。演示数据里就有一个"渠道账缺失"的任务。

### 3. 差异分级：可忽略 / 待确认 / 致命

识别规则写在 `ReconcileEngine.diff()`：

| 类型 | 触发条件 | 级别 |
|---|---|---|
| `QTY_MISMATCH` | 实物/渠道账与系统账数量差 1~2 件 | IGNORABLE（自动平账） |
| `QTY_MISMATCH` | 数量差 3~19 件 | PENDING（转人工） |
| `QTY_MISMATCH` | 数量差 ≥ 20 件 | FATAL（盘亏/盘盈必须查） |
| `MISSING_DOC` | 实物账缺该 SKU 记录 | FATAL |
| `DUPLICATE_DEDUCT` | 渠道账同一单号出现多条 | FATAL |

### 4. 阈值内自动核销 + 幂等

`autoWriteOff()` 只处理 `IGNORABLE 且 |差值| ≤ 阈值` 的差异，每条都走幂等账本（键 `任务号:差异号:AUTO`）。重复点"自动核销"第二次 `written=0`，不会产生第二条核销凭证。

### 5. 人工裁决持久化 + 拒绝重复裁决

`decide()` 先判 `decision == OPEN`，已处理的差异再提交直接抛"该差异已核销（MANUAL_ADJUST），不能重复提交"。裁决同时写入任务检查点与独立的 `data/adjudications/decisions.json`，用第二个实例能读回（测试 `adjudicationPersisted`）。

## 三、架构

```
浏览器工作台 ──► ReconcileController (/api/tasks/*)
                        │
                ReconcileEngine
     ┌──────────────┬───────────────┬────────────────┐
  collect()      diff()        autoWriteOff()     decide()
  三源模拟      差异分级        阈值内平账         人工裁决
     │              │               │                │
CheckpointStore  Idempotency    AdjudicationLog   AuditService
  JSONL           ledger.json   decisions.json    events.jsonl
```

状态流转：

```
INIT ──start-collect──► COLLECTING ──collect-done──► (采集完成)
                          │  ▲
                 collect-fail│  │重采
                          ▼  │
                        COLLECTING
COLLECTING ──diff-start──► DIFFING ──auto-writeoff──► RESOLVING
                                                        │ 差异全清
                                                        ▼
                                                      CLOSED
```

## 四、目录结构

```
inventory-reconcile
├── pom.xml
├── src/main/java/com/myzhgjb/inventory
│   ├── InventoryReconcileApplication.java
│   ├── adjudication/AdjudicationLog.java   人工裁决台账（持久化）
│   ├── api/ReconcileController.java
│   ├── audit/AuditService.java
│   ├── checkpoint/{Checkpoint,CheckpointStore}.java
│   ├── domain/ReconcileTask.java           任务 + 三源明细 + 差异
│   ├── engine/ReconcileEngine.java         采集/识别/核销/裁决
│   ├── idempotency/IdempotencyService.java
│   └── statemachine/ReconcileState.java
├── src/main/resources
│   ├── application.yml
│   └── static/{index.html,style.css,app.js}
├── src/test/java/com/myzhgjb/inventory/ReconcileFlowTest.java
└── screenshots/
```

## 五、运行

### 1. 环境要求

JDK 17、Maven 3.9+，无数据库、无 npm、无 CDN。

### 2. 打包

```bash
export PATH="$HOME/.workbuddy/binaries/maven/apache-maven-3.9.9/bin:$PATH"
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B clean package -DskipTests
```

真实输出：

```
[INFO] BUILD SUCCESS
[INFO] Total time:  17.026 s
```

### 3. 启动

```bash
java -jar target/inventory-reconcile-1.0.0.jar --server.port=8122
```

真实启动日志：

```
Tomcat started on port 8122 (http) with context path ''
Started InventoryReconcileApplication in 3.444 seconds (process running for 4.15)
```

### 4. 打开工作台 / 调接口

浏览器打开 `http://127.0.0.1:8122/`，先点「一键造演示任务」。

```bash
# 造 3 个任务：渠道采集失败 / 待裁决 / 已关账
curl -X POST http://127.0.0.1:8122/api/seed

# 查看某个任务的差异
curl http://127.0.0.1:8122/api/tasks/RT1151347-2

# 人工裁决一条差异
curl -X POST http://127.0.0.1:8122/api/tasks/RT1151347-2/diffs/D-02/decide \
  -H "Content-Type: application/json" \
  -d '{"action":"ADJUST","operator":"财务主管","note":"已核实为录单错误，按实物调整"}'

# 重复裁决同一条差异会返回 400
```

### 5. 跑测试

```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B test
```

真实结果：

```
[INFO] Tests run: 12, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

## 六、运行截图

### 01-workbench.png

![](screenshots/01-workbench.png)

- 顶部 KPI：对账任务 3、待裁决 1、致命差异 3、自动核销 2、待人工 4 / 已关账 1
- 左侧列表区分三种任务：已关账（周度抽盘）、待裁决（月度全量）、采集失败（渠道日终）
- 三源数据卡：系统账 5,040 件 / 实物账 4,740 件（与系统账 -300）/ 渠道账 5,040 件，都带"已完成"徽章
- 进度环 100% 与采集明细，右侧条形图对比自动核销 1 / 人工 0 / 未决 4
- 差异明细表 5 条，含致命/待确认/可忽略三种级别与"自动平账"状态
- 检查点时间线 9 条（start-collect → collect-system/physical/channel → collect-done → diff-start → diff-done → auto-writeoff）

### 02-closed-after-adjudication.png

![](screenshots/02-closed-after-adjudication.png)

- 4 条差异全部裁决后任务变为"已关账"，KPI 中待裁决降为 0、待人工 0 / 已关账 2
- 差异表状态列变成"按实物 / 按账面"，自动平账仍保留在 D-01
- 右下角"裁决台账"4 条记录，显示 `D-05 MANUAL_ADJUST / 财务主管 / 03:40:56` 等
- 检查点增至 14 条，末尾是 `#14 close / CLOSED`
- 裁决面板显示"差异已全部处理，当前任务可自动关账"

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI（待裁决/致命/自动核销/待人工） |
| GET | `/api/tasks` | 任务列表 |
| GET | `/api/tasks/{id}` | 任务详情 + 三源明细 + 差异 + 裁决台账 + 检查点 |
| POST | `/api/tasks` | 创建任务（可带 `delayMs`、`failSource`） |
| POST | `/api/tasks/{id}/collect` | 采集三源（失败停在 COLLECTING） |
| POST | `/api/tasks/{id}/diff` | 差异识别与分级（三源不全抛异常） |
| POST | `/api/tasks/{id}/auto-writeoff` | 阈值内自动核销（幂等） |
| POST | `/api/tasks/{taskId}/diffs/{diffId}/decide` | 人工裁决（重复提交抛异常） |
| POST | `/api/tasks/{id}/crash` | 模拟强杀 |
| POST | `/api/tasks/{id}/resume` | 从检查点恢复 |
| POST | `/api/seed` | 造 3 个演示任务 |
| POST | `/api/reset` | 清空演示数据 |

## 八、实测数据

| 指标 | 实测值 | 来源 |
|---|---|---|
| 单元测试 | 12 项全绿（1.5s） | `Tests run: 12, Failures: 0, Errors: 0` |
| 启动耗时 | 3.444 秒 | 启动日志 |
| 单任务差异 | 5 条（1 可忽略 / 1 待确认 / 3 致命） | 截图 01 |
| 自动核销 | 1 条（机械键盘差 2 件，阈值 ±2） | `autoWritten=1` |
| 人工裁决 | 4 条（2 按实物 + 2 按账面） | 截图 02 裁决台账 |
| 重复裁决 | 第二次返回 400 "不能重复提交" | 测试 `duplicateDecisionRejected` |
| 重复自动核销 | 第二次 `written=0`，幂等账本仅 1 条 | 测试 `autoWriteOffIdempotent` |
| 崩溃恢复 | 恢复后 cpSeq / 未决差异与原状态一致 | 测试 `crashThenResume` |

## 九、与原版/理想方案的差距

- 三源数据是内置的确定性样本，真实系统要对接 ERP/盘点机/电商平台接口并做签名校验。
- 采集是同步 sleep 模拟，生产应改成异步任务 + 进度事件，避免请求线程被占。
- 自动平账只覆盖"数量差"，没有覆盖金额/批次/库位维度。
- 差异表全量返回前端，万级差异需要分页与聚合视图。
- 没有做多任务并发控制，同一仓库两个任务同时核销需要额外加业务锁。

## 十、许可

MIT
