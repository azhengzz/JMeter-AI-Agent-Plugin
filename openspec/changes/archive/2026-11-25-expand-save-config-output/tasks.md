# Tasks

## 1. 读取侧展开

- [x] 1.1 `JMeterTreeUtils`：新增静态方法 `toSaveConfigMap(SampleSaveConfiguration)`，按 design D2 的表序（即 schema 键序）向 `LinkedHashMap<String, Object>` 插入 28 个键，值为 `Boolean`；在 `buildPropertiesData` 的 `CollectionProperty` 分支之后加入 design D1 的 `ObjectProperty` 分支（值为 `SampleSaveConfiguration` 时输出展开映射），其余对象属性落回既有兜底。验证：`mvn clean test-compile` 通过（直接调用 getter，签名不符会在编译期暴露）
- [x] 1.2 新增 `src/test/java/org/gitee/jmeter/ai/agent/tools/jmeter/utils/JMeterTreeUtilsTest.java`（纯单测，不依赖 GUI；夹具用 `ComponentSchemaLoader(Paths.get("src/main/jmeter-agent/skills"))` 加载三份监听器 schema），覆盖六项：
  - **形态**：缺省 `ResultCollector` 的 `saveConfig` 是 `Map`，28 个键的值全是 `Boolean`，序列化后不含 `SampleSaveConfiguration@` 字样；
  - **如实反映**：经 setter 把若干键设成非缺省值（如 `setResponseData(true)`、`setTime(false)`、`setAsXml(true)`）后读取，这些键如实输出，其余键与一个新建缺省配置对象的读取结果相同；
  - **键集守卫**：输出的键列表与 ViewResultsTree / SummaryReport / AggregateReport 三份 schema 的 `saveConfig` 嵌套属性名**有序**相等，失败信息列出差异键；
  - **读写往返**：读出非缺省配置监听器 A 的 `saveConfig`，原样作为 `saveConfig` 入参经 `SchemaBasedPropertyHandler.setProperties` 写到缺省监听器 B，再读 B，两者逐键相等且键序一致；
  - **回退**：持有非 `SampleSaveConfiguration` 值的 `ObjectProperty` 仍以字符串输出，值为 `null` 时照旧不输出；
  - **树集成**：`ListedHashTree`（TestPlan → ThreadGroup → ResultCollector）经 `convertHashTreeToTreeNodes` 与 `buildTreeData` 后，监听器节点的 `properties.saveConfig` 为嵌套对象，同级 `ResultCollector.error_logging` 仍是字符串；`includeProperties=false` 时节点没有 `properties`。

  测试期望值一律来自程序化构造的配置对象或显式 setter 赋值，不得出现字面缺省值（缺省值取自 `jmeter.save.saveservice.*`，随安装环境而变）。验证：`mvn test -Dtest='JMeterTreeUtilsTest,SchemaBasedPropertyHandlerTest,ValidateTestPlanToolTest,JmxFileParserTest'` 绿

## 2. 文档同步

- [x] 2.1 `AGENTS.md`：`JMeterTreeUtils` 条目补属性输出口径——它是 `get_test_plan_tree` / `find_element` / `get_selected_element` / `open_jmx_file` / `query_element_properties` 的属性输出唯一出口；监听器 `saveConfig`（`ObjectProperty` 持有的 `SampleSaveConfiguration`）展开为 schema 键集的布尔映射；`parse_jmx_file` 走独立 DOM 解析器、不输出 `saveConfig`。验证：表述与 spec `property-output-shape` 一致；AGENTS.md 其余段落不动（含「schema 回扫族已移除」那句历史缘由）。**评审后补充：`JmxFileParser` 类注释补一句例外——`objProp` / `saveConfig` 不输出，而 `buildPropertiesData` 会展开——与本条目口径一致**
- [x] 2.2 三份监听器参考文档（`src/main/jmeter-agent/skills/jmeter/references/native/listeners/` 下的 `ViewResultsTree.md`、`SummaryReport.md`、`AggregateReport.md`）的 Notes 各补一条英文说明：读取类工具把 `saveConfig` 返回为以 schema 属性名为键的布尔对象；更新 `saveConfig` 是整对象替换（replaced as a whole），未提供的键回落 JMeter 缺省——先读全量、改键后整体写回。验证：`grep -l "replaced as a whole" src/main/jmeter-agent/skills/jmeter/references/native/listeners/*.md` 命中且仅命中这三份；参数表与示例不动。**评审后修订：读取工具列表补上 `open_jmx_file`（其 `includeProperties` 缺省为 false，须启用才返回属性）**
- [x] 2.3 `skills/jmeter-cli/references/cli-reference.md` 的 `tree` 段补两句：监听器 `saveConfig` 以布尔对象返回；`update` 对 `saveConfig` 是整对象替换（replaced as a whole），须带全量键。属性名记法沿用该文档既有写法。验证：`mvn test -Dtest=JmeterCliSkillPackageTest` 绿（文档漂移守门，红了改文档不改测试）

## 3. 集成验证

- [x] 3.1 真 GUI 验收（需先设 `JMETER_HOME`）：清理 `lib/ext` 下的旧版本插件 jar，`mvn clean install -DskipTests`，从 JMeter 的 `bin` 目录启动 GUI；在计划里添加 View Results Tree，并经 GUI 菜单添加一个 Simple Data Writer（无 schema 的监听器）。在对话中让 Agent 调 `get_test_plan_tree`、选中监听器后调 `get_selected_element`、以 `propertyName="saveConfig"` 调 `query_element_properties`，再经 `jmeter-cli tree --json` 取一次输出。验证：四处输出里两个监听器的 `saveConfig` 都是 28 键布尔对象、同一元素逐键一致，无 `SampleSaveConfiguration@` 字样；`jmeter.log` 无新增异常。**结果（2026-11-25）：安装成功，`lib/ext` 仅 0.5.3 一份 jar、原地覆盖，无旧版本可清；GUI 从 `bin` 启动，View Results Tree 经 CLI `create` 添加并随之成为选中节点，Simple Data Writer 经 `open` 回载；Agent 回合经 `jmeter-cli agent` 驱动（GUI 内同一 Agent Loop），其调用的三个工具的结果自实例会话文件核对——两个监听器的 `saveConfig` 均为 28 键布尔对象、同一元素逐键一致、无哈希串；`jmeter-cli tree` / `get` / `query` / `open` 四路输出同样核对通过。偏差：`jmeter.log` 有 1 条 ERROR，与本次改动无关——该回合最终回答的 LLM 流式调用 600 秒未返回，服务端 5 分钟超时取消回合、向已断开的客户端回写 504 时抛 `IOException`；三个工具调用各约 1ms 完成，堆栈只涉及 `IpcServer`。验收实例的端口文件与会话文件已清理**
- [x] 3.2 运行 `openspec validate "expand-save-config-output" --strict` 与全量 `mvn clean test`（全量单独跑，不与其它重任务并行）。验证：validate 退出码 0；全量测试日志中无失败与 error（以日志内容为准，不以退出码或后台通知为准）
