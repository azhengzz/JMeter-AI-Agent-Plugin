package org.gitee.jmeter.ai.packaging;

import org.gitee.jmeter.ai.utils.VersionUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Opt-in guard for the two-jar packaging ({@code -Djar.smoke=true}), run after {@code mvn package}
 * against a real JMeter installation: {@code -Djmeter.home=<dir>} or, when that is not given, the
 * {@code JMETER_HOME} environment variable.
 *
 * <p>Static structure first: the plugin jar holds only plugin code and the dependency jar holds
 * none; the dependency jar does not ship byte-identical copies of what JMeter's lib already
 * provides (those are never loaded); both jars carry the same dependency revision. Then the
 * run-time checks in a separate JVM ({@link JarSmokeBoot}) and the CLI, which must work from the
 * plugin jar alone.
 */
class PackagedJarSmokeTest {

    private static final String DEPS_JAR = "jmeter-agent-deps.jar";
    private static final String REVISION_ATTRIBUTE = "Jmeter-Agent-Deps-Revision";
    private static final String MARKER = "META-INF/jmeter-agent/revision";
    private static final String OWN_PREFIX = "org/gitee/jmeter/ai/";
    /**
     * Kept on purpose for the CLI; in the GUI their classes are shadowed by JMeter's lib. The
     * {@code Log4j-} entries are log4j-core's schemas, which live at the jar root.
     */
    private static final String[] INTENTIONAL_COPIES = {"com/fasterxml/jackson/", "kotlin/", "org/apache/logging/",
            "org/slf4j/", "Log4j-"};

    @TempDir
    static Path temp;

    private static Path pluginJar;
    private static Path depsJar;
    private static Path jmeterHome;
    private static Path basedir;

    @BeforeAll
    static void locate() {
        assumeTrue(Boolean.getBoolean("jar.smoke"), "packaged-jar smoke is opt-in: -Djar.smoke=true");
        basedir = Paths.get(System.getProperty("basedir", ".")).toAbsolutePath();
        pluginJar = basedir.resolve("target").resolve("jmeter-agent-" + VersionUtils.getVersion() + ".jar");
        depsJar = basedir.resolve("target").resolve(DEPS_JAR);
        assumeTrue(Files.isRegularFile(pluginJar) && Files.isRegularFile(depsJar),
                "packaged jars not found under target/: run mvn package first");
        // An explicitly passed -Djmeter.home wins over the machine-wide environment variable, which
        // may point at a different installation.
        String home = System.getProperty("jmeter.home");
        if (home == null || home.isBlank()) {
            home = System.getenv("JMETER_HOME");
        }
        assumeTrue(home != null && Files.isDirectory(Paths.get(home, "lib")),
                "JMETER_HOME unavailable; packaged-jar smoke skipped");
        jmeterHome = Paths.get(home);
    }

    @Test
    void pluginJarHoldsOnlyPluginCodeAndDependencyJarHoldsNone() throws IOException {
        List<String> foreign = new ArrayList<>();
        try (JarFile jf = new JarFile(pluginJar.toFile())) {
            for (Enumeration<JarEntry> e = jf.entries(); e.hasMoreElements();) {
                String n = e.nextElement().getName();
                if (n.endsWith(".class") && !n.startsWith(OWN_PREFIX)) {
                    foreign.add(n);
                }
            }
        }
        assertTrue(foreign.isEmpty(), "third-party classes found in the plugin jar: " + foreign);

        List<String> own = new ArrayList<>();
        try (JarFile jf = new JarFile(depsJar.toFile())) {
            for (Enumeration<JarEntry> e = jf.entries(); e.hasMoreElements();) {
                String n = e.nextElement().getName();
                if (n.startsWith(OWN_PREFIX)) {
                    own.add(n);
                }
            }
        }
        assertTrue(own.isEmpty(), "plugin classes found in the dependency jar: " + own);
    }

    @Test
    void dependencyJarDoesNotDuplicateWhatJmeterShips() throws IOException {
        Map<String, Long> libEntries = new HashMap<>();            // entry name -> CRC-32 of its content
        for (String dir : new String[] {"lib", "lib/junit", "lib/ext"}) {
            if (!Files.isDirectory(jmeterHome.resolve(dir))) {
                continue;
            }
            List<Path> jars;
            try (var entries = Files.list(jmeterHome.resolve(dir))) {
                // the plugin's own jars are the pair under test, and an older fat jar holds everything
                jars = entries.filter(p -> p.toString().endsWith(".jar") && !p.getFileName().toString().startsWith("jmeter-agent"))
                        .toList();
            }
            for (Path jar : jars) {
                try (JarFile jf = new JarFile(jar.toFile())) {
                    for (Enumeration<JarEntry> e = jf.entries(); e.hasMoreElements();) {
                        JarEntry entry = e.nextElement();
                        if (!entry.isDirectory()) {
                            libEntries.putIfAbsent(entry.getName(), entry.getCrc());
                        }
                    }
                }
            }
        }
        List<String> duplicates = new ArrayList<>();
        try (JarFile jf = new JarFile(depsJar.toFile())) {
            for (Enumeration<JarEntry> e = jf.entries(); e.hasMoreElements();) {
                JarEntry entry = e.nextElement();
                String n = entry.getName();
                if (entry.isDirectory() || n.startsWith("META-INF/") || isIntentionalCopy(n)) {
                    continue;
                }
                Long crc = libEntries.get(n);
                if (crc != null && crc == entry.getCrc()) {
                    duplicates.add(n);
                }
            }
        }
        assertTrue(duplicates.isEmpty(), () -> "the dependency jar ships byte-identical copies of JMeter's own lib"
                + " (never loaded in the GUI, pure dead weight): exclude that artifact in the shade plugin's"
                + " artifactSet. e.g. " + duplicates.subList(0, Math.min(10, duplicates.size())));
    }

    @Test
    void dependencyJarIsTheOneThePluginJarWasBuiltWith() throws IOException {
        // The build derives the revision from the dependencies and the shade configuration, so a
        // stale hand-maintained number cannot let a mismatched pair pass.
        String expected = revisionOf(pluginJar);
        assertNotNull(expected, "Jmeter-Agent-Deps-Revision missing from the plugin jar manifest");
        assertTrue(expected.matches("[0-9a-f]{16}"), () -> "the revision was not resolved at build time: " + expected);
        assertEquals(expected, revisionOf(depsJar), "dependency revision of the two jar manifests differs");

        // PackagingCheck looks the dependency jar up through this file. It must be in the dependency
        // jar only: in the plugin jar it would answer the lookup first and the check would compare the
        // plugin jar with itself.
        try (JarFile jf = new JarFile(pluginJar.toFile())) {
            assertNull(jf.getJarEntry(MARKER), "the revision marker must not be in the plugin jar");
        }
        String marker;
        try (JarFile jf = new JarFile(depsJar.toFile())) {
            JarEntry entry = jf.getJarEntry(MARKER);
            assertNotNull(entry, "revision marker missing from the dependency jar");
            try (InputStream in = jf.getInputStream(entry)) {
                marker = new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
            }
        }
        assertEquals(expected, marker, "revision marker of the dependency jar differs from the plugin jar");
    }

    private static String revisionOf(Path jar) throws IOException {
        try (JarFile jf = new JarFile(jar.toFile())) {
            return jf.getManifest().getMainAttributes().getValue(REVISION_ATTRIBUTE);
        }
    }

    @Test
    void jarsWorkInsideJmeter() throws Exception {
        Path testClasses = Paths.get(PackagedJarSmokeTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String out = run(List.of(java(), "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8",
                "-Duser.dir=" + temp, "-cp", testClasses.toString(), JarSmokeBoot.class.getName(),
                jmeterHome.toString(), testClasses.toString(), pluginJar + File.pathSeparator + depsJar,
                basedir.resolve("src/main/jmeter-agent/skills").toString()), temp, Map.of(), 0);
        System.out.println(out);
        assertTrue(out.contains("== packaged-jar smoke: pass=") && out.contains(" fail=0 =="),
                () -> "packaged-jar smoke failed:\n" + out);
    }

    @Test
    void cliRunsFromThePluginJarAlone() throws Exception {
        Path emptyHome = Files.createDirectory(temp.resolve("jmeter-home"));
        Map<String, String> env = Map.of("JMETER_HOME", emptyHome.toString());
        String list = run(List.of(java(), "-jar", pluginJar.toString(), "list"), emptyHome, env, 0);
        assertFalse(list.contains("NoClassDefFoundError") || list.contains("ClassNotFoundException"),
                () -> "the CLI is not self-contained:\n" + list);
        assertTrue(list.contains("no running JMeter AI instance"), () -> list);
        String help = run(List.of(java(), "-jar", pluginJar.toString(), "--help"), emptyHome, env, 0);
        assertTrue(help.contains("Usage"), () -> help);
        String unknown = run(List.of(java(), "-jar", pluginJar.toString(), "no-such-command"), emptyHome, env, 2);
        assertTrue(unknown.contains("Unknown command"), () -> unknown);
    }

    private static boolean isIntentionalCopy(String name) {
        for (String prefix : INTENTIONAL_COPIES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String java() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        return Paths.get(System.getProperty("java.home"), "bin", "java" + (windows ? ".exe" : "")).toString();
    }

    /** Runs a command to completion in the given directory and returns its combined output. */
    private static String run(List<String> command, Path directory, Map<String, String> environment, int expectedExit)
            throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true);
        pb.environment().putAll(environment);
        Process process = pb.start();
        String out;
        try (InputStream in = process.getInputStream()) {
            out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(process.waitFor(10, TimeUnit.MINUTES), () -> "process did not finish: " + command);
        String tail = out.length() > 4000 ? "..." + out.substring(out.length() - 4000) : out;
        assertEquals(expectedExit, process.exitValue(), () -> "unexpected exit code of " + command + "\n" + tail);
        return out;
    }
}
