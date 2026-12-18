package com.panl.installer.adb

import android.content.Context
import android.content.Intent
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

/** ADB-specific provenance attached to PUI's normal install Intent/service flow. */
data class AdbRequest(
    val id: Int,
    val stageDir: String,
    val packageName: String
) {
    fun putTo(intent: Intent): Intent = intent
        .putExtra(EXTRA_ADB_REQUEST_ID, id)
        .putExtra(EXTRA_ADB_STAGE_DIR, stageDir)
        .putExtra(EXTRA_ADB_PACKAGE, packageName)

    companion object {
        const val EXTRA_ADB_REQUEST_ID = "com.panl.installer.extra.ADB_REQUEST_ID"
        const val EXTRA_ADB_STAGE_DIR = "com.panl.installer.extra.ADB_STAGE_DIR"
        const val EXTRA_ADB_PACKAGE = "com.panl.installer.extra.ADB_PACKAGE"
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

        fun fromIntent(context: Context, intent: Intent?): AdbRequest? {
            if (intent == null) return null
            val id = intent.getIntExtra(EXTRA_ADB_REQUEST_ID, -1)
            val dir = intent.getStringExtra(EXTRA_ADB_STAGE_DIR) ?: return null
            val pkg = intent.getStringExtra(EXTRA_ADB_PACKAGE) ?: return null
            if (id <= 0 || !PACKAGE.matches(pkg)) return null
            val root = File(context.cacheDir, AdbStage.ROOT).canonicalFile
            val actual = runCatching { File(dir).canonicalFile }.getOrNull() ?: return null
            if (actual.parentFile != root || !actual.name.startsWith("$id-")) return null
            return AdbRequest(id, actual.absolutePath, pkg)
        }
    }
}

/** Only accept the package manager's sealed staging tree, never arbitrary broadcast paths. */
internal object AdbStage {
    const val ROOT = "adb-confirm"
    private const val MANIFEST = ".pui-adb-sha256"
    private val base = Regex("""/data/app/vmdl([1-9][0-9]{0,9})\.tmp/base\.apk""")
    private val split = Regex("""split_[A-Za-z0-9_.-]+\.apk""")

    fun sessionId(path: String?, flags: Int): Int? {
        if (flags and 0x20 == 0 || path == null) return null // INSTALL_FROM_ADB
        return base.matchEntire(path)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun path(id: Int) = "/data/app/vmdl${id}.tmp/base.apk"

    data class Snapshot(
        val dir: File,
        val files: List<File>,
        val digests: Map<String, ByteArray>
    ) {
        val base: File get() = files.first()
    }

    fun files(baseFile: File): List<File> {
        val dir = requireNotNull(baseFile.parentFile)
        require(baseFile.name == "base.apk" && dir.canonicalFile == dir.absoluteFile)
        val others = dir.listFiles().orEmpty().filter { it.name.endsWith(".apk") && it != baseFile }
        require(others.all { split.matches(it.name) })
        return (listOf(baseFile) + others.sortedBy { it.name }).onEach {
            require(it.canonicalFile == it.absoluteFile && it.isFile && it.length() > 0 && it.canRead())
        }
    }

    // Verify the exact bytes written to the session, not just a filename or a version.
    fun digest(file: File, output: OutputStream? = null): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                hash.update(buffer, 0, n)
                output?.write(buffer, 0, n)
            }
        }
        return hash.digest()
    }

    /**
     * Freeze the vendor staging files into PUI's private cache before inspecting them.
     * The user then approves the exact bytes that can later be written to our session,
     * even if the ADB client or the vendor's temporary tree changes meanwhile.
     */
    fun snapshot(context: Context, id: Int): Snapshot {
        val source = files(File(path(id)))
        val root = File(context.cacheDir, ROOT).apply { mkdirs() }
        val now = System.currentTimeMillis()
        root.listFiles()?.filter { now - it.lastModified() > 6 * 3600_000L }
            ?.forEach { runCatching { it.deleteRecursively() } }
        val dir = File(root, "$id-${UUID.randomUUID()}").apply {
            require(mkdirs()) { "无法创建 ADB 暂存目录" }
        }
        try {
            val copied = source.map { input ->
                val output = File(dir, input.name)
                val before = input.length()
                val digest = input.inputStream().buffered().use { sourceStream ->
                    FileOutputStream(output).use { destination ->
                        digestStream(sourceStream, destination)
                    }
                }
                require(input.length() == before && output.length() == before) { "APK 在读取时发生变化" }
                output to digest
            }
            File(dir, MANIFEST).writeText(
                copied.joinToString("\n") {
                    "${it.second.toHex()} ${it.first.name}"
                }
            )
            return Snapshot(dir, copied.map { it.first }, copied.associate { it.first.name to it.second })
        } catch (t: Throwable) {
            runCatching { dir.deleteRecursively() }
            throw t
        }
    }

    /** Re-open a bridge snapshot and verify every byte again before the normal PUI installer uses it. */
    fun restore(context: Context, request: AdbRequest): Snapshot {
        val root = File(context.cacheDir, ROOT).canonicalFile
        val dir = File(request.stageDir).canonicalFile
        require(dir.parentFile == root && dir.name.startsWith("${request.id}-")) { "非法的 ADB 暂存目录" }
        val files = files(File(dir, "base.apk"))
        val manifest = File(dir, MANIFEST).takeIf { it.isFile }?.readLines().orEmpty()
        val expected = manifest.associate { line ->
            val parts = line.trim().split(' ', limit = 2)
            require(parts.size == 2 && parts[0].length == 64) { "ADB 暂存清单损坏" }
            parts[1] to parts[0]
        }
        require(expected.keys == files.map { it.name }.toSet()) { "ADB 暂存文件列表不一致" }
        val actual = files.associate { file ->
            val digest = digest(file).toHex()
            require(expected[file.name] == digest) { "APK 在确认前发生变化，已取消安装" }
            file.name to digest
        }
        return Snapshot(
            dir = dir,
            files = files,
            digests = files.associate { it.name to hexToBytes(actual.getValue(it.name)) }
        )
    }

    fun cleanup(context: Context, request: AdbRequest) {
        val root = File(context.cacheDir, ROOT).canonicalFile
        val dir = runCatching { File(request.stageDir).canonicalFile }.getOrNull() ?: return
        if (dir.parentFile == root && dir.name.startsWith("${request.id}-")) {
            runCatching { dir.deleteRecursively() }
        }
    }

    private fun digestStream(input: java.io.InputStream, output: OutputStream?): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n == -1) break
            hash.update(buffer, 0, n)
            output?.write(buffer, 0, n)
        }
        return hash.digest()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
}
