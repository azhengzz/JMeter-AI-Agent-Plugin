# property-output-shape Specification

## Purpose

定义工具返回测试计划元素属性时的读取形态：嵌套的非 TestElement 配置对象（监听器 `saveConfig`）以与写侧 schema 同键集的布尔对象输出，供 Agent 读懂现状并整体写回，且所有返回属性的工具共享同一形态。

## Requirements

### Requirement: saveConfig 以可读键值结构输出

工具返回的元素属性中，凡持有采样结果保存配置（监听器的 `saveConfig`）的对象属性，系统 SHALL 将其输出为嵌套对象：键为监听器 schema 为 `saveConfig` 定义的全部属性名，顺序与 schema 一致；值为 JSON 布尔，如实反映该元素当前的保存配置。系统 MUST NOT 以「类名@哈希」字符串或任何不可反推的摘要代替该结构。是否展开按属性值的类型判定，不依赖该元素类型是否收录了 schema。

#### Scenario: 新建监听器的保存配置可读
- **WHEN** 测试计划含一个缺省配置的监听器（如 View Results Tree），以缺省参数调用 `get_test_plan_tree`
- **THEN** 该监听器的 `properties.saveConfig` 为对象，含 schema 定义的全部键，每个值都是布尔
- **AND** 输出中不出现 `SampleSaveConfiguration@` 形式的字符串

#### Scenario: 修改后的配置如实反映
- **WHEN** 监听器的 `saveConfig.responseData` 被设为 `true` 后读取其属性
- **THEN** 输出的 `saveConfig.responseData` 为 `true`
- **AND** 其余各键保持各自的当前值

#### Scenario: 回载计划中的监听器同样可读
- **WHEN** 经 `open_jmx_file` 打开一个含监听器的 `.jmx` 并读取返回的树
- **THEN** 监听器的 `saveConfig` 为同一键值结构

#### Scenario: 未收录 schema 的监听器同样可读
- **WHEN** 读取一个没有组件 schema 的监听器（如 Simple Data Writer）
- **THEN** 其 `saveConfig` 同样展开为同一组键的布尔对象

### Requirement: 读取键集与写侧 schema 保持一致

读出结构的键集 SHALL 与各监听器 schema 中 `saveConfig` 的属性名集合完全一致——不多（schema 未收录的配置字段不输出）、不少；值类型 SHALL 为写侧 schema 接受的布尔。读出的结构 SHALL 可以原样作为属性写入的 `saveConfig` 入参。

#### Scenario: 读出结构原样写回
- **WHEN** 把从监听器 A 读出的 `saveConfig` 结构原样作为 `saveConfig` 入参更新到缺省配置的监听器 B，再读取 B
- **THEN** B 读出的 `saveConfig` 与 A 的结构逐键相等

#### Scenario: schema 键集与读取侧漂移被守卫
- **WHEN** 任一监听器 schema 的 `saveConfig` 增删了属性名而读取侧未同步
- **THEN** 键集一致性测试失败，并指出不一致的键

### Requirement: 返回元素属性的工具共享同一读取形态

`get_test_plan_tree`、`find_element`、`get_selected_element`、`open_jmx_file`、`query_element_properties` SHALL 对同一元素输出一致的 `saveConfig` 结构；经 CLI 透传这些工具的 `tree` / `get` / `find` / `query` / `open` SHALL 呈现同一结构。

#### Scenario: 选中监听器后读取
- **WHEN** GUI 中选中一个监听器节点并调用 `get_selected_element`
- **THEN** 其 `saveConfig` 与 `get_test_plan_tree` 中同一元素的输出逐键一致

#### Scenario: 按属性名查询命中监听器
- **WHEN** 以 `propertyName` 为 `saveConfig` 调用 `query_element_properties`
- **THEN** 命中的监听器随之返回，其 `saveConfig` 为可读键值结构

### Requirement: 其余属性形态不变

不属于上述对象属性的其它属性（标量、嵌套测试元素、集合、持有其它类型值的对象属性）SHALL 保持既有的输出形态与属性名；`includeProperties=false` 时 SHALL NOT 输出任何属性。

#### Scenario: 监听器的同级标量照旧
- **WHEN** 读取监听器的属性
- **THEN** `ResultCollector.error_logging` 等标量仍为字符串，`saveConfig` 的属性名不变

#### Scenario: 其它对象属性仍按字符串回退
- **WHEN** 元素含一个持有非保存配置类型值的对象属性
- **THEN** 该属性仍按既有行为以字符串输出

#### Scenario: 不含属性时无保存配置
- **WHEN** 以 `includeProperties=false` 调用 `get_test_plan_tree`
- **THEN** 输出不含 `properties`，因而不含 `saveConfig`

### Requirement: 面向 Agent 的文档写明读取形态与更新语义

三份监听器参考文档（View Results Tree / Summary Report / Aggregate Report）与外部 CLI 参考的 `tree` 说明 SHALL 写明：读取类工具把 `saveConfig` 返回为以 schema 属性名为键的布尔对象；更新 `saveConfig` 是整对象替换，未提供的键回落 JMeter 缺省值，因此应先读全量、改键后整体写回。

#### Scenario: 监听器参考文档含更新语义
- **WHEN** 阅读任一监听器参考文档的 Notes
- **THEN** 其中写明 `saveConfig` 的读取形态，以及「整对象替换、须带全量键」的更新语义

#### Scenario: 外部 CLI 参考含同样说明
- **WHEN** 阅读 `skills/jmeter-cli/references/cli-reference.md` 的 `tree` 段
- **THEN** 其中写明监听器 `saveConfig` 以布尔对象返回，以及 `update` 对 `saveConfig` 的整对象替换语义
