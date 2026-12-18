import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Load-checks a jar: force-links every class and reports which ones fail, categorized.
 *
 * Used by extract-bridge.sh to prove the frame rewrite in fix-bridge-frames.java never makes a
 * class less verifiable than it was before the rewrite. VerifyError is the interesting category;
 * NoClassDefFoundError for classes that simply aren't on the JVM's classpath (android.*, vendor
 * packages the extraction deliberately dropped) is expected and not a defect of the jar itself.
 *
 * Usage: java verify-bridge-jar.java <candidate.jar> [<baseline.jar>] [<android.jar>]
 * Exits non-zero if any class links in the baseline but not in the candidate (a regression).
 */
public class verifybridgejar {

    public static void main(String[] args) throws Exception {
        JarFile candidateJar = new JarFile(args[0]);
        JarFile baselineJar = args.length > 1 && !args[1].isEmpty() ? new JarFile(args[1]) : null;
        // The caller omits this argument (rather than passing "") when no Android SDK was found.
        JarFile androidJar = args.length > 2 && !args[2].isEmpty() ? new JarFile(Path.of(args[2]).toFile()) : null;

        // android.* types are common to both passes, so they load once, in a shared parent.
        ClassLoader androidLoader = androidJar == null
                ? null
                : new HierarchyLoader(List.of(androidJar), verifybridgejar.class.getClassLoader());
        ClassLoader parent = androidLoader != null ? androidLoader : verifybridgejar.class.getClassLoader();

        // Each pass gets its OWN loader. A loader shared between the passes would define every
        // candidate class on the first pass, and loadClass consults findLoadedClass BEFORE
        // findClass — so the baseline pass would be handed the candidate's already-defined classes,
        // never read the baseline jar's bytes, and mirror candidateFailures exactly. The regression
        // gate would then be vacuous: equal counts in every environment, and it could never fire.
        Scan candidate = scan(candidateJar, new HierarchyLoader(List.of(candidateJar), parent));
        Scan baseline = baselineJar == null
                ? new Scan(0, new HashMap<>())
                : scan(baselineJar, new HierarchyLoader(List.of(baselineJar), parent));

        var regressions = new ArrayList<String>();
        var improvements = new ArrayList<String>();
        for (String cn : candidate.failures.keySet()) {
            if (!baseline.failures.containsKey(cn)) {
                regressions.add(cn);
            }
        }
        for (String cn : baseline.failures.keySet()) {
            if (!candidate.failures.containsKey(cn)) {
                improvements.add(cn);
            }
        }

        // These two listings are the evidence that both jars were really consulted: a class the
        // rewrite fixed appears as IMPROVED (failed before, links now); a class the rewrite broke
        // appears as REGRESSION and fails the run.
        for (String cn : sortedKeys(improvements)) {
            System.out.println("IMPROVED " + cn + " -> was: " + baseline.failures.get(cn));
        }
        for (Map.Entry<String, String> entry : sorted(candidate.failures)) {
            System.out.println("FAIL " + entry.getKey() + " -> " + entry.getValue());
        }

        System.out.println("verify-bridge-jar: checked=" + candidate.checked
                + " candidateFailures=" + candidate.failures.size()
                + " baselineFailures=" + baseline.failures.size()
                + " improvements=" + improvements.size()
                + " regressions=" + regressions.size());
        if (!regressions.isEmpty()) {
            System.out.println("verify-bridge-jar: REGRESSIONS (linked in the baseline, broken in the candidate):");
            for (String cn : regressions) {
                System.out.println("  REGRESSION " + cn + " -> " + candidate.failures.get(cn));
            }
            System.exit(1);
        }
    }

    static final class Scan {
        final int checked;
        final Map<String, String> failures;

        Scan(int checked, Map<String, String> failures) {
            this.checked = checked;
            this.failures = failures;
        }
    }

    /** Force-links every class of [jar] through [loader], a loader that must be used for it only. */
    static Scan scan(JarFile jar, HierarchyLoader loader) {
        int checked = 0;
        var failures = new HashMap<String, String>();
        var e = jar.entries();
        while (e.hasMoreElements()) {
            JarEntry je = e.nextElement();
            String n = je.getName();
            if (!n.endsWith(".class")) {
                continue;
            }
            String cn = n.substring(0, n.length() - 6).replace('/', '.');
            checked++;
            String problem = linkProblem(cn, loader);
            if (problem != null) {
                failures.put(cn, problem);
            }
        }
        return new Scan(checked, failures);
    }

    /** Returns null if the class links cleanly, otherwise a one-line problem description. */
    static String linkProblem(String className, HierarchyLoader loader) {
        try {
            Class<?> c = Class.forName(className, false, loader);
            c.getDeclaredMethods();   // forces linking + bytecode verification
            c.getDeclaredFields();
            return null;
        } catch (Throwable t) {
            String first = String.valueOf(t.getMessage()).split("\n")[0];
            return t.getClass().getSimpleName() + ": " + first;
        }
    }

    static List<Map.Entry<String, String>> sorted(Map<String, String> m) {
        var l = new ArrayList<>(m.entrySet());
        l.sort(Map.Entry.comparingByKey());
        return l;
    }

    static List<String> sortedKeys(List<String> keys) {
        var l = new ArrayList<>(keys);
        l.sort(null);
        return l;
    }

    /**
     * Parent-last loader: its own jars first, then the shared android.jar loader (or the app
     * classloader), so the classes being checked are the jar's own bytes.
     */
    static final class HierarchyLoader extends ClassLoader {
        private final List<JarFile> jars;

        HierarchyLoader(List<JarFile> jars, ClassLoader parent) {
            super(parent);
            this.jars = jars;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            String path = name.replace('.', '/') + ".class";
            for (JarFile jar : jars) {
                JarEntry je = jar.getJarEntry(path);
                if (je != null) {
                    try (InputStream s = jar.getInputStream(je)) {
                        byte[] bytes = s.readAllBytes();
                        return defineClass(name, bytes, 0, bytes.length);
                    } catch (Throwable t) {
                        throw new ClassNotFoundException(name, t);
                    }
                }
            }
            throw new ClassNotFoundException(name);
        }
    }
}
