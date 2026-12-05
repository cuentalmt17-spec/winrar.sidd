package com.siddhartha.winrar

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipInputStream

enum class FileCategory {
    FOLDER, ARCHIVE, SPLIT_FIRST, VIDEO_OR_FILE
}

data class FileItem(
    val file: File,
    val name: String,
    val category: FileCategory,
    val meta: String,
    var isSelected: Boolean = false
)

object FileEngine {

    private val videoExtensions = setOf("mkv", "mp4", "avi", "mov", "flv", "webm", "mpeg", "3gp")

    fun listDirectory(dir: File): List<FileItem> {
        val rawFiles = dir.listFiles()?.filter { !it.name.startsWith(".") } ?: return emptyList()
        val items = mutableListOf<FileItem>()
        val seenMergeBases = mutableSetOf<String>()

        val sorted = rawFiles.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))

        for (f in sorted) {
            if (f.isDirectory) {
                val count = f.listFiles()?.size ?: 0
                items.add(
                    FileItem(
                        file = f,
                        name = f.name,
                        category = FileCategory.FOLDER,
                        meta = "$count elementos"
                    )
                )
                continue
            }

            val lower = f.name.lowercase(Locale.ROOT)
            val sizeText = formatBytes(f.length())

            // Detección de primeras partes para unir (.001, .aa, .part.00, .part.01)
            if (Regex("""\.(001|aa|part\.00|part\.01)$""").containsMatchIn(lower)) {
                val base = f.name.replace(Regex("""\.(001|aa|part\.00|part\.01)$""", RegexOption.IGNORE_CASE), "")
                if (seenMergeBases.add(base)) {
                    items.add(
                        FileItem(
                            file = f,
                            name = f.name,
                            category = FileCategory.SPLIT_FIRST,
                            meta = "Parte inicial • $sizeText"
                        )
                    )
                }
                continue
            }

            // Ocultar partes secundarias (.002, .part.01 si existe .00, .ab, etc.) para no saturar la vista
            if (Regex("""\.(\d{3}|[a-z]{2}|part\.\d{2})$""").containsMatchIn(lower) &&
                !lower.endsWith(".mp4") && !lower.endsWith(".mkv") && !lower.endsWith(".avi") &&
                !lower.endsWith(".3gp") && !lower.endsWith(".rar") && !lower.endsWith(".zip") && !lower.endsWith(".7z")
            ) {
                continue
            }

            val isArchive = lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".7z") ||
                    lower.contains(".part1.rar") || lower.contains(".part01.rar")

            val category = if (isArchive) FileCategory.ARCHIVE else FileCategory.VIDEO_OR_FILE
            val tag = when {
                isArchive -> "Comprimido"
                videoExtensions.contains(f.extension.lowercase(Locale.ROOT)) -> "Video"
                else -> "Archivo"
            }

            items.add(
                FileItem(
                    file = f,
                    name = f.name,
                    category = category,
                    meta = "$tag • $sizeText"
                )
            )
        }
        return items
    }

    fun parseSplitBytes(rawInput: String): Long {
        val clean = rawInput.trim()
        val matchCmd = Regex("""-b\s+(\d+)\s*([MGmg])""").find(clean)
        val target = if (matchCmd != null) {
            "${matchCmd.groupValues[1]}${matchCmd.groupValues[2].uppercase(Locale.ROOT)}"
        } else {
            clean.uppercase(Locale.ROOT)
        }

        val matchSize = Regex("""^(\d+)([MG])$""").find(target)
        return if (matchSize != null) {
            val amount = matchSize.groupValues[1].toLongOrNull() ?: 1024L
            val unit = matchSize.groupValues[2]
            if (unit == "G") amount * 1024L * 1024L * 1024L else amount * 1024L * 1024L
        } else {
            1024L * 1024L * 1024L // 1G por defecto
        }
    }

    fun formatSizeTag(rawInput: String): String {
        val matchCmd = Regex("""-b\s+(\d+)\s*([MGmg])""").find(rawInput.trim())
        if (matchCmd != null) {
            return "${matchCmd.groupValues[1]}${matchCmd.groupValues[2].uppercase(Locale.ROOT)}"
        }
        val clean = rawInput.trim().uppercase(Locale.ROOT)
        return if (Regex("""^\d+[MG]$""").matches(clean)) clean else "1G"
    }

    fun splitFile(
        sourceFile: File,
        baseDir: File,
        chunkSizeBytes: Long,
        sizeTag: String,
        rawCommand: String,
        isCancelled: () -> Boolean,
        onProgress: (Int) -> Unit
    ): Boolean {
        val rootPartsDir = File(baseDir, "winrar - partes")
        if (!rootPartsDir.exists()) rootPartsDir.mkdirs()

        val infoFile = File(rootPartsDir, "info_comando.txt")
        val cmdLine = if (rawCommand.contains("split")) {
            "$rawCommand\n"
        } else {
            "for f in *.mkv; do split -b $sizeTag \"\$f\" \"\${f%.mkv}.part.\"; done\n"
        }
        infoFile.writeText(cmdLine, Charsets.UTF_8)

        val videoFolder = File(rootPartsDir, "Partes de ${sourceFile.name}")
        if (!videoFolder.exists()) videoFolder.mkdirs()

        val totalSize = sourceFile.length().coerceAtLeast(1L)
        var totalRead = 0L
        var partIndex = 0
        val buffer = ByteArray(1024 * 1024) // 1 MB buffer

        BufferedInputStream(FileInputStream(sourceFile)).use { input ->
            var currentOut: BufferedOutputStream? = null
            var bytesInCurrentPart = 0L

            try {
                while (true) {
                    if (isCancelled()) return false
                    val read = input.read(buffer)
                    if (read == -1) break

                    var offset = 0
                    while (offset < read) {
                        if (currentOut == null || bytesInCurrentPart >= chunkSizeBytes) {
                            currentOut?.flush()
                            currentOut?.close()
                            val suffix = String.format(Locale.ROOT, "%02d", partIndex++)
                            val partFile = File(videoFolder, "${sourceFile.name}.part.$suffix")
                            currentOut = BufferedOutputStream(FileOutputStream(partFile))
                            bytesInCurrentPart = 0L
                        }

                        val remainingInPart = (chunkSizeBytes - bytesInCurrentPart).toInt()
                        val toWrite = minOf(read - offset, remainingInPart)
                        currentOut?.write(buffer, offset, toWrite)
                        offset += toWrite
                        bytesInCurrentPart += toWrite
                        totalRead += toWrite
                        onProgress(((totalRead * 100) / totalSize).toInt().coerceIn(0, 100))
                    }
                }
            } finally {
                currentOut?.flush()
                currentOut?.close()
            }
        }
        return true
    }

    fun mergeParts(
        firstPartFile: File,
        deletePartsAfter: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (Int) -> Unit
    ): Boolean {
        val parent = firstPartFile.parentFile ?: return false
        val name = firstPartFile.name

        val outputName: String
        val parts: List<File>

        when {
            Regex("""\.part\.0[0-1]$""", RegexOption.IGNORE_CASE).containsMatchIn(name) -> {
                outputName = name.replace(Regex("""\.part\.0[0-1]$""", RegexOption.IGNORE_CASE), "")
                parts = parent.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("$outputName.part.") }
                    ?.sortedBy { it.name } ?: emptyList()
            }
            Regex("""\.001$""", RegexOption.IGNORE_CASE).containsMatchIn(name) -> {
                outputName = name.replace(Regex("""\.001$""", RegexOption.IGNORE_CASE), "")
                parts = parent.listFiles()
                    ?.filter { it.isFile && Regex("""^${Regex.escape(outputName)}\.\d{3}$""").matches(it.name) }
                    ?.sortedBy { it.name } ?: emptyList()
            }
            Regex("""\.aa$""", RegexOption.IGNORE_CASE).containsMatchIn(name) -> {
                outputName = name.replace(Regex("""\.aa$""", RegexOption.IGNORE_CASE), "")
                parts = parent.listFiles()
                    ?.filter { it.isFile && Regex("""^${Regex.escape(outputName)}\.[a-z]{2}$""", RegexOption.IGNORE_CASE).matches(it.name) }
                    ?.sortedBy { it.name } ?: emptyList()
            }
            else -> return false
        }

        if (parts.isEmpty()) return false

        val totalBytes = parts.sumOf { it.length() }.coerceAtLeast(1L)
        var writtenBytes = 0L
        val outFile = File(parent, outputName)
        val buffer = ByteArray(1024 * 1024)

        BufferedOutputStream(FileOutputStream(outFile)).use { output ->
            for (part in parts) {
                if (isCancelled()) {
                    outFile.delete()
                    return false
                }
                BufferedInputStream(FileInputStream(part)).use { input ->
                    while (true) {
                        if (isCancelled()) {
                            outFile.delete()
                            return false
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        writtenBytes += read
                        onProgress(((writtenBytes * 100) / totalBytes).toInt().coerceIn(0, 100))
                    }
                }
            }
        }

        if (outFile.exists() && outFile.length() > 0L) {
            if (deletePartsAfter) {
                parts.forEach { it.delete() }
            }
            return true
        }
        return false
    }

    fun extractZip(
        zipFile: File,
        destBaseDir: File,
        singleFolderMode: Boolean,
        deleteSourceAfter: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (Int) -> Unit
    ): Boolean {
        if (!zipFile.name.lowercase(Locale.ROOT).endsWith(".zip")) {
            return false
        }

        val targetFolder = if (singleFolderMode) {
            destBaseDir
        } else {
            val baseName = zipFile.nameWithoutExtension
            var candidate = File(destBaseDir, baseName)
            var counter = 2
            while (candidate.exists()) {
                candidate = File(destBaseDir, "$baseName[$counter]")
                counter++
            }
            candidate
        }

        if (!targetFolder.exists()) targetFolder.mkdirs()

        val totalSize = zipFile.length().coerceAtLeast(1L)
        var processed = 0L
        val buffer = ByteArray(256 * 1024)

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (isCancelled()) return false
                val newFile = File(targetFolder, entry.name)
                val canonicalDest = targetFolder.canonicalPath
                if (!newFile.canonicalPath.startsWith(canonicalDest)) {
                    throw SecurityException("Zip entry fuera de destino")
                }

                if (entry.isDirectory) {
                    newFile.mkdirs()
                } else {
                    newFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(newFile)).use { fos ->
                        while (true) {
                            val count = zis.read(buffer)
                            if (count == -1) break
                            fos.write(buffer, 0, count)
                            processed += count
                            onProgress(((processed * 100) / totalSize).toInt().coerceIn(0, 99))
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        onProgress(100)
        if (deleteSourceAfter) {
            zipFile.delete()
        }
        return true
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.ROOT, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.ROOT, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.ROOT, "%.2f GB", gb)
    }
}
