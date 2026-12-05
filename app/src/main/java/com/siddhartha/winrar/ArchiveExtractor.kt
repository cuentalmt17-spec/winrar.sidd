package com.siddhartha.winrar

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

    private const val BUFFER_SIZE = 65536 // 64 KB para mayor velocidad en archivos grandes

    data class ExtractResult(
        val okCount: Int,
        val errorCount: Int,
        val errors: List<String> = emptyList()
    )

    suspend fun extractFiles(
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
                    "zip" -> {
                        extractZip(archiveFile, targetFolder) { entryPercent ->
                            val combined = basePercent + (entryPercent / totalFiles)
                            withContext(Dispatchers.Main) {
                                onProgress(archiveFile.name, combined.coerceIn(0, 100))
                            }
                        }
                        okCount++
                    }
                    "rar" -> {
                        extractRar(archiveFile, targetFolder) { entryPercent ->
                            val combined = basePercent + (entryPercent / totalFiles)
                            withContext(Dispatchers.Main) {
                                onProgress(archiveFile.name, combined.coerceIn(0, 100))
                            }
                        }
                        okCount++
                    }
                    else -> {
                        errorCount++
                        errors.add("${archiveFile.name}: formato no soportado (.${archiveFile.extension})")
                    }
                }
            } catch (e: Exception) {
                errorCount++
                errors.add("${archiveFile.name}: ${e.localizedMessage ?: "error al extraer"}")
            }
        }

        withContext(Dispatchers.Main) {
            onProgress("Listo", 100)
        }

        ExtractResult(okCount, errorCount, errors)
    }

    private suspend fun extractZip(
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

    private suspend fun extractRar(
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

    // Evita vulnerabilidad Zip Slip y asegura que quede dentro de destDir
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
