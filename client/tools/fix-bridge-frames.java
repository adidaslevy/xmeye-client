import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;

/**
 * Recomputes StackMapTable frames for every class in a jar.
 *
 * dex2jar emits class files at version 52 with NO StackMapTable attributes, which modern JVMs
 * (the strict type-checking verifier, no inference-verifier failover anymore) refuse to load:
 * any branchy method throws VerifyError. This makes the vendor bridge jar usable in JVM unit
 * tests, which is the whole point of the FunSdkApi seam.
 *
 * Frames are recomputed with ASM's COMPUTE_FRAMES. Hierarchy questions ("common super class")
 * are answered from the jar's own class metadata first and the JVM's classes second, so vendor
 * classes are never linked during the rewrite (linking is what fails on the original bytecode).
 *
 * Usage: java fix-bridge-frames.java <in.jar> <out.jar>
 * Exits non-zero if any class fails to rewrite.
 */
public class fixbridgeframes {

    /** Vendor class -> (superName, interfaces) parsed from the jar itself, no linking. */
    static final Map<String, String> SUPER = new HashMap<>();

    static final class MetaClassWriter extends ClassWriter {
        MetaClassWriter() {
            super(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            if (type1.equals(type2)) {
                return type1;
            }
            for (String t = type1; t != null; t = superOf(t)) {
                if (t.equals(type2)) {
                    return type1;
                }
            }
            for (String t = type2; t != null; t = superOf(t)) {
                if (t.equals(type1)) {
                    return type2;
                }
            }
            String common = commonSuper(type1, type2);
            return common != null ? common : "java/lang/Object";
        }

        /** Nearest shared ancestor of two chains, or null if unrelated (caller falls back to Object). */
        private String commonSuper(String a, String b) {
            Map<String, Integer> depth = new HashMap<>();
            int d = 0;
            for (String t = a; t != null && !depth.containsKey(t); t = superOf(t)) {
                depth.put(t, d++);
            }
            String best = null;
            int bestDepth = Integer.MAX_VALUE;
            for (String t = b; t != null; t = superOf(t)) {
                Integer da = depth.get(t);
                if (da != null && da < bestDepth) {
                    best = t;
                    bestDepth = da;
                }
            }
            return best;
        }

        private String superOf(String type) {
            String inJar = SUPER.get(type);
            if (inJar != null || SUPER.containsKey(type)) {
                return inJar;
            }
            try {
                // initialize=false: load JDK metadata without running static initializers.
                Class<?> c = Class.forName(type.replace('/', '.'), false, fixbridgeframes.class.getClassLoader());
                Class<?> s = c.getSuperclass();
                return s == null ? null : s.getName().replace('.', '/');
            } catch (Throwable t) {
                // Not a JDK class and not in the jar (android.*, optional deps): unknown.
                return null;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path in = Path.of(args[0]);
        Path out = Path.of(args[1]);

        try (JarFile jar = new JarFile(in.toFile())) {
            Enumeration<JarEntry> e = jar.entries();
            while (e.hasMoreElements()) {
                JarEntry je = e.nextElement();
                if (je.getName().endsWith(".class")) {
                    try (InputStream s = jar.getInputStream(je)) {
                        ClassReader r = new ClassReader(s);
                        SUPER.put(r.getClassName(), r.getSuperName());
                    }
                }
            }
        }

        int rewritten = 0;
        int failed = 0;
        try (JarOutputStream outJar = new JarOutputStream(Files.newOutputStream(out))) {
            try (JarFile jar = new JarFile(in.toFile())) {
                Enumeration<JarEntry> e = jar.entries();
                while (e.hasMoreElements()) {
                    JarEntry je = e.nextElement();
                    if (je.isDirectory()) {
                        continue;
                    }
                    byte[] bytes;
                    try (InputStream s = jar.getInputStream(je)) {
                        bytes = s.readAllBytes();
                    }
                    if (je.getName().endsWith(".class")) {
                        try {
                            ClassReader r = new ClassReader(bytes);
                            MetaClassWriter w = new MetaClassWriter();
                            r.accept(w, 0);
                            bytes = w.toByteArray();
                            rewritten++;
                        } catch (Throwable t) {
                            failed++;
                            System.err.println("fix-bridge-frames: cannot rewrite " + je.getName() + ": " + t);
                        }
                    }
                    outJar.putNextEntry(new JarEntry(je.getName()));
                    outJar.write(bytes);
                }
            }
        }
        System.out.println("fix-bridge-frames: rewrote " + rewritten + " classes (" + failed + " failed) -> " + out);
        if (failed > 0) {
            System.exit(1);
        }
    }
}
