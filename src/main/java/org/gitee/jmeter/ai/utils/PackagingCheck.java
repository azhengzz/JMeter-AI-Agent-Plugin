package org.gitee.jmeter.ai.utils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps the plugin jar and its dependency jar together.
 *
 * <p>The plugin is installed as two jars that belong to the same build: the plugin jar (this one)
 * and the dependency jar {@code jmeter-agent-deps.jar}. Both carry the same dependency revision,
 * computed while they are built from what determines the dependency jar's content: the resolved
 * runtime dependencies and the shade configuration. The plugin jar has it in its manifest
 * ({@code Jmeter-Agent-Deps-Revision}); the dependency jar in a file at {@value #REVISION_RESOURCE},
 * a path nothing else uses. A plugin jar therefore never runs silently against a dependency jar
 * built from other inputs, which would otherwise surface as {@code NoClassDefFoundError} in
 * whichever feature needs a missing class.
 *
 * <p>{@link #verify()} looks the file up through the class loader, so it also proves that the
 * dependency jar is actually reachable (JMeter reaches it through the plugin jar's manifest
 * {@code Class-Path}), and {@link #problem()} exposes the result. The check covers the dependency
 * jar only: a leftover older plugin jar in {@code lib/ext} is not detected (the install step
 * removes older plugin jars for that reason).
 */
public final class PackagingCheck {

    static final String REVISION_ATTRIBUTE = "Jmeter-Agent-Deps-Revision";

    /** The dependency revision inside the dependency jar, and only there (see the shade plugin in pom.xml). */
    static final String REVISION_RESOURCE = "META-INF/jmeter-agent/revision";

    private static final Logger log = LoggerFactory.getLogger(PackagingCheck.class);

    /** The shade plugin's block in the pom: everything that decides what the dependency jar contains. */
    private static final Pattern SHADE_BLOCK = Pattern.compile("(?s)<artifactId>maven-shade-plugin</artifactId>(.*?)</plugin>");

    private static final Pattern COMMENT = Pattern.compile("(?s)<!--.*?-->");

    private static final Pattern REVISION = Pattern.compile("[0-9a-f]{16}");

    /** Null while the pair is consistent (or when not running from jars); otherwise a user-facing message. */
    private static volatile String problem;

    private PackagingCheck() {
    }

    /**
     * @return the installation problem found by {@link #verify()}, or {@code null} when the two jars
     *         belong together
     */
    public static String problem() {
        return problem;
    }

    /**
     * Compares the dependency revision of the plugin jar with the one inside the dependency jar. Safe
     * to call more than once; it does nothing when the plugin does not run from jars (unit tests, IDE).
     */
    public static synchronized void verify() {
        String expected = expectedRevision();
        if (expected == null) {
            return;
        }

        URL marker = PackagingCheck.class.getClassLoader().getResource(REVISION_RESOURCE);
        if (marker == null) {
            problem = missingJarMessage();
            log.error(problem);
            return;
        }

        String jarName = jarNameOf(marker.toString());
        String actual;
        try {
            actual = readRevision(marker);
        } catch (IOException e) {
            actual = null;
        }
        if (actual == null) {
            problem = unreadableMarkerMessage(jarName);
            log.error(problem);
            return;
        }

        problem = mismatch(expected, actual, jarName);
        if (problem == null) {
            log.info("Dependency jar {} provides dependencies revision {}", jarName, actual);
        } else {
            log.error(problem);
        }
    }

    /**
     * Build-time entry: {@code revision <pom.xml> <runtime-classpath file> <output file>}. Runs inside
     * Maven's own JVM, so it reports failure by throwing instead of exiting.
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 4 || !"revision".equals(args[0])) {
            throw new IllegalArgumentException(
                    "usage: PackagingCheck revision <pom.xml> <runtime-classpath file> <output file>");
        }
        String revision = revision(Files.readString(Path.of(args[1]), StandardCharsets.UTF_8),
                String.join("\n", Files.readAllLines(Path.of(args[2]), StandardCharsets.UTF_8)));
        Files.writeString(Path.of(args[3]), revision, StandardCharsets.US_ASCII);
    }

    /**
     * Dependency revision from what determines the dependency jar's content.
     *
     * @param pom the project's pom.xml; only the shade plugin's block matters, so releasing a new
     *            version or touching unrelated build configuration keeps the revision (and with it
     *            the dependency jar) unchanged
     * @param runtimeClasspath the output of {@code mvn dependency:build-classpath -DincludeScope=runtime};
     *            only the jar file names matter, not where the local repository is
     * @return 16 hex characters
     */
    static String revision(String pom, String runtimeClasspath) {
        Matcher block = SHADE_BLOCK.matcher(pom);
        String configuration = block.find() ? COMMENT.matcher(block.group(1)).replaceAll("") : "";
        configuration = configuration.replace("\r", "").replaceAll("\\s+", " ").trim();

        List<String> jars = new ArrayList<>();
        for (String entry : runtimeClasspath.split(File.pathSeparator)) {
            String name = entry.replace('\\', '/');
            name = name.substring(name.lastIndexOf('/') + 1).trim();
            if (!name.isEmpty()) {
                jars.add(name);
            }
        }
        Collections.sort(jars);

        String input = configuration + "\n" + String.join("\n", jars);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** @return the revision this plugin jar was built with, or {@code null} when it has none */
    static String expectedRevision() {
        try {
            URL location = PackagingCheck.class.getProtectionDomain().getCodeSource().getLocation();
            if (!"file".equals(location.getProtocol())) {
                return null;
            }
            File own = new File(location.toURI());
            if (!own.isFile()) {
                return null; // classes are loaded from a directory: IDE or build, not an installation
            }
            String revision = readRevision(own);
            return revision == null || revision.startsWith("${") ? null : revision;
        } catch (Exception e) {
            log.warn("Could not read the plugin jar manifest: {}", e.toString());
            return null;
        }
    }

    /** @return the dependency revision stamped into {@code jar}'s manifest, or {@code null} when absent */
    static String readRevision(File jar) throws Exception {
        try (JarFile open = new JarFile(jar)) {
            String revision = open.getManifest().getMainAttributes().getValue(REVISION_ATTRIBUTE);
            return revision == null || revision.isEmpty() ? null : revision;
        }
    }

    /** @return the dependency revision in the marker resource, or {@code null} when it is not a plain 16-digit hex value */
    static String readRevision(URL marker) throws IOException {
        String content;
        try (InputStream in = marker.openStream()) {
            content = new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
        }
        return REVISION.matcher(content).matches() ? content : null;
    }

    /** @return the file name of the jar a resource URL points into */
    static String jarNameOf(String resourceUrl) {
        String path = resourceUrl;
        int bang = path.lastIndexOf('!');
        if (path.startsWith("jar:") && bang > 0) {
            path = path.substring("jar:".length(), bang);
        }
        path = path.replace('\\', '/');
        return path.substring(path.lastIndexOf('/') + 1);
    }

    /** @return a message when the revisions differ, {@code null} when they match */
    static String mismatch(String expected, String actual, String jarName) {
        if (expected.equals(actual)) {
            return null;
        }
        return "The plugin jar and the dependency jar do not match: this plugin needs dependencies revision "
                + expected + ", but " + jarName + " provides revision " + actual + ". "
                + "Install both jars from the same build (mvn clean install) and restart JMeter.";
    }

    static String missingJarMessage() {
        // No marker anywhere on the class path: either the dependency jar is absent, or it predates the
        // marker. Both are cured the same way, and the older jar cannot be checked at all.
        return "The dependency jar jmeter-agent-deps.jar is missing or too old to be checked: it belongs "
                + "next to the plugin jar in lib/ext and must come from the same build. "
                + "Run mvn clean install and restart JMeter.";
    }

    static String unreadableMarkerMessage(String jarName) {
        return "The dependency jar " + jarName + " is damaged or too old to be checked: its revision "
                + REVISION_RESOURCE + " is missing or malformed. Run mvn clean install and restart JMeter.";
    }
}
