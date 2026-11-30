package org.gitee.jmeter.ai.agent.tools.jmeter.utils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.jmeter.config.ConfigTestElement;
import org.apache.jmeter.control.LoopController;
import org.apache.jmeter.gui.tree.JMeterTreeNode;
import org.apache.jmeter.reporters.ResultCollector;
import org.apache.jmeter.samplers.SampleSaveConfiguration;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.testelement.TestPlan;
import org.apache.jmeter.testelement.property.ObjectProperty;
import org.apache.jmeter.threads.ThreadGroup;
import org.apache.jorphan.collections.ListedHashTree;
import org.gitee.jmeter.ai.agent.tools.jmeter.property.SchemaBasedPropertyHandler;
import org.gitee.jmeter.ai.agent.validation.ComponentSchema;
import org.gitee.jmeter.ai.agent.validation.ComponentSchemaLoader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Property output shape of {@link JMeterTreeUtils#buildPropertiesData}: a listener's
 * {@code saveConfig} is returned as a keyed map of booleans whose keys mirror the listener
 * schemas, while every other property keeps its existing shape.
 *
 * <p>Expected values never use literal defaults. {@link SampleSaveConfiguration} takes its
 * defaults from the {@code jmeter.save.saveservice.*} properties of the JMeter installation, so
 * they differ per environment; expectations are derived from freshly constructed instances or
 * from explicit setters instead.
 */
class JMeterTreeUtilsTest {

    private static final String SAVE_CONFIG = "saveConfig";
    private static final int MAX_LENGTH = 2048;

    private static ComponentSchemaLoader schemaLoader;

    @BeforeAll
    static void loadSchemas() {
        Path skillsDir = Paths.get("src/main/jmeter-agent/skills");
        schemaLoader = new ComponentSchemaLoader(skillsDir);
    }

    // ===== Shape =====

    @Test
    void saveConfigIsABooleanMapInsteadOfAnOpaqueString() throws JsonProcessingException {
        ResultCollector listener = new ResultCollector();

        Map<String, Object> saveConfig = saveConfigOf(listener);

        assertNotNull(saveConfig, SAVE_CONFIG + " must be part of the listener's properties");
        assertFalse(saveConfig.isEmpty());
        saveConfig.forEach((key, value) ->
                assertTrue(value instanceof Boolean, key + " must be a Boolean, got: " + value));

        String json = new ObjectMapper().writeValueAsString(propertiesOf(listener));
        assertFalse(json.contains(SampleSaveConfiguration.class.getName() + "@"),
                "saveConfig must not be rendered as class@hash: " + json);
        assertTrue(json.contains("\"responseData\":true") || json.contains("\"responseData\":false"),
                "saveConfig values must be JSON booleans: " + json);
    }

    @Test
    void saveConfigReflectsTheListenerCurrentConfiguration() {
        // Flip each changed key relative to a fresh instance, not to a literal value.
        SampleSaveConfiguration defaults = new SampleSaveConfiguration();
        SampleSaveConfiguration changed = new SampleSaveConfiguration();
        changed.setResponseData(!defaults.saveResponseData());
        changed.setTime(!defaults.saveTime());
        changed.setAsXml(!defaults.saveAsXml());
        changed.setFileName(!defaults.saveFileName());
        changed.setAssertionResultsFailureMessage(!defaults.saveAssertionResultsFailureMessage());
        changed.setConnectTime(!defaults.saveConnectTime());
        Set<String> changedKeys = Set.of("responseData", "time", "xml", "fileName",
                "assertionResultsFailureMessage", "connectTime");
        ResultCollector listener = new ResultCollector();
        listener.setSaveConfig(changed);

        Map<String, Object> actual = saveConfigOf(listener);
        Map<String, Object> baseline = saveConfigOf(new ResultCollector());

        for (Map.Entry<String, Object> entry : actual.entrySet()) {
            String key = entry.getKey();
            boolean expected = changedKeys.contains(key) != (Boolean) baseline.get(key);
            assertEquals(expected, entry.getValue(), key);
        }
    }

    // ===== Key set mirrors the listener schemas =====

    @ParameterizedTest(name = "saveConfig keys match the {0} schema, in order")
    @ValueSource(strings = {"viewresultstree", "summaryreport", "aggregatereport"})
    void saveConfigKeysMatchListenerSchemaInOrder(String elementType) {
        List<String> schemaKeys = schemaSaveConfigKeys(elementType);
        List<String> readKeys = new ArrayList<>(saveConfigOf(new ResultCollector()).keySet());

        assertEquals(schemaKeys, readKeys, () -> describeKeyDrift(elementType, schemaKeys, readKeys));
    }

    @Test
    void readSaveConfigIsAcceptedUnchangedByTheWritePath() {
        SchemaBasedPropertyHandler handler = new SchemaBasedPropertyHandler();
        ComponentSchema schema = schemaLoader.loadSchema("viewresultstree");

        // Every key flipped relative to a fresh listener, so an ignored key cannot pass unnoticed.
        Map<String, Object> flipped = new LinkedHashMap<>();
        saveConfigOf(new ResultCollector()).forEach((key, value) -> flipped.put(key, !(Boolean) value));

        ResultCollector source = new ResultCollector();
        handler.setProperties(source, Map.<String, Object>of(SAVE_CONFIG, flipped), schema);
        Map<String, Object> readFromSource = saveConfigOf(source);
        assertEquals(flipped, readFromSource, "every key the read side emits must be writable");

        ResultCollector target = new ResultCollector();
        handler.setProperties(target, Map.<String, Object>of(SAVE_CONFIG, readFromSource), schema);
        Map<String, Object> readFromTarget = saveConfigOf(target);

        assertEquals(readFromSource, readFromTarget);
        assertEquals(new ArrayList<>(readFromSource.keySet()), new ArrayList<>(readFromTarget.keySet()),
                "key order must survive the round trip");
    }

    @Test
    void partialSaveConfigUpdateLeavesOmittedKeysAtJMeterDefaults() {
        // The listener docs tell agents to send the whole object back; this pins the reason why.
        SchemaBasedPropertyHandler handler = new SchemaBasedPropertyHandler();
        ComponentSchema schema = schemaLoader.loadSchema("viewresultstree");

        Map<String, Object> flipped = new LinkedHashMap<>();
        saveConfigOf(new ResultCollector()).forEach((key, value) -> flipped.put(key, !(Boolean) value));
        ResultCollector listener = new ResultCollector();
        handler.setProperties(listener, Map.<String, Object>of(SAVE_CONFIG, flipped), schema);

        Object provided = flipped.get("responseData");
        handler.setProperties(listener,
                Map.<String, Object>of(SAVE_CONFIG, Map.of("responseData", provided)), schema);

        Map<String, Object> after = saveConfigOf(listener);
        Map<String, Object> defaults = saveConfigOf(new ResultCollector());
        assertEquals(provided, after.get("responseData"));
        for (String key : flipped.keySet()) {
            if (!"responseData".equals(key)) {
                assertEquals(defaults.get(key), after.get(key),
                        key + " was omitted from the update and must fall back to the JMeter default");
            }
        }
    }

    // ===== Everything else keeps its shape =====

    @Test
    void objectPropertyHoldingAnotherValueKeepsTheStringFallback() {
        Object opaque = new Object() {
            @Override
            public String toString() {
                return "opaque-value";
            }
        };
        ConfigTestElement element = new ConfigTestElement();
        element.setProperty(new ObjectProperty("customObject", opaque));

        assertEquals("opaque-value", propertiesOf(element).get("customObject"));
    }

    @Test
    void nullValuedObjectPropertyIsStillLeftOut() {
        ConfigTestElement element = new ConfigTestElement();
        element.setProperty(new ObjectProperty("nullObject"));

        assertFalse(propertiesOf(element).containsKey("nullObject"));
    }

    @Test
    void listenerNodeInTheTreeCarriesTheExpandedSaveConfig() {
        JMeterTreeNode plan = JMeterTreeUtils.convertHashTreeToTreeNodes(planWithListener());
        assertNotNull(plan, "tree conversion must produce the test plan node");

        Map<String, Object> tree = JMeterTreeUtils.buildTreeData(plan, true, -1, 0);
        Map<String, Object> listenerNode = findNodeByName(tree, "View Results Tree");
        assertNotNull(listenerNode, "the listener must be in the tree");

        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) listenerNode.get("properties");
        assertEquals(saveConfigOf(new ResultCollector()), props.get(SAVE_CONFIG));
        assertEquals(String.class, props.get("ResultCollector.error_logging").getClass(),
                "sibling scalar properties must stay strings");

        assertNoProperties(JMeterTreeUtils.buildTreeData(plan, false, -1, 0));
    }

    // ===== Helpers =====

    private static Map<String, Object> propertiesOf(TestElement element) {
        return JMeterTreeUtils.buildPropertiesData(element, MAX_LENGTH);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> saveConfigOf(ResultCollector listener) {
        return (Map<String, Object>) propertiesOf(listener).get(SAVE_CONFIG);
    }

    private static List<String> schemaSaveConfigKeys(String elementType) {
        ComponentSchema schema = schemaLoader.loadSchema(elementType);
        assertNotNull(schema, "schema must load for " + elementType);
        ComponentSchema.PropertyDefinition saveConfig = schema.getProperty(SAVE_CONFIG);
        assertNotNull(saveConfig, elementType + " schema must define " + SAVE_CONFIG);
        return saveConfig.getNestedProperties().stream()
                .map(ComponentSchema.PropertyDefinition::getName)
                .toList();
    }

    private static String describeKeyDrift(String elementType, List<String> schemaKeys,
                                            List<String> readKeys) {
        Set<String> missing = new LinkedHashSet<>(schemaKeys);
        missing.removeAll(readKeys);
        Set<String> extra = new LinkedHashSet<>(readKeys);
        extra.removeAll(schemaKeys);
        String detail = missing.isEmpty() && extra.isEmpty()
                ? "the key sets are equal but the order differs"
                : "missing from the read output: " + missing + "; not defined in the schema: " + extra;
        return "saveConfig keys of the " + elementType + " schema and the read side drifted: " + detail
                + ". Change the schema and JMeterTreeUtils.toSaveConfigMap together.";
    }

    private static ListedHashTree planWithListener() {
        TestPlan plan = new TestPlan();
        plan.setName("Test Plan");
        ThreadGroup threadGroup = new ThreadGroup();
        threadGroup.setName("Thread Group");
        threadGroup.setSamplerController(new LoopController());
        ResultCollector listener = new ResultCollector();
        listener.setName("View Results Tree");

        ListedHashTree tree = new ListedHashTree();
        tree.add(plan).add(threadGroup).add(listener);
        return tree;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> findNodeByName(Map<String, Object> node, String name) {
        if (name.equals(node.get("name"))) {
            return node;
        }
        Object children = node.get("children");
        if (children instanceof List) {
            for (Map<String, Object> child : (List<Map<String, Object>>) children) {
                Map<String, Object> found = findNodeByName(child, name);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static void assertNoProperties(Map<String, Object> node) {
        assertFalse(node.containsKey("properties"),
                "includeProperties=false must not emit properties on " + node.get("name"));
        Object children = node.get("children");
        if (children instanceof List) {
            for (Map<String, Object> child : (List<Map<String, Object>>) children) {
                assertNoProperties(child);
            }
        }
    }
}
