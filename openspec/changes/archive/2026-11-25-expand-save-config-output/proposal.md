# Proposal

## Why

读取类工具把监听器的 `saveConfig` 输出成一串 `org.apache.jmeter.samplers.SampleSaveConfiguration@f48ad40e`。`SampleSaveConfiguration` 没有覆写 `toString()`，`@` 后面是它逐字段折叠的内容哈希——相同配置得到相同后缀，但既不可读也不可反推。Agent 因此看不到一个监听器到底保存哪些字段，而这些字段的缺省值取自 JMeter 安装的 `jmeter.save.saveservice.*` 配置、随环境而变，无法凭常识推断。

读不到现状还有一层实际风险：写侧对 `saveConfig` 是整对象替换，本次没传的键一律回落到 JMeter 缺省值。Agent 想只改一个键，就必须先拿到完整现状再整体写回——而这正是它现在拿不到的东西。

## What Changes

- **`saveConfig` 展开为可读键值结构**：工具返回元素属性时，遇到持有 `SampleSaveConfiguration` 的对象属性，输出嵌套对象——键为监听器 schema 中 `saveConfig` 的全部属性名（28 个，顺序同 schema），值为 JSON 布尔，如实反映元素当前配置。
- **一处修改、五个工具受益**：`get_test_plan_tree`、`find_element`、`get_selected_element`、`open_jmx_file`、`query_element_properties` 共用同一个属性序列化出口，输出一致。CLI 的 `tree` / `get` / `find` / `query` / `open` 经 IPC 透传同一份输出，随之变化。
- **读写键集一致**：读出的结构可以原样作为 `update` 的 `saveConfig` 入参写回。守卫测试钉定「读取键集 == 三份监听器 schema 的键集」，schema 增删键而读取侧未跟进时测试变红。
- **其余属性形态不变**：标量、嵌套测试元素、集合照旧；持有其它类型值的对象属性仍按既有字符串回退。
- **文档同步**：`AGENTS.md` 的 `JMeterTreeUtils` 条目；三份监听器参考文档的 Notes（读到的形态与「整对象替换」的更新语义）；外部 skill `skills/jmeter-cli` 的 `tree` / `update` 说明。
- **BREAKING（仅输出形态）**：`properties.saveConfig` 的 JSON 类型由字符串变为对象。把该值当字符串消费的调用方需要适配；仓库内没有这类消费方（五个工具都只把属性映射交给 Jackson 序列化，CLI 不解析这份输出）。

非目标（明确不做）：

- 不改写侧语义。`saveConfig` 的更新保持整对象替换，不做按键合并。
- 不改 `query_element_properties` 的按值匹配。`saveConfig.responseData = true` 这类按值查询仍匹配不到——现状如此，本次只保证查询结果里看到的 `saveConfig` 可读。
- 不改 `parse_jmx_file`。它走独立的 DOM 解析器，本就不识别 `objProp`，输出里 `saveConfig` 整体缺席；本次不动。
- 不恢复 `validate_test_plan` 的 schema 回扫族。
- 不展开 `SampleSaveConfiguration` 中 schema 未收录的字段（`responseDataOnError`、`printMilliseconds`、`delimiter`）。写侧设不了它们（按未知嵌套参数拒绝），读出来只会诱导被拒的更新。
- 不新增配置开关。

## Capabilities

### New Capabilities

- `property-output-shape`: 元素属性的读取形态契约——工具返回测试计划元素属性时，嵌套的非 TestElement 配置对象（监听器 `saveConfig`）以与写侧 schema 同键集的布尔对象输出，且所有返回属性的工具共享同一形态。

### Modified Capabilities

（无。CLI 侧只是透传工具输出，`cli-tool-surface` 的各项要求不受影响。）

## Impact

- **代码**：`JMeterTreeUtils.buildPropertiesData` 新增一个 `ObjectProperty` 分支与一个 `toSaveConfigMap` 方法，约 40 行。无新类、无新依赖、无配置项；`SchemaBasedPropertyHandler` 与各工具类不动。
- **测试**：新增 `JMeterTreeUtilsTest`（纯单测，不依赖 GUI）——输出形态、修改后如实反映、读写往返、schema 键集守卫、其它对象属性回退、树节点集成。现有测试没有一条断言旧的不可读输出，也没有一条直接覆盖树序列化函数。
- **文档**：`AGENTS.md`；`src/main/jmeter-agent/skills/jmeter/references/native/listeners/{ViewResultsTree,SummaryReport,AggregateReport}.md`；`skills/jmeter-cli/references/cli-reference.md`。
- **行为变化——输出体积**：每个监听器约 +650 字符（深度 1–2 实测 652；每深一层再多约 56）。工具结果上限 `agent.tool.result.max.chars` 缺省 16000，监听器多的大计划会更早触顶、尾部被截断。Agent 可用 `includeProperties=false`、`maxDepth` 或定点读取规避，上限本身可配。
- **安全**：只读路径上的纯展示变化，不扩大任何写面。IPC 白名单不变。
