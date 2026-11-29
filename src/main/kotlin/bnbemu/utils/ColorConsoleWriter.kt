package bnbemu.utils

import org.tinylog.Level
import org.tinylog.core.LogEntry
import org.tinylog.core.LogEntryValue
import org.tinylog.writers.ConsoleWriter
import org.tinylog.writers.Writer
import java.lang.management.ManagementFactory

/**
 * Console writer with ANSI colored output per severity level.
 *
 * tinylog has no built-in color support (no color token, no console option), so this wraps one
 * [ConsoleWriter] per level, each configured with the same user format prefixed by that level's
 * ANSI color sequence. Only the console writer is replaced; file writers stay plain text.
 *
 * Configuration (in tinylog.properties, keys without the `writerN.` prefix):
 * - `color = auto | always | never` (default `auto`) - see [Ansi.shouldColorize]
 * - `format` / `stream` / `charset` are forwarded to the wrapped [ConsoleWriter] unchanged
 */
class ColorConsoleWriter(configuration: Map<String, String>) : Writer {

    private val lock = Any()
    private val writersByLevel: Map<Level, Writer>
    private val fallback: Writer?

    init {
        if (Ansi.shouldColorize(configuration["color"])) {
            val format = configuration["format"] ?: DEFAULT_FORMAT
            writersByLevel = LEVELS.associateWith { level ->
                buildWriter(configuration, Ansi.wrap(level, format), defaultStreamOf(level))
            }
            fallback = null
        } else {
            writersByLevel = emptyMap()
            // No stream override here: keep tinylog's own default (WARN/ERROR to stderr).
            fallback = buildWriter(configuration, null, null)
        }
    }

    override fun getRequiredLogEntryValues(): Collection<LogEntryValue> =
        (writersByLevel.values.firstOrNull() ?: fallback)?.requiredLogEntryValues ?: emptyList()

    override fun write(logEntry: LogEntry) {
        val writer = writersByLevel[logEntry.level] ?: fallback ?: return
        synchronized(lock) { writer.write(logEntry) }
    }

    override fun flush() {
        synchronized(lock) {
            writersByLevel.values.forEach { it.flush() }
            fallback?.flush()
        }
    }

    override fun close() {
        synchronized(lock) {
            writersByLevel.values.forEach { it.close() }
            fallback?.close()
        }
    }

    private fun buildWriter(base: Map<String, String>, format: String?, defaultStream: String?): Writer {
        val config = HashMap<String, String>()
        base["format"]?.let { config["format"] = it }
        base["stream"]?.let { config["stream"] = it }
        base["charset"]?.let { config["charset"] = it }
        if (format != null) {
            config["format"] = format
        }
        if (defaultStream != null && base["stream"] == null) {
            config["stream"] = defaultStream
        }
        return ConsoleWriter(config)
    }

    private fun defaultStreamOf(level: Level): String =
        if (level.ordinal >= Level.WARN.ordinal) "err" else "out"

    private companion object {
        const val DEFAULT_FORMAT = "{date: HH:mm:ss} [{level}] {message}"
        val LEVELS = listOf(Level.TRACE, Level.DEBUG, Level.INFO, Level.WARN, Level.ERROR)
    }
}

private object Ansi {

    private const val RESET = "\u001B[0m"
    private const val GRAY = "\u001B[90m"
    private const val YELLOW = "\u001B[33m"
    private const val RED = "\u001B[31m"

    fun colorOf(level: Level): String = when (level) {
        Level.TRACE, Level.DEBUG -> GRAY
        Level.WARN -> YELLOW
        Level.ERROR -> RED
        else -> ""
    }

    fun wrap(level: Level, format: String): String {
        val color = colorOf(level)
        return if (color.isEmpty()) format else "$color$format$RESET"
    }

    fun shouldColorize(mode: String?): Boolean = when (mode?.trim()?.lowercase()) {
        "always", "true", "yes", "on" -> true
        "never", "false", "no", "off" -> false
        else -> autoDetect()
    }

    /**
     * `auto` only enables colors when ANSI sequences are actually understood by the consumer:
     * respects the NO_COLOR convention, and requires either an IDE console that decodes ANSI
     * itself or a real terminal. On Windows the console host does not get
     * ENABLE_VIRTUAL_TERMINAL_PROCESSING enabled by the JVM, so a plain `System.console()` is
     * deliberately not trusted there - only known VT-capable terminals and IDE consoles are.
     */
    private fun autoDetect(): Boolean {
        val env = System.getenv()
        if (!env["NO_COLOR"].isNullOrEmpty()) return false
        // An IDE console is more specific than the TERM heuristic: IntelliJ often inherits
        // TERM=dumb from the shell that launched it, yet still renders ANSI itself.
        if (isAnsiAwareConsole(env)) return true
        if (env["TERM"].equals("dumb", ignoreCase = true)) return false
        if (isWindows()) return false
        return System.console() != null
    }

    private fun isAnsiAwareConsole(env: Map<String, String>): Boolean {
        if (!env["WT_SESSION"].isNullOrEmpty() ||
            !env["TERMINAL_EMULATOR"].isNullOrEmpty() ||
            !env["TERM_PROGRAM"].isNullOrEmpty()
        ) {
            return true
        }
        // IntelliJ IDEA starts applications with -javaagent:<idea.home>/lib/idea_rt.jar=<port>.
        // Its run console decodes ANSI sequences itself, even though stdout is a pipe and
        // System.console() returns null - which is exactly why Spring Boot's "detect" mode
        // falls back to plain text there while Maven's own output stays colored.
        val jvmArgs = runCatching { ManagementFactory.getRuntimeMXBean().inputArguments }
            .getOrDefault(emptyList())
        return jvmArgs.any { it.contains("idea_rt.jar") }
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")
}
