package com.panl.installer.adb

import android.content.Context
import java.io.FileOutputStream
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

/** Only accept the package manager's sealed staging tree, never arbitrary broadcast paths. */
internal object AdbStage {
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
        val root = File(context.cacheDir, "adb-confirm").apply { mkdirs() }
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
            return Snapshot(dir, copied.map { it.first }, copied.associate { it.first.name to it.second })
        } catch (t: Throwable) {
            runCatching { dir.deleteRecursively() }
            throw t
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
}
