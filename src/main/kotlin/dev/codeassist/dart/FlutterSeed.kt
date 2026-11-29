package dev.codeassist.dart

import dev.ide.platform.log.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The plugin-wide seed ([FlutterSession.seed]) built ahead of time, so the first preview or Run of a Flutter app
 * starts its compiler warm: well under a second and ~360 MB, instead of a cold compile that measured up to 16 s and
 * ~590 MB on a phone.
 *
 * Without this the seed is written by the first compile that had none, which is exactly the slow one. Here it is
 * compiled in the background from a package that is ready to compile (its packages resolved, so no network is
 * needed), soon after the package is opened or resolved. Any Flutter app's kernel will do: a seed is mostly the
 * framework, and the compiler checks each library it reuses against its source.
 *
 * It must never be the reason the IDE runs short:
 *  - it waits [DELAY_MS] first, so it does not race the analysis server's own first pass over the framework;
 *  - it runs at a lower CPU priority ([FrontendServer] `nice`);
 *  - a real compile starting ([yield]) stops it, so two compilers never hold memory at once;
 *  - it is skipped on phones with less than 3 GB ([Proc.lowRam]) and runs at most once per process;
 *  - across the IDE's processes (a Run compiles in the build process), it holds a file lock while it builds, so only
 *    one process ever builds a seed, and it gives way to a Run of the package ([FlutterSession.runActive]), which it
 *    checks before it starts and every couple of seconds while it compiles.
 */
internal object FlutterSeed {
    private const val DELAY_MS = 20_000L
    private const val NICE = 10

    /** Where the seed's progress is logged; the plugin's logger once [DartPlugin.register] set it. */
    @Volatile var log: Logger? = null

    private val attempted = AtomicBoolean(false)
    private val running = AtomicReference<FrontendServer?>()
    @Volatile private var yielded = false

    /** Build the seed from [pkg] in the background, if there is none yet and [pkg] can compile without pub. */
    fun buildInBackground(pkg: Path, sdk: DartSdk, flutter: FlutterSdk) {
        if (Files.isRegularFile(FlutterSession.seed(sdk)) || Proc.lowRam) return
        if (!FlutterSdk.isFlutterPackage(pkg) || DartPackages.needsPubGet(pkg)) return
        if (!Files.isRegularFile(pkg.resolve("lib/main.dart"))) return
        if (!attempted.compareAndSet(false, true)) return
        yielded = false
        Thread({ build(pkg, sdk, flutter) }, "flutter-seed").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /** A real compile is starting: stop the background one, which would only compete with it. */
    fun yield() {
        yielded = true
        running.getAndSet(null)?.let { runCatching { it.close() } }
    }

    private fun build(pkg: Path, sdk: DartSdk, flutter: FlutterSdk) {
        runCatching { Thread.sleep(DELAY_MS) }
        val target = FlutterSession.seed(sdk)
        if (yielded || Files.isRegularFile(target) || FlutterSession.runActive(pkg)) return
        if (sdk.prepare() is DartSdk.Status.Unavailable || flutter.prepare() is FlutterSdk.Status.Unavailable) return
        // One process at a time: another holding the lock is building it already.
        val lockFile = sdk.home.resolve("flutter").resolve("seed.lock")
        runCatching { Files.createDirectories(lockFile.parent) }
        val raf = runCatching { java.io.RandomAccessFile(lockFile.toFile(), "rw") }.getOrNull() ?: return
        raf.use {
            val lock = runCatching { raf.channel.tryLock() }.getOrNull() ?: return
            lock.use { buildLocked(pkg, sdk, flutter, target) }
        }
    }

    private fun buildLocked(pkg: Path, sdk: DartSdk, flutter: FlutterSdk, target: Path) {
        if (Files.isRegularFile(target)) return
        val name = runCatching { DartPackages.nameOf(String(Files.readAllBytes(pkg.resolve(DartPackages.PUBSPEC)))) }
            .getOrNull() ?: return
        val work = sdk.home.resolve("flutter").resolve("seed-build")
        val compiler = FrontendServer(sdk, flutter, pkg, work.resolve("seed.dill"), nice = NICE)
        running.set(compiler)
        val started = System.nanoTime()
        // A Run in the build process cannot call [yield]; its heartbeat file says it started instead.
        Thread({
            while (running.get() === compiler) {
                runCatching { Thread.sleep(2_000) }
                if (running.get() === compiler && FlutterSession.runActive(pkg)) yield()
            }
        }, "flutter-seed-watch").apply { isDaemon = true; start() }
        try {
            if (yielded) return
            compiler.start()
            val result = compiler.compile("package:$name/main.dart")
            val dill = result.dill
            if (!result.ok || dill == null || yielded || Files.isRegularFile(target)) return
            Files.createDirectories(target.parent)
            val partial = target.resolveSibling(target.fileName.toString() + ".partial")
            Files.copy(dill, partial, StandardCopyOption.REPLACE_EXISTING)
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            val ms = (System.nanoTime() - started) / 1_000_000
            log?.info("Flutter seed built in the background in $ms ms")
            Stats.record("flutter_seed_ms", ms)
            compiler.peakRssMb()?.let { Stats.record("flutter_compiler_rss_mb", it, "use" to "seed") }
        } catch (e: Exception) {
            if (!yielded) log?.info("the background Flutter seed was not built: ${e.message}")
        } finally {
            running.compareAndSet(compiler, null)
            runCatching { compiler.close() }
            runCatching { work.toFile().deleteRecursively() }
        }
    }
}
