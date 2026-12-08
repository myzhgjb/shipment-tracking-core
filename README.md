# 跨境物流跟踪（shipment-tracking）

一条跨境运单要跑 5~10 天，中间会经历四家承运商、二十几次状态推送、无数次客户催问。
这个项目把"长周期跟踪"拆成四件必须做对的事：**状态归一化、重复推送去重、停滞自动转异常、通知幂等**。

## 一、这个项目想解决什么

物流跟踪的难点不在"查快递"，而在长周期里的四类失控：

1. **状态码各说各话**。顺丰说"已揽收"、DHL 说 `PU`、UPS 说 `TR`、圆通说 `GOT`，
   接入四家就要写四套 if-else，加第五家又要改一遍。
2. **重复推送污染时间线**。承运商回调重试、补发是常态，同一节点被记 3 次，
   客户看到"您的包裹已揽收"连着弹三条。
3. **停滞无人发现**。包裹卡在清关中心 5 天，系统还显示"运输中"，等客户投诉才知道。
4. **异常处理拍脑袋**。改派、补发、退回都是花钱的动作，客服一句话就执行，事后没人认账。

这个项目的答案：**归一化 + 去重键 + 48 小时停滞扫描 + 审批门禁 + 检查点恢复**。

## 二、核心工程点

### 1. 多承运商归一化：接入新承运商只加一张表

`Carrier` 枚举里每家承运商带一张 `codeMap`（原始码 → 统一状态）和一个时效系数：

| 承运商 | 时效系数 | 原始码示例 | 状态码数 |
|---|---|---|---|
| 顺丰国际 SF | 0.9 | 已揽收 / 清关中 / 已签收 | 6 |
| DHL Express | 1.0 | PU / CU / OK / EX | 7 |
| UPS | 1.1 | TR / CC / DL / RS | 7 |
| 圆通国际 YTO | 1.25 | GOT / TRANSIT / SIGNED | 6 |

`normalize()` 对**未知码返回 null 而不是猜**——上层会把这条轨迹忽略并写一条 `unknown_code` 审计。
猜错比不处理更危险：把 `PROBLEM` 猜成"派送中"，客户就会白等一天。

### 2. 轨迹去重：dedupKey 而不是"状态没变就丢"

```
dedupKey = 承运商 | 统一状态 | 时间(分钟精度) | 地点
```

- 同一条轨迹被推两次 → 命中同一个 key，返回 `duplicated: true`，时间线不新增；
- 同一状态但**时间或地点不同** → 是真实的新节点，照常记录（走 `event_same_state` 分支）。

这里刻意不用"状态相同即重复"：包裹在同一个"运输中"状态里会经过香港、安克雷奇、洛杉矶三个中转场，
每个都值得留痕。

### 3. 状态机：允许跳跃，禁止后退

跨境物流的节点不一定都能收到，所以 `CREATED` 可以直接跳到 `CUSTOMS`。
但**后退一律判为路由异常**：

```
rank(目标) < rank(当前)  →  enterException("路由异常：状态从 运输中 回退到 已揽收")
```

`EXCEPTION` 是唯一能进出任意正常状态的节点，处理方案批准后回到"异常前状态"
（`previousState` 字段），所以异常不会被抹掉历史，恢复后仍能接着走。

### 4. 停滞扫描：48 小时没更新就转异常

`detectStale(now)` 的时间由调用方传入，测试里直接构造"两天后"：

- 跳过 `DELIVERED` / `EXCEPTION`；
- `hoursSinceUpdate >= 48` → 转异常、发通知、落检查点、写审计；
- 接口 `POST /api/detect-stale?offsetHours=49` 让演示可以一键"穿越两天"。

### 5. 通知幂等：内存去重 + 落盘账本双保险

- `Shipment.notifyOnce()`：每个「运单 + 统一状态」只发一次，存在内存里；
- `IdempotencyService`：幂等键 = SHA-256(`notify:运单:状态` | 运单号) 前 24 位，
  RUNNING → 执行 → DONE 三段落盘。进程被强杀在"已发送、未记账"之间时，
  用对账函数 `s.notifiedFor(state)` 确认外部是否已生效，而不是无脑重发。

实测：seed 数据 20 条通知 ↔ 账本 20 条 DONE，一一对应，没有多发也没有漏发。

### 6. 检查点与崩溃恢复

每步追加 JSONL（`seq / step / state / 快照`），快照里连**轨迹数组和通知数组一起存**。

关键顺序：**先落状态与通知，再写检查点**。早期版本把检查点写在 `notifyOnce` 之前，
恢复后总是少最后一条通知记录——检查点快照必须自洽，否则"恢复"等于"回退"。

`simulateCrash` 直接把对象从内存 Map 里删掉（模拟进程被杀），`resume` 从最后一条检查点重建：
轨迹 3 条、通知 3 条一条不少，且恢复后同一节点不会再次通知。

### 7. 异常处理审批门禁

改派 / 补发 / 退回都要花钱，所以走 `ApprovalGate`：

- `requestResolution` 生成 `PendingApproval` 落盘（`data/approvals/approvals.json`），运单保持 `EXCEPTION`；
- 已有待审批时再次提交直接抛异常，防止重复建单；
- `approveResolution` 才真正把运单拉回 `previousState`，并写 `exception_resolved` 检查点；
- 同一审批重复决策抛异常——审批是一次性的。

## 三、架构

```
                 ┌───────────────────────────────────────────────┐
  浏览器 ──────►  │ ShipmentController  /api/...                   │
  (原生 JS)      └───────┬───────────────────────────────────────┘
                         │
                 ┌───────▼──────────────────────────────────────┐
                 │ ShipmentEngine                                │
                 │  归一化 / 去重 / 状态流转 / 停滞扫描 / 审批 / 恢复 │
                 └──┬────────┬──────────┬──────────┬────────────┘
                    │        │          │          │
        ┌───────────▼──┐ ┌───▼──────┐ ┌─▼────────┐ ┌▼─────────────┐
        │ Checkpoint   │ │Approval  │ │Idempotent│ │ AuditService │
        │ Store(JSONL) │ │Gate      │ │Ledger    │ │ (JSONL)      │
        └──────────────┘ └──────────┘ └──────────┘ └──────────────┘
```

状态流转：

```
CREATED ──► PICKED_UP ──► IN_TRANSIT ──► CUSTOMS ──► OUT_FOR_DELIVERY ──► DELIVERED
   │            │             │            │              │                 (终态)
   └────────────┴─────────────┴────────────┴──────────────┘
                              │  任意状态
                              ▼
                          EXCEPTION ──审批通过──► 回到 previousState
                              ▲
                    状态回退 / 承运商异常码 / 停滞 48h
```

## 四、目录结构

```
shipment-tracking/
├── pom.xml
├── README.md
├── screenshots/
│   ├── 01-workbench.png
│   └── 02-delivered.png
└── src/
    ├── main/
    │   ├── java/com/myzhgjb/shipment/
    │   │   ├── ShipmentTrackingApplication.java
    │   │   ├── api/ShipmentController.java
    │   │   ├── approval/{ApprovalGate,PendingApproval}.java
    │   │   ├── audit/AuditService.java
    │   │   ├── checkpoint/{Checkpoint,CheckpointStore,ShipmentCodec}.java
    │   │   ├── domain/{Carrier,Shipment,TrackEvent}.java
    │   │   ├── engine/ShipmentEngine.java
    │   │   ├── idempotency/IdempotencyService.java
    │   │   └── statemachine/ShipmentState.java
    │   └── resources/
    │       ├── application.yml
    │       └── static/{index.html,style.css,app.js}
    └── test/java/com/myzhgjb/shipment/{Fixture,ShipmentFlowTest}.java
```

## 五、运行

### 1. 环境要求

- JDK 17
- Maven 3.9+

### 2. 打包（含测试）

```bash
export PATH="$HOME/.workbuddy/binaries/maven/apache-maven-3.9.9/bin:$PATH"
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B clean package
```

真实输出（节选）：

```
[INFO] Running com.myzhgjb.shipment.ShipmentFlowTest
[INFO] Tests run: 18, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 2.340 s
[INFO] Results:
[INFO] Tests run: 18, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
[INFO] Total time:  18.618 s
```

### 3. 启动

```bash
java -jar target/shipment-tracking-1.0.0.jar
```

真实启动日志：

```
2026-12-08T12:12:57.153+08:00  INFO 24720 --- [shipment-tracking] [main] c.m.s.ShipmentTrackingApplication : Started ShipmentTrackingApplication in 2.053 seconds (process running for 2.474)
```

### 4. 打开工作台 / 调接口

浏览器打开 <http://127.0.0.1:8154/>。支持 `?select=<运单ID>` 直接定位到某条运单。

```bash
B=http://127.0.0.1:8154/api

# 建单
curl -s -X POST $B/shipments -H 'Content-Type: application/json' \
  -d '{"trackingNo":"DHL99001122","carrier":"DHL","origin":"中国深圳","destination":"美国洛杉矶"}'

# 推进一程（等价于承运商推了一条下阶段轨迹）
curl -s -X POST $B/shipments/<ID>/advance

# 推原始码（未归一化的承运商状态码）
curl -s -X POST $B/shipments/<ID>/events -H 'Content-Type: application/json' \
  -d '{"rawCode":"CU","location":"洛杉矶清关中心"}'

# 停滞扫描（offsetHours 模拟"两天后"）
curl -s -X POST "$B/detect-stale?offsetHours=49"

# 异常处理：提交方案 → 主管审批
curl -s -X POST $B/shipments/<ID>/resolution -H 'Content-Type: application/json' \
  -d '{"plan":"改派其他航班","operator":"客服专员"}'
curl -s -X POST $B/approvals/<AP>/approve -H 'Content-Type: application/json' \
  -d '{"operator":"物流主管","comment":"同意改派"}'

# 崩溃与恢复
curl -s -X POST $B/shipments/<ID>/crash
curl -s -X POST $B/shipments/<ID>/resume
```

### 5. 跑测试

```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B test
```

真实结果：

```
Tests run: 18, Failures: 0, Errors: 0, Skipped: 0
```

## 六、运行截图

### 01-workbench.png

![](screenshots/01-workbench.png)

- 顶部 KPI：在途 2、异常 1、今日签收 2、平均剩余 2.4 天、客户通知 20。
- 承运商对比：顺丰 2 单（1 异常 1 签收，均剩 2.7 天）、DHL 1 单已签收、UPS 1 单均剩 0.6 天、圆通 1 单均剩 3.8 天；
  卡片底部横条是件数占比，右上角是时效系数。
- 左侧列表按状态染色：异常单红底、运输中蓝、已签收绿。
- 详情顶部红色告警条写明异常原因「状态从 运输中 回退到 已揽收」与异常前状态。
- 路由进度条：前 3 个节点打勾，第 4~6 个未到达，最后多出一个红色「异常」节点。
- 轨迹状态推进曲线：3 个点，纵轴是 6 个统一状态，异常点标红。
- 轨迹时间线：异常 / 运输中 / 已揽收，每条带原始码、地点、去重键。
- 检查点表 5 条（created → event_PICKED_UP → event_IN_TRANSIT → exception_route → resolution_pending），seq 连续。
- 审批门禁：`AP-26721e4a` 待「物流主管」签字，右侧批准 / 驳回。
- 客户通知 3 条，幂等键形如 `notify:SHP-179832-780:IN_TRANSIT`。

### 02-delivered.png

![](screenshots/02-delivered.png)

- 同一条链路的完整终态：6 个节点全部打勾，当前节点「已签收」高亮。
- 推进曲线是单调上升的 5 点折线（揽收→运输→清关→派送→签收），没有异常点。
- 检查点 6 条，最后一条是 `event_DELIVERED`。
- 通知表 5 行，与 5 个节点一一对应——每个节点只发一次。
- 「异常处理审批门禁」显示空态：已签收的运单没有处理方案。

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI 汇总 + 审计事件 |
| GET | `/api/shipments` | 运单列表 |
| GET | `/api/shipments/{id}` | 详情 + 检查点 + 审批记录 |
| POST | `/api/shipments` | 建单 |
| POST | `/api/shipments/{id}/events` | 推送承运商原始轨迹（归一化 + 去重） |
| POST | `/api/shipments/{id}/advance` | 推进一程（演示） |
| POST | `/api/detect-stale?offsetHours=` | 停滞扫描（48h） |
| POST | `/api/shipments/{id}/resolution` | 提交异常处理方案 |
| POST | `/api/approvals/{id}/approve` | 批准方案，恢复运输 |
| POST | `/api/approvals/{id}/reject` | 驳回方案 |
| POST | `/api/shipments/{id}/crash` | 模拟崩溃（清除内存上下文） |
| POST | `/api/shipments/{id}/resume` | 从检查点恢复 |
| GET | `/api/carriers` | 承运商对比统计 |
| GET | `/api/approvals` | 待审批队列 |
| POST | `/api/reset` | 重置演示数据（含审批与账本） |

## 八、实测数据

seed 脚本造了 5 条运单后的真实看板数字：

| 指标 | 值 | 说明 |
|---|---|---|
| 运单总数 | 5 | 顺丰 2 / DHL 1 / UPS 1 / 圆通 1 |
| 在途 | 2 | 运输中 1 + 派送中 1 |
| 异常 | 1 | 路由回退（运输中 → 已揽收） |
| 今日签收 | 2 | 顺丰、DHL 各 1 |
| 平均剩余时效 | 2.4 天 | 各段基准 × 承运商系数 |
| 客户通知 | 20 | 每个「运单 + 节点」一条 |
| 幂等账本 DONE | 20 | 与通知数严格一致 |
| 待审批 | 1 | 异常单方案等主管签字 |
| 检查点 run | 5 | 每条运单一个 run，seq 无断号 |

单条运单完整走完 5 个节点：轨迹 5 条、通知 5 条、检查点 6 条（含 created）。

## 九、与原版/理想方案的差距

- **时效系数是经验值**。0.9 / 1.0 / 1.1 / 1.25 是拍出来的，真实场景应该用历史签收数据回归。
- **ETA 是线性外推**。剩余天数 = 当前段基准 × 系数，没有考虑节假日、清关排队、天气。
- **停滞阈值单一**。所有状态都用 48 小时，但"清关中"和"派送中"的合理停留时间差很多，
  真实系统应该按状态配不同阈值。
- **去重键依赖时间精度**。分钟精度下，同一分钟内同一地点的两次真实推送会被判重复；
  更稳的做法是用承运商提供的事件 ID。
- **承运商接入是静态枚举**。真实系统要从配置中心下发 codeMap，加承运商不该重新发版。
- **通知渠道是假的**。`notifyOnce` 只记一条记录，没有真接短信/APP 推送。

## 十、许可

MIT
