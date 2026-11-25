# Design

## Context

动机见 proposal.md「Why」。与方案直接相关的现状：

- **唯一出口**：`JMeterTreeUtils.buildPropertiesData(TestElement, maxLength)` 是「元素属性 → 输出映射」的唯一出口。`buildTreeData` 经它服务 `get_test_plan_tree` / `find_element` / `get_selected_element` / `open_jmx_file` / `query_element_properties`；`validate_test_plan` 也调用它，但产出的属性映射没有被任何分析器读取。它按属性类型分派：`TestElementProperty` → 嵌套映射或集合条目，`CollectionProperty` → 列表，其余一律 `getStringValue()`、截断后作字符串。
- **病灶**：监听器的 `saveConfig` 是 `ObjectProperty`，落入兜底分支。`ObjectProperty.getStringValue()` 即 `Objects.toString(value)`，而 `SampleSaveConfiguration` 没有 `toString()`、只覆写了内容哈希 `hashCode()`。JMeter 5.6.3 全源码里 `new ObjectProperty(` 只有 `ResultCollector` 构造器一处。
- **写侧语义**：`SchemaBasedPropertyHandler.handleNonTestElementObject` 对 `mountMode: ObjectProperty` 的属性做整对象替换——新建 `SampleSaveConfiguration()` → 只应用本次传入的键 → 替换原对象。没传的键回落 JMeter 缺省，而不是元素当前值。
- **schema 契约**：三份监听器 schema（ViewResultsTree / SummaryReport / AggregateReport）为 `saveConfig` 定义了同样的 28 个 Boolean 键，键集与键序完全一致。每个键都有对应的公开布尔 getter，唯一不按 `save<键>` 命名的是 `xml` ↔ `saveAsXml()`（写侧同样靠 `setterOverride: setAsXml`）。`SampleSaveConfiguration` 另有 `responseDataOnError`、`printMilliseconds`、`delimiter` 三个 schema 未收录的字段。
- **缺省值随环境变**：`SampleSaveConfiguration` 的缺省值在静态块里读 `jmeter.save.saveservice.*`。本机 JMeter 安装就把 `response_data`、`samplerData`、各 headers 等显式设为 `true`，`new SampleSaveConfiguration()` 读出来几乎全真——JMeter 文档里的缺省值在这台机器上不成立。
- **体积上限**：工具结果超过 `agent.tool.result.max.chars`（缺省 16000）时尾部被截断。树用 Jackson 缺省美化输出，展开后每个监听器的属性段从 130 字符增至 782（深度 1–2 实测），每深一层再多约 56。
- **消费方**：`properties` 映射只被交给 Jackson 序列化，仓库内没有代码把其中的值当字符串取用。CLI 是薄客户端，不解析这份输出。
- **测试空白**：没有任何测试直接覆盖 `buildPropertiesData` / `buildTreeData`，也没有测试断言旧的不可读输出。

## Goals / Non-Goals

**Goals:**

- 监听器 `saveConfig` 在所有返回元素属性的工具里是同一个可读的布尔对象。
- 读出的结构可以不改一字地作为 `saveConfig` 入参写回。
- 键集与 schema 的任何漂移在测试期暴露。

**Non-Goals:**

- 通用的「任意 bean 展开器」。只处理 `SampleSaveConfiguration`，其它对象属性保持字符串回退。
- 读取时加载 schema。键集是代码里的静态表。
- 改写侧：不做按键合并，不改嵌套对象的整对象替换约定。
- 改 `query_element_properties` 的按值匹配、`parse_jmx_file` 的 DOM 解析、结果长度上限或输出排版。

## Decisions

### D1 展开点：在类型分派上加一个分支，按值类型识别

在 `buildPropertiesData` 的 `CollectionProperty` 分支之后新增一个分支——属性是 `ObjectProperty` 且其值是 `SampleSaveConfiguration` 时输出展开后的映射，否则落回既有兜底：

```java
} else if (prop instanceof ObjectProperty
        && ((ObjectProperty) prop).getObjectValue() instanceof SampleSaveConfiguration) {
    props.put(propName, toSaveConfigMap((SampleSaveConfiguration) ((ObjectProperty) prop).getObjectValue()));
} else {
    // 既有兜底：getStringValue() 截断后作字符串
}
```

- **为什么是这里**：一个分支即覆盖五个工具，不存在各工具输出漂移的可能。
- **为什么按值类型而不是属性名**：所有 `ResultCollector` 系监听器都受益，包括没有 schema 的（Simple Data Writer 等）和运行期注入的结果收集器节点，也不受某个插件换属性名的影响。
- **备选——各工具自行后处理**：五处重复，迟早漂移。否决。
- **边界**：值为 `null` 的 `ObjectProperty` 不满足 `instanceof`，照旧落回兜底分支（空串被跳过），行为不变。布尔值不受 `maxLength` 截断影响。

### D2 键集：代码内静态映射，直接调用 getter

`JMeterTreeUtils` 新增一个静态方法 `toSaveConfigMap(SampleSaveConfiguration)`，返回 `LinkedHashMap<String, Object>`，按下表自上而下的顺序（即 schema 键序）插入 28 个键，逐个调用 getter：

| 序 | 键 | getter |
|---|---|---|
| 1 | `time` | `saveTime()` |
| 2 | `latency` | `saveLatency()` |
| 3 | `timestamp` | `saveTimestamp()` |
| 4 | `success` | `saveSuccess()` |
| 5 | `label` | `saveLabel()` |
| 6 | `code` | `saveCode()` |
| 7 | `message` | `saveMessage()` |
| 8 | `threadName` | `saveThreadName()` |
| 9 | `dataType` | `saveDataType()` |
| 10 | `encoding` | `saveEncoding()` |
| 11 | `assertions` | `saveAssertions()` |
| 12 | `subresults` | `saveSubresults()` |
| 13 | `responseData` | `saveResponseData()` |
| 14 | `samplerData` | `saveSamplerData()` |
| 15 | `xml` | `saveAsXml()` |
| 16 | `fieldNames` | `saveFieldNames()` |
| 17 | `responseHeaders` | `saveResponseHeaders()` |
| 18 | `requestHeaders` | `saveRequestHeaders()` |
| 19 | `assertionResultsFailureMessage` | `saveAssertionResultsFailureMessage()` |
| 20 | `bytes` | `saveBytes()` |
| 21 | `sentBytes` | `saveSentBytes()` |
| 22 | `url` | `saveUrl()` |
| 23 | `fileName` | `saveFileName()` |
| 24 | `hostname` | `saveHostname()` |
| 25 | `threadCounts` | `saveThreadCounts()` |
| 26 | `sampleCount` | `saveSampleCount()` |
| 27 | `idleTime` | `saveIdleTime()` |
| 28 | `connectTime` | `saveConnectTime()` |

- **为什么不在读取时加载 schema**：`buildPropertiesData` 是无 schema 语境的静态工具，跑在 loop 线程或只读工具的池线程上。在这里读 YAML 会给只读热路径引入 IO、失败模式和对工作目录的依赖，还会让输出取决于「该元素类型有没有 schema」——没有 schema 的监听器就会退回不可读。
- **为什么不用反射拼 getter 名**：`xml` ↔ `saveAsXml()` 本来就需要特例表；直接调用在编译期受检（规划期已用编译器核对 28 个 getter 全部存在于 JMeter 5.6.3 core），反射只会在运行期才报错，没有换来任何东西。
- **漂移怎么办**：schema 增删键时静态表必须跟上，由 D5 的守卫测试负责暴露。

### D3 值类型：JSON 布尔

展开后的值是 `Boolean`，Jackson 序列化为 JSON `true` / `false`。

- **为什么不是字符串**：schema 把这些键定义为 Boolean，写侧原生接受的就是布尔；读出即合法的写回类型。字符串 `"false"` 还会与「值为 false」和「值为空」产生歧义。
- **与同级标量的不一致**：`ResultCollector.error_logging` 等仍是字符串。不借这次机会统一它们——那是一次波及全部元素的输出变更，与本题无关。带类型的标量在工具输出里也并非首例，`parse_jmx_file` 本就输出 `Boolean` / `Integer` / `Long`。

### D4 输出全量 28 键，不输出 schema 外字段

- **为什么全量**：写侧是整对象替换，Agent 需要「完整现状」才能改一个键而不丢其余键。与缺省值相同的键也照常输出——期望形态里本来就有 `fileName: false` 这类缺省项。
- **为什么不只输出与缺省不同的键**：缺省值随 JMeter 安装配置而变，「与缺省不同」对 Agent 不是一个可判断的概念，且会把键的存在性藏起来。
- **为什么不带上 `responseDataOnError` / `printMilliseconds` / `delimiter`**：写侧对 schema 未收录的嵌套键按未知参数拒绝（`ComponentValidator` 递归校验嵌套对象，报 `Unknown nested parameter(s) [saveConfig.xxx]`），读出来只会诱导被拒的更新。将来若要让 Agent 配置它们，顺序应是先补 schema 的写入口径，再补读取表（守卫测试会提示缺键）。

### D5 守卫测试：有序键列表逐份比对，不对缺省值做字面断言

- **比对方式**：读取侧输出的键列表与三份监听器 schema 的 `saveConfig` 嵌套属性名列表逐一做**有序**相等断言。三份 schema 目前键集与键序完全一致，有序比对既钉住键集也钉住键序，失败信息直接列出差异键。
- **为什么不能断言缺省值**：缺省值取自 `jmeter.save.saveservice.*`，本机与 JMeter 出厂值不同，CI 或另一台机器又可能不同。测试的期望值一律来自程序化构造的配置对象或显式 setter 赋值，不出现字面缺省值。
- **夹具**：经 `ComponentSchemaLoader` 加载三份监听器 schema，路径约定与 `SchemaBasedPropertyHandlerTest` 相同（`Paths.get("src/main/jmeter-agent/skills")`）。

### D6 体积：不做特殊处理，把代价写明

- 每个监听器约 +650 字符，占 16000 上限的 4% 左右。常见的 1–3 个监听器在 2k 字符以内。
- **备选——把小对象压成单行**：需要自定义美化器，会同时改变所有嵌套映射的排版。否决。
- **备选——加开关或按需展开**：为一个小众场景增加参数面。否决。
- **规避手段**：Agent 可用 `includeProperties=false`、`maxDepth` 或定点读取（`get_selected_element`、按 `elementId` 的 `find_element`）；上限 `agent.tool.result.max.chars` 本身可配。截断带有显式 `...(truncated)` 标记，不会静默丢尾部。

### D7 文档：读取形态与更新语义写在同一处

读侧变得可读之后，Agent 会自然地想「读出来、改一个键、写回去」。`skills/jmeter-cli/SKILL.md` 里「`update` 和 `batch` 只触碰列出的属性」这句话容易被过度解读到嵌套键上，而 `saveConfig` 的嵌套键恰恰是整体替换的。因此三处文档同步时，把更新语义紧挨着读取形态写：

- `AGENTS.md`：`JMeterTreeUtils` 条目补一句属性输出口径（含 `parse_jmx_file` 不输出 `saveConfig` 的事实）。
- 三份监听器参考文档的 Notes：读到的形态 + 整对象替换、须带全量键。
- `skills/jmeter-cli/references/cli-reference.md` 的 `tree` 段：同上两句。

写侧语义本身不改：整对象替换是嵌套对象的既有约定（嵌套测试元素同样如此），改它是另一个变更。

## Risks / Trade-offs

- [监听器多的大计划更早触顶、尾部被截断] → 代价已量化并记入 proposal；提供 `includeProperties` / `maxDepth` / 定点读取三条规避路径，上限可配；截断有显式标记。
- [schema 增删了 `saveConfig` 的键而静态表没跟上] → 守卫测试按有序列表比对三份 schema，失败时列出差异键。
- [JMeter 升级改名或删除了某个 getter] → 直接调用在编译期报错，不会带到运行期。
- [外部脚本把 `saveConfig` 当字符串消费] → proposal 已标注 BREAKING（仅输出形态）；仓库内无此类消费方，CLI 不解析。
- [Agent 发了只含部分键的 `saveConfig`，其余键回落缺省] → 既有写侧语义，本次不改；D7 的文档说明专门针对这个误用。若仍成问题，再单独立项做按键合并。
- [非 EDT 线程读到正在被 EDT 修改的配置] → 暴露面不变：今天的 `getStringValue()` 经 `hashCode()` 同样无锁读全部字段。本次不引入新的同步。
- [守卫测试依赖源码树的相对路径] → 与 `SchemaBasedPropertyHandlerTest` 同一约定（surefire 的工作目录是项目根），路径不对时测试直接失败而非跳过。
- [`validate_test_plan` 的属性映射里多了一个嵌套对象] → 该映射未被任何分析器读取，无可见变化。

## Migration Plan

无数据迁移、无配置变更。部署即重新构建并安装插件 jar（安装前清理 `lib/ext` 下的旧版本 jar）。回滚即还原该提交，不涉及任何持久化数据。

## Open Questions

无。`parse_jmx_file` 输出 `saveConfig`、按值查询 `saveConfig.<键>`、`saveConfig` 的按键合并写入，均为 proposal 列明的后续项，不影响本变更的规格、方案与任务拆分。
