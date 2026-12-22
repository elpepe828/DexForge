package com.example.engine

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import com.example.model.ApkMetadataSummary
import com.example.model.FileEntry
import com.example.model.KeystoreProfile
import com.example.model.SignatureReport
import com.example.model.ZipAlignReport
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object ApkArchiveEngine {

  fun listArchiveDirectory(archiveFile: File, internalDir: String): List<FileEntry> {
    val normalizedDir = internalDir.trim('/').let { if (it.isEmpty()) "" else "$it/" }
    val directories = linkedMapOf<String, FileEntry>()
    val files = mutableListOf<FileEntry>()

    ZipFile(archiveFile).use { zip ->
      val enumEntries = zip.entries()
      while (enumEntries.hasMoreElements()) {
        val entry = enumEntries.nextElement()
        val name = entry.name.trimStart('/')
        if (!name.startsWith(normalizedDir)) continue
        val remainder = name.removePrefix(normalizedDir)
        if (remainder.isEmpty()) continue

        val slashIndex = remainder.indexOf('/')
        if (slashIndex >= 0) {
          val dirName = remainder.substring(0, slashIndex)
          val dirPath = "$normalizedDir$dirName"
          if (!directories.containsKey(dirPath)) {
            directories[dirPath] = FileEntry(
              id = "zip:$dirPath",
              name = dirName,
              path = dirPath,
              isDirectory = true,
              sizeBytes = 0L,
              lastModifiedMillis = entry.time,
              isArchiveEntry = true,
            )
          }
        } else if (!entry.isDirectory) {
          files += FileEntry(
            id = "zip:$name",
            name = remainder,
            path = name,
            isDirectory = false,
            sizeBytes = entry.size.coerceAtLeast(0L),
            lastModifiedMillis = entry.time,
            isArchiveEntry = true,
            compressedSize = entry.compressedSize.coerceAtLeast(0L),
          )
        }
      }
    }

    return directories.values.sortedBy { it.name.lowercase() } +
      files.sortedBy { it.name.lowercase() }
  }

  fun readArchiveEntryBytes(archiveFile: File, entryPath: String): ByteArray {
    ZipFile(archiveFile).use { zip ->
      val entry = zip.getEntry(entryPath)
        ?: throw IllegalArgumentException("No se encontró '$entryPath' en ${archiveFile.name}")
      zip.getInputStream(entry).use { input ->
        return input.readBytes()
      }
    }
  }

  fun extractArchiveEntry(archiveFile: File, entryPath: String, destinationFile: File) {
    destinationFile.parentFile?.mkdirs()
    ZipFile(archiveFile).use { zip ->
      val entry = zip.getEntry(entryPath)
        ?: throw IllegalArgumentException("No se encontró '$entryPath' en ${archiveFile.name}")
      zip.getInputStream(entry).use { input ->
        FileOutputStream(destinationFile).buffered().use { output ->
          input.copyTo(output, bufferSize = 64 * 1024)
        }
      }
    }
  }

  fun listDexFilesFast(apkFile: File): List<String> {
    val dexFiles = mutableListOf<String>()
    ZipFile(apkFile).use { zip ->
      val enumEntries = zip.entries()
      while (enumEntries.hasMoreElements()) {
        val name = enumEntries.nextElement().name
        if (name.matches(Regex("""^classes\d*\.dex$"""))) {
          dexFiles += name
        }
      }
    }
    dexFiles.sortWith(compareBy<String> {
      val num = it.removePrefix("classes").removeSuffix(".dex")
      if (num.isEmpty()) 1 else num.toIntOrNull() ?: 999
    })
    return dexFiles
  }

  fun extractDexEntriesToDir(
    apkFile: File,
    dexNames: Collection<String>,
    destDir: File,
  ): Map<String, File> {
    if (dexNames.isEmpty()) return emptyMap()
    destDir.mkdirs()
    val result = linkedMapOf<String, File>()
    ZipFile(apkFile).use { zip ->
      for (dexName in dexNames) {
        val entry = zip.getEntry(dexName) ?: continue
        val outFile = File(destDir, dexName)
        outFile.parentFile?.mkdirs()
        zip.getInputStream(entry).use { input ->
          FileOutputStream(outFile).buffered().use { output ->
            input.copyTo(output, bufferSize = 64 * 1024)
          }
        }
        result[dexName] = outFile
      }
    }
    return result
  }

  fun extractArchiveDirectory(archiveFile: File, internalDir: String, destRoot: File): Int {
    val prefix = internalDir.trim('/').let { if (it.isEmpty()) "" else "$it/" }
    var count = 0
    ZipFile(archiveFile).use { zip ->
      val enumEntries = zip.entries()
      while (enumEntries.hasMoreElements()) {
        val entry = enumEntries.nextElement()
        val entryName = entry.name.trimStart('/')
        if (!entryName.startsWith(prefix) || entry.isDirectory) continue
        val relPath = entryName.removePrefix(prefix).ifEmpty { entryName }
        val target = File(destRoot, relPath)
        // Guard against Zip Slip
        if (!target.canonicalPath.startsWith(destRoot.canonicalPath)) continue
        target.parentFile?.mkdirs()
        zip.getInputStream(entry).use { input ->
          FileOutputStream(target).use { output -> input.copyTo(output) }
        }
        count++
      }
    }
    return count
  }

  /**
   * Replaces or adds entries inside an APK/ZIP, stripping stale META-INF signature files
   * when modifying an APK so it can be cleanly re-signed with apksig.
   */
  fun replaceOrAddEntries(
    sourceArchive: File,
    outputArchive: File,
    replacements: Map<String, ByteArray>,
    deletions: Set<String> = emptySet(),
    stripSignatures: Boolean = true,
  ) {
    val tempOut = File(outputArchive.parentFile, ".tmp_${outputArchive.name}_${System.nanoTime()}")
    val written = hashSetOf<String>()

    ZipFile(sourceArchive).use { zipIn ->
      ZipOutputStream(FileOutputStream(tempOut)).use { zos ->
        val entries = zipIn.entries()
        while (entries.hasMoreElements()) {
          val entry = entries.nextElement()
          val name = entry.name
          if (name in deletions) continue
          if (stripSignatures && isSignatureArtifact(name)) continue

          val data = replacements[name] ?: zipIn.getInputStream(entry).use { it.readBytes() }
          written += name
          writeZipEntry(zos, name, data, shouldStoreUncompressed(name))
        }

        for ((name, data) in replacements) {
          if (name !in written && name !in deletions) {
            writeZipEntry(zos, name, data, shouldStoreUncompressed(name))
          }
        }
      }
    }

    if (outputArchive.exists()) outputArchive.delete()
    if (!tempOut.renameTo(outputArchive)) {
      tempOut.copyTo(outputArchive, overwrite = true)
      tempOut.delete()
    }
  }

  private fun writeZipEntry(
    zos: ZipOutputStream,
    name: String,
    data: ByteArray,
    stored: Boolean,
  ) {
    val newEntry = ZipEntry(name)
    if (stored) {
      newEntry.method = ZipEntry.STORED
      newEntry.size = data.size.toLong()
      newEntry.compressedSize = data.size.toLong()
      val crc = CRC32().apply { update(data) }.value
      newEntry.crc = crc
    } else {
      newEntry.method = ZipEntry.DEFLATED
    }
    zos.putNextEntry(newEntry)
    zos.write(data)
    zos.closeEntry()
  }

  private fun shouldStoreUncompressed(name: String): Boolean {
    val lower = name.lowercase()
    return lower == "resources.arsc" || lower.endsWith(".so")
  }

  private fun isSignatureArtifact(name: String): Boolean {
    val upper = name.uppercase()
    if (!upper.startsWith("META-INF/")) return false
    val fileName = upper.removePrefix("META-INF/")
    if ('/' in fileName) return false
    return fileName == "MANIFEST.MF" ||
      fileName.endsWith(".SF") ||
      fileName.endsWith(".RSA") ||
      fileName.endsWith(".DSA") ||
      fileName.endsWith(".EC")
  }

  fun signApk(
    inputApk: File,
    outputApk: File,
    keystoreProfile: KeystoreProfile,
    enableV1: Boolean,
    enableV2: Boolean,
    enableV3: Boolean,
  ) {
    val keyMaterial = X509CertGenerator.loadKeystore(
      keystoreFile = File(keystoreProfile.filePath),
      storeType = keystoreProfile.storeType,
      alias = keystoreProfile.alias,
      storePassword = keystoreProfile.storePassword,
      keyPassword = keystoreProfile.keyPassword,
    )

    // Strip any prior JAR signatures into a staging APK so ApkSigner starts cleanly
    val stagedUnsigned = File(outputApk.parentFile, ".staged_${System.nanoTime()}.apk")
    val targetOut = if (inputApk.absolutePath == outputApk.absolutePath) {
      File(outputApk.parentFile, ".signed_${System.nanoTime()}.apk")
    } else {
      outputApk
    }

    try {
      replaceOrAddEntries(
        sourceArchive = inputApk,
        outputArchive = stagedUnsigned,
        replacements = emptyMap(),
        stripSignatures = true,
      )

      val signerConfig = ApkSigner.SignerConfig.Builder(
        keyMaterial.alias,
        keyMaterial.privateKey,
        listOf(keyMaterial.certificate),
      ).build()

      val builder = ApkSigner.Builder(listOf(signerConfig))
        .setInputApk(stagedUnsigned)
        .setOutputApk(targetOut)
        .setV1SigningEnabled(enableV1)
        .setV2SigningEnabled(enableV2)
        .setV3SigningEnabled(enableV3)
        .setCreatedBy("DexForge")

      builder.build().sign()

      if (targetOut != outputApk) {
        if (outputApk.exists()) outputApk.delete()
        if (!targetOut.renameTo(outputApk)) {
          targetOut.copyTo(outputApk, overwrite = true)
          targetOut.delete()
        }
      }
    } finally {
      stagedUnsigned.delete()
      if (targetOut != outputApk && targetOut.exists()) targetOut.delete()
    }
  }

  fun verifyApkSignature(apkFile: File): SignatureReport {
    return try {
      val result = ApkVerifier.Builder(apkFile).build().verify()
      val cert = result.signerCertificates.firstOrNull()
      val encoded = cert?.encoded
      SignatureReport(
        isVerified = result.isVerified,
        v1Verified = result.isVerifiedUsingV1Scheme,
        v2Verified = result.isVerifiedUsingV2Scheme,
        v3Verified = result.isVerifiedUsingV3Scheme,
        signerSubject = cert?.subjectX500Principal?.name,
        sha256Fingerprint = encoded?.let { digestHex(it, "SHA-256") },
        sha1Fingerprint = encoded?.let { digestHex(it, "SHA-1") },
        errors = result.errors.map { it.toString() },
        warnings = result.warnings.map { it.toString() },
      )
    } catch (e: Exception) {
      SignatureReport(
        isVerified = false,
        v1Verified = false,
        v2Verified = false,
        v3Verified = false,
        signerSubject = null,
        sha256Fingerprint = null,
        sha1Fingerprint = null,
        errors = listOf(e.message ?: "Error al verificar APK"),
        warnings = emptyList(),
      )
    }
  }

  fun inspectApk(apkFile: File): ApkMetadataSummary {
    val dexFiles = mutableListOf<String>()
    var entryCount = 0
    var manifestBytes: ByteArray? = null

    ZipFile(apkFile).use { zip ->
      val enumEntries = zip.entries()
      while (enumEntries.hasMoreElements()) {
        val entry = enumEntries.nextElement()
        if (!entry.isDirectory) entryCount++
        if (entry.name.matches(Regex("""^classes\d*\.dex$"""))) {
          dexFiles += entry.name
        } else if (entry.name == "AndroidManifest.xml") {
          manifestBytes = zip.getInputStream(entry).use { it.readBytes() }
        }
      }
    }

    dexFiles.sortWith(compareBy<String> {
      val num = it.removePrefix("classes").removeSuffix(".dex")
      if (num.isEmpty()) 1 else num.toIntOrNull() ?: 999
    })

    val decodedManifest = manifestBytes?.let { AxmlDecoder.decode(it) }
      ?: "<!-- AndroidManifest.xml no encontrado -->"

    val pkg = AxmlDecoder.extractManifestField(decodedManifest, "package")
    val vName = AxmlDecoder.extractManifestField(decodedManifest, "versionName")
    val vCode = AxmlDecoder.extractManifestField(decodedManifest, "versionCode")
    val signature = verifyApkSignature(apkFile)
    val alignReport = verifyZipAlignment(apkFile)

    return ApkMetadataSummary(
      apkFilePath = apkFile.absolutePath,
      apkName = apkFile.name,
      fileSizeBytes = apkFile.length(),
      packageName = pkg,
      versionName = vName,
      versionCode = vCode,
      dexFiles = dexFiles,
      entryCount = entryCount,
      decodedManifestXml = decodedManifest,
      signatureReport = signature,
      zipAlignReport = alignReport,
    )
  }

  /**
   * Inspects local file header data offsets inside an APK/ZIP to verify 4-byte alignment
   * for STORED entries and 4096-byte page alignment for uncompressed native (.so) libraries.
   */
  fun verifyZipAlignment(apkFile: File): ZipAlignReport {
    return runCatching {
      val unaligned = mutableListOf<String>()
      var checked = 0
      var aligned4 = true
      var alignedNative = true

      RandomAccessFile(apkFile, "r").use { raf ->
        val fileLen = raf.length()
        var pos = 0L
        val header = ByteArray(30)
        while (pos + 30L <= fileLen) {
          raf.seek(pos)
          raf.readFully(header)
          val sig = readIntLE(header, 0)
          if (sig != 0x04034B50) break

          val flags = readShortLE(header, 6)
          val method = readShortLE(header, 8)
          val compressedSize = readIntLE(header, 18).toLong() and 0xFFFFFFFFL
          val nameLen = readShortLE(header, 26)
          val extraLen = readShortLE(header, 28)

          val nameBytes = ByteArray(nameLen)
          raf.readFully(nameBytes)
          val name = String(nameBytes, Charsets.UTF_8)

          val dataOffset = pos + 30L + nameLen.toLong() + extraLen.toLong()
          if (method == ZipEntry.STORED && !name.endsWith("/")) {
            checked++
            val isSo = name.endsWith(".so", ignoreCase = true)
            if ((dataOffset % 4L) != 0L) {
              aligned4 = false
              unaligned += name
            }
            if (isSo && (dataOffset % 4096L) != 0L) {
              alignedNative = false
              if (name !in unaligned) unaligned += "$name (4KB)"
            }
          }

          // If data descriptor flag (bit 3) is set, fall back safely without breaking loop
          if ((flags and 0x0008) != 0) {
            break
          }
          pos = dataOffset + compressedSize
        }
      }

      ZipAlignReport(
        isAligned4Byte = aligned4,
        isNativeLibsAligned = alignedNative,
        checkedStoredEntries = checked,
        unalignedEntries = unaligned.take(12),
      )
    }.getOrElse {
      ZipAlignReport(
        isAligned4Byte = false,
        isNativeLibsAligned = false,
        checkedStoredEntries = 0,
        unalignedEntries = listOf(it.message ?: "Error leyendo cabeceras ZIP"),
      )
    }
  }

  /**
   * Rewrites an APK/ZIP with aligned local-file data offsets: 4-byte aligned for STORED entries
   * and 4096-byte page aligned for uncompressed .so native libraries.
   * Strips stale v1 signatures because entry offsets change.
   */
  fun zipAlignApk(inputApk: File, outputApk: File): ZipAlignReport {
    val tempOut = File(outputApk.parentFile, ".align_${System.nanoTime()}.apk")
    val offsets = LinkedHashMap<String, Long>()
    val entryMetas = mutableListOf<AlignedCentralEntry>()

    try {
      ZipFile(inputApk).use { zipIn ->
        FileOutputStream(tempOut).buffered().use { out ->
          var currentOffset = 0L
          val enumEntries = zipIn.entries()
          while (enumEntries.hasMoreElements()) {
            val entry = enumEntries.nextElement()
            if (entry.isDirectory || isSignatureArtifact(entry.name)) continue

            val raw = zipIn.getInputStream(entry).use { it.readBytes() }
            val storeUncompressed = shouldStoreUncompressed(entry.name) || entry.method == ZipEntry.STORED
            val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(raw) }.value

            val payload: ByteArray
            val method: Int
            if (storeUncompressed) {
              payload = raw
              method = ZipEntry.STORED
            } else {
              val deflater = java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true)
              deflater.setInput(raw)
              deflater.finish()
              val baos = ByteArrayOutputStream(raw.size.coerceAtLeast(16))
              val buf = ByteArray(8192)
              while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                baos.write(buf, 0, n)
              }
              deflater.end()
              payload = baos.toByteArray()
              method = ZipEntry.DEFLATED
            }

            val alignment = when {
              method != ZipEntry.STORED -> 0
              entry.name.endsWith(".so", ignoreCase = true) -> 4096
              else -> 4
            }

            val baseDataOffset = currentOffset + 30L + nameBytes.size.toLong()
            val padLen = if (alignment > 0) {
              val rem = (baseDataOffset % alignment.toLong()).toInt()
              if (rem == 0) 0 else alignment - rem
            } else {
              0
            }
            val extra = if (padLen > 0) ByteArray(padLen) else ByteArray(0)

            offsets[entry.name] = currentOffset
            // Write Local File Header (LFH)
            val lfh = ByteArrayOutputStream(30 + nameBytes.size + extra.size)
            writeIntLE(lfh, 0x04034B50)
            writeShortLE(lfh, 20) // version needed
            writeShortLE(lfh, 0x0800) // UTF-8
            writeShortLE(lfh, method)
            writeShortLE(lfh, 0) // mod time
            writeShortLE(lfh, 0) // mod date
            writeIntLE(lfh, crc.toInt())
            writeIntLE(lfh, payload.size)
            writeIntLE(lfh, raw.size)
            writeShortLE(lfh, nameBytes.size)
            writeShortLE(lfh, extra.size)
            lfh.write(nameBytes)
            lfh.write(extra)
            val lfhBytes = lfh.toByteArray()

            out.write(lfhBytes)
            out.write(payload)

            entryMetas += AlignedCentralEntry(
              nameBytes = nameBytes,
              method = method,
              crc = crc.toInt(),
              compressedSize = payload.size,
              uncompressedSize = raw.size,
              localHeaderOffset = currentOffset,
            )
            currentOffset += lfhBytes.size.toLong() + payload.size.toLong()
          }

          val centralStart = currentOffset
          var centralSize = 0L
          for (meta in entryMetas) {
            val cdh = ByteArrayOutputStream(46 + meta.nameBytes.size)
            writeIntLE(cdh, 0x02014B50)
            writeShortLE(cdh, 20) // version made by
            writeShortLE(cdh, 20) // version needed
            writeShortLE(cdh, 0x0800) // UTF-8
            writeShortLE(cdh, meta.method)
            writeShortLE(cdh, 0)
            writeShortLE(cdh, 0)
            writeIntLE(cdh, meta.crc)
            writeIntLE(cdh, meta.compressedSize)
            writeIntLE(cdh, meta.uncompressedSize)
            writeShortLE(cdh, meta.nameBytes.size)
            writeShortLE(cdh, 0) // extra len
            writeShortLE(cdh, 0) // comment len
            writeShortLE(cdh, 0) // disk start
            writeShortLE(cdh, 0) // internal attrs
            writeIntLE(cdh, 0) // external attrs
            writeIntLE(cdh, meta.localHeaderOffset.toInt())
            cdh.write(meta.nameBytes)
            val cdhBytes = cdh.toByteArray()
            out.write(cdhBytes)
            centralSize += cdhBytes.size.toLong()
          }

          // End of Central Directory (EOCD)
          val eocd = ByteArrayOutputStream(22)
          writeIntLE(eocd, 0x06054B50)
          writeShortLE(eocd, 0)
          writeShortLE(eocd, 0)
          writeShortLE(eocd, entryMetas.size)
          writeShortLE(eocd, entryMetas.size)
          writeIntLE(eocd, centralSize.toInt())
          writeIntLE(eocd, centralStart.toInt())
          writeShortLE(eocd, 0)
          out.write(eocd.toByteArray())
        }
      }

      if (outputApk.exists()) outputApk.delete()
      if (!tempOut.renameTo(outputApk)) {
        tempOut.copyTo(outputApk, overwrite = true)
        tempOut.delete()
      }
      return verifyZipAlignment(outputApk)
    } finally {
      if (tempOut.exists()) tempOut.delete()
    }
  }

  /**
   * Merges a split APK bundle (.xapk / .apks / .apkm / .zip containing base.apk + split APKs)
   * into a single aligned APK ready to inspect, patch, or sign.
   * Returns the number of merged split APKs.
   */
  fun mergeSplitApkBundle(
    bundleFile: File,
    outputApk: File,
    workRoot: File,
  ): Int {
    val stageDir = File(workRoot, "split_merge_${System.nanoTime()}").apply { mkdirs() }
    val unalignedOut = File(stageDir, "merged_unaligned.apk")

    try {
      val splitFiles = mutableListOf<File>()
      ZipFile(bundleFile).use { zip ->
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
          val e = entries.nextElement()
          if (e.isDirectory || !e.name.endsWith(".apk", ignoreCase = true)) continue
          val safeName = File(e.name).name
          val dest = File(stageDir, "${splitFiles.size}_$safeName")
          zip.getInputStream(e).use { input ->
            FileOutputStream(dest).buffered().use { out -> input.copyTo(out) }
          }
          splitFiles += dest
        }
      }
      if (splitFiles.isEmpty()) {
        throw IllegalArgumentException("No se encontraron archivos APK dentro de ${bundleFile.name}")
      }

      // Ensure base.apk is merged first so AndroidManifest.xml and resources.arsc come from base.
      splitFiles.sortWith(compareBy<File> { f ->
        val lower = f.name.lowercase()
        when {
          "base" in lower -> 0
          "main" in lower -> 1
          else -> 2
        }
      }.thenBy { it.name.lowercase() })

      val mergedEntries = LinkedHashMap<String, ByteArray>()
      var nextDexNumber = 1
      val dexRegex = Regex("""^classes\d*\.dex$""")

      // Pre-count dex files from base.apk so split dex entries never overwrite base dexes.
      ZipFile(splitFiles.first()).use { baseZip ->
        val en = baseZip.entries()
        while (en.hasMoreElements()) {
          val e = en.nextElement()
          if (e.isDirectory || isSignatureArtifact(e.name)) continue
          if (dexRegex.matches(e.name)) {
            val num = e.name.removePrefix("classes").removeSuffix(".dex").toIntOrNull() ?: 1
            if (num >= nextDexNumber) nextDexNumber = num + 1
          }
          mergedEntries[e.name] = baseZip.getInputStream(e).use { it.readBytes() }
        }
      }

      for (splitApk in splitFiles.drop(1)) {
        ZipFile(splitApk).use { splitZip ->
          val en = splitZip.entries()
          while (en.hasMoreElements()) {
            val e = en.nextElement()
            if (e.isDirectory || isSignatureArtifact(e.name)) continue
            // Skip duplicate split manifests/arsc unless missing
            if (e.name == "AndroidManifest.xml" && e.name in mergedEntries) continue
            if (e.name == "resources.arsc" && e.name in mergedEntries) continue

            val targetName = if (dexRegex.matches(e.name)) {
              val renamed = if (nextDexNumber == 1) "classes.dex" else "classes$nextDexNumber.dex"
              nextDexNumber++
              renamed
            } else {
              e.name
            }
            if (targetName !in mergedEntries) {
              mergedEntries[targetName] = splitZip.getInputStream(e).use { it.readBytes() }
            }
          }
        }
      }

      ZipOutputStream(FileOutputStream(unalignedOut)).use { zos ->
        for ((name, data) in mergedEntries) {
          writeZipEntry(zos, name, data, shouldStoreUncompressed(name))
        }
      }

      outputApk.parentFile?.mkdirs()
      zipAlignApk(unalignedOut, outputApk)
      return splitFiles.size
    } finally {
      runCatching { stageDir.deleteRecursively() }
    }
  }

  private data class AlignedCentralEntry(
    val nameBytes: ByteArray,
    val method: Int,
    val crc: Int,
    val compressedSize: Int,
    val uncompressedSize: Int,
    val localHeaderOffset: Long,
  )

  private fun readShortLE(buf: ByteArray, offset: Int): Int {
    return (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)
  }

  private fun readIntLE(buf: ByteArray, offset: Int): Int {
    return (buf[offset].toInt() and 0xFF) or
      ((buf[offset + 1].toInt() and 0xFF) shl 8) or
      ((buf[offset + 2].toInt() and 0xFF) shl 16) or
      ((buf[offset + 3].toInt() and 0xFF) shl 24)
  }

  private fun writeShortLE(out: ByteArrayOutputStream, v: Int) {
    out.write(v and 0xFF)
    out.write((v ushr 8) and 0xFF)
  }

  private fun writeIntLE(out: ByteArrayOutputStream, v: Int) {
    out.write(v and 0xFF)
    out.write((v ushr 8) and 0xFF)
    out.write((v ushr 16) and 0xFF)
    out.write((v ushr 24) and 0xFF)
  }

  private fun digestHex(bytes: ByteArray, algorithm: String): String {
    val digest = MessageDigest.getInstance(algorithm).digest(bytes)
    return digest.joinToString(":") { "%02X".format(it) }
  }
}
