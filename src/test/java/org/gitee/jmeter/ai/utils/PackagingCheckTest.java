package org.gitee.jmeter.ai.utils;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the two-jar consistency check (PackagingCheck).
 */
public class PackagingCheckTest {

    private static final String SHADE_BLOCK = "<plugin>\n"
            + "  <artifactId>maven-shade-plugin</artifactId>\n"
            + "  <configuration>\n"
            + "    <!-- an allowlist entry -->\n"
            + "    <filters>\n"
            + "      <filter>\n"
            + "        <artifact>com.openai:openai-java-core</artifact>\n"
            + "        <includes>\n"
            + "          <include>com/openai/core/**</include>\n"
            + "        </includes>\n"
            + "      </filter>\n"
            + "    </filters>\n"
            + "  </configuration>\n"
            + "</plugin>";

    private static String pom(String shadeBlock) {
        return "<project>\n  <version>1.0.0</version>\n  <build>\n    <plugins>\n      " + shadeBlock + "\n    </plugins>\n  </build>\n</project>\n";
    }

    private static String classpath(String... jars) {
        StringBuilder sb = new StringBuilder();
        for (String j : jars) {
            if (sb.length() > 0) {
                sb.append(File.pathSeparator);
            }
            sb.append("/some/local/repository/").append(j);
        }
        return sb.toString();
    }

    private static final String OPENAI = "openai-java-core-4.43.0.jar";
    private static final String ANTHROPIC = "anthropic-java-core-2.53.0.jar";

    // ------------------------------------------------------------------ revision of the dependency jar's inputs

    @Test
    public void revisionIgnoresWhereTheRepositoryLivesAndHowThePomIsFormatted() {
        String a = PackagingCheck.revision(pom(SHADE_BLOCK), classpath(OPENAI, ANTHROPIC));
        String windows = pom(SHADE_BLOCK).replace("\n", "\r\n");
        String commented = pom(SHADE_BLOCK.replace("<!-- an allowlist entry -->", "<!-- a much longer comment\nspanning lines -->"));
        String otherRoot = classpath(ANTHROPIC, OPENAI).replace("/some/local/repository/", "D:\\m2\\").replace('/', '\\');
        assertEquals(a, PackagingCheck.revision(windows, otherRoot));
        assertEquals(a, PackagingCheck.revision(commented, classpath(OPENAI, ANTHROPIC)));
    }

    @Test
    public void revisionIgnoresUnrelatedPomEdits() {
        String a = PackagingCheck.revision(pom(SHADE_BLOCK), classpath(OPENAI));
        String nextVersion = pom(SHADE_BLOCK).replace("<version>1.0.0</version>", "<version>1.1.0</version>")
                .replace("<plugins>\n", "<plugins>\n      <plugin><artifactId>maven-surefire-plugin</artifactId><version>9.9.9</version></plugin>");
        assertEquals(a, PackagingCheck.revision(nextVersion, classpath(OPENAI)));
    }

    @Test
    public void revisionChangesWithADependencyVersion() {
        String a = PackagingCheck.revision(pom(SHADE_BLOCK), classpath(OPENAI, ANTHROPIC));
        assertNotEquals(a, PackagingCheck.revision(pom(SHADE_BLOCK), classpath(OPENAI, "anthropic-java-core-2.54.0.jar")));
        assertNotEquals(a, PackagingCheck.revision(pom(SHADE_BLOCK), classpath(OPENAI)));
    }

    @Test
    public void revisionChangesWithTheShadeConfiguration() {
        String a = PackagingCheck.revision(pom(SHADE_BLOCK), classpath(OPENAI));
        String widerAllowlist = pom(SHADE_BLOCK.replace("<include>com/openai/core/**</include>",
                "<include>com/openai/core/**</include>\n<include>com/openai/client/**</include>"));
        assertNotEquals(a, PackagingCheck.revision(widerAllowlist, classpath(OPENAI)));
    }

    @Test
    public void revisionIsAShortHexString() {
        String revision = PackagingCheck.revision(pom(SHADE_BLOCK), classpath(OPENAI));
        assertTrue(revision.matches("[0-9a-f]{16}"), revision);
    }

    // ------------------------------------------------------------------ locating the dependency jar

    private static final String MARKER = PackagingCheck.REVISION_RESOURCE;

    private static java.net.URL markerFile(String content) throws IOException {
        Path file = Files.createTempFile("revision", ".txt");
        Files.writeString(file, content, StandardCharsets.US_ASCII);
        return file.toUri().toURL();
    }

    @Test
    public void readsTheRevisionFromTheMarkerResource() throws Exception {
        assertEquals("0123456789abcdef", PackagingCheck.readRevision(markerFile("0123456789abcdef\n")));
    }

    @Test
    public void emptyOrMalformedMarkerIsNoRevision() throws Exception {
        assertNull(PackagingCheck.readRevision(markerFile("")));
        assertNull(PackagingCheck.readRevision(markerFile("not-a-revision")));
        assertNull(PackagingCheck.readRevision(markerFile("ad0fa20848983603 trailing junk")));
    }

    @Test
    public void namesTheJarBehindAMarkerUrl() {
        assertEquals("jmeter-agent-deps.jar", PackagingCheck.jarNameOf(
                "jar:file:/D:/tools/apache-jmeter-5.6.3/lib/ext/jmeter-agent-deps.jar!/" + MARKER));
        assertEquals("revision", PackagingCheck.jarNameOf("file:/tmp/exploded/" + MARKER));
    }

    @Test
    public void unreadableMarkerHasItsOwnMessage() {
        String problem = PackagingCheck.unreadableMarkerMessage("jmeter-agent-deps.jar");
        assertNotNull(problem);
        assertTrue(problem.contains("jmeter-agent-deps.jar"), problem);
        assertTrue(problem.contains("mvn clean install"), problem);
    }

    // ------------------------------------------------------------------ comparing two jars

    @Test
    public void readsTheRevisionStampedIntoAJarManifest() throws Exception {
        Path jar = jarWithManifest(PackagingCheck.REVISION_ATTRIBUTE, "abc123");
        assertEquals("abc123", PackagingCheck.readRevision(jar.toFile()));
    }

    @Test
    public void jarWithoutTheStampReportsNoRevision() throws Exception {
        Path jar = jarWithManifest("Some-Other-Attribute", "x");
        assertNull(PackagingCheck.readRevision(jar.toFile()));
    }

    @Test
    public void equalRevisionsAreConsistent() {
        assertNull(PackagingCheck.mismatch("2", "2", "jmeter-agent-deps.jar"));
    }

    @Test
    public void mismatchNamesBothRevisionsAndTheRemedy() {
        String problem = PackagingCheck.mismatch("aaa", "bbb", "jmeter-agent-deps.jar");
        assertNotNull(problem);
        assertTrue(problem.contains("revision aaa"), problem);
        assertTrue(problem.contains("revision bbb"), problem);
        assertTrue(problem.contains("jmeter-agent-deps.jar"), problem);
        assertTrue(problem.contains("mvn clean install"), problem);
    }

    @Test
    public void missingDependencyJarHasItsOwnMessage() {
        String problem = PackagingCheck.missingJarMessage();
        assertNotNull(problem);
        assertTrue(problem.contains("jmeter-agent-deps.jar"), problem);
    }

    private static Path jarWithManifest(String name, String value) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(new Attributes.Name(name), value);
        Path jar = Files.createTempFile("deps", ".jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new JarEntry("META-INF/placeholder.txt"));
            out.write('x');
            out.closeEntry();
        }
        return jar;
    }
}
