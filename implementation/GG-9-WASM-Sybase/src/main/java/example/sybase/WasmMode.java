package example.sybase;

import com.dylibso.chicory.runtime.CompiledModule;
import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.runtime.Machine;
import com.dylibso.chicory.wasm.WasmModule;
import java.io.InputStream;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Chooses how a WASM module is executed.
 *
 * <ul>
 *   <li><b>aot</b> (default). In order of preference:
 *     <ol>
 *       <li><i>build-time</i>: {@code build-tools/AotGenerate.java} (run by {@code mvn package}) compiled every module under
 *           {@code generated/} to JVM classes, listed in {@code example/sybase/aot/index.properties}. Nothing is compiled
 *           at run time and neither the compiler nor ASM is needed on the nodes.</li>
 *       <li><i>run-time</i>: Chicory's compiler compiles the module on its first call and the factory is cached. Used for
 *           modules that were not compiled at build time (e.g. when run from the Gradle build) and only if the compiler is
 *           on the classpath.</li>
 *       <li>otherwise the interpreter.</li>
 *     </ol></li>
 *   <li><b>interpreter</b>: Chicory's interpreter. Selected with {@code SYBASE_WASM_MODE=interpreter} (or
 *       {@code -Dsybase.wasm.mode=interpreter}), and used automatically for any call that needs the interpreter's execution
 *       listener: per-call tracing of local-variable writes, and cancellation during CPU-only WASM code (compiled code is
 *       still cancelled at the next host call, i.e. the next SQL statement).</li>
 * </ul>
 *
 * The caches only survive between calls when this class is on the node's classpath (each node's lib/ or ext-lib): classes of a
 * deployment unit are reloaded for every job. A compiled machine only accepts the module it was built from, so the module
 * and the machine factory are cached together.
 */
public final class WasmMode {
    private static final boolean AOT = !"interpreter".equalsIgnoreCase(
            System.getProperty("sybase.wasm.mode", System.getenv().getOrDefault("SYBASE_WASM_MODE", "aot")));
    private static final String INDEX = "/example/sybase/aot/index.properties";

    /** The module an instance must be built from, and the machine factory for it. */
    public record Compiled(WasmModule module, Function<Instance, Machine> factory, String kind) {
    }

    private static final Map<String, WasmModule> MODULES = new ConcurrentHashMap<>();
    private static final Map<String, java.util.Optional<Compiled>> COMPILED = new ConcurrentHashMap<>();
    private static final Properties BUILD_TIME = loadIndex();
    private static volatile boolean runtimeCompilerAvailable = true;

    private WasmMode() {
    }

    private static Properties loadIndex() {
        Properties index = new Properties();
        try (InputStream in = WasmMode.class.getResourceAsStream(INDEX)) {
            if (in != null) {
                index.load(in);
            }
        } catch (Exception ignored) {
            // no build-time classes: fall back to run-time compilation
        }
        return index;
    }

    /**
     * The parsed module for a resource, parsed once per JVM. Used for the interpreter and for tracing, which need the
     * module with its code.
     */
    public static WasmModule module(String resource, Supplier<WasmModule> parse) {
        return MODULES.computeIfAbsent(resource, key -> parse.get());
    }

    /** True when calls run compiled unless they ask for the interpreter. */
    public static boolean aot() {
        return AOT;
    }

    /** The compiled module for a resource, or null when this call must use the interpreter. */
    public static Compiled compiled(String resource, WasmModule module, boolean needsInterpreter) {
        if (!AOT || needsInterpreter) {
            return null;
        }
        return COMPILED.computeIfAbsent(resource, key -> java.util.Optional.ofNullable(build(key, module))).orElse(null);
    }

    private static Compiled build(String resource, WasmModule module) {
        String className = BUILD_TIME.getProperty(resource);
        if (className != null) {
            try {
                CompiledModule compiled = (CompiledModule) Class.forName(className, true, WasmMode.class.getClassLoader())
                        .getDeclaredConstructor().newInstance();
                return new Compiled(compiled.wasmModule(), compiled.machineFactory(), "build-time");
            } catch (Exception | LinkageError error) {
                // fall through to run-time compilation
            }
        }
        if (runtimeCompilerAvailable) {
            try {
                return new Compiled(module, RuntimeCompiler.factory(module), "run-time");
            } catch (LinkageError missingCompiler) {
                runtimeCompilerAvailable = false;
            }
        }
        return null;
    }

    public static String describe() {
        return AOT ? "aot (build-time classes: " + BUILD_TIME.size() + "; run-time compile for the rest; interpreter for traced calls)"
                : "interpreter";
    }

    /** Isolated so that a missing compiler jar fails only here (NoClassDefFoundError) and not when WasmMode loads. */
    private static final class RuntimeCompiler {
        static Function<Instance, Machine> factory(WasmModule module) {
            return com.dylibso.chicory.compiler.MachineFactoryCompiler.builder(module)
                    .withInterpreterFallback(com.dylibso.chicory.compiler.InterpreterFallback.SILENT).compile();
        }
    }
}
