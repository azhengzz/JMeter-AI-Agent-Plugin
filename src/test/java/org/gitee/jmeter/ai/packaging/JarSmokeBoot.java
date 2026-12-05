package org.gitee.jmeter.ai.packaging;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * JDK-only launcher of {@link JarSmoke}.
 *
 * <p>Rebuilds JMeter 5.6.3's class path the way {@code NewDriver} does: the jars of {@code lib},
 * {@code lib/ext} and {@code lib/junit}, each directory sorted by name, in ONE {@code URLClassLoader}
 * whose parent only has the JDK. The candidate jar(s) take the place of
 * {@code lib/ext/jmeter-agent-*.jar}. {@link JarSmoke} is then loaded through a child of that
 * loader, so every plugin, SDK and JMeter class it touches is resolved with the real search order
 * and nothing can leak in from this JVM's own class path.
 *
 * <p>Usage: {@code JarSmokeBoot <jmeterHome> <testClassesDir> <candidate.jar[<pathSeparator>candidate2.jar]> <skillsDir>}
 */
public final class JarSmokeBoot {

    private JarSmokeBoot() {
    }

    public static void main(String[] a) throws Exception {
        String jhome = a[0].replace('\\', '/');
        File classes = new File(a[1]);
        String[] candidates = a[2].split(File.pathSeparator);
        StringBuilder classPath = new StringBuilder(System.getProperty("java.class.path"));
        List<URL> urls = new ArrayList<>();
        for (String sub : new String[] {"lib", "lib/ext", "lib/junit"}) {
            File dir = new File(jhome, sub);
            List<File> list = new ArrayList<>();
            File[] jars = dir.listFiles((d, n) -> n.endsWith(".jar"));
            if (jars != null) {
                for (File f : jars) {
                    if (!f.getName().startsWith("jmeter-agent")) {   // the candidates replace the installed jars
                        list.add(f);
                    }
                }
            }
            if ("lib/ext".equals(sub)) {
                for (String c : candidates) {
                    list.add(new File(c));
                }
            }
            list.sort(Comparator.comparing(File::getName));          // same order NewDriver applies
            if ("lib/ext".equals(sub)) {
                System.out.println("== lib/ext search order ==   (JMeter home: " + jhome + ")");
                for (File f : list) {
                    boolean candidate = !f.getParentFile().getAbsolutePath().equals(dir.getAbsolutePath());
                    System.out.println("   " + f.getName() + (candidate ? "    <-- candidate: " + f.getPath() : ""));
                }
            }
            for (File f : list) {
                urls.add(f.toURI().toURL());
                classPath.append(File.pathSeparator).append(f.getPath());
            }
        }
        // ClassFinder and friends read java.class.path instead of asking the loader
        System.setProperty("java.class.path", classPath.toString());
        URLClassLoader replica = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
        Thread.currentThread().setContextClassLoader(replica);
        URLClassLoader smokeLoader = new URLClassLoader(new URL[] {classes.toURI().toURL()}, replica);
        Class<?> smoke = Class.forName("org.gitee.jmeter.ai.packaging.JarSmoke", true, smokeLoader);
        Method main = smoke.getMethod("main", String[].class);
        main.invoke(null, (Object) new String[] {jhome, a[2], a[3]});
    }
}
