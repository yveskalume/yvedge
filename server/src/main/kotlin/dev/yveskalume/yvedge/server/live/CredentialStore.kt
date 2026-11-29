package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.server.AppJson
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/**
 * Secret storage for broker and notification credentials. Values never leave the server: the API
 * only reports which keys are set, and nothing here is logged.
 */
interface CredentialStore {
    /** Human-readable description of where secrets are kept (shown in Settings). */
    val description: String
    /** True when secrets are protected by the operating system (keychain). */
    val secure: Boolean
    fun get(key: String): String?
    fun set(key: String, value: String?)
}

/** In-memory store for tests. */
class MemoryCredentialStore : CredentialStore {
    private val map = mutableMapOf<String, String>()
    override val description = "memory (tests)"
    override val secure = false
    override fun get(key: String) = synchronized(map) { map[key] }
    override fun set(key: String, value: String?) { synchronized(map) { if (value == null) map.remove(key) else map[key] = value } }
}

/**
 * Fallback: a JSON file in the data directory, readable only by the current user where the file
 * system supports POSIX permissions. Not encrypted; the UI says so.
 */
class FileCredentialStore(private val file: Path) : CredentialStore {
    private val ser = MapSerializer(String.serializer(), String.serializer())
    override val description = "file ${file.toAbsolutePath()} (owner-only permissions, not encrypted)"
    override val secure = false

    @Synchronized override fun get(key: String): String? = read()[key]

    @Synchronized override fun set(key: String, value: String?) {
        val m = read().toMutableMap()
        if (value == null) m.remove(key) else m[key] = value
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
        Files.writeString(tmp, AppJson.encodeToString(ser, m))
        runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    private fun read(): Map<String, String> =
        if (Files.exists(file)) runCatching { AppJson.decodeFromString(ser, Files.readString(file)) }.getOrDefault(emptyMap()) else emptyMap()
}

/**
 * OS keychain through its command-line tool: `security` on macOS (login keychain) and
 * `secret-tool` (libsecret) on Linux. Secrets are passed on stdin where the tool supports it.
 */
class CommandLineKeychain private constructor(private val kind: Kind) : CredentialStore {
    private enum class Kind { MAC, LIBSECRET }

    override val description = if (kind == Kind.MAC) "macOS keychain (service yvedge)" else "system keyring via libsecret (service yvedge)"
    override val secure = true

    override fun get(key: String): String? = when (kind) {
        Kind.MAC -> run(listOf("security", "find-generic-password", "-s", SERVICE, "-a", key, "-w"))
        Kind.LIBSECRET -> run(listOf("secret-tool", "lookup", "service", SERVICE, "key", key))
    }?.trimEnd('\n')?.ifEmpty { null }

    override fun set(key: String, value: String?) {
        when (kind) {
            Kind.MAC -> {
                run(listOf("security", "delete-generic-password", "-s", SERVICE, "-a", key))
                // `security` has no stdin mode for -w; the value is visible to local process listings briefly.
                if (value != null) run(listOf("security", "add-generic-password", "-s", SERVICE, "-a", key, "-w", value, "-U"))
                    ?: throw IllegalStateException("Could not write to the macOS keychain")
            }
            Kind.LIBSECRET -> {
                if (value == null) run(listOf("secret-tool", "clear", "service", SERVICE, "key", key))
                else run(listOf("secret-tool", "store", "--label=YvEdge $key", "service", SERVICE, "key", key), stdin = value)
                    ?: throw IllegalStateException("Could not write to the system keyring")
            }
        }
    }

    private fun run(cmd: List<String>, stdin: String? = null): String? = runCatching {
        val p = ProcessBuilder(cmd).redirectErrorStream(false).start()
        if (stdin != null) p.outputStream.use { it.write(stdin.toByteArray()) } else p.outputStream.close()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); return null }
        if (p.exitValue() == 0) out else null
    }.getOrNull()

    companion object {
        private const val SERVICE = "yvedge"

        /** The best available keychain, or null when none can be used. */
        fun detect(): CommandLineKeychain? {
            val os = System.getProperty("os.name").lowercase()
            val candidate = when {
                os.contains("mac") -> CommandLineKeychain(Kind.MAC)
                os.contains("linux") && hasCommand("secret-tool") -> CommandLineKeychain(Kind.LIBSECRET)
                else -> null
            } ?: return null
            // Probe with a harmless round trip; headless Linux often has secret-tool but no keyring.
            return runCatching {
                candidate.set("probe", "ok")
                val ok = candidate.get("probe") == "ok"
                candidate.set("probe", null)
                if (ok) candidate else null
            }.getOrNull()
        }

        private fun hasCommand(name: String) = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparator).any { Files.isExecutable(Path.of(it, name)) }
    }
}
