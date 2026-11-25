# 浏览器录制 HTTP 请求能力方案

> 状态：方案评审稿（2026-10-24）
> 参考项目：dsh-web-recorder（本地 `D:\WorkHome\git\github\dsh-web-recorder`，CDP 录制模式的验证来源）
> 关联里程碑：M1–M4（见第 12 节）

---

## 1. 背景与目标

性能/接口测试脚本的编写成本主要在「把业务操作翻译成 HTTP 请求序列」。本方案为插件增加浏览器录制能力：

1. **自动唤起浏览器**（Chrome）；打开后先处**预备态**——登录等准备动作不录制，用户显式点击「开始录制」后才进入采集；
2. 插件在浏览器内部（CDP）**实时记录**录制态期间的业务接口请求（含请求/响应明细）与 UI 操作事件；
3. 停录后**确定性转换器**将请求流生成为 JMeter 测试计划骨架（采样器/HeaderManager/CookieManager）；
4. **Agent 增强层**按需在骨架上做业务分组、变量关联、参数化、断言。

录制层模式（attach/launch、事件配对、实时落盘、自动收官）移植自已验证的 dsh-web-recorder；**JMeter 转换层在参考项目中不存在，为本方案从零设计**。

### 明确不做（v1）

- 不做 WebSocket / SSE 帧级捕获（默认 resourceType 白名单即排除）
- 不支持 Firefox / Safari / Edge（仅支持 Chrome；Edge 支持已按用户要求移除）
- 不做浏览器扩展分发
- 不做 HTTP 代理 / MITM 证书方案

---

## 2. 用户故事（典型走查）

```
① 用户点击聊天面板 ●REC 按钮
   → 弹轻量参数窗（起始 URL / 只采域名，均选填，记住上次）
   → 点「打开」：新开专用录制浏览器实例（见 5.2）
   → 进入【预备态】：不采集任何流量，用户先做登录等准备动作

② 准备就绪后，用户点浏览器内悬浮控制条「●开始录制」（或回 JMeter 点按钮）
   → 进入【录制态】：实时记录请求/响应 + UI 点击/输入事件，jsonl 落盘
   → 悬浮控制条与 JMeter 按钮（■STOP + 请求计数徽标）同步显示状态

③ 用户点悬浮控制条「■停止」/ JMeter 按钮，或直接关闭浏览器窗口
   → 自动收官：宽限 ≤2s 等待未完响应体 → 生成 events.jsonl 终稿
   → 弹产物落点窗：【插入当前测试计划】 / 【另存独立 .jmx】 / 【放弃】
   （预备态直接关浏览器 = 取消：零事件、不弹产物窗，聊天区提示「已取消」）

④ 选择插入当前树：
   确定性转换器生成骨架（事务控制器 + Cookie/Header 管理器 + N 个采样器）
   聊天区提示：「已生成 N 个采样器，需要关联/断言跟我说」

⑤ 用户：「优化一下录制的脚本」
   → Agent 增强回合：读录制数据，做业务分组命名、${var} 关联提取、参数化、加断言
```

---

## 3. 总体架构

```
┌─────────────────────────── JMeter GUI 进程 ───────────────────────────┐
│                                                                        │
│  AiChatPanel(输入卡按钮行)                                             │
│      ●REC 按钮 ──直连──┐                                               │
│                        ▼                                               │
│              ┌─────────────────────┐        ┌──────────────────────┐  │
│  浏览器 ──CDP│  RecorderEngine      │ jsonl  │ recordings/          │  │
│  (Chrome/   │  (agent 旁路，       │──────▶ │ rec_{ts}-{instanceId}/│  │
│   Chrome) ◀─┼─ 薄 CDP 客户端)      │ 实时   │   events.jsonl       │  │
│  WebSocket  └─────────┬───────────┘  落盘   └──────────┬───────────┘  │
│                        │ 停录收割                          │            │
│                        ▼                                  ▼            │
│              ┌─────────────────────┐        ┌──────────────────────┐  │
│              │ SkeletonConverter    │──────▶│ JMeter 测试计划树     │  │
│              │ (确定性,零 LLM)      │ 弹窗   │ (Transaction/采样器/  │  │
│              └─────────────────────┘ 选落点 │  Header/CookieMgr)   │  │
│                                                └──────────┬───────────┘  │
│  Agent 工具面(M3,薄包装同一引擎)                           │ 按需增强     │
│  start/stop/get_recording_status  ◀── 聊天/goal 回合 ──────┘              │
└────────────────────────────────────────────────────────────────────────┘
```

分层原则（对齐 dsh 哲学）：**录制归录制（确定性），转换骨架归代码（确定性），业务理解归模型（LLM 按需）**。

---

## 4. 决策记录

### 4.1 已确认决策（评审共识）

| # | 决策点 | 结论 | 备注 |
|---|--------|------|------|
| D1 | 技术路线 | 自研薄 CDP 客户端 | Java 17 内置 `java.net.http` WebSocket，零新依赖，无 MITM/证书 |
| D2 | 浏览器范围 | v1 仅 **Chrome** | Edge 支持已按用户要求移除（2026-10-26）；`jmeter.ai.recorder.browser` 默认 `chrome`，可配可执行文件绝对路径 |
| D3 | 交互形态 | GUI 录制按钮 | 聊天面板输入卡按钮行，●REC/■STOP 切换 |
| D4 | 按钮联动模型 | 按钮直驱 + 按需增强 | 开/停/转换不经 LLM 回合；Agent 增强由用户自然语言触发 |
| D5 | 浏览器实例 | v1 即带 attach 能力 | cdpUrl 属性 → 扫描本机带调试端口实例 → 新开专用实例（dsh 优先链）**（attach 两腿已于 2026-10-28 移除，现仅存专用实例 + 占用仲裁，见 §5.2）** |
| D6 | UI 事件采集 | 采集点击/输入/提交 | 作为 Agent 增强的业务流上下文 |
| D7 | 转换分层 | 确定性骨架 + Agent 增强 | 骨架走既有元素创建与 schema 校验管线 |
| D8 | 会话生命周期 | dsh 模式（参数与落盘） | url/includeDomains 参数；停录双通道（控制条/按钮/关浏览器自动收官）；jsonl 实时落盘 |
| D9 | 敏感数据 | 凭证全程完整保留 | 落盘/LLM 上下文/测试树三处均明文，见第 10 节风险注记 |
| D10 | 产物落点 | 每次弹窗让用户选 | 插入当前测试计划树 / 另存独立 .jmx / 放弃 |
| D11 | 实施节奏 | 四里程碑 M1–M4 | 见第 12 节 |
| D12 | 启动模型 | 两阶段：预备态 + 显式开始 | 打开浏览器后**不采集**，用户显式点「开始录制」才记录——登录等准备动作不入流；显式取代 dsh `waitSeconds` 静默期（评审补充 2026-10-24） |
| D13 | 骨架包裹层级 | ThreadGroup + TransactionController 双层 | JMeter 引擎只从线程组执行采样，且静态校验在无启用线程组时直接报错——仅包事务控制器的骨架插入空计划后 validate 必 FAIL（评审修复 2026-10-25） |
| D14 | cookie 快照时点 | 开始录制基线 ∪ 录制期 Set-Cookie ∪ 停止时刷新 | 关浏览器停止通道连接已断，收官时快照发不出去；基线取于 ARMED→RECORDING 迁移点（连接必然存活、预备态登录 cookie 必然在场）（评审修复 2026-10-25） |
| D15 | attach 现实预期 | 探活 + 专用实例为主路径 | Chrome 136+ 在默认 profile 下静默忽略调试端口参数，「附着日常浏览器」大多不可行；扫描命中必须探活端点（评审修复 2026-10-25）**（attach 已整体移除，本条仅存档）** |
| D16 | 控制通道防伪造 | CDP 隔离世界承载注入脚本与控制 binding | 注入脚本、UI 事件监听与控制 binding 全部运行在隔离世界（`worldName`/`executionContextName` = `__jaiRecWorld`）——页面主世界的脚本既看不到 `__jaiRec` 也无法伪造开始/停止（真实 Chrome 实测主世界 `typeof __jaiRec === undefined`）。原「一次性令牌」方案可被页面覆盖全局 setter 窃取，已弃用（第二轮评审 P0-1 实证） |
| D17 | 宽限窗与基线等待 | FINALIZING 仍收补拉结果；收官等待基线 future | 收官状态迁移到 FINALIZING 后，宽限窗（≤2s）内到达的响应体/请求体补拉结果照常落盘（原来被 state 检查丢弃 = 宽限空转）；cookie 基线 future 在收官时短超时等待（≤1.5s）——慢应答不再静默丢登录 cookie（评审修复 2026-10-25，P1-2/P1-3） |

### 4.2 待确认假设（未走完评审，采纳推荐值，可低成本翻转）

| # | 假设 | 采纳值 | 若翻转的影响 |
|---|------|--------|--------------|
| A1 | 录制参数来源 | 点 ●REC 弹轻量参数窗（记住上次输入，全局属性可预填），直接「打开」=默认全录 | 改为「立即启动+全局属性」则删参数窗，参数仅认 `jmeter.ai.recorder.*` |
| A2 | Agent 工具面 | 保留薄工具面（`start/stop/get_recording_status` 包装同一引擎），M3 起注册 | 若 v1 按钮专属，M3/M4 中聊天触发与 goal 引用录制的路径后移 |

### 4.3 被否决的备选（留档防翻烧）

- **JMeter 内置代理录制器（ProxyControl）**：活在编译期排除的 `ApacheJMeter_http` 中只能反射驱动；HTTPS 需浏览器信任自签 CA；请求经代理重建有损。
- **Playwright/Selenium Java**：driver/node 二进制进胖 jar 体积爆炸；大量传递依赖撞 JMeter 父级类加载器（pom 中已有 Jackson 遮蔽冲突前科）。
- **纯 LLM 转换**：百级请求 token 爆炸，结构可靠性差。
- **纯确定性转换**：无法产出关联/参数化，带动态 token 的系统回放必失败。

---

## 5. M1 — 录制核心

### 5.1 薄 CDP 客户端（新包 `org.gitee.jmeter.ai.recorder.cdp`）

零第三方依赖，`java.net.http.HttpClient.newWebSocketBuilder()` 直连 DevTools 协议。仅实现所需最小域：

| 域/命令 | 用途 |
|---------|------|
| `HTTP GET /json/version` | 取 `webSocketDebuggerUrl`（browser 级端点） |
| `Target.setAutoAttach`（flatten + waitForDebuggerOnStart） | 自动附着每个页面（含新开标签页/弹窗），获得 per-page sessionId；waitForDebuggerOnStart 兜住新页「先加载后注入」竞态 |
| `Network.enable` + `requestWillBeSent` / `responseReceived` / `loadingFailed` | 请求/响应事件流，`requestId` 配对 |
| `Network.getRequestPostData` / `Network.getResponseBody` | 按需拉取请求体/响应体（收割期补拉） |
| `Page.addScriptToEvaluateOnNewDocument`（`worldName`=隔离世界 + `runImmediately`） | 注入 UI 事件采集脚本 + 悬浮控制条；runImmediately 覆盖 attach 时已加载的既有文档（第二轮评审 P1-5） |
| `Runtime.enable` + `Runtime.addBinding`（`executionContextName`=隔离世界）+ `bindingCalled` | binding 只存在于隔离世界（页面主世界不可见不可调）；接收 UI 事件与悬浮条控制指令 |
| `Storage.getCookies`（老浏览器回退 `Network.getAllCookies`） | cookie 快照：**ARMED→RECORDING 迁移时**取基线（此刻连接必然存活、预备态登录 cookie 必然在场），控制面停止且连接仍活时刷新一次；快照按只采域名过滤；`Network.getAllCookies` 已被 Chromium 弃用，仅回退 |
| `Network.responseReceivedExtraInfo` | 原始响应头通道：`responseReceived.headers` 被 Chrome 裁剪掉 Set-Cookie，录制期 Set-Cookie 从此事件获取（多值以 `\n` 连接，按行拆分后与 response 配对；第二轮评审 P0-2） |

实现要点：

- 事件与命令经单 WebSocket 多路复用（CDP `sessionId` 路由），自维护递增 `id` 与 pending-future 表；
- UI 采集脚本从 dsh `init-script.ts` 移植为等价 JS 常量：捕获阶段监听 `click`/`change`/`submit`，密码输入只记动作不记值；
- 收割宽限：stop 后对 pending 的响应体 `getResponseBody` 最多等待 2s（dsh 同款）；**关浏览器通道下连接已断**，pending 响应体降级为无正文事件（dsh 同款已文档化限制），cookie 以开始时基线为准。

### 5.2 浏览器实例策略（专用实例唯一路径 + 并行占用仲裁）

```
新开专用实例（唯一路径，attach 模式已移除）：
  --remote-debugging-port=0 --user-data-dir={workspace}/browser-profile
  （持久 profile 保留登录态，跨 JMeter 重启稳定）
  端口从 <profile>/DevToolsActivePort 联合轮询读取（端口文件出现 + 端点探活，≤10s 冷启动预算）

并行占用仲裁（Chrome 以 user-data-dir 为单例域，同目录第二次 spawn 会被单例转交
进已有实例——起始页开进对方窗口、新进程退出）：
  spawn 前先取持久 profile 上的跨进程占用声明（FileLock on <profile>/.recorder-claim，
  持有进程退出自动释放）；拿不到声明 = 另一录制实例正在使用，不 spawn 进对方单例域，
  秒级回退临时目录并记录原因（本场登录态不跨会话保留）。
```

**attach 移除动因**：Chrome 136+（2025 起）在默认用户配置目录下**静默忽略** `--remote-debugging-port`——日常浏览器即默认 profile，「附着日常浏览器」在现行版本大多不可行；两条 attach 腿（显式 cdp.url 属性 / PowerShell 扫描本机调试端口实例）连同其配置键、参数窗预填已整体删除。

停止语义：

- **自有实例**（唯一来源）：收官树杀浏览器进程（Windows 上只杀启动器会留子进程带 profile 锁成僵尸）；杀后有界等待进程退出再释放占用声明，防他实例在垂死期抢到声明 spawn 进残留单例域；端点 10s 超时的失败路径同样树杀。
- **JMeter 进程退出**：录制会话活跃时经 shutdown hook 收尾（关进程树、释放声明），防浏览器孤儿化与调试端口敞开（先例：回合快照冲刷的 shutdown hook）。

浏览器关闭或 WebSocket 断开均触发**自动收官**，与按钮停止互为冗余通道；收官 single-flight 幂等。

### 5.3 事件模型（`RecordedEvent`，jsonl 每行一条，实时追加）

对齐 dsh 事件集，裁剪 console（对 JMeter 转换是纯噪音）；所有事件盖 `seq` + `ts`（+页面序号 `pageId`）：

| 事件 | 载荷 |
|------|------|
| `navigate` | `url` |
| `click` | `url, selector, tag, text` |
| `change` | `url, selector, tag, name, value`（密码字段只记动作） |
| `submit` | `url, selector` |
| `request` | `requestId, method, url, resourceType, headers, postData?` |
| `response` | `requestId, status, url, headers, body?, bodyTruncated?` |
| `requestfailed` | `requestId, url, errorText` |

过滤（采集期，非白名单请求不登记 requestId，其响应/失败事件自然丢弃）：

- `resourceType` 白名单默认 `xhr,fetch`（`jmeter.ai.recorder.resource.types` 可配）；
- `includeDomains` 非空时仅采命中域名；
- 采集仅发生在 RECORDING 态——ARMED 预备态（登录等准备动作）零采集（见 5.4），取代 dsh 的 `waitSeconds` 静默期；
- 落盘 body 截断至 `maxBodyBytes`（默认 65536），截断标记随事件。

### 5.4 会话状态机与控制面

引擎状态机（进程内单会话；多 JMeter 实例各自独立，录制引擎不进 IPC 注册表）：

```
IDLE ──点●REC(参数窗)──▶ ARMED ──显式开始──▶ RECORDING ──停止/关浏览器──▶ 收官
                          │
                          └──关浏览器──▶ 取消（零事件，不弹产物窗）
```

**ARMED（预备态）不采集任何流量**——登录、导航到目标页等准备动作不入录制（D12）。这是 dsh `waitSeconds` 静默期的显式化替代：静默窗口不再靠猜秒数，而是用户亲手按下开始键；参数窗随之去掉静默期项。

两个控制面，同步驱动同一状态机：

- **浏览器内悬浮控制条**（主控制面——用户操作期间注意力所在处）：CDP 注入的固定悬浮胶囊（右上角、高 z-index），状态同步：灰「● 开始录制」（预备态）⇄ 红「■ 停止 + 请求计数」（录制态）；点击经 `Runtime` binding 回传引擎切换状态。随 `addScriptToEvaluateOnNewDocument` 每页注入、SPA 导航存活；CDP 注入的脚本不受页面 CSP 限制。
- **JMeter 面板按钮**（输入卡按钮行，模型选择器/Stop 同排）：`●REC`（空闲，点击弹参数窗）→ `⏺ PREP`（预备中，点击 = 开始录制）→ `■STOP + 请求计数徽标`（录制中，点击 = 停止收官）→ `…`（收割瞬态）；悬浮控制条失效时面板按钮可独立完成全流程（降级兜底）。

点击 ●REC →（A1）轻量参数窗：起始 URL / 只采域名，选填，记住上次，`jmeter.ai.recorder.*` 预填；直接「打开」= 默认全录（autoAttach 覆盖录制实例全部标签页，空域名过滤 = 全量明文落盘，可按需收紧）。停录双通道（控制条/面板按钮 + 关浏览器自动收官）与 single-flight 幂等收官不变。

### 5.5 落盘

`{recordings}/rec_{yyyyMMdd-HHmmss}-{instanceId}/events.jsonl`（`recordings` = `jmeter.ai.recorder.output.dir` 解析结果，默认 `{workspace}/recordings`；定宽 `yyyyMMdd` 前缀保证字典序 = 时间序、跨年不失效，instanceId 段隔离双实例——照抄 SnapshotNames 先例）。实时追加、崩溃不丢已录数据；无自动清理（与 autosave 累积策略一致），恢复/复盘走技能文档说明。

---

## 6. M2 — 确定性转换器（`org.gitee.jmeter.ai.recorder.convert`）

输入 events.jsonl，输出 JMeter 树片段。**零 LLM**，全部走既有 `JMeterElementManager` 创建管线（ELEMENT_CLASS_MAP + schema 校验），可测试。

### 6.1 映射规则

| 录制数据 | 生成元素 | 规则 |
|----------|----------|------|
| 整场录制 | `ThreadGroup`「录制 {时间戳}」（1 线程 1 迭代起步） | 最外层包裹——JMeter 引擎只从线程组执行采样，且静态校验在无启用线程组时直接报错；线程数/迭代留 Agent 增强调整（D13） |
| 整场录制（第二层） | `TransactionController`「录制 {时间戳}」 | ThreadGroup 内包裹全部采样器与配置元件 |
| 高频 origin（协议+域名+端口） | `HTTPRequestDefaults`（domain/port/protocol） | 统计出现频率取主 origin；**命中判定须协议一致**（http 采样器不继承 https defaults）；否则写完整 URL |
| cookie 三源合并（基线 ∪ 录制期 `Set-Cookie`（ExtraInfo）∪ 停止刷新） | `CookieManager`（clearEachIteration=false） | 身份 = 规范化 domain + **path** + name（同名不同 path 不合并；Set-Cookie 无 Domain 回退 URL host、无 Path 按 RFC 6265 默认路径；`Max-Age=0`/过期 `Expires` 执行删除语义）；**收官刷新（refresh）存在时为权威终态**（避免被服务端删除的 baseline 残留）；关浏览器通道靠基线 + Set-Cookie 闭环（D14） |
| 出现 ≥1 次的业务请求头 | `HeaderManager`（每场一份） | **剥离浏览器固有/上下文头**：`host/content-length/user-agent/accept/accept-encoding/accept-language/connection/upgrade/origin/cache-control/pragma/if-none-match/if-modified-since` 与 `sec-ch-*`/`sec-fetch-*` 前缀（Origin 因目标而异，全局化会改变 CORS 行为）；`cookie/authorization` 不进全局 HeaderManager（前者归 CookieManager，后者按 6.2 留采样器级）；`referer` 属业务头保留 |
| 每个 request（白名单后） | `HTTPSamplerProxy` | 命名 `方法 路径?查询#序号`；**无体 GET 类请求**的 query 拆进 arguments（JMeter 拼查询串）；**带体请求** query 留在路径上——表单体拆 `Arguments`，JSON/其他 raw body 进 body data + Content-Type 头（arguments 与 raw body 不混用） |
| 重定向中间跳 | 跳过 | 同 `requestId` 多次 `requestWillBeSent` 带 `redirectResponse`，只取最终请求 |
| UI 事件 | 不生成元素 | 仅作 Agent 增强层的数据源 |
| 断言/定时器/控制器嵌套 | 不生成 | 归 Agent 增强层 |

`authorization` 等凭证头按 D9 明文保留在采样器级 HeaderManager（与请求同保真）。

### 6.2 产物落点弹窗（D10）

收官后弹模态窗，展示摘要（请求数/命中域名/时长/将生成采样器数）三选一：

- **插入当前测试计划**：骨架挂到测试计划根下（不动既有内容）；若此刻有活跃 Agent 回合在编辑树，此按钮禁用并提示「Agent 正在编辑测试计划，可另存文件或稍后导入」（jsonl 已安全落盘，可后续重导入）；
- **另存独立 .jmx**：骨架（含 TestPlan 根 + ThreadGroup 包裹，构成完整可打开文件）序列化为新文件（默认 workspace 下 `recording-{时间戳}-{instanceId}.jmx`），用户自行 `open_jmx_file` 打开；
- **放弃**：不入树，jsonl 保留（逃生门）。

---

## 7. M3 — Agent 增强层与工具面

### 7.1 增强流程（按需触发）

聊天提示语（M2 弹窗关闭后自动附一行）引导用户说「优化录制的脚本」。Agent 增强回合的标准动作（写入技能文档，教而不是硬编码）：

1. 读 `recordings/` 最新场次 `events.jsonl`（UI 事件与请求时间交错 → 业务步骤边界）；
2. 事务分组：按 UI 点击聚类重命名采样器/嵌套 TransactionController；
3. 关联提取：响应中的 id/token → `RegexExtractor`/`JSONPostProcessor` → 后续请求引用 `${var}`；
4. 参数化：明显输入值（用户名/搜索词）→ `UserDefinedVariables`/CSV；
5. 断言：按响应 status/关键业务字段补 `ResponseAssertion`/JSON 断言；
6. 用既有 update/batch_update/create 工具落改动（走 schema 校验）。

新参考文档 [`recording-workflow.md`](../src/main/jmeter-agent/skills/jmeter/references/recording-workflow.md)：录制数据结构、增强套路、反模式（如不要把登录期 cookie 硬编码两份）。

### 7.2 Agent 工具面（A2）

`tools/recorder` 四工具薄包装同一 `RecorderEngine`，一一映射两阶段状态机：`open_recording_browser(url?, include_domains?)`（打开浏览器入预备态）/ `begin_recording()`（显式开始）/ `stop_recording()`（停止收官）/ `get_recording_status()`（当前态与计数）。供聊天自然语言触发（「打开录制浏览器……好，开始录」）、CLI/IPC 回合与 M4 goal 使用；与 GUI 按钮/悬浮控制条互斥于同一单会话。

---

## 8. M4 — goal / 冒烟闭环集成

- goal 回合可经工具面引用**已有**录制场次做增强与验证（`validate_test_plan` + `run_test smoke` 全链路复用）；
- `/goal` 需求含「基于录制」时，goal 提示词引导 Agent 先读 recordings 指定场次；
- 录制本身仍需人工操作浏览器，不进 goal 自主循环（Agent 不代操作浏览器，边界与 dsh 一致）。

---

## 9. 配置项（`jmeter-ai-sample.properties` 同步补充）

| 属性 | 默认 | 说明 |
|------|------|------|
| `jmeter.ai.recorder.enabled` | `true` | 总开关，false 时不注册按钮与工具 |
| `jmeter.ai.recorder.browser` | `chrome` | `chrome`/可执行文件绝对路径（Edge 不支持） |
| `jmeter.ai.recorder.resource.types` | `xhr,fetch` | resourceType 白名单 |
| `jmeter.ai.recorder.max.body.bytes` | `65536` | 落盘 body 截断 |
| `jmeter.ai.recorder.output.dir` | `{workspace}/recordings` | 录制数据目录 |

---

## 10. 隐私与安全注记（D9 的既定取舍）

- **决定**：cookie/token/authorization 从落盘、LLM 上下文到测试树**全程明文**。理由：录的是用户本机自己操作的流量，首要目标是「能直接回放需登录的系统」。
- **已知代价（接受）**：凭证全文会进入 LLM 上下文（Agent 直读录制文件），并随 LangSmith tracing 上送（若开启）。方案不在数据通路上脱敏，后续若需收紧，最小改动点在「技能文档的读取指引」一处。
- **保留的非隐私截断**：技能文档指引 Agent 读 events.jsonl 时对超长正文按 16KB 截断（token 经济性措施，不是脱敏）；不设独立的「LLM 摘要」生成环节。
- 录制文件含完整凭证，`recordings/` 目录的共享/提交由用户自行负责（技能文档中提示）。

---

## 11. 边界与已知限制

- WebSocket/SSE 帧不捕获（白名单即排除）；需压测长连接的场景另行手写；
- 仅支持 Chrome；Firefox/Safari/Edge 不在支持范围；
- CDP 注入脚本不受页面 CSP 限制；真正的覆盖缺口是**跨域 iframe 与 shadow DOM 内的 UI 事件**（网络事件不受影响，UI 事件缺失时增强层退化为按 URL 语义分组）；
- 录制实例内**所有**标签页流量都会被记录（空域名过滤 = 全量落盘，可在参数窗收紧）；跨域 iframe 的 UI 事件依赖注入覆盖情况；
- `document` 类型导航默认不生成采样器（JMeter 的 HTTP 采样器语义不同于页面导航），导航仅记 `navigate` 事件；
- 单实例并发录制会话数 = 1；响应体超过 4MB（编码长度）不拉取（防大导出文件内存尖峰）；UI 事件载荷服务端截断（text 200 / selector 300 / value 200）；
- `navigate` 事件与 cookie 快照同样受只采域名约束（不把跨域导航与全站 cookie 写入产物）；
- 单场录制 = 单段：RECORDING 一旦停止即收官，录制中途暂停/多段拼场留待后续迭代。

---

## 12. 里程碑与验收

| 里程碑 | 内容 | 验收标准 |
|--------|------|----------|
| M1 录制核心 | 薄 CDP 客户端、实例优先链（含探活）、两阶段状态机（预备/录制）、事件采集、面板按钮 + 浏览器内悬浮控制条 + 参数窗、jsonl 落盘、JVM 退出收尾钩子 | Chrome 中先登录（预备态，验证零采集）再显式开始录制列表页操作：`events.jsonl` 含成对 request/response 与 UI 事件且**不含登录期请求**；关浏览器自动收官（cookie 以开始基线闭环）无损 |
| M2 确定性转换器 | 映射规则全表、产物落点弹窗 | 弹窗选插入后，树上出现事务控制器+采样器 N 个，`validate_test_plan` PASS；骨架对录制流回放（smoke）行为与浏览器一致（静态站） |
| M3 Agent 增强层与工具面 | 技能文档、聊天引导、三工具 | 「优化录制的脚本」一句话完成关联+断言（演示站：下单→支付 token 传递）；聊天可 start/stop 录制 |
| M4 goal/冒烟集成 | goal 引用录制场次 | `/goal 基于 recordings 最新录制做增强并通过冒烟` 全程无人工干预跑通 |

依赖顺序 M1→M2→M3→M4，每个里程碑独立可交付。

---

## 13. 开放问题

1. **A1/A2 两个假设的正式确认**（第 4.2 节）——当前按推荐值设计，翻转成本均限于单个里程碑内的局部改动；
2. 录制中用户切换 JMeter 测试计划文件（Load/Close）时，M2 弹窗「插入当前树」的落点语义（当前方案：按弹窗时刻的树为准）；
3. `recordings/` 目录是否需要与 autosave 一致的「无清理」策略确认（当前：一致，不清理）。
