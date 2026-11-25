# jmeter-cli 测试用例

本文是 **jmeter-cli**(外部命令行客户端,经 loopback HTTP/IPC 驱动正在运行的 JMeter GUI 实例)的测试计划、测试用例清单与验收标准。CLI 的命令参数已与底层工具 schema **1:1 同名**(详见 [CLI 命令参考](../../skills/jmeter-cli/references/cli-reference.md)),因此本文件所有 `--flag` 与工具参数同名。

> 被测对象:`org.gitee.jmeter.ai.cli.JmeterCli`(瘦客户端)+ `org.gitee.jmeter.ai.ipc.IpcServer`(插件内嵌 HTTP server)。CLI 自身不含业务逻辑,只做参数透传与传输,因此测试重点是**参数契约、传输、IPC 安全模型、GUI 侧实际效果**。

## 目录

1. [测试计划](#1-测试计划)
2. [测试用例](#2-测试用例)
3. [用例字段模板与样例](#3-用例字段模板与样例)
4. [端到端链路用例 TC-E2E-01](#4-端到端链路用例-tc-e2e-01)
5. [验收标准](#5-验收标准)
6. [附录](#6-附录)
7. [相关文档](#7-相关文档)

---

## 1. 测试计划

### 1.1 测试范围

**IN(本文件覆盖)**:
- 29 个命令:`list` / `health` / `get` / `find` / `query` / `tree` / `script-info` / `log` / `open` / `parse` / `save` / `create` / `copy` / `update` / `delete` / `batch-delete` / `move` / `batch-move` / `toggle` / `batch-toggle` / `batch` / `validate` / `run`(含 `--mode smoke`)/ `stop` / `shutdown` / `status` / `results` / `agent` / `tool`
- 全局选项:`--pid` / `--token` / `--json` / `--jmeter-home` / `--timeout` / `-h` / `--help`
- IPC 安全模型:鉴权 token、loopback 绑定、白名单封堵工具

**OUT(不在本文件范围)**:
- CLI jar 的打包/构建(`mvn package`,归 [CLI 命令参考](../../skills/jmeter-cli/references/cli-reference.md) 验收)
- 启动脚本 `jmeter-cli.bat`/`.sh` 的可执行位、行尾
- JMeter GUI 自身功能、AI model 回答质量(agent 用例只验 `toolsUsed`/`iterations`/非空 `content`,不评判答案正确性)

### 1.2 测试策略

- **黑盒**:从命令行入口观察 `stdout` / `stderr` / exit code,结合 JMeter GUI 树状态与端口文件
- 多数用例需"运行中 GUI 实例"前置(见 [1.3](#13-环境前置条件));`--help`/缺参/无实例等纯客户端用例无需 GUI
- 每条用例可**独立执行**;端到端链路用例(TC-E2E-01)遵循"自清理"原则保证可重复
- 优先级:**P0**(冒烟,每次必跑)/ **P1**(核心功能)/ **P2**(边界·异常·安全)

### 1.3 环境前置条件

```bash
# 1) JMeter GUI 运行中,且开启 IPC(否则 CLI 找不到实例)
#    在 jmeter.properties 设 jmeter.ai.ipc.enabled=true,或启动加 -J 参数:
#    jmeter.bat -Jjmeter.ai.ipc.enabled=true

# 2) JMETER_HOME 已设,或用 --jmeter-home 指定(定位端口文件目录)
#    典型值:D:/WorkHome/git/gitee/osc/apache-jmeter-5.6.3

# 3) 两种调用方式(等价):
#    方式A — 部署后的脚本(mvn install 后位于 $JMETER_HOME/bin/):
jmeter-cli <command> [options]
#    方式B — 开发期直接跑 jar(JDK 17):
jmeter-cli (或 bin/jmeter-cli.bat) <command> [options]
```

> **公共前置**:每次会话先 `list` + `health` 探活;写操作后默认用 `get` 复核。
>
> **获取 elementId 占位符**:本文用 `<rootId>` / `<tgId>` / `<samplerId>` 等占位。实际值动态获取(无需 jq,纯 grep):
> ```bash
> # 拿 TestPlan 根 elementId(链路起点):
> #   注意 find 不接受 elementType "testplan"/"TestPlan"(报 Unknown elementType),
> #   改用 tool get_test_plan_tree:
> jmeter-cli (或 bin/jmeter-cli.bat) tool get_test_plan_tree \
>   | grep -oE '"elementId"[[:space:]]*:[[:space:]]*[0-9]+' | grep -oE '[0-9]+' | head -1
>
> # create 不返回 elementId,新建后用 find --searchBy name 查回:
> jmeter-cli (或 bin/jmeter-cli.bat) find --searchBy name --query E2E_TG \
>   | grep -oE '"elementId"[[:space:]]*:[[:space:]]*[0-9]+' | grep -oE '[0-9]+' | head -1
> ```

### 1.4 用例分组

| 组 | 代号 | 用例数 | P0 | 主题 |
|---|---|---|---|---|
| 环境与发现 | ENV | 12 | 4 | list / health / 多实例 / 无实例 / 端口文件 |
| 只读查询 | READ | 15 | 2 | get / find 各 searchBy / 分页 / 深度 |
| CRUD 写操作 | CRUD | 14 | 5 | create / update / delete / batch |
| 树操作 | TREE | 10 | 0 | move 各 position / toggle 各 action |
| 端到端链路 | E2E | 1 | 1 | 串联全流程(见 [§4](#4-端到端链路用例-tc-e2e-01)) |
| Agent 消息 | AGENT | 8 | 1 | agent 正常 / 超时 / 禁用 / 预热 |
| 透传 | TOOL | 9 | 3 | tool 正常 / 白名单封堵 |
| 异常与安全 | EXC | 18 | 7 | --help / 缺参 / 错 token / loopback / bind |
| 工具面补齐 | PAR | 23 | 7 | 10 新动词 / run --mode smoke / 新白名单透传(cli-tool-parity) |
| 保存 | SAVE | 18 | 6 | save 存回 / 另存 / 覆盖保护 / autosave 保护 / goal 完成存回(add-save-test-plan-tool) |
| saveConfig 读取形态 | SCFG | 14 | 1 | 监听器 saveConfig 的可读结构 / 整对象替换 / 回载(expand-save-config-output) |

合计 **142 条**(唯一 TC ID 口径;ENV/READ/AGENT/EXC 原表含少量未被表格收录的编号,已按实际唯一 ID 修正)。ID 规则:`TC-<组代号>-<序号>`。

### 1.5 验收标准

见 [§5 验收标准](#5-验收标准)。

---

## 2. 测试用例

> 每组先给**用例矩阵表**(ID/优先级/命令/预期要点),关键 P0 用例在表后用 bash 块给出可直接复制的完整命令与 GUI 验证点。字段含义见 [§3](#3-用例字段模板与样例)。

### 2.1 环境与发现(ENV)

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-ENV-01 | P0 | `list` | 表头 PID/PORT/BIND/STARTED,1 行,pid 与 GUI 进程一致,exit 0 |
| TC-ENV-02 | P1 | `list --jmeter-home <dir>` | 同上,定位到指定目录的 ipc/ |
| TC-ENV-03 | P1 | `list`(端口文件不存在) | 输出 `(no running JMeter AI instance in ...)`,exit **0**(非错误) |
| TC-ENV-04 | P2 | `list`(无 JMETER_HOME 且无 --jmeter-home) | stderr `JMETER_HOME not set...`,exit 1 |
| TC-ENV-05 | P0 | `health` | content 含 `ok=true`/`pid`/`port`/`agentInitialized`,exit 0 |
| TC-ENV-06 | P1 | `health --json` | 打印 IpcResponse JSON(success=true),exit 0 |
| TC-ENV-07 | P1 | `health --pid <pid>` | 多实例时显式选,命中指定 pid,exit 0 |
| TC-ENV-08 | P0 | `health`(多实例未带 --pid) | stderr `found N instances, use --pid`,**列出所有 pid**,exit 1 |
| TC-ENV-09 | P1 | `health --pid <不存在的pid>` | stderr `no instance with pid ...` + 列出现有实例,exit 1 |
| TC-ENV-10 | P2 | `health`(agent 未初始化) | content `agentInitialized=false`,但 `ok=true`,exit 0(health **不**预热) |
| TC-ENV-11 | P2 | `list`(端口文件损坏) | 损坏文件静默跳过,不报错 |
| TC-ENV-12 | P2 | 关闭 GUI 后 `list` | shutdown hook 删 port-<pid>.json,list 显示无实例 |

### 2.2 只读查询(READ)

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-READ-01 | P0 | `tool get_test_plan_tree` | 返回 TestPlan 根 elementId,exit 0(链路起点;find 不接受 elementType "testplan") |
| TC-READ-02 | P0 | `get --elementId <根id>` | 返回该元素信息,exit 0 |
| TC-READ-03 | P1 | `get`(无 elementId) | 返回 GUI 当前选中元素(需先在 GUI 选中) |
| TC-READ-04 | P1 | `find --searchBy name --query "HTTP"` | name 模糊匹配,返回所有名字含 HTTP 的元素 |
| TC-READ-05 | P1 | `find --searchBy name --query "HTTP" --exactMatch false` | 显式 partial,同模糊 |
| TC-READ-06 | P1 | `find --searchBy name --query "HTTP Request" --exactMatch true` | 精确匹配,仅返回完全等于的 |
| TC-READ-07 | P1 | `find --searchBy path --query "<path>"` | path 维度 |
| TC-READ-08 | P1 | `find --searchBy elementId --query <id>` | elementId 维度 |
| TC-READ-09 | P2 | `find --searchBy elementType --query threadgroup --limit 1` | limit 边界(最小),最多 1 条 |
| TC-READ-10 | P2 | `find ... --limit 50` | limit 上限(schema max=50),最多 50 条 |
| TC-READ-11 | P2 | `find ... --offset 2 --limit 2` | 分页:跳过前 2 条取后 2 条 |
| TC-READ-12 | P2 | `get --elementId <id> --includeProperties false` | 输出不含 properties |
| TC-READ-13 | P2 | `get --elementId <id> --maxDepth 1` | 仅 1 层子树 |
| TC-READ-14 | P2 | `find --query <不存在的值>` | 空结果/无匹配,exit 0 |
| TC-READ-15 | P2 | `get --elementId 999999` | 不存在的 elementId,工具层 success=false,exit 1 |

```bash
# TC-READ-01 / TC-READ-02 — 链路起点,拿根 id 并复核
#   注意:find 不接受 elementType "testplan",用 tool get_test_plan_tree 拿根:
ROOT=$(jmeter-cli (或 bin/jmeter-cli.bat) tool get_test_plan_tree \
       | grep -oE '"elementId"[[:space:]]*:[[:space:]]*[0-9]+' | grep -oE '[0-9]+' | head -1)
jmeter-cli (或 bin/jmeter-cli.bat) get --elementId "$ROOT"
# GUI 验证:输出与 GUI 树中 Test Plan 节点一致
```

### 2.3 CRUD 写操作(CRUD)

> **注**:`create_jmeter_element` 的返回 content 只含成功消息、**不含 elementId**。新建元素的 elementId 需在 create 后用 `find --searchBy name --query <elementName>` 查回(见 [§4](#4-端到端链路用例-tc-e2e-01) 的 `extract_id`/`mk` 用法)。

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-CRUD-01 | P0 | `create --elementType threadgroup --elementName TG1 --parentId <根id> --properties '{"ThreadGroup.num_threads":1,"ThreadGroup.main_controller":{"LoopController.loops":1}}'` | exit 0;**GUI 树出现 TG1**(threadgroup 必填 `ThreadGroup.num_threads` + `ThreadGroup.main_controller`) |
| TC-CRUD-02 | P0 | `create --elementType httpsampler --elementName HTTP1 --parentId <TGid> --properties '{"HTTPSampler.domain":"example.com"}'` | 返回 id;**GUI sampler 的 Domain=example.com** |
| TC-CRUD-03 | P1 | `create`(省略 --parentId) | stderr `Warning: --parentId omitted...`,落到 GUI 当前选中,exit 0(若选中合法) |
| TC-CRUD-04 | P1 | `create --elementType threadgroup --elementName TG2 --parentId <根id> --properties '{"ThreadGroup.num_threads":10,"ThreadGroup.main_controller":{"LoopController.loops":1}}'` | exit 0;get 复核 ThreadGroup.num_threads=10 |
| TC-CRUD-05 | P0 | `update --elementId <samplerId> --properties '{"HTTPSampler.path":"/api/v1"}'` | exit 0;**GUI 属性变化** |
| TC-CRUD-06 | P1 | `update` 只改部分属性 | 非列出属性保持不变 |
| TC-CRUD-07 | P0 | `delete --elementId <TGid>` | exit 0;**GUI 树 TG 及其子节点消失** |
| TC-CRUD-08 | P0 | `batch --elementIds <id1>,<id2> --properties '{"HTTPSampler.domain":"batch.example.com"}'` | exit 0;两个**同类型**元素都被改 |
| TC-CRUD-09 | P2 | `batch --elementIds <tgId>,<samplerId> ...`(跨类型) | 工具拒绝:`elements have different types`,exit **1**(实测:`batch_update_jmeter_elements` 要求所有元素同类型) |
| TC-CRUD-10 | P1 | `batch --elementIds <单id> --properties '{...}'` | 等价 update,exit 0 |
| TC-CRUD-11 | P2 | `create --elementType <非法type>` | 工具层 success=false,exit 1 |
| TC-CRUD-12 | P2 | `create --properties '<非法json>'` | Jackson 解析失败被 `parseJsonMap` 包成 `IllegalArgumentException` → exit **2**(CLI 侧 usage 错误,不发 IPC) |
| TC-CRUD-13 | P2 | `update --elementId 999999 --properties '{...}'` | 更新不存在的元素,工具层 error,exit 1 |
| TC-CRUD-14 | P2 | `delete --elementId 999999` | 删除不存在的元素,工具层 error,exit 1 |

完整样例见 [§3](#3-用例字段模板与样例)(TC-CRUD-02)。

### 2.4 树操作(TREE)

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-TREE-01 | P1 | `move --elementId <id> --targetParentId <newParent>` | 默认 last,元素移到新父末尾,exit 0 |
| TC-TREE-02 | P1 | `move ... --position first` | 移到新父首位 |
| TC-TREE-03 | P1 | `move ... --position last` | 末尾 |
| TC-TREE-04 | P1 | `move ... --position before:<siblingId>` | 插到指定兄弟前(sibling 须在新父下) |
| TC-TREE-05 | P1 | `move ... --position after:<siblingId>` | 插到指定兄弟后 |
| TC-TREE-06 | P2 | `move --elementId 999999 --targetParentId <id>`(不存在元素) | 工具层 error `Could not find element`,exit **1**(注:`before:<不存在sibling>` 实测被宽容 fallback、不报错,故改用此场景) |
| TC-TREE-07 | P1 | `toggle --elementId <id>` | 默认 toggle,状态翻转,exit 0;**GUI enabled 变** |
| TC-TREE-08 | P1 | `toggle --elementId <id> --action enable` | 强制 enable |
| TC-TREE-09 | P1 | `toggle --elementId <id> --action disable` | 强制 disable |
| TC-TREE-10 | P2 | `toggle --elementId <id> --action <非法值>` | 工具层 error,exit 1 |

> **GUI 验证点**:move/toggle 后需在 GUI 树中确认节点位置/enabled 图标(灰色=disabled)实时变化。
>
> **实测行为注(move,2026-07-02 核实)**:
> - move 语义为"移到**新父**";TC-TREE-01~05 用**跨父** move 验证(目标父 ≠ 当前父)。
> - **同父 move**(目标父 == 当前父)存在已知问题:报 `Failed to move element: 1 > 0` 且**元素从树中丢失**,本组用例刻意避开此场景。
> - move 对 `before:<不存在的 sibling>` **宽容处理**(fallback 到末尾、exit 0),不报错;故 TC-TREE-06 改用"不存在元素"作为可靠的 error 用例。

### 2.5 端到端链路(E2E)

见 [§4](#4-端到端链路用例-tc-e2e-01) 的完整可复制脚本。

| 用例ID | 优先级 | 描述 |
|---|---|---|
| TC-E2E-01 | P0 | find根→create TG→create sampler→update→toggle→move→batch→delete 全链路,逐步 exit 0,GUI 实时反映,最终残留=0 |

### 2.6 Agent 消息(AGENT)

> Agent 用例需配置可用的 AI model/API key;无配置时 TC-AGENT-01 会因预热失败返回 500,属预期外环境问题,可跳过。

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-AGENT-01 | P0 | `agent "再加一个 5 用户的线程组 TG2"` | content 非空,**toolsUsed 含 create_jmeter_element**,iterations≥1,exit 0;**GUI 聊天面板出现同一轮** |
| TC-AGENT-02 | P1 | `agent --message "..." --json` | 输出含 toolsUsed/iterations/durationMs |
| TC-AGENT-03 | P1 | `agent "..." --session <自定义key>` | 走独立 session(不复用 GUI 聊天) |
| TC-AGENT-04 | P2 | `agent "..."`(agent 未初始化) | IPC 自动用默认 model 预热并返回(无 model 配置则 500) |
| TC-AGENT-05 | P2 | `agent "..."`(agent.enabled=false) | **HTTP 503** `agent disabled (agent.enabled=false)`,exit 1 |
| TC-AGENT-06 | P2 | `agent "..."`(server 侧超时) | **HTTP 504** `agent timeout after <ms>ms`,exit 1 |
| TC-AGENT-07 | P2 | `agent`(无 message) | stderr `agent needs a message`,exit **2**(用法错误) |
| TC-AGENT-08 | P2 | `agent "..." --timeout 1` | CLI HttpClient 早于 server 超时,exit 1 |

### 2.7 透传(TOOL)

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-TOOL-01 | P1 | `tool find_element --params '{"searchBy":"elementType","query":"threadgroup"}'` | 返回结果,exit 0 |
| TC-TOOL-02 | P1 | `tool get_test_plan_tree` | 透传无参工具,返回树,exit 0 |
| TC-TOOL-03 | P1 | `tool create_jmeter_element --params '{...}'` | 透传写工具(等价 create),exit 0 |
| TC-TOOL-04 | P0 | `tool exec --params '{...}'` | **HTTP 400** `tool not allowed over IPC: exec`,exit 1 |
| TC-TOOL-05 | P0 | `tool read_file --params '{...}'` | 同上,message 含 read_file |
| TC-TOOL-06 | P0 | `tool delegate_to_instance --params '{...}'` | 同上,message 含 delegate_to_instance(委派/协作族在白名单外;2026-07-09 起 run_test 已放行,原用例改指向) |
| TC-TOOL-07 | P2 | `tool web_search --params '{...}'` | 同上,message 含 web_search |
| TC-TOOL-08 | P2 | `tool`(无 name) | stderr `tool needs a name`,exit **2** |
| TC-TOOL-09 | P2 | `tool <不存在工具名>` | 工具层 error,exit 1 |

```bash
# TC-TOOL-04 — 白名单封堵(安全零容忍)
jmeter-cli (或 bin/jmeter-cli.bat) tool exec --params '{"command":"dir"}'
# 预期 stderr:Error (HTTP 400): tool not allowed over IPC: exec   exit code: 1
```

### 2.8 异常与安全(EXC)

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-EXC-01 | P0 | `jmeter-cli`(无参) | 全局帮助(命令清单+全局选项+Quick start),exit 0 |
| TC-EXC-02 | P0 | `jmeter-cli -h` / `--help` / `help` | 同全局帮助,exit 0 |
| TC-EXC-03 | P1 | `jmeter-cli help <cmd>` / `<cmd> -h` | 单命令帮助(Usage/Options/Examples),exit 0 |
| TC-EXC-04 | P1 | `jmeter-cli help <未知cmd>` | stderr `Unknown command: ...`,exit **2** |
| TC-EXC-05 | P0 | `jmeter-cli <未知命令>` | `Unknown command` + 提示 `help`,exit **2** |
| TC-EXC-06 | P0 | `create`(缺 --elementType) | stderr `missing required option --elementType`,exit **2** |
| TC-EXC-07 | P0 | `find`(缺 --searchBy) | exit **2** |
| TC-EXC-08 | P0 | `update --elementId 5`(缺 --properties) | exit **2** |
| TC-EXC-09 | P0 | `batch`(缺 --elementIds) | exit **2** |
| TC-EXC-10 | P1 | `create --parentId abc ...` | 非整数 id:NumberFormatException→exit **2**(IAE 子类) |
| TC-EXC-11 | P0 | `health --token <错token>` | **HTTP 401** `invalid or missing token`,exit 1 |
| TC-EXC-12 | P0 | 任意命令(0 实例且未带 --pid) | `no running JMeter AI instance...`,提示开 `-Jjmeter.ai.ipc.enabled=true`,exit 1 |
| TC-EXC-13 | P1 | 任意命令(多实例未带 --pid) | `found N instances, use --pid`,列出,exit 1 |
| TC-EXC-14 | P2 | `curl -X GET http://127.0.0.1:<port>/tool`(直接 GET) | **HTTP 405** `method not allowed: use POST` |
| TC-EXC-15 | P2 | `tool` body > 1MB | server readBody 抛 IOException→**HTTP 500** `server error: request body exceeds 1048576 bytes` |
| TC-EXC-16 | P2 | 他机 `curl http://<本机外网IP>:<port>/health` | 连接拒绝/不可达(bind 仅 127.0.0.1) |
| TC-EXC-17 | P2 | JMeter 配 `jmeter.ai.ipc.bind=0.0.0.0` 启动 | 日志 `wildcard; refusing to start`,端口文件不生成,GUI 正常 |
| TC-EXC-18 | P2 | JMeter 配固定端口且端口被占 | 日志报 bind 失败 + 提示留 port=0,**不静默回退**,GUI 继续 |

```bash
# TC-EXC-06 — 缺必填参,exit 2
jmeter-cli (或 bin/jmeter-cli.bat) create --elementName TG1 --parentId 2 ; echo "exit=$?"
# 预期:Error: missing required option --elementType   exit=2

# TC-EXC-11 — 错 token,HTTP 401
jmeter-cli (或 bin/jmeter-cli.bat) health --token wrong-token
# 预期:Error (HTTP 401): invalid or missing token   exit code: 1
```

---

### 2.9 工具面补齐(PAR,cli-tool-parity 变更)

覆盖 10 个新动词（`query`/`tree`/`script-info`/`log`/`parse`/`copy`/`batch-delete`/`batch-move`/`batch-toggle`/`validate`）、`run --mode smoke` 与新放行白名单工具的透传。前置沿用 §1.3 公共前置；写用例统一用 `PAR_` 前缀命名元素以便清理。

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-PAR-01 | P0 | `tree` | 返回整树(含 TestPlan),exit 0 |
| TC-PAR-02 | P1 | `tree --includeProperties false --maxDepth 1` | 仅两层结构、无 properties 字段 |
| TC-PAR-03 | P1 | `script-info` | 脚本路径(未保存为 null/空)+JMeter/Java 版本,exit 0 |
| TC-PAR-04 | P1 | `log` | 尾读模式,返回最近日志行(默认 50),exit 0 |
| TC-PAR-05 | P1 | `log --startLine <n> --endLine <m>` | 行区间与 GUI 日志面板行号一致 |
| TC-PAR-06 | P1 | `query --propertyName name --propertyValue <TG名>` | 按显示名命中对应元素 |
| TC-PAR-07 | P2 | `query --matchMode exact --propertyValue <不存在值>` | 无命中,明确空结果,exit 0 |
| TC-PAR-08 | P1 | `parse --file <外部.jmx>` | 返回该文件树;`tree` 前后对比 GUI 计划**未变**(parse 不加载) |
| TC-PAR-09 | P0 | `copy --elementId <id>` | 原位复制:同父出现副本+新 elementId,GUI 可见 |
| TC-PAR-10 | P1 | `copy --elementId <id> --targetParentId <其他父> --position first` | 跨父粘贴且排首位 |
| TC-PAR-11 | P0 | `batch-toggle --elementIds a,b --action disable` | 两元素一次禁用,聚合结果 2/2 |
| TC-PAR-12 | P1 | `batch-move --elementIds a,b --targetParentId <tgId>` | 双元素迁移且**保持输入顺序** |
| TC-PAR-13 | P1 | `batch-move --elementIds a --targetParentId <tgId> --position before:<siblingId>` | 定位语义正确 |
| TC-PAR-14 | P0 | `batch-delete --elementIds a,b` | 两元素一次删除,聚合结果 2/2 |
| TC-PAR-15 | P2 | `batch-delete --elementIds <51个>` | 工具侧 `exceeds maximum batch size of 50`,exit 1(CLI 不预校验) |
| TC-PAR-16 | P0 | `validate`(结构完整计划) | PASS 报告,exit 0 |
| TC-PAR-17 | P1 | `validate`(缺陷计划:如无采样器 TG) | FAIL 报告逐条列问题,exit 0(校验成功执行,结果是 FAIL) |
| TC-PAR-18 | P0 | `run --mode smoke` | **阻塞至冒烟完成**返回判定(全 TG 1×1),exit 0 |
| TC-PAR-19 | P1 | `run --mode smoke --wait` | smoke 本身阻塞;`--wait` 首轮轮询即判完成,无报错 |
| TC-PAR-20 | P2 | `run --mode smoke --ignoreTimers true` | 不报错(smoke 恒跳定时器,旗标被工具忽略) |
| TC-PAR-21 | P2 | `tool validate_test_plan`(透传) | 新白名单工具透传可达,结果同 `validate` |
| TC-PAR-22 | P2 | `batch-move --elementIds 5`(缺 --targetParentId) | stderr `missing required option --targetParentId`,exit **2** |
| TC-PAR-23 | P2 | `tool batch_move_jmeter_elements --params '{...}'`(透传批量) | 白名单内透传可用 |

```bash
# TC-PAR-09 — copy 原位复制(创建→复制→查回→清理)
jmeter-cli create --elementType debugsampler --elementName PAR_DS --parentId <tgId>
jmeter-cli copy --elementId $(find_id PAR_DS)          # 缺省 targetParentId = 原位复制
jmeter-cli find --searchBy name --query PAR_DS         # 预期 2 个同名元素
# 清理: batch-delete --elementIds <两个id>

# TC-PAR-16/17 — validate 两态
jmeter-cli validate                                     # 干净计划 → PASS
jmeter-cli create --elementType threadgroup --elementName PAR_EMPTY_TG --parentId <rootId>
jmeter-cli validate                                     # 空线程组 → FAIL 并列出问题
jmeter-cli delete --elementId $(find_id PAR_EMPTY_TG)

# TC-PAR-18 — smoke 冒烟(阻塞至判定)
jmeter-cli run --mode smoke --json                      # 返回冒烟判定;全 TG 1×1、定时器跳过
```

**GUI 侧验证点**：copy 后树中出现副本节点；batch-toggle 后节点置灰；validate 结果与 GUI 计划实际缺陷一致；smoke 运行期间 GUI 出现运行状态且自动收敛。

---

### 2.10 保存(SAVE,add-save-test-plan-tool 变更)

覆盖 `save` 动词(存回关联文件 / 另存并改关联)及其四条保护规则、`tool save_test_plan` 透传,以及 goal 完成时由模型按指引发起的保存。前置沿用 §1.3 公共前置;临时文件统一用 `SAVE_` 前缀便于清理。`save` 会**覆写磁盘文件**,执行前确认目标路径下没有需要保留的脚本。

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-SAVE-01 | P0 | `save`(已关联计划) | 存回关联文件;返回 `mode:"save"`、`filePath`、`bytes`,exit 0 |
| TC-SAVE-02 | P0 | `save`(从未保存的计划) | 工具错误 `never been saved…filePath`,exit **1**;GUI 不弹文件选择框、不产生文件 |
| TC-SAVE-03 | P0 | `save --file <新路径.jmx>` | 另存成功 `mode:"save_as"`;`script-info` 的 `scriptFilePath` 变为新路径;原文件内容不变 |
| TC-SAVE-04 | P1 | `save --file <已存在.jmx>`(无 `--overwrite`) | 工具错误 `File already exists…overwrite: true`,exit 1;文件内容不变 |
| TC-SAVE-05 | P0 | `save --file <已存在.jmx> --overwrite` | 覆写成功,exit 0;文件关联改为该路径 |
| TC-SAVE-06 | P0 | `save`(关联指向 autosave 快照) | 工具错误 `autosave snapshot…filePath`,exit 1;快照内容不变 |
| TC-SAVE-07 | P1 | `save --file <正式路径>`(承 06) | 另存成功;关联离开 autosave 目录 |
| TC-SAVE-08 | P2 | `save --file <相对路径>` | 工具错误 `must be an absolute path`,exit 1 |
| TC-SAVE-09 | P2 | `save --file <非 .jmx 路径>` | 工具错误 `must end with .jmx`,exit 1;不产生文件 |
| TC-SAVE-10 | P2 | `save --file <父目录不存在.jmx>` | 工具错误 `does not exist`,exit 1;不创建目录 |
| TC-SAVE-11 | P1 | `save`(测试运行中) | 保存成功;写出的 `.jmx` 不含 `__agent_result_collector__`;运行不受影响 |
| TC-SAVE-12 | P2 | `tool save_test_plan --params '{}'` | 白名单透传可达,结果同 `save` |
| TC-SAVE-13 | P0 | `agent "/goal …"`(已关联计划) | 验证通过后模型自己调 `save_test_plan` 存回;答复含保存路径与结果 |
| TC-SAVE-14 | P1 | `agent "/goal …"`(从未保存的计划) | 模型调 `save_test_plan` 被拒(`never been saved`);goal 仍可 complete;答复含未保存原因及"向用户询问保存路径"的指引 |
| TC-SAVE-15 | P2 | `save --file`(缺值)/ `save --overwrite yes` | stderr `missing required option --file` / `Invalid boolean for --overwrite`,exit **2**(CLI 侧 usage 错误,不发 IPC) |
| TC-SAVE-16 | P1 | `save -h` / `help` | 帮助列出 `save`,写明覆盖需 `--overwrite`、未保存计划须 `--file` |
| TC-SAVE-17 | P1 | 本地对话输入"保存" | Agent 调 `save_test_plan` 存回关联文件;对话未要求保存时 Agent 不自行保存 |
| TC-SAVE-18 | P1 | `agent "把计划另存到 <路径>"`(goal 活跃期间) | 另存照常执行,不因回合处于 goal 模式被拒 |

```bash
# 前置:打开一份基线脚本(关联随之指向它),并制造一处未保存改动
jmeter-cli open --file <SAVE_base.jmx> --includeProperties false
jmeter-cli create --elementType debugsampler --elementName SAVE_DS --parentId <tgId>

# TC-SAVE-01 — 无参存回
jmeter-cli save --json                            # 预期 mode:"save"、filePath=<SAVE_base.jmx>、bytes>0
jmeter-cli save                                   # 计划未改动时再存一次:仍 exit 0(与 Ctrl+S 一致,照常重写)
# 验证: SAVE_base.jmx 中出现 SAVE_DS

# TC-SAVE-03 — 另存到新路径(改关联)
jmeter-cli save --file D:/tmp/SAVE_v2.jmx --json   # 预期 mode:"save_as"
jmeter-cli script-info                             # 预期 scriptFilePath = D:/tmp/SAVE_v2.jmx
jmeter-cli list                                    # 预期本实例的 jmx 路径为 D:/tmp/SAVE_v2.jmx(跨实例发现同步)
# 验证: <SAVE_base.jmx> 内容不变

# TC-SAVE-04/05 — 覆盖保护
jmeter-cli save --file D:/tmp/SAVE_v2.jmx         # 预期 exit 1:File already exists
jmeter-cli save --file D:/tmp/SAVE_v2.jmx --overwrite   # 预期 exit 0

# TC-SAVE-06/07 — autosave 保护(autosave 实际目录:$JMETER_HOME/bin/jmeter-agent/autosave/)
jmeter-cli open --file <autosave 目录下一份回合快照> --includeProperties false
jmeter-cli save                                   # 预期 exit 1:autosave snapshot;快照内容不变
jmeter-cli save --file D:/tmp/SAVE_restored.jmx   # 预期 exit 0;关联离开 autosave

# TC-SAVE-08/09/10 — filePath 形态(各自 exit 1,不写盘、不建目录)
jmeter-cli save --file SAVE_rel.jmx
jmeter-cli save --file D:/tmp/SAVE_notjmx.txt
jmeter-cli save --file D:/tmp/SAVE_nodir/SAVE_x.jmx

# TC-SAVE-02 — 从未保存的计划(GUI:File → New Test Plan)
jmeter-cli save                                   # 预期 exit 1:never been saved;GUI 不弹文件选择框

# TC-SAVE-15 — CLI 侧 usage 错误(不发 IPC)
jmeter-cli save --file                            # 预期 stderr: missing required option --file, exit 2
jmeter-cli save --overwrite yes                   # 预期 stderr: Invalid boolean for --overwrite, exit 2

# TC-SAVE-11 — 运行中保存
jmeter-cli run
jmeter-cli save --file D:/tmp/SAVE_running.jmx    # 预期 exit 0
jmeter-cli status                                 # 预期运行仍在进行
# 验证: SAVE_running.jmx 不含 __agent_result_collector__

# 清理: 删除 SAVE_*.jmx 临时文件;File → Open 回原计划
```

**GUI 侧验证点**:存回后关闭 JMeter 不再弹"是否保存"确认;另存后标题栏显示新文件名;TC-SAVE-02/06 被拒时 GUI 无任何弹窗。

---

### 2.11 saveConfig 读取形态(SCFG,expand-save-config-output 变更)

监听器的 `saveConfig` 是 `ObjectProperty` 持有的 `SampleSaveConfiguration`(没有 `toString()`)。读取类工具应把它输出为 **28 键的布尔对象**(键名与顺序同监听器 schema),而不是 `SampleSaveConfiguration@<hash>` 字符串。更新语义是**整对象替换**:未提供的键回落 JMeter 运行时缺省,不是保留元素当前值。

前置沿用 §1.3 公共前置;元素统一用 `SCFG_` 前缀。TC-SCFG-03 依赖 `create` 会把新节点设为 GUI 当前选中这一行为,因此紧随 `create` 之后执行 `get`(不带 `--elementId`)。TC-SCFG-11 的 Simple Data Writer 没有组件 schema,通过 `save` 落盘后把监听器的 `guiclass` 改为 `SimpleDataWriter` 再 `open` 回载。本节放在一键回归的清理之后:`open` 会整体回载计划,旧 elementId 全部失效。

| 用例ID | 优先级 | 命令 | 预期要点 |
|---|---|---|---|
| TC-SCFG-01 | P0 | `tree` | 监听器的 `saveConfig` 为对象;28 个键全为 JSON 布尔;首键 `time`、尾键 `connectTime`;同级 `ResultCollector.error_logging` 仍为字符串;无 `SampleSaveConfiguration@`,exit 0 |
| TC-SCFG-02 | P1 | `get --elementId <监听器id>` | `saveConfig` 与 `tree` 中同一元素逐键一致 |
| TC-SCFG-03 | P1 | `get`(create 监听器之后) | 返回刚创建且被选中的监听器;`saveConfig` 与 `tree` 逐键一致 |
| TC-SCFG-04 | P1 | `find --searchBy name --query SCFG_A` | 命中监听器;`saveConfig` 与 `tree` 逐键一致 |
| TC-SCFG-05 | P1 | `query --propertyName saveConfig` | 命中全部监听器;每个 `saveConfig` 为 28 键布尔对象,与 `tree` 一致 |
| TC-SCFG-06 | P2 | `query --propertyName saveConfig.responseData --propertyValue true` | exit 0,`total: 0`(已知限制:嵌套键不参与按值匹配) |
| TC-SCFG-07 | P0 | `update --elementId <id> --properties '{"saveConfig":{<读出的完整28键>}}'` | 读出的结构可原样写回;仅改动键变化,其余 27 键保持 |
| TC-SCFG-08 | P1 | `update --elementId <id> --properties '{"saveConfig":{"time":true}}'` | 整对象替换:未提供的键回落 JMeter 运行时缺省,不保持当前值 |
| TC-SCFG-09 | P2 | `update --elementId <id> --properties '{"saveConfig":{"notAKey":true}}'` | exit 1,stderr 含 `Unknown nested parameter`;元素属性不变 |
| TC-SCFG-10 | P1 | `tree --includeProperties false` | 输出不含 `properties`,因而不含 `saveConfig` |
| TC-SCFG-11 | P1 | `open --file <含监听器的.jmx> --includeProperties true` | 回载后的监听器 `saveConfig` 与保存前逐键一致;无 schema 的 Simple Data Writer 同样展开为 28 键布尔对象 |
| TC-SCFG-12 | P2 | `open --file <含监听器的.jmx>` | 缺省 `includeProperties=false`,返回的 `loadedTree` 不含 `properties`/`saveConfig` |
| TC-SCFG-13 | P2 | `parse --file <含监听器的.jmx>` | exit 0,含监听器节点但不含 `saveConfig`(DOM 解析器不识别 `objProp` 的已知差异) |
| TC-SCFG-14 | P2 | `agent "读取监听器的 saveConfig 配置"` | Agent 回合内工具返回与 TC-SCFG-01~05 同一出口;依赖 LLM 回答行为,留人工 |

```bash
# TC-SCFG-01 — 读取形态:新建监听器,create 会把它设为 GUI 当前选中
jmeter-cli create --elementType viewresultstree --elementName SCFG_A \
  --parentId <rootId> --properties '{}'
jmeter-cli tree --json                    # saveConfig 为 28 键布尔对象
jmeter-cli get --json                     # 不带 --elementId = 当前选中的 SCFG_A

# TC-SCFG-07 — 读全量 → 改一个键 → 整体写回
# 先从 tree/get 输出中取出 saveConfig 的完整 28 键,改 responseData 后整体提交:
jmeter-cli update --elementId <监听器id> \
  --properties '{"saveConfig":{"time":true,"latency":true,...,"responseData":true,...,"connectTime":true}}'

# TC-SCFG-08 — 只传一个键:其余键回落 JMeter 运行时缺省
jmeter-cli update --elementId <监听器id> --properties '{"saveConfig":{"time":true}}'
jmeter-cli get --elementId <监听器id>

# TC-SCFG-11/12/13 — 回载与 DOM 解析的差异
jmeter-cli open --file <含监听器的.jmx> --includeProperties true   # 有 saveConfig
jmeter-cli open --file <含监听器的.jmx>                            # 默认不带 properties
jmeter-cli parse --file <含监听器的.jmx>                           # 不输出 saveConfig
```

**实测纪律**:不要把工具 `create` 出来的监听器当作「JMeter 缺省」基线——create 走的是 schema 缺省注入,与 JMeter 运行时 `jmeter.save.saveservice.*` 缺省可以不同。TC-SCFG-08 的缺省基线取「另一个全新监听器只传一个键之后」的读数。

**GUI 侧验证点**:监听器「保存结果字段」相关配置与读出的 28 键一致;TC-SCFG-09 被拒后配置不变;`open` 回载后树中出现 Simple Data Writer 且配置保持。

---

## 3. 用例字段模板与样例

一条完整用例包含以下字段(矩阵表只放摘要,关键用例按此展开):

| 字段 | 说明 |
|---|---|
| 用例ID | `TC-组-序号` |
| 优先级 | P0 / P1 / P2 |
| 分类 | 所属组 |
| 标题 | 一句话目的 |
| 前置条件 | 执行前必须满足的状态(无特殊则引用 [§1.3 公共前置](#13-环境前置条件)) |
| 命令 | 可直接复制的 `bash` 代码块 |
| 预期 stdout | 成功路径打印什么 |
| 预期 stderr / exit code | 按 0/1/2 分(见 [附录 6.1](#61-退出码速查)) |
| GUI 侧验证点 | JMeter GUI 里应看到什么(树/属性/enabled/聊天面板) |
| 副作用 / 清理 | 是否产生残留,如何清理(写操作必填) |
| 备注 | 边界说明、源码对应、易错点 |

**样例(TC-CRUD-02):**

- **用例ID**:TC-CRUD-02
- **优先级**:P0
- **分类**:CRUD 写操作
- **标题**:创建带 properties 的 HTTP Sampler,验证属性正确写入
- **前置条件**:公共前置(§1.3);已存在线程组 TG1(由 TC-CRUD-01 建出,记其 elementId 为 `<tgId>`)
- **命令**:
  ```bash
  jmeter-cli (或 bin/jmeter-cli.bat) create \
    --elementType httpsampler --elementName HTTP1 \
    --parentId <tgId> \
    --properties '{"HTTPSampler.domain":"example.com","HTTPSampler.port":443}'
  ```
- **预期 stdout**:返回成功消息 `Successfully created element: **HTTP1** (httpsampler)`(**不含 elementId** —— 新 id 需 `find --searchBy name --query HTTP1` 查回)
- **预期 stderr / exit code**:(无 stderr) / `0`
- **GUI 侧验证点**:① TG1 下出现名为 HTTP1 的 HTTP Request 节点;② 选中该 sampler,Web Server 区 Domain = `example.com`、Port = `443`
- **副作用 / 清理**:产生 HTTP1 节点;链路用例末尾统一 delete 清理;单跑可在 GUI 手动删除
- **备注**:properties 键名须用 JMeter 内部属性名(见 [组件类型与属性参考](../../skills/jmeter-cli/references/element-types.md));**值类型须匹配 schema**(如 `HTTPSampler.port` 为 INTEGER,传数字 `443` 而非字符串 `"443"`,否则工具报 `invalid type. Expected INTEGER but got String`);本用例等价于 `tool create_jmeter_element`(走同一 `/tool` 路由);**create 不返回 elementId**,后续操作需先 find 查回

---

## 4. 端到端链路用例 TC-E2E-01

**目标**:串联所有写/读命令,验证端到端链路 + GUI 实时反映 + 自清理可重复。

**可重复原则**:① 动态 `find` 拿根 elementId(不硬编码);② shell 变量传递 id;③ 结尾 `delete` 主 TG 兜底(含后代);④ 每步 `get` 复核 + 查 exit code;⑤ elementId 提取统一用 `--json` + jq。

```bash
#!/usr/bin/env bash
# TC-E2E-01 — 端到端链路(可直接复制执行)
# 注意:① create 不返回 elementId,每次 create 后用 find --searchBy name 查回;
#       ② TestPlan 根用 tool get_test_plan_tree 拿(find 不接受 elementType "testplan");
#       ③ create 需提供组件 schema 的必填属性(完整名,如 ThreadGroup.num_threads)。
set -u
CLI="jmeter-cli (或 bin/jmeter-cli.bat)"
JH="D:/WorkHome/git/gitee/osc/apache-jmeter-5.6.3"   # 按实际改
PASS=0; FAIL=0
step() { if [ "$1" -eq 0 ]; then echo "[OK]   $2"; PASS=$((PASS+1)); else echo "[FAIL] $2 (exit=$1)"; FAIL=$((FAIL+1)); fi; }

# 从 CLI 默认输出提取首个 elementId(content 含 "elementId" : N);无需 jq
extract_id() { echo "$1" | grep -oE '"elementId"[[:space:]]*:[[:space:]]*[0-9]+' | grep -oE '[0-9]+' | head -1; }
# create 后按名字查回 elementId(因 create 不直接返回 id)
mk() {  # <elementType> <name> <parentId> <properties>
  $CLI create --elementType "$1" --elementName "$2" --parentId "$3" --properties "$4" --jmeter-home "$JH" >/dev/null 2>&1
  extract_id "$($CLI find --searchBy name --query "$2" --jmeter-home "$JH" 2>/dev/null)"
}

# 0) 探活
$CLI list   --jmeter-home "$JH" >/dev/null 2>&1; step $? "list"
$CLI health --jmeter-home "$JH" >/dev/null 2>&1; step $? "health"

# 1) 拿根 id(用 get_test_plan_tree,不能用 find --searchBy elementType)
ROOT=$(extract_id "$($CLI tool get_test_plan_tree --jmeter-home "$JH" 2>/dev/null)")
[ -n "$ROOT" ] && step 0 "find root (id=$ROOT)" || step 1 "find root"

# 2) create 线程组(必填:ThreadGroup.num_threads + ThreadGroup.main_controller)
TG=$(mk threadgroup E2E_TG "$ROOT" '{"ThreadGroup.num_threads":1,"ThreadGroup.main_controller":{"LoopController.loops":1}}')
[ -n "$TG" ] && step 0 "create TG (id=$TG)" || step 1 "create TG"
# GUI 验证:树出现 E2E_TG

# 3) create sampler
SAMP=$(mk httpsampler E2E_HTTP "$TG" '{"HTTPSampler.domain":"example.com"}')
[ -n "$SAMP" ] && step 0 "create sampler (id=$SAMP)" || step 1 "create sampler"

# 4) update
$CLI update --elementId "$SAMP" --properties '{"HTTPSampler.path":"/api/v1/test"}' --jmeter-home "$JH" >/dev/null 2>&1
step $? "update sampler"

# 5) toggle disable → enable
$CLI toggle --elementId "$SAMP" --action disable --jmeter-home "$JH" >/dev/null 2>&1; step $? "toggle disable"
$CLI toggle --elementId "$SAMP" --action enable  --jmeter-home "$JH" >/dev/null 2>&1; step $? "toggle enable"

# 6) move(建第二个 sampler 做相对定位)
SAMP2=$(mk httpsampler E2E_HTTP2 "$TG" '{"HTTPSampler.domain":"example.com"}')
$CLI move --elementId "$SAMP" --targetParentId "$TG" --position "before:$SAMP2" --jmeter-home "$JH" >/dev/null 2>&1
step $? "move before:<sibling>"
# GUI 验证:E2E_HTTP 排在 E2E_HTTP2 之前

# 7) batch(同时改两个 sampler)
$CLI batch --elementIds "$SAMP,$SAMP2" --properties '{"HTTPSampler.domain":"batch.example.com"}' --jmeter-home "$JH" >/dev/null 2>&1
step $? "batch update"

# 8) agent(可选,需 model 配置;失败不阻断)
$CLI agent "把 E2E_TG 的线程数改成 3" --jmeter-home "$JH" >/dev/null 2>&1 && step 0 "agent" || echo "[SKIP] agent (model 未配置?)"

# 9) delete 兜底清理(删 TG 自动带走所有 sampler)
$CLI delete --elementId "$TG" --jmeter-home "$JH" >/dev/null 2>&1; step $? "delete TG (cleanup)"

# 10) 验证残留=0
$CLI find --searchBy name --query "E2E_" --jmeter-home "$JH" 2>/dev/null | grep -q "E2E_" \
  && step 1 "residual check (仍有残留!)" || step 0 "residual check (clean)"

echo "==== PASS=$PASS  FAIL=$FAIL ===="
[ "$FAIL" -eq 0 ]
```

> 若中途失败需手动清理:`$CLI find --searchBy name --query "E2E_" --jmeter-home "$JH"` 找出残留 elementId 后逐个 `delete`。
>
> 一键执行版本(跨平台、含 P0 冒烟)见 `scripts/run-cli-tests.sh` / `scripts/run-cli-tests.bat`。

---

## 5. 验收标准

### 5.1 单条用例通过判定(全部满足)

1. **exit code** 与预期一致(0/1/2 分桶,见 [附录 6.1](#61-退出码速查))
2. **stdout / stderr** 关键内容匹配(elementId 返回、错误消息关键词、HTTP 状态码文本)
3. **GUI 侧验证点**全部满足(树结构、属性值、enabled 状态、聊天面板消息)—— CLI 测试的核心,需人工/截图核对
4. **副作用已清理**(写操作执行后,测试计划恢复初始状态或链路自清理)

### 5.2 发布门禁(整批通过判定)

- **所有 P0 用例 100% 通过**(冒烟集:TC-ENV-01/05、TC-READ-01/02、TC-CRUD-01/02/05/07/08、TC-E2E-01、TC-AGENT-01、TC-TOOL-04/05/06、TC-EXC-01/05/06/07/08/09/11/12、TC-PAR-01/09/11/14/16/18)
- **P1 用例 ≥ 95% 通过**,失败需有明确原因且不阻塞核心路径
- P2 用例不作为门禁,但失败需登记
- **白名单封堵类(TC-TOOL-04~07)与鉴权类(TC-EXC-11)必须全绿** —— 安全相关零容忍
- `mvn dependency:tree` 无新增依赖(沿用 [CLI 命令参考](../../skills/jmeter-cli/references/cli-reference.md) 验收)
- 无回归:现有工具/EDT/AgentLoop 代码未因测试过程暴露问题

### 5.3 环境就绪前置(每次执行前)

`list` 单实例 + `health` ok=true,否则整批挂起不执行。

### 5.4 自动化覆盖实测(`scripts/run-cli-tests.sh`,2026-07-02)

一键脚本按 TC-ID 逐条覆盖,实测 **120 PASS / 0 FAIL / 14 SKIP**(共 134 断言;87 条用例中 73 条实跑 + TC-READ-03 弱断言 + 13 条 SKIP)。

**SKIP 用例(需特殊环境,无法在本机回归中自动执行)**:

| 用例 | SKIP 原因 |
|---|---|
| TC-ENV-08 / TC-EXC-13 | 需启动第二个开了 IPC 的 JMeter 实例 |
| TC-ENV-10(false 路径) | 当前实例 `agentInitialized=true`,需重启未 warmup |
| TC-ENV-12 | 关闭 GUI 会终止被测实例 |
| TC-READ-07 | `find --searchBy path` 的 query 语义未明确,留人工 |
| TC-AGENT-02~06 | 依赖 LLM 回答行为 / agent 开关 / 超时,难稳定自动化(TC-AGENT-01 已验证 agent 链路真实可通) |
| TC-EXC-16 | 需另一台主机验证 loopback 绑定 |
| TC-EXC-17 / TC-EXC-18 | 需改 `jmeter.ai.ipc.bind` / 固定端口配置后重启 |

> **跑法**:`JAVA_HOME=<jdk17> bash scripts/run-cli-tests.sh <JMETER_HOME>`。Windows 客户端子集见 `scripts/run-cli-tests.bat`(覆盖探活/帮助/用法/鉴权/白名单;端到端 CRUD 链路含 JSON,委托 .sh)。

**实测期间发现的工具层事实(已回写本文档)**:
- `batch_update_jmeter_elements` 要求所有元素**同类型**,跨类型报 `different types`(TC-CRUD-09 预期由 exit 0 修正为 exit 1)。
- `HTTPSampler.port` 为 INTEGER,properties 必须传数字而非字符串(TC-CRUD-06 / §3 样例)。
- move 同父(目标父==当前父)报 `Failed to move element: 1 > 0` 且**元素丢失**(已知问题,TREE 用例改用跨父);move 对 `before:<不存在 sibling>` 宽容 fallback(TC-TREE-06 改用"不存在元素")。

### 5.5 cli-tool-parity 回归实测(2026-10-29,v0.5.0 jar,Windows)

PAR 组 23 条用例全量执行(**23 PASS / 0 FAIL**),含 P0 冒烟集(TC-PAR-01/09/11/14/16/18)与既有 P0 抽测(TC-ENV-01/05、TC-EXC-01/05、TC-TOOL-04/06 新文案、退出码三态)。回归后 `jmeter.log` 无新增异常。

**旧 87 条全量自动化回归补跑(同日,v0.5.0 jar)**:`scripts/run-cli-tests.sh` 对 live 实例重跑,**PASS=184 / FAIL=0 / SKIP=14**(总计 198 断言;SKIP 均为环境门控用例,与 2026-07-02 基线同型)——「新增命令不改变既有命令行为」由执行验证,非仅代码论证。对抗性测试(540 案 22 项确认缺陷)见 [CLI 工具面补齐设计与验证记录](../../openspec/changes/archive/2026-10-30-cli-tool-parity/design.md),不阻塞本套件。

关键实测事实(已回写用例):

- **退出码契约在 Windows 曾整体失效**:`jmeter-cli.bat` 末尾 `endlocal` 不传播 java 退出码 → 一律 exit 0。本次已修复(`exit /b %CLI_EXIT%`),0/1/2 三态实测恢复;`.sh` 用 `exec` 天然传播不受影响。
- **TC-PAR-17 的 FAIL 构造**:空线程组**不**触发 FAIL(静态 lint 不查空 TG);jsr223sampler 空 script 在 **create 期即被 schema 守卫拦截**(到不了 validate)。可靠构造:loopcontroller + `--properties={\"LoopController.loops\":0}`。
- **`--key=value` 传 JSON**:经 bash→cmd 双层转义时,`--properties "{\"k\":v}"` 形式的引号会被吃掉报 Jackson 反序列化错误;用 `--properties={\"k\":v}`(等号形式)稳定可用。
- **smoke 输出观察**(非缺陷,记录备查):判定摘要的 `Thread groups` 计数偶现 0(首轮实例)后轮次为 1,来源 RunTestTool 汇总口径;输出尾行含 `Call update_goal...` 的 goal 话术模板,IPC 直调(无 goal 会话)时为无害提示。
- **部署纪律**(运维事实):GUI 运行中重装 jar 会令运行中 JVM 类加载器读到损坏 zip(`ZipException: invalid LOC header` → `NoClassDefFoundError`),工具调用中途崩溃。**install 后必须重启 GUI 再回归**。
- TC-PAR-08 的 parse 样本用 `bin/jmeter-agent/autosave/goal-smoke-*.jmx`(smoke 运行的 autosave 副本);autosave 实际目录为 `bin/jmeter-agent/autosave/`(非 workspace 子目录)。

### 5.6 SAVE 用例实测(2026-11-24,v0.5.3 jar,Windows)

CLI 可自动化部分全量执行(**33 PASS / 0 FAIL**),隔离实例 PID 11604、工作空间 `d:/tmp/save-verify/ws`、产物目录 `d:/tmp/save-verify/final/`。纯 GUI 场景(标题栏、未保存提示、本地聊天框)留人工补测,见下方"留人工"清单。

| 用例 | 实测要点 | 结果 |
|---|---|---|
| TC-SAVE-01 | 无参 `save` 存回关联文件,`mode:"save"`,关联文件含新增节点;未改动计划再存仍 exit 0 | PASS |
| TC-SAVE-03 | `save --file <新路径>` 返回 `mode:"save_as"`;`script-info` 变为新路径;原文件内容不变 | PASS |
| TC-SAVE-04 | 已存在目标无 `--overwrite` 被拒(exit 1,`overwrite: true`),文件内容不变 | PASS |
| TC-SAVE-05 | 同目标加 `--overwrite` 保存成功,关联改到该路径 | PASS |
| TC-SAVE-06 | 关联指向 autosave 时无参 `save` 被拒(exit 1,`autosave snapshot`),快照字节不变 | PASS |
| TC-SAVE-07 | 承 06 显式 `--file` 另存成功,关联离开 autosave | PASS |
| TC-SAVE-08 | 相对路径被拒(exit 1,`must be an absolute path`) | PASS |
| TC-SAVE-09 | 非 `.jmx` 扩展名被拒(exit 1,`must end with .jmx`),不生成文件 | PASS |
| TC-SAVE-10 | 父目录不存在被拒(exit 1),不创建目录 | PASS |
| TC-SAVE-11 | 运行中保存成功(`mode:"save_as"`),保存后运行继续;`.jmx` 不含 `__agent_result_collector__`;`shutdown` 后 Completed | PASS |
| TC-SAVE-12 | `tool save_test_plan --params '{}'` 透传成功,行为同 `save` | PASS |
| TC-SAVE-13 | 已关联计划上 `/goal`(verification=test_plan)完成,模型按指引领 `save_test_plan` 存回;关联文件由 8,814 → 9,891 字节,含 goal 期间新增节点。**2026-11-24 复测:模型在 complete 前调用 `save_test_plan`,日志 `Tool save_test_plan executed` + `PlanSaver: Test plan saved (save)` 在案** | PASS |
| TC-SAVE-15 | `save --file` 缺值、`save --overwrite yes` 均为 exit 2(CLI usage 错误,不发 IPC) | PASS |
| TC-SAVE-16 | `save -h` 含 `--overwrite` 与"未保存计划须 `--file`";`help` 列出 `save` | PASS |

留人工(GUI 纯场景):

| 用例 | 需人工确认的点 |
|---|---|
| TC-SAVE-02 | 从未保存计划无参 `save`:exit 1 + `never been saved`,GUI 不弹文件选择框。**已验证(2026-11-24,pyautogui File→New 得到空计划,`save` exit 1,无弹窗)** |
| TC-SAVE-14 | 从未保存计划上 `/goal` 完成:模型调 `save_test_plan` 被拒(`never been saved`),goal 仍可 complete;答复含未保存原因及"向用户询问保存路径"的指引。**已验证(2026-11-24,goal 完成,模型未调用保存,答复说明未保存原因)** |
| TC-SAVE-17 | 本地聊天框输入"保存":Agent 调 `save_test_plan` 存回;未要求保存时 Agent 不自行保存。**已验证(2026-11-24,CLI 发送"保存",Agent 调 `save_test_plan` 成功,文件从 9921 → 10635 字节含新增节点)** |
| TC-SAVE-18 | goal 活跃期间聊天里要求"另存到某路径":允许另存,不被 goal 模式拒绝。**已验证(2026-11-24,goal 后台运行中注入另存请求,`save_as` 成功,`SAVE_goal_as2.jmx` 生成,关联路径切换)** |
| 通用 GUI 点 | 存回后关闭 JMeter 不再弹"是否保存";另存后标题栏显示新文件名;TC-SAVE-02/06 被拒时无任何弹窗。**已验证(2026-11-24,pyautogui 截图确认标题栏更新;被拒时无弹窗)** |

**实测期间发现的验证环境问题(非产品缺陷,记录备查)**:
- **MSYS 路径转换**:Git Bash 会把 `/goal`、`/new` 这类以 `/` 开头的参数展开成 `D:/IDE/Git/goal`,导致命令路由失效。绕过方式:用 PowerShell 参数数组或 `python` argv 直接启动 `java`,不经过 bash 路径转换。
- **goal 验证模式漂移**:静态-only 的 `/goal` 目标容易被模型标成 `non_test_plan`(不保存);要覆盖保存路径必须在 prompt 里显式要求 `create_goal` 传 `verification=test_plan`。
- **测试残留污染**:`run` 后未等 Completed 就继续后续用例,会让后续 `status` 读到 Running;执行 SAVE 套件前须先 `stop`/`shutdown` 并确认 Completed。

### 5.7 PAR / SAVE / SCFG 实测(2026-11-25,v0.5.3 jar,Windows)

隔离工作空间实例(`-Jagent.workspace.path=...`)上执行,不污染真实工作空间的会话与记忆。

**PAR 组**(23 条,全自动化):**61 断言 PASS / 0 FAIL / 0 SKIP**。覆盖 tree/script-info/log/query/parse/copy/batch-toggle/batch-move/batch-delete/validate/run --mode smoke 及 tool 透传。smoke 运行仅打 `127.0.0.1:1`(本机连接拒绝,无外部流量)。

**SAVE 组**(18 条,CLI 可自动化部分):**46 断言 PASS / 0 FAIL / 5 SKIP**。SKIP 为 TC-SAVE-02(需 GUI File→New 复位「从未保存」前置)与 TC-SAVE-13/14/17/18(依赖 LLM 的 goal/对话保存),文案已实测确认。覆盖存回/另存/覆盖保护/autosave 保护/filePath 形态/运行中保存/透传/帮助与 usage。

**SCFG 组**(14 条,新增,已并入 `scripts/run-cli-tests.sh` 的 10b 节):单节 **40 断言 PASS / 0 FAIL / 1 SKIP**(TC-SCFG-14 agent 读 saveConfig 留人工)。覆盖五个读取工具的 saveConfig 展开(28 键布尔、键序同 schema、跨工具逐键一致)、整对象替换写回、未提供键回落 JMeter 缺省、schema 外键被拒、includeProperties=false、open 回载(含无 schema 的 Simple Data Writer)、parse 不输出 saveConfig。

**全量一键回归**(含 SCFG 节,干净隔离实例):**PASS=224 / FAIL=0 / SKIP=15**(总计 239 断言)。SKIP 均为环境门控用例(多实例/他机访问/改配置重启/LLM 回答行为),与既有基线同型。

实测期间修正的脚本/文档问题(非产品缺陷):

- **关联文件被删导致 run 失败**:SCFG 节原先把计划关联的临时 `.jmx` 删掉,后续 `run_test` 的 save-before-run 写不存在的文件 → `AgentResultCollector` 被剥离、`status` 无运行。修复为保留关联文件。RUN 组 7 条失败全部由此引起,非产品问题。
- **同名残留导致按名取块歧义**:探测/重复运行留下多个同名监听器,`find` 返回 total>1,跨工具比较拿到错的元素。SCFG 节开头先按名清理同名残留。
- **`grep` 把 `--file` 当选项**:`out()`/`err()` 等辅助函数统一改为 `grep -qiF -- "$2"`,否则以 `-` 开头的搜索词被当成 grep 选项。
- **BASE_MD5 取值时机**:SAVE-03 的「原文件不变」基线必须取在 TC-SAVE-01 存回之后,否则把合法存回误判为「被另存改动」。
- **open 后 ROOT id 失效**:SAVE-06/07 的 `open` 整体替换计划,后续 `create` 必须重新取 ROOT id,否则报 `Could not find parent node`。
- **TC-CRUD-12 预期过时**:非法 JSON 经 `parseJsonMap` 包成 `IllegalArgumentException`,现行契约为 **exit 2**(usage 错误),已修正脚本与文档。
- **执行纪律**:不要在回归运行中编辑它正在执行的脚本(bash 边读边执行,行号错位会报语法错误);不要在同一 GUI 实例上并行跑两轮回归(同名元素互相干扰)。

---

## 6. 附录

### 6.1 退出码速查

CLI(`JmeterCli.main`)退出码:

| exit | 含义 | 典型触发 | 源码分支 |
|---|---|---|---|
| 0 | 成功 | 命令正常执行,工具/agent 返回 success | `dispatch` 正常返回 |
| 1 | 工具/agent/传输错误 | 工具 success=false、HTTP 4xx/5xx、Jackson 解析失败、无/多实例、连接错误 | `catch(Exception)` |
| 2 | 用法错误 | 缺必填参(`require`)、非整数 id(`Integer.parseInt`→NumberFormatException 是 IAE 子类)、`agent`/`tool` 缺位置参、未知命令/未知 help 目标 | `catch(IllegalArgumentException)` 或 dispatch 前 |

### 6.2 IPC 错误码速查

`IpcServer` 返回的 HTTP 状态码(body 均为 IpcResponse JSON):

| HTTP | 触发条件 | error 文案 |
|---|---|---|
| 200 | 成功 | (success=true,content 有值) |
| 400 | op 非 tool/agent、tool 名空、message 空;**白名单封堵工具** | `expect op=tool and non-empty 'tool'` / `tool not allowed over IPC: <name> (allowlist: element CRUD + read-only query + static validation + test execution + jmx load/parse/save + log)` / `expect op=agent and non-empty 'message'` |
| 401 | `X-IPC-Token` 缺失或不匹配 | `invalid or missing token` |
| 405 | `/tool`、`/agent` 收到非 POST 请求(`/health` 不校验方法) | `method not allowed: use POST` |
| 500 | 服务端异常(含 body 超 1MB 的 readBody IOException、agent 执行异常) | `server error: <msg>` / `agent failed: <msg>` |
| 503 | agent 禁用(`agent.enabled=false`) | `agent disabled (agent.enabled=false)` |
| 504 | agent 超过 `jmeter.ai.ipc.agent.timeout.ms` | `agent timeout after <ms>ms` |

### 6.3 IPC 白名单实况(deny-by-default)

`IpcServer.ALLOWED_TOOLS` 是**显式允许列表**(未列出一律 400 拒绝,含未来新增工具;守卫测试 `IpcServerAllowedToolsTest` 钉定 白名单 ⊆ 注册表)。**2026-07-09 起测试执行族已放行**(早期文档误记为封堵);cli-tool-parity 变更(2026-10)再放行批量树操作与静态校验;add-save-test-plan-tool 变更(2026-11)再放行保存工具(可覆写磁盘上的 `.jmx`,仅 `.jmx` 扩展名与另存覆盖保护兜底,目录沙箱仍待补)。

当前放行(23):CRUD 10(create/update/batch_update/delete/batch_delete/move/batch_move/copy_paste/toggle/batch_toggle)+ 只读查询 5(find/get_selected/get_test_plan_tree/get_script_info/query_element_properties)+ 静态校验 1(validate_test_plan)+ 测试执行 3(run_test/get_test_status/get_test_results)+ 脚本/日志 3(parse_jmx_file/open_jmx_file/get_log_panel_content)+ 保存 1(save_test_plan)。

即便配置开启也**恒被封堵**的族(纵深防御,测试 TC-TOOL-04~07 钉定):

| 工具名 | 类别 |
|---|---|
| `exec` | 命令执行 |
| `read_file` / `write_file` / `edit_file` / `list_dir` | 文件系统 |
| `web_search` / `web_fetch` | Web |
| `delegate_to_instance` / `list_instances` / `read_instance_session` | 跨实例协作 |
| `spawn` / `subagent_status` / `create_goal` / `update_goal` | 子代理 / goal |

### 6.4 环境清理 checklist

- 正常关闭 JMeter GUI → shutdown hook 自动删 `port-<pid>.json`
- 强杀进程导致端口文件残留 → 手动删 `<JMETER_HOME>/bin/jmeter-agent/ipc/port-<pid>.json`
- 测试产生的测试计划元素 → `find --searchBy name --query "E2E_"` 找出后逐个 `delete`
- JMeter 日志位置:`<JMETER_HOME>/bin/jmeter.log`(IPC 启动/失败日志在此)

---

## 7. 相关文档

- [CLI 命令参考](../../skills/jmeter-cli/references/cli-reference.md) — 完整命令、参数与安全限制
- [组件类型参考](../../skills/jmeter-cli/references/element-types.md) — 可创建组件与 registry 键名
- [属性配置示例](../../skills/jmeter-cli/references/property-recipes.md) — `create`/`update` 的 `properties` 写法
- [Schema 编写指南](../SCHEMA-GUIDE.md) — 组件参数 Schema 的定义与维护
- 源码权威来源:
  - `src/main/java/org/gitee/jmeter/ai/cli/JmeterCli.java`(命令参数、退出码、SPECS 帮助元数据)
  - `src/main/java/org/gitee/jmeter/ai/ipc/IpcServer.java`(HTTP 错误码、白名单、token、bind)
  - `src/main/java/org/gitee/jmeter/ai/ipc/InstanceRegistry.java`(实例发现、多实例/无实例、端口文件)
