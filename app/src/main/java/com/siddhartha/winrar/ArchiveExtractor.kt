package com.siddhartha.winrar

import android.content.Context
import com.github.junrar.Archive
import com.github.junrar.rarfile.FileHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

object ArchiveExtractor {

    private const val BUFFER_SIZE = 65536

    data class ExtractResult(
        val okCount: Int,
        val errorCount: Int,
        val errors: List<String> = emptyList()
    )

    suspend fun extractFiles(
        context: Context,
        files: List<File>,
        destRoot: File,
        onProgress: (currentFile: String, percent: Int) -> Unit = { _, _ -> }
    ): ExtractResult = withContext(Dispatchers.IO) {
        var okCount = 0
        var errorCount = 0
        val errors = mutableListOf<String>()

        if (!destRoot.exists()) {
            destRoot.mkdirs()
        }

        val native7z = File(context.applicationInfo.nativeLibraryDir, "lib7z.so")
        val totalFiles = files.size.coerceAtLeast(1)

        files.forEachIndexed { index, archiveFile ->
            val basePercent = (index * 100) / totalFiles
            withContext(Dispatchers.Main) {
                onProgress(archiveFile.name, basePercent)
            }

            try {
                val targetFolder = File(destRoot, archiveFile.nameWithoutExtension)
                if (!targetFolder.exists()) {
                    targetFolder.mkdirs()
                }

                when (archiveFile.extension.lowercase()) {
                    "rar", "zip", "7z" -> {
                        if (native7z.exists() && native7z.canExecute()) {
                            extractWith7z(
                                binary7z = native7z,
                                archiveFile = archiveFile,
                                destDir = targetFolder
                            ) { entryPercent ->
                                val combined = basePercent + (entryPercent / totalFiles)
                                withContext(Dispatchers.Main) {
                                    onProgress(archiveFile.name, combined.coerceIn(0, 100))
                                }
                            }
                            okCount++
                        } else if (archiveFile.extension.equals("zip", ignoreCase = true)) {
                            extractZipFallback(archiveFile, targetFolder) { entryPercent ->
                                val combined = basePercent + (entryPercent / totalFiles)
                                withContext(Dispatchers.Main) {
                                    onProgress(archiveFile.name, combined.coerceIn(0, 100))
                                }
                            }
                            okCount++
                        } else if (archiveFile.extension.equals("rar", ignoreCase = true)) {
                            extractRarFallback(archiveFile, targetFolder) { entryPercent ->
                                val combined = basePercent + (entryPercent / totalFiles)
                                withContext(Dispatchers.Main) {
                                    onProgress(archiveFile.name, combined.coerceIn(0, 100))
                                }
                            }
                            okCount++
                        } else {
                            errorCount++
                            errors.add("${archiveFile.name}: falta lib7z.so para .${archiveFile.extension}")
                        }
                    }

                    else -> {
                        errorCount++
                        errors.add("${archiveFile.name}: formato no soportado (.${archiveFile.extension})")
                    }
                }
            } catch (t: Throwable) {
                errorCount++
                val causeMsg = t.cause?.let { " | causa: ${it.javaClass.simpleName}: ${it.message}" } ?: ""
                val detail = "${t.javaClass.simpleName}: ${t.message ?: "sin mensaje"}$causeMsg"
                errors.add("${archiveFile.name}: $detail")
            }
        }

        withContext(Dispatchers.Main) {
            onProgress("Listo", 100)
        }

        ExtractResult(okCount, errorCount, errors)
    }

    private suspend fun extractWith7z(
        binary7z: File,
        archiveFile: File,
        destDir: File,
        onEntryProgress: suspend (Int) -> Unit
    ) {
        val cmd = listOf(
            binary7z.absolutePath,
            "x",
            archiveFile.absolutePath,
            "-o${destDir.absolutePath}",
            "-bd",
            "-aoa",
            "-p-"
        )

        val process = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start()

        val expectedSize = archiveFile.length().coerceAtLeast(1L)
        var lastPct = -1
        var finished = false
        val outputBuilder = StringBuilder()

        val readerThread = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (outputBuilder.length < 4000) {
                            outputBuilder.append(line).append('\n')
                        }
                        val percentMatch = Regex("""(\d+)%""").find(line)
                        if (percentMatch != null) {
                            val pct = percentMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 100)
                            if (pct != null && pct != lastPct) {
                                lastPct = pct
                            }
                        } else {
                            val currentExtracted = calcFolderSize(destDir)
                            val pct = ((currentExtracted * 100) / expectedSize).toInt().coerceIn(0, 99)
                            if (pct > lastPct) {
                                lastPct = pct
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        readerThread.start()

        while (!finished) {
            if (process.waitFor(300, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                finished = true
            } else {
                val currentExtracted = calcFolderSize(destDir)
                val pct = ((currentExtracted * 100) / expectedSize).toInt().coerceIn(0, 99)
                if (pct != lastPct) {
                    lastPct = pct
                    onEntryProgress(pct)
                }
            }
        }

        readerThread.join(1000)
        val exitCode = process.exitValue()
        if (exitCode != 0) {
            val extraOutput = outputBuilder.toString().trim().takeLast(300)
            throw RuntimeException("7z código $exitCode${if (extraOutput.isNotEmpty()) " -> $extraOutput" else ""}")
        }
        onEntryProgress(100)
    }

    private fun calcFolderSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    private suspend fun extractZipFallback(
        zipFile: File,
        destDir: File,
        onEntryProgress: suspend (Int) -> Unit
    ) {
        val totalSize = zipFile.length().coerceAtLeast(1L)
        var bytesReadTotal = 0L
        var lastReportedPercent = -1

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), BUFFER_SIZE)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = safeResolve(destDir, entry.name)
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile), BUFFER_SIZE).use { bos ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var len: Int
                        while (zis.read(buffer).also { len = it } != -1) {
                            bos.write(buffer, 0, len)
                            bytesReadTotal += len
                            val pct = ((bytesReadTotal * 100) / totalSize).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPercent) {
                                lastReportedPercent = pct
                                onEntryProgress(pct)
                            }
                        }
                        bos.flush()
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private suspend fun extractRarFallback(
        rarFile: File,
        destDir: File,
        onEntryProgress: suspend (Int) -> Unit
    ) {
        val totalSize = rarFile.length().coerceAtLeast(1L)
        var bytesExtractedTotal = 0L
        var lastReportedPercent = -1

        Archive(rarFile).use { archive ->
            val headers: List<FileHeader> = archive.fileHeaders
            for (header in headers) {
                val entryName = header.fileName.replace('\\', '/')
                val outFile = safeResolve(destDir, entryName)

                if (header.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile), BUFFER_SIZE).use { bos ->
                        archive.extractFile(header, bos)
                        bos.flush()
                    }
                    bytesExtractedTotal += header.fullUnpackSize.coerceAtLeast(header.packSize).coerceAtLeast(0L)
                    val pct = ((bytesExtractedTotal * 100) / totalSize).toInt().coerceIn(0, 100)
                    if (pct != lastReportedPercent) {
                        lastReportedPercent = pct
                        onEntryProgress(pct)
                    }
                }
            }
        }
    }

    private fun safeResolve(destDir: File, entryName: String): File {
        val target = File(destDir, entryName)
        val destCanonical = destDir.canonicalPath
        val targetCanonical = target.canonicalPath
        if (!targetCanonical.startsWith(destCanonical + File.separator) && targetCanonical != destCanonical) {
            throw SecurityException("Ruta inválida en el archivo comprimido: $entryName")
        }
        return target
    }
}
