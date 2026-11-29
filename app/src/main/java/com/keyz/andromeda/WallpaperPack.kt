package com.keyz.andromeda

import java.io.File
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest

internal fun packFileName(name: String) = name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*\\.webp", RegexOption.IGNORE_CASE))

internal fun packPhotoName(file: String) = file.substringBeforeLast('.').replace(Regex("^\\d+[_-]"), "")
    .replace('_', ' ').replace('-', ' ')

internal fun wallpaperAfterAuroraRemoval(saved: String?, packDir: File): String = when (saved) {
    null -> Bing.CHOICE
    "res:Arctic Aurora" -> {
        val file = "05_Arctic_Aurora.webp"
        if (File(packDir, file).isFile) "pack:$file" else Bing.CHOICE
    }
    else -> saved
}

internal data class PackPhoto(val file: String, val size: Long, val sha: String) {
    init {
        require(packFileName(file) && size in 12..50_000_000 && sha.matches(Regex("[a-f0-9]{40}")))
    }

    // GitHub identifies a file by the SHA-1 of its Git blob, including this header.
    private fun digest() = MessageDigest.getInstance("SHA-1").apply { update("blob $size\u0000".toByteArray(Charsets.UTF_8)) }

    fun current(dir: File) = File(dir, file).let { it.isFile && matches(it) }

    /** Replace only this file after verification. A failed download keeps the installed image. */
    fun download(dir: File, open: () -> InputStream): Boolean {
        if (current(dir)) return false
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create $dir")
        val part = File(dir, ".$file.part")
        try {
            open().use { input -> part.outputStream().use { out ->
                val buffer = ByteArray(8192)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > size) throw IOException("Oversized wallpaper: $file")
                    out.write(buffer, 0, count)
                }
            } }
            val bytes = ByteArray(12)
            DataInputStream(part.inputStream()).use { it.readFully(bytes) }
            val header = bytes.toString(Charsets.US_ASCII)
            if (!header.startsWith("RIFF") || !header.endsWith("WEBP") || !matches(part)) throw IOException("Invalid wallpaper: $file")
            Files.move(part.toPath(), File(dir, file).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            return true
        } finally {
            part.delete()
        }
    }

    private fun matches(file: File): Boolean {
        if (file.length() != size) return false
        val hash = digest()
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) } == sha
    }
}

/** The Andromeda Collection: wallpapers that ship inside the app, in assets/andromeda-pack/. */
internal const val BUNDLED_PACK = "andromeda-pack"

/**
 * Copies the bundled Andromeda Collection into the wallpaper pack folder, so it shows next to the downloaded pack.
 * Missing files are copied, and so are files whose size no longer matches the bundled one (an updated picture),
 * through a temporary file, so a copy cut short never leaves half a picture.
 * Returns true when something new was copied. IO thread only.
 */
internal fun installBundledPack(context: android.content.Context, dir: java.io.File): Boolean {
    val names = context.assets.list(BUNDLED_PACK).orEmpty().filter { packFileName(it) }
    var copied = false
    dir.mkdirs()
    for (name in names) {
        val target = java.io.File(dir, name)
        if (target.isFile) bundledSize(context, name).let { if (it < 0 || it == target.length()) continue }
        val part = java.io.File(dir, "$name.part")
        try {
            context.assets.open("$BUNDLED_PACK/$name").use { input -> part.outputStream().use { input.copyTo(it) } }
            if (part.renameTo(target)) copied = true
        } catch (e: java.io.IOException) {
            android.util.Log.w("Andromeda", "bundled wallpaper $name", e)
        } finally {
            part.delete()
        }
    }
    return copied
}

/** Size of a bundled wallpaper, or -1 when the asset is stored compressed and its size is unknown (then it is never replaced). */
private fun bundledSize(context: android.content.Context, name: String): Long = try {
    context.assets.openFd("$BUNDLED_PACK/$name").use { it.length }
} catch (e: java.io.IOException) {
    -1L
}
