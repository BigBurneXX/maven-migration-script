/*
 * migrate_v2.java - launcher for the Phase 2 migration tool (sources in v2/src/main/java).
 *
 *     java migrate_v2.java [options] <project-dir>        (JDK 17 or newer; nothing else needed)
 *
 * Java 17 can only run single-file programs from source (JEP 330); multi-file source launch needs JDK 22 (JEP 458).
 * This launcher therefore compiles the tool's sources in memory with the JDK's own compiler (javax.tools), loads
 * the classes from memory and calls maven4migrate.Main. Nothing is written to disk, not even a class cache.
 */

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

public class migrate_v2 {

    public static void main(String[] args) throws Exception {
        Path sourceRoot = locateSources();
        Map<String, byte[]> classes = compile(sourceRoot);
        ClassLoader loader = new MemoryClassLoader(classes, migrate_v2.class.getClassLoader());
        Method main = loader.loadClass("maven4migrate.Main").getMethod("main", String[].class);
        try {
            main.invoke(null, (Object) args);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }

    /** v2/src/main/java next to this launcher file. */
    private static Path locateSources() {
        Path root = launcherDirectory().resolve("v2/src/main/java");
        if (!Files.isDirectory(root)) {
            System.err.println("error: cannot find the tool sources in " + root);
            System.exit(2);
        }
        return root;
    }

    /**
     * The directory of this launcher: the source launcher gives the class the source file as code source (JDK 11+);
     * newer JDKs also set jdk.launcher.sourcefile; the working directory is the last resort.
     */
    private static Path launcherDirectory() {
        try {
            java.security.CodeSource source = migrate_v2.class.getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null && "file".equals(source.getLocation().getProtocol())) {
                return Path.of(source.getLocation().toURI()).toAbsolutePath().getParent();
            }
        } catch (java.net.URISyntaxException | IllegalArgumentException e) {
            // fall through to the other strategies
        }
        String launcher = System.getProperty("jdk.launcher.sourcefile");
        return launcher != null ? Path.of(launcher).toAbsolutePath().getParent() : Path.of("").toAbsolutePath();
    }

    private static Map<String, byte[]> compile(Path sourceRoot) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            System.err.println("error: a JDK (not only a JRE) is required to run this script");
            System.exit(2);
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(sourceRoot)) {
            files = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
        StandardJavaFileManager standard = compiler.getStandardFileManager(null, null, null);
        MemoryFileManager manager = new MemoryFileManager(standard);
        StringWriter diagnostics = new StringWriter();
        Iterable<? extends JavaFileObject> units = standard.getJavaFileObjectsFromPaths(files);
        boolean ok = compiler.getTask(diagnostics, manager, null, List.of("--release", "17", "-proc:none",
                "-encoding", "UTF-8"), null, units).call();
        if (!ok) {
            System.err.println("error: compiling the tool failed:\n" + diagnostics);
            System.exit(2);
        }
        return manager.classes;
    }

    /** Keeps compiled classes in memory. */
    private static final class MemoryFileManager extends ForwardingJavaFileManager<JavaFileManager> {
        final Map<String, byte[]> classes = new HashMap<>();

        MemoryFileManager(JavaFileManager delegate) {
            super(delegate);
        }

        @Override
        public JavaFileObject getJavaFileForOutput(Location location, String className, JavaFileObject.Kind kind,
                FileObject sibling) {
            return new SimpleJavaFileObject(URI.create("mem:///" + className.replace('.', '/') + kind.extension),
                    kind) {
                @Override
                public OutputStream openOutputStream() {
                    return new ByteArrayOutputStream() {
                        @Override
                        public void close() {
                            classes.put(className, toByteArray());
                        }
                    };
                }
            };
        }
    }

    /** Loads classes from the in-memory compilation result. */
    private static final class MemoryClassLoader extends ClassLoader {
        private final Map<String, byte[]> classes;

        MemoryClassLoader(Map<String, byte[]> classes, ClassLoader parent) {
            super(parent);
            this.classes = classes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = classes.get(name);
            if (bytes == null) {
                throw new ClassNotFoundException(name);
            }
            return defineClass(name, bytes, 0, bytes.length);
        }
    }
}
