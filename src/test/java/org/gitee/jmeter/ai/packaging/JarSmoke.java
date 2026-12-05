package org.gitee.jmeter.ai.packaging;

import com.knuddels.jtokkit.api.Encoding;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.jmeter.util.JMeterUtils;
import org.gitee.jmeter.ai.agent.model.LLMResponse;
import org.gitee.jmeter.ai.agent.model.LlmCallOptions;
import org.gitee.jmeter.ai.agent.model.Message;
import org.gitee.jmeter.ai.agent.model.StreamDeltaListener;
import org.gitee.jmeter.ai.agent.model.ToolDefinition;
import org.gitee.jmeter.ai.agent.validation.ComponentSchema;
import org.gitee.jmeter.ai.agent.validation.ComponentSchemaLoader;
import org.gitee.jmeter.ai.service.ClaudeService;
import org.gitee.jmeter.ai.service.provider.OpenAICompatibleProvider;
import org.gitee.jmeter.ai.service.provider.ProviderRegistry;
import org.gitee.jmeter.ai.service.provider.ProviderSpec;
import org.gitee.jmeter.ai.tracing.LangSmithClient;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Proves that the packaged plugin jars work inside JMeter, without starting the GUI. Started by
 * {@link JarSmokeBoot} through a child of a replica of JMeter's class loader.
 *
 * <p>What it checks, against the real jars and the real JMeter installation:
 * <ol>
 *   <li>linkage: reflecting over every class of both jars resolves every signature, except where
 *       optional integrations (okhttp TLS providers, log4j appenders) are expected to dangle;</li>
 *   <li>every plugin class initialises;</li>
 *   <li>the two-jar consistency check accepts this pair;</li>
 *   <li>the real provider code completes plain, tool-call and streaming requests against a local
 *       fake HTTP server (OpenAI-compatible, Anthropic Messages, LangSmith runs), and token
 *       counting and schema loading work with what JMeter's lib provides.</li>
 * </ol>
 * It cannot see Swing/EDT behaviour, real gateways or ServiceLoader timing.
 */
public final class JarSmoke {

    private static final String OWN_PREFIX = "org/gitee/jmeter/ai/";

    private JarSmoke() {
    }

    // ------------------------------------------------------------------ bookkeeping and the fake server

    private static int pass = 0;
    private static int fail = 0;
    private static final Map<String, AtomicInteger> HITS = new ConcurrentHashMap<>();
    private static final AtomicInteger OPENAI_TOOL_TURN = new AtomicInteger();
    private static final AtomicInteger ANTHROPIC_TOOL_TURN = new AtomicInteger();

    private static void check(boolean ok, String what) {
        if (ok) {
            pass++;
            System.out.println("PASS  " + what);
        } else {
            fail++;
            System.out.println("FAIL  " + what);
        }
    }

    private static void fail(String what, Throwable t) {
        fail++;
        System.out.println("FAIL  " + what + ": " + t);
    }

    private static String oaPlain(String text) {
        return "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"smoke-model\",\"choices\":[{\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":\"" + text + "\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}";
    }

    private static final String OA_TOOL = "{\"id\":\"chatcmpl-2\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"smoke-model\",\"choices\":[{\"index\":0,"
            + "\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
            + "\"function\":{\"name\":\"echo_value\",\"arguments\":\"{\\\"value\\\":\\\"smoke-arg\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}],"
            + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":4,\"total_tokens\":7}}";

    private static String oaChunk(String delta, String finish, boolean usage) {
        return "{\"id\":\"chatcmpl-3\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"smoke-model\",\"choices\":[{\"index\":0,\"delta\":"
                + delta + ",\"finish_reason\":" + finish + "}]}"
                + (usage ? ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}" : "") + "}";
    }

    private static final String OA_SSE_TEXT = sse(
            oaChunk("{\"role\":\"assistant\",\"content\":\"\"}", "null", false),
            oaChunk("{\"content\":\"stream ok\"}", "null", false),
            oaChunk("{}", "\"stop\"", true), "data: [DONE]");

    private static final String OA_SSE_TOOL = sse(
            oaChunk("{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
                    + "\"function\":{\"name\":\"echo_value\",\"arguments\":\"\"}}]}", "null", false),
            oaChunk("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"value\\\":\\\"smoke-arg\\\"}\"}}]}", "null", false),
            oaChunk("{}", "\"tool_calls\"", true), "data: [DONE]");

    private static String anText(String text) {
        return "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"smoke-model\",\"content\":[{\"type\":\"text\",\"text\":\"" + text
                + "\"}],\"stop_reason\":\"end_turn\",\"stop_sequence\":null,\"usage\":{\"input_tokens\":3,\"output_tokens\":2}}";
    }

    private static final String AN_TOOL = "{\"id\":\"msg_2\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"smoke-model\",\"content\":[{\"type\":\"tool_use\","
            + "\"id\":\"toolu_1\",\"name\":\"echo_value\",\"input\":{\"value\":\"smoke-arg\"}}],\"stop_reason\":\"tool_use\",\"stop_sequence\":null,"
            + "\"usage\":{\"input_tokens\":3,\"output_tokens\":4}}";

    private static String ev(String event, String data) {
        return "event: " + event + "\ndata: " + data + "\n\n";
    }

    private static final String AN_START = ev("message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_3\",\"type\":\"message\",\"role\":\"assistant\","
            + "\"model\":\"smoke-model\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":3,\"output_tokens\":0}}}");

    private static final String AN_SSE_TEXT = AN_START
            + ev("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
            + ev("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"anthropic stream\"}}")
            + ev("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}")
            + ev("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":2}}")
            + ev("message_stop", "{\"type\":\"message_stop\"}");

    private static final String AN_SSE_TOOL = AN_START
            + ev("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_2\","
                    + "\"name\":\"echo_value\",\"input\":{}}}")
            + ev("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\","
                    + "\"partial_json\":\"{\\\"value\\\":\\\"smoke-arg\\\"}\"}}")
            + ev("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}")
            + ev("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":4}}")
            + ev("message_stop", "{\"type\":\"message_stop\"}");

    /** The LangSmith SDK asks the server for its batching limits before it queues any run. */
    private static final String LS_INFO = "{\"version\":\"0.1.0\",\"batch_ingest_config\":{\"scale_up_nanos\":5000000000,"
            + "\"scale_down_nanos\":120000000000,\"size_limit\":100,\"size_limit_bytes\":20000000,\"use_multipart_endpoint\":false}}";

    private static String sse(String... frames) {
        StringBuilder sb = new StringBuilder();
        for (String f : frames) {
            sb.append(f.startsWith("data:") ? f + "\n\n" : "data: " + f + "\n\n");
        }
        return sb.toString();
    }

    private static void handle(HttpExchange ex) throws java.io.IOException {
        String path = ex.getRequestURI().getPath();
        String body;
        try (InputStream in = ex.getRequestBody()) {
            body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String kind = path.contains("chat/completions") ? "openai"
                : path.endsWith("/messages") ? "anthropic"
                : path.contains("/runs") ? "langsmith"
                : path.endsWith("/info") ? "ls-info" : "other";
        boolean stream = body.contains("\"stream\":true");
        boolean tools = body.contains("\"tools\"");
        HITS.computeIfAbsent(kind, k -> new AtomicInteger()).incrementAndGet();
        String resp;
        String type = "application/json";
        switch (kind) {
            case "openai":
                if (stream) {
                    resp = tools ? OA_SSE_TOOL : OA_SSE_TEXT;
                    type = "text/event-stream";
                } else {
                    resp = tools && OPENAI_TOOL_TURN.incrementAndGet() == 1 ? OA_TOOL : oaPlain(tools ? "tool done" : "plain ok");
                }
                break;
            case "anthropic":
                if (stream) {
                    resp = tools ? AN_SSE_TOOL : AN_SSE_TEXT;
                    type = "text/event-stream";
                } else {
                    resp = tools && ANTHROPIC_TOOL_TURN.incrementAndGet() == 1 ? AN_TOOL : anText(tools ? "tool done" : "anthropic ok");
                }
                break;
            case "langsmith":
                resp = path.contains("batch") ? "{\"response\":[]}" : "{}";
                break;
            case "ls-info":
                resp = LS_INFO;
                break;
            default:
                resp = "{\"error\":\"unexpected path " + path + "\"}";
                break;
        }
        byte[] b = resp.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    private static int hits(String kind) {
        AtomicInteger n = HITS.get(kind);
        return n == null ? 0 : n.get();
    }

    // ------------------------------------------------------------------ sweeps

    /** @return the dotted name of the class that could not be loaded, following the cause chain */
    static String missingName(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        String m = String.valueOf(c.getMessage()).replace('/', '.');
        if (m.startsWith("Type ") && m.endsWith(" not present")) {
            m = m.substring("Type ".length(), m.length() - " not present".length());
        }
        return m;
    }

    /**
     * Libraries the dependency jar deliberately leaves out (the shade plugin's artifactSet in pom.xml).
     * Third-party code naming them belongs to optional SDK features the plugin never calls, such as
     * the LangSmith SDK's OpenTelemetry-based tracing and its prompt templates.
     */
    private static final String[] LEFT_OUT = {"io.opentelemetry.", "com.github.luben.zstd.", "com.samskivert.mustache."};

    /**
     * A dangling signature that does not indicate a broken jar:
     * <ul>
     *   <li>third-party code naming a library that is left out on purpose (a plugin class doing so
     *       is still a failure);</li>
     *   <li>okhttp probing optional TLS providers;</li>
     *   <li>log4j naming its optional integrations (disruptor, kafka, zeromq, csv, ...).</li>
     * </ul>
     */
    static boolean tolerated(String source, String missing) {
        if (!source.startsWith(OWN_PREFIX) && isLeftOut(missing)) {
            return true;
        }
        if (source.startsWith("okhttp3.internal.platform.")) {
            return missing.startsWith("org.conscrypt") || missing.startsWith("android.")
                    || missing.startsWith("org.bouncycastle.jsse") || missing.startsWith("org.openjsse");
        }
        return source.startsWith("org.apache.logging.log4j.") && !missing.startsWith("org.apache.logging.log4j.");
    }

    private static boolean isLeftOut(String missing) {
        for (String prefix : LEFT_OUT) {
            if (missing.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> classesOf(String candidates, boolean ownOnly) throws Exception {
        List<String> names = new ArrayList<>();
        for (String one : candidates.split(java.io.File.pathSeparator)) {
            try (JarFile jf = new JarFile(one)) {
                for (Enumeration<JarEntry> e = jf.entries(); e.hasMoreElements();) {
                    String n = e.nextElement().getName();
                    if (!n.endsWith(".class") || n.startsWith("META-INF/versions/") || n.equals("module-info.class")) {
                        continue;
                    }
                    if (!ownOnly || n.startsWith(OWN_PREFIX)) {
                        names.add(n.substring(0, n.length() - 6).replace('/', '.'));
                    }
                }
            }
        }
        return names;
    }

    // ------------------------------------------------------------------ main

    public static void main(String[] a) throws Exception {
        String jhome = a[0];
        String candidates = a[1];
        Path skills = Paths.get(a[2]);
        System.out.println("== packaged-jar smoke ==");
        ClassLoader replica = JarSmoke.class.getClassLoader().getParent();
        Path workspace = Files.createTempDirectory("jar-smoke-workspace");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", JarSmoke::handle);
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        int exit = 1;
        try {
            System.out.println("-- where contested classes come from --");
            String[][] probes = {
                    {"com.fasterxml.jackson.databind.ObjectMapper", "jackson-databind"},
                    {"org.yaml.snakeyaml.Yaml", "snakeyaml"},
                    {"kotlin.Metadata", "kotlin-stdlib"},
                    {"org.apache.logging.log4j.Logger", "log4j-api"},
                    {"com.fasterxml.jackson.module.kotlin.KotlinModule", "jackson-module-kotlin"},
                    {"com.openai.client.okhttp.OpenAIOkHttpClient", "openai sdk"},
                    {"okhttp3.OkHttpClient", "okhttp"},
                    {"com.knuddels.jtokkit.api.EncodingRegistry", "jtokkit"},
                    {"org.gitee.jmeter.ai.service.ClaudeService", "plugin own"}};
            for (String[] p : probes) {
                try {
                    Class<?> c = Class.forName(p[0], false, replica);
                    String src = c.getProtectionDomain().getCodeSource() == null ? "?"
                            : Paths.get(c.getProtectionDomain().getCodeSource().getLocation().toURI()).getFileName().toString();
                    System.out.println("   " + p[1] + " -> " + src);
                } catch (Throwable t) {
                    // the plugin jar's manifest Class-Path pulls in the dependency jar sitting next to it
                    fail(p[1] + " (is the dependency jar next to the plugin jar?)", t);
                }
            }

            JMeterUtils.setJMeterHome(jhome);
            JMeterUtils.loadJMeterProperties(Paths.get(jhome, "bin", "jmeter.properties").toString());
            JMeterUtils.setProperty("agent.workspace.path", workspace.toString());
            JMeterUtils.setProperty("jmeter.ai.default.model", "smoke-model");
            JMeterUtils.setProperty("jmeter.ai.default.provider", "deepseek");
            JMeterUtils.setProperty("deepseek.api.key", "smoke");
            JMeterUtils.setProperty("deepseek.api.base.url", origin + "/v1");
            JMeterUtils.setProperty("anthropic.api.key", "smoke");
            JMeterUtils.setProperty("anthropic.api.base.url", origin);
            JMeterUtils.setProperty("langsmith.enabled", "true");
            JMeterUtils.setProperty("langsmith.api.key", "smoke");
            JMeterUtils.setProperty("langsmith.endpoint", origin + "/langsmith");

            System.out.println("-- linkage: reflect over every class of both jars --");
            List<String> all = classesOf(candidates, false);
            List<String> unexpected = new ArrayList<>();
            int toleratedCount = 0;
            for (String cn : all) {
                try {
                    Class<?> c = Class.forName(cn, false, replica);
                    c.getDeclaredMethods();
                    c.getDeclaredConstructors();
                    c.getDeclaredFields();
                    c.getSuperclass();
                    c.getInterfaces();
                } catch (Throwable t) {
                    String missing = missingName(t);
                    if (tolerated(cn, missing)) {
                        toleratedCount++;
                    } else {
                        unexpected.add(cn + " -> " + missing);
                    }
                }
            }
            check(unexpected.isEmpty(), "linkage: " + all.size() + " classes reflected, " + unexpected.size()
                    + " unexpected dangling signatures, " + toleratedCount + " tolerated"
                    + (unexpected.isEmpty() ? "" : "; e.g. " + unexpected.subList(0, Math.min(8, unexpected.size()))));

            System.out.println("-- static initialisers of every plugin class --");
            List<String> own = classesOf(candidates, true);
            List<String> initFailed = new ArrayList<>();
            for (String cn : own) {
                try {
                    Class.forName(cn, true, replica);
                } catch (Throwable t) {
                    initFailed.add(cn + " -> " + t);
                }
            }
            check(initFailed.isEmpty(), "static-init: " + (own.size() - initFailed.size()) + " of " + own.size()
                    + " plugin classes initialised" + (initFailed.isEmpty() ? "" : "; failed: " + initFailed));

            System.out.println("-- two-jar consistency --");
            try {
                Class<?> packaging = Class.forName("org.gitee.jmeter.ai.utils.PackagingCheck", true, replica);
                packaging.getMethod("verify").invoke(null);
                Object problem = packaging.getMethod("problem").invoke(null);
                check(problem == null, "PackagingCheck accepts this pair of jars" + (problem == null ? "" : ": " + problem));
            } catch (Throwable t) {
                fail("PackagingCheck", t);
            }

            System.out.println("-- token counting --");
            try {
                Class<?> mc = Class.forName("org.gitee.jmeter.ai.agent.memory.MemoryConsolidator", true, replica);
                Field f = mc.getDeclaredField("ENCODING");
                f.setAccessible(true);
                int tokens = ((Encoding) f.get(null)).countTokens("hello world, token counting smoke test");
                check(tokens >= 5, "MemoryConsolidator initialised and counted " + tokens + " tokens");
            } catch (Throwable t) {
                fail("MemoryConsolidator", t);
            }

            System.out.println("-- schema loading --");
            try {
                ComponentSchemaLoader loader = new ComponentSchemaLoader(skills);
                Field cf = ComponentSchemaLoader.class.getDeclaredField("schemaCache");
                cf.setAccessible(true);
                int n = ((Map<?, ?>) cf.get(loader)).size();
                ComponentSchema http = loader.loadSchema("HTTPRequest");
                check(n >= 70 && http != null, "ComponentSchemaLoader parsed " + n + " schemas, loadSchema(HTTPRequest)="
                        + (http != null ? "ok" : "null"));
            } catch (Throwable t) {
                fail("ComponentSchemaLoader", t);
            }

            List<Message> msgs = new ArrayList<>();
            msgs.add(Message.user("hello"));
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("type", "object");
            params.put("properties", new LinkedHashMap<String, Object>(Map.of("value", Map.of("type", "string"))));
            List<ToolDefinition> tools = new ArrayList<>();
            tools.add(ToolDefinition.builder().name("echo_value").description("echo").parameters(params).build());

            System.out.println("-- OpenAI-compatible provider --");
            String section = "OpenAI-compatible provider";
            try {
                ProviderSpec spec = ProviderRegistry.findByName("deepseek");
                OpenAICompatibleProvider oa = new OpenAICompatibleProvider(spec);
                LLMResponse r1 = oa.generateResponseWithTools(msgs, null);
                check(contains(r1, "plain ok"), "plain completion: " + brief(r1));
                OPENAI_TOOL_TURN.set(0);
                LLMResponse r2 = oa.generateResponseWithTools(msgs, tools);
                check(calls(r2), "tool-call round 1: " + brief(r2));
                LLMResponse r3 = oa.generateResponseWithTools(msgs, tools);
                check(contains(r3, "tool done"), "tool-call round 2: " + brief(r3));
                StringBuilder deltas = new StringBuilder();
                LLMResponse r4 = oa.generateResponseWithTools(msgs, null, streaming(deltas));
                check(deltas.indexOf("stream ok") >= 0, "streaming deltas delivered: \"" + deltas + "\"; " + brief(r4));
                LLMResponse r5 = oa.generateResponseWithTools(msgs, tools, streaming(new StringBuilder()));
                check(calls(r5), "streaming tool-call: " + brief(r5));
            } catch (Throwable t) {
                fail(section, t);
            }

            System.out.println("-- ClaudeService --");
            section = "ClaudeService";
            try {
                ClaudeService cs = new ClaudeService();
                LLMResponse r1 = cs.generateResponseWithTools(msgs, null);
                check(contains(r1, "anthropic ok"), "plain message: " + brief(r1));
                ANTHROPIC_TOOL_TURN.set(0);
                LLMResponse r2 = cs.generateResponseWithTools(msgs, tools);
                check(calls(r2), "tool-use round 1: " + brief(r2));
                LLMResponse r3 = cs.generateResponseWithTools(msgs, tools);
                check(contains(r3, "tool done"), "tool-use round 2: " + brief(r3));
                StringBuilder deltas = new StringBuilder();
                LLMResponse r4 = cs.generateResponseWithTools(msgs, null, streaming(deltas));
                check(deltas.indexOf("anthropic stream") >= 0, "streaming deltas delivered: \"" + deltas + "\"; " + brief(r4));
                LLMResponse r5 = cs.generateResponseWithTools(msgs, tools, streaming(new StringBuilder()));
                check(calls(r5), "streaming tool-use: " + brief(r5));
            } catch (Throwable t) {
                fail(section, t);
            }

            System.out.println("-- LangSmith tracing client --");
            section = "LangSmithClient";
            try {
                LangSmithClient ls = LangSmithClient.getInstance();
                check(ls.isEnabled(), "LangSmith client enabled against the fake endpoint");
                LangSmithClient.LLMRun run = ls.createRun("smoke-run", new LinkedHashMap<String, Object>(Map.of("k", "v")));
                check(run != null, "createRun returned a run handle");
                if (run != null) {
                    run.complete(new LinkedHashMap<String, Object>(Map.of("ok", true)));
                }
                long deadline = System.currentTimeMillis() + 15000;   // the SDK submits runs from a background queue
                while (System.currentTimeMillis() < deadline && hits("langsmith") == 0) {
                    Thread.sleep(250);
                }
                check(hits("langsmith") >= 1, "LangSmith runs reached the fake endpoint " + HITS);
            } catch (Throwable t) {
                fail(section, t);
            }

            check(hits("other") == 0, "the fake server saw no unexpected requests " + HITS);
            exit = fail == 0 ? 0 : 1;
        } finally {
            server.stop(0);
            System.out.println("== packaged-jar smoke: pass=" + pass + " fail=" + fail + " ==");
        }
        System.exit(exit);
    }

    private static boolean contains(LLMResponse r, String text) {
        return r.getContent() != null && r.getContent().contains(text);
    }

    private static boolean calls(LLMResponse r) {
        return r.hasToolCalls() && "echo_value".equals(r.getToolCalls().get(0).getName());
    }

    private static LlmCallOptions streaming(StringBuilder deltas) {
        return LlmCallOptions.builder().streamDeltaListener(new StreamDeltaListener() {
            @Override
            public void onContentDelta(String text) {
                deltas.append(text);
            }

            @Override
            public void onReasoningDelta(String text) {
            }
        }).build();
    }

    private static String brief(LLMResponse r) {
        if (r == null) {
            return "null response";
        }
        StringBuilder t = new StringBuilder();
        if (r.getToolCalls() != null) {
            for (org.gitee.jmeter.ai.agent.model.ToolCall c : r.getToolCalls()) {
                t.append(c.getName()).append('(').append(c.getArgumentsAsString()).append(") ");
            }
        }
        return "content=[" + r.getContent() + "] tools=[" + t.toString().trim() + "] err=[" + r.getErrorMessage() + "]";
    }
}
