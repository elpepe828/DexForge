package com.example.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Decodes Android Binary XML (AXML) used in compiled AndroidManifest.xml and res/ XML files.
 */
object AxmlDecoder {

  private const val CHUNK_AXML_FILE = 0x00080003
  private const val CHUNK_STRING_POOL = 0x001C0001
  private const val CHUNK_RESOURCE_IDS = 0x00080180
  private const val CHUNK_XML_START_NAMESPACE = 0x00100100
  private const val CHUNK_XML_END_NAMESPACE = 0x00100101
  private const val CHUNK_XML_START_TAG = 0x00100102
  private const val CHUNK_XML_END_TAG = 0x00100103
  private const val CHUNK_XML_TEXT = 0x00100104

  fun isBinaryXml(bytes: ByteArray): Boolean {
    if (bytes.size < 8) return false
    val buf = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
    val type = buf.int
    return (type and 0xFFFF) == 0x0003
  }

  fun decode(bytes: ByteArray): String {
    if (!isBinaryXml(bytes)) {
      return String(bytes, StandardCharsets.UTF_8)
    }
    return try {
      decodeInternal(bytes)
    } catch (e: Exception) {
      "<!-- Error decodificando XML binario: ${e.message} -->"
    }
  }

  private fun decodeInternal(bytes: ByteArray): String {
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val fileType = buf.int
    if ((fileType and 0xFFFF) != 0x0003) {
      return String(bytes, StandardCharsets.UTF_8)
    }
    buf.int // file size

    var strings: List<String> = emptyList()
    val namespaces = mutableMapOf<String, String>() // uri -> prefix
    val pendingNs = mutableListOf<Pair<String, String>>()
    val out = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
    var indent = 0

    while (buf.remaining() >= 8) {
      val chunkStart = buf.position()
      val chunkHeader = buf.int
      val chunkType = chunkHeader and 0xFFFF
      val headerSize = (chunkHeader ushr 16) and 0xFFFF
      val chunkSize = buf.int

      if (chunkSize < 8 || chunkStart + chunkSize > bytes.size) break

      when (chunkHeader) {
        CHUNK_STRING_POOL -> {
          strings = parseStringPool(bytes, chunkStart, chunkSize)
        }
        CHUNK_RESOURCE_IDS -> {
          // Skip resource ID table
        }
        CHUNK_XML_START_NAMESPACE -> {
          buf.int // lineNumber
          buf.int // comment
          val prefixIdx = buf.int
          val uriIdx = buf.int
          val prefix = strings.getOrNull(prefixIdx).orEmpty()
          val uri = strings.getOrNull(uriIdx).orEmpty()
          if (uri.isNotEmpty()) {
            namespaces[uri] = prefix
            pendingNs += prefix to uri
          }
        }
        CHUNK_XML_END_NAMESPACE -> {
          // Handled via tag scoping
        }
        CHUNK_XML_START_TAG -> {
          buf.int // lineNumber
          buf.int // comment
          val nsIdx = buf.int
          val nameIdx = buf.int
          val attrStart = buf.short.toInt() and 0xFFFF
          val attrSize = buf.short.toInt() and 0xFFFF
          val attrCount = buf.short.toInt() and 0xFFFF
          buf.short // idIndex
          buf.short // classIndex
          buf.short // styleIndex

          val tagName = strings.getOrNull(nameIdx).orEmpty()
          val nsPrefix = prefixFor(strings, namespaces, nsIdx)
          val fullTag = if (nsPrefix.isNotEmpty()) "$nsPrefix:$tagName" else tagName

          out.append("  ".repeat(indent)).append('<').append(fullTag)

          if (pendingNs.isNotEmpty()) {
            for ((p, u) in pendingNs) {
              if (p.isNotEmpty()) {
                out.append(" xmlns:").append(p).append("=\"").append(escapeXml(u)).append('"')
              } else {
                out.append(" xmlns=\"").append(escapeXml(u)).append('"')
              }
            }
            pendingNs.clear()
          }

          val attrsOffset = chunkStart + headerSize + attrStart
          if (attrsOffset >= chunkStart && attrsOffset <= chunkStart + chunkSize) {
            buf.position(attrsOffset)
          }

          for (i in 0 until attrCount) {
            if (buf.remaining() < 20) break
            val attrNsIdx = buf.int
            val attrNameIdx = buf.int
            val attrRawIdx = buf.int
            val valueSize = buf.short.toInt() and 0xFFFF
            buf.get() // res0
            val valueType = buf.get().toInt() and 0xFF
            val valueData = buf.int

            val attrName = strings.getOrNull(attrNameIdx) ?: "attr_$i"
            val attrPrefix = prefixFor(strings, namespaces, attrNsIdx)
            val fullAttr = if (attrPrefix.isNotEmpty()) "$attrPrefix:$attrName" else attrName

            val attrVal = formatAttrValue(strings, attrRawIdx, valueType, valueData)
            if (attrCount > 1) {
              out.append('\n').append("  ".repeat(indent + 1))
            } else {
              out.append(' ')
            }
            out.append(fullAttr).append("=\"").append(escapeXml(attrVal)).append('"')
            if (attrSize > 20) {
              buf.position((buf.position() + (attrSize - 20)).coerceAtMost(chunkStart + chunkSize))
            }
          }

          out.append(">\n")
          indent++
        }
        CHUNK_XML_END_TAG -> {
          buf.int // lineNumber
          buf.int // comment
          val nsIdx = buf.int
          val nameIdx = buf.int
          indent = (indent - 1).coerceAtLeast(0)
          val tagName = strings.getOrNull(nameIdx).orEmpty()
          val nsPrefix = prefixFor(strings, namespaces, nsIdx)
          val fullTag = if (nsPrefix.isNotEmpty()) "$nsPrefix:$tagName" else tagName
          out.append("  ".repeat(indent)).append("</").append(fullTag).append(">\n")
        }
        CHUNK_XML_TEXT -> {
          buf.int // lineNumber
          buf.int // comment
          val textIdx = buf.int
          val text = strings.getOrNull(textIdx).orEmpty().trim()
          if (text.isNotEmpty()) {
            out.append("  ".repeat(indent)).append(escapeXml(text)).append('\n')
          }
        }
        else -> {
          if (chunkType == 0x0001) {
            strings = parseStringPool(bytes, chunkStart, chunkSize)
          }
        }
      }

      buf.position(chunkStart + chunkSize)
    }

    return out.toString()
  }

  private fun parseStringPool(bytes: ByteArray, start: Int, size: Int): List<String> {
    val buf = ByteBuffer.wrap(bytes, start, size).order(ByteOrder.LITTLE_ENDIAN)
    buf.position(start + 8)
    val stringCount = buf.int
    val styleCount = buf.int
    val flags = buf.int
    val stringsOffset = buf.int
    buf.int // stylesOffset

    val isUtf8 = (flags and (1 shl 8)) != 0
    val offsets = IntArray(stringCount) { buf.int }
    repeat(styleCount) { if (buf.remaining() >= 4) buf.int }

    val poolDataStart = start + stringsOffset
    val result = ArrayList<String>(stringCount)
    for (i in 0 until stringCount) {
      val pos = poolDataStart + offsets[i]
      if (pos < start || pos >= start + size) {
        result += ""
        continue
      }
      result += if (isUtf8) readUtf8String(bytes, pos, start + size) else readUtf16String(bytes, pos, start + size)
    }
    return result
  }

  private fun readUtf8String(bytes: ByteArray, offset: Int, limit: Int): String {
    var p = offset
    // UTF-16 length (1 or 2 bytes)
    if (p >= limit) return ""
    if ((bytes[p].toInt() and 0x80) != 0) p += 2 else p += 1
    if (p >= limit) return ""
    var byteLen = bytes[p].toInt() and 0x7F
    if ((bytes[p].toInt() and 0x80) != 0 && p + 1 < limit) {
      byteLen = ((bytes[p].toInt() and 0x7F) shl 8) or (bytes[p + 1].toInt() and 0xFF)
      p += 2
    } else {
      p += 1
    }
    val safeLen = byteLen.coerceIn(0, (limit - p).coerceAtLeast(0))
    return String(bytes, p, safeLen, StandardCharsets.UTF_8)
  }

  private fun readUtf16String(bytes: ByteArray, offset: Int, limit: Int): String {
    if (offset + 2 > limit) return ""
    var p = offset
    var charLen = (bytes[p].toInt() and 0xFF) or ((bytes[p + 1].toInt() and 0xFF) shl 8)
    p += 2
    if ((charLen and 0x8000) != 0 && p + 2 <= limit) {
      val low = (bytes[p].toInt() and 0xFF) or ((bytes[p + 1].toInt() and 0xFF) shl 8)
      charLen = ((charLen and 0x7FFF) shl 16) or low
      p += 2
    }
    val byteLen = (charLen * 2).coerceIn(0, (limit - p).coerceAtLeast(0))
    return String(bytes, p, byteLen, StandardCharsets.UTF_16LE)
  }

  private fun prefixFor(strings: List<String>, namespaces: Map<String, String>, nsIdx: Int): String {
    if (nsIdx < 0) return ""
    val uri = strings.getOrNull(nsIdx) ?: return ""
    return namespaces[uri] ?: if (uri.endsWith("/android")) "android" else ""
  }

  private fun formatAttrValue(strings: List<String>, rawIdx: Int, type: Int, data: Int): String {
    if (rawIdx >= 0) {
      strings.getOrNull(rawIdx)?.let { return it }
    }
    return when (type) {
      0x03 -> strings.getOrNull(data) ?: ""
      0x01 -> "@0x${data.toUInt().toString(16).padStart(8, '0')}"
      0x02 -> "?0x${data.toUInt().toString(16).padStart(8, '0')}"
      0x04 -> java.lang.Float.intBitsToFloat(data).toString()
      0x10 -> data.toString()
      0x11 -> "0x${data.toUInt().toString(16)}"
      0x12 -> (data != 0).toString()
      in 0x1C..0x1F -> "#${data.toUInt().toString(16).padStart(8, '0')}"
      else -> data.toString()
    }
  }

  private fun escapeXml(value: String): String =
    value.replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")

  fun extractManifestField(decodedXml: String, attributeName: String): String? {
    val regex = Regex("""\b$attributeName\s*=\s*"([^"]*)"""")
    return regex.find(decodedXml)?.groupValues?.getOrNull(1)
  }

  /**
   * Re-encodes plain XML back into Android Binary XML (AXML), preserving known android:*
   * attribute resource IDs (and any resource IDs extracted from [originalBinary]) plus typed
   * values (int, hex, boolean, float, @0x... ref, ?0x... attr, #color, string).
   */
  fun encode(xmlText: String, originalBinary: ByteArray? = null): ByteArray {
    val knownResIds = linkedMapOf(
      "theme" to 0x01010000,
      "label" to 0x01010001,
      "icon" to 0x01010002,
      "name" to 0x01010003,
      "permission" to 0x01010006,
      "readPermission" to 0x01010007,
      "writePermission" to 0x01010008,
      "protectionLevel" to 0x01010009,
      "enabled" to 0x0101000e,
      "debuggable" to 0x0101000f,
      "exported" to 0x01010010,
      "process" to 0x01010011,
      "launchMode" to 0x0101001d,
      "screenOrientation" to 0x0101001e,
      "configChanges" to 0x0101001f,
      "allowBackup" to 0x01010280,
      "versionCode" to 0x0101021b,
      "versionName" to 0x0101021c,
      "minSdkVersion" to 0x0101020c,
      "targetSdkVersion" to 0x01010270,
      "compileSdkVersion" to 0x01010572,
      "compileSdkVersionCodename" to 0x01010573,
      "roundIcon" to 0x0101052c,
      "supportsRtl" to 0x010103af,
      "extractNativeLibs" to 0x010104ea,
      "usesCleartextTraffic" to 0x010104ec,
      "requestLegacyExternalStorage" to 0x01010603,
      "authorities" to 0x01010018,
      "grantUriPermissions" to 0x0101001b,
      "resource" to 0x01010025,
      "value" to 0x01010024,
      "scheme" to 0x01010027,
      "host" to 0x01010028,
      "path" to 0x0101002a,
      "mimeType" to 0x01010026,
      "hardwareAccelerated" to 0x010102d3,
      "largeHeap" to 0x0101035a,
      "windowSoftInputMode" to 0x0101022b,
      "id" to 0x010100d0,
      "layout_width" to 0x010100f4,
      "layout_height" to 0x010100f5,
      "text" to 0x0101014f,
      "orientation" to 0x010100c4,
      "gravity" to 0x010100af,
      "padding" to 0x010100d5,
      "visibility" to 0x010100dc,
      "background" to 0x010100d4,
    )

    // Merge resource IDs from original AXML when available so custom attributes round-trip cleanly.
    if (originalBinary != null && isBinaryXml(originalBinary)) {
      extractOriginalResIds(originalBinary).forEach { (attrName, id) ->
        if (id != 0) knownResIds[attrName] = id
      }
    }

    val parser = org.xmlpull.v1.XmlPullParserFactory.newInstance().apply {
      isNamespaceAware = true
    }.newPullParser()
    parser.setInput(java.io.StringReader(xmlText))

    data class PendingAttr(val nsUri: String, val name: String, val rawValue: String)
    data class NodeEvent(
      val type: Int,
      val line: Int,
      val nsUri: String,
      val name: String,
      val prefix: String = "",
      val attrs: List<PendingAttr> = emptyList(),
      val text: String = "",
    )

    val events = mutableListOf<NodeEvent>()
    val attrNamesWithResId = linkedSetOf<String>()
    val otherStrings = linkedSetOf<String>()
    val openedNamespaces = mutableListOf<Pair<String, String>>()

    var eventType = parser.eventType
    while (eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
      when (eventType) {
        org.xmlpull.v1.XmlPullParser.START_TAG -> {
          val nsStart = parser.getNamespaceCount(parser.depth - 1)
          val nsEnd = parser.getNamespaceCount(parser.depth)
          for (i in nsStart until nsEnd) {
            val prefix = parser.getNamespacePrefix(i).orEmpty()
            val uri = parser.getNamespaceUri(i).orEmpty()
            if (uri.isNotEmpty()) {
              otherStrings += prefix
              otherStrings += uri
              openedNamespaces += prefix to uri
              events += NodeEvent(CHUNK_XML_START_NAMESPACE, parser.lineNumber.coerceAtLeast(1), uri, "", prefix)
            }
          }

          val tagNs = parser.namespace.orEmpty()
          val tagName = parser.name.orEmpty()
          if (tagNs.isNotEmpty()) otherStrings += tagNs
          otherStrings += tagName

          val attrs = mutableListOf<PendingAttr>()
          for (i in 0 until parser.attributeCount) {
            val aNs = parser.getAttributeNamespace(i).orEmpty()
            val aName = parser.getAttributeName(i).orEmpty()
            val aVal = parser.getAttributeValue(i).orEmpty()
            if (aNs.isNotEmpty()) otherStrings += aNs
            if (aNs.endsWith("/android") && aName in knownResIds) {
              attrNamesWithResId += aName
            } else {
              otherStrings += aName
            }
            val parsedVal = parseTypedAttrValue(aVal)
            if (parsedVal.storeString) {
              otherStrings += aVal
            }
            attrs += PendingAttr(aNs, aName, aVal)
          }
          events += NodeEvent(CHUNK_XML_START_TAG, parser.lineNumber.coerceAtLeast(1), tagNs, tagName, attrs = attrs)
        }
        org.xmlpull.v1.XmlPullParser.TEXT -> {
          val t = parser.text.orEmpty().trim()
          if (t.isNotEmpty()) {
            otherStrings += t
            events += NodeEvent(CHUNK_XML_TEXT, parser.lineNumber.coerceAtLeast(1), "", "", text = t)
          }
        }
        org.xmlpull.v1.XmlPullParser.END_TAG -> {
          val tagNs = parser.namespace.orEmpty()
          val tagName = parser.name.orEmpty()
          events += NodeEvent(CHUNK_XML_END_TAG, parser.lineNumber.coerceAtLeast(1), tagNs, tagName)

          val nsStart = parser.getNamespaceCount(parser.depth - 1)
          val nsEnd = parser.getNamespaceCount(parser.depth)
          for (i in nsEnd - 1 downTo nsStart) {
            val prefix = parser.getNamespacePrefix(i).orEmpty()
            val uri = parser.getNamespaceUri(i).orEmpty()
            if (uri.isNotEmpty()) {
              events += NodeEvent(CHUNK_XML_END_NAMESPACE, parser.lineNumber.coerceAtLeast(1), uri, "", prefix)
            }
          }
        }
      }
      eventType = parser.next()
    }

    // Put attributes with resource IDs at the front of the string pool so the resId table indices align 1:1.
    val poolList = ArrayList<String>(attrNamesWithResId.size + otherStrings.size)
    val resIdList = ArrayList<Int>(attrNamesWithResId.size)
    val stringIndex = HashMap<String, Int>()
    for (name in attrNamesWithResId) {
      stringIndex[name] = poolList.size
      poolList += name
      resIdList += knownResIds[name] ?: 0
    }
    for (s in otherStrings) {
      if (s !in stringIndex) {
        stringIndex[s] = poolList.size
        poolList += s
      }
    }

    val stringPoolChunk = encodeAxmlStringPool(poolList)
    val resIdChunk = encodeAxmlResIdChunk(resIdList.toIntArray())
    val body = java.io.ByteArrayOutputStream()

    for (ev in events) {
      when (ev.type) {
        CHUNK_XML_START_NAMESPACE, CHUNK_XML_END_NAMESPACE -> {
          writeIntLE(body, ev.type)
          writeIntLE(body, 24)
          writeIntLE(body, ev.line)
          writeIntLE(body, -1)
          writeIntLE(body, stringIndex[ev.prefix] ?: -1)
          writeIntLE(body, stringIndex[ev.nsUri] ?: -1)
        }
        CHUNK_XML_START_TAG -> {
          // Sort android-resId attrs first, matching aapt2 expectations.
          val sortedAttrs = ev.attrs.sortedBy { a ->
            if (a.nsUri.endsWith("/android") && a.name in knownResIds) knownResIds[a.name] ?: Int.MAX_VALUE
            else Int.MAX_VALUE
          }
          val chunkSize = 36 + sortedAttrs.size * 20
          writeIntLE(body, CHUNK_XML_START_TAG)
          writeIntLE(body, chunkSize)
          writeIntLE(body, ev.line)
          writeIntLE(body, -1)
          writeIntLE(body, if (ev.nsUri.isEmpty()) -1 else stringIndex[ev.nsUri] ?: -1)
          writeIntLE(body, stringIndex[ev.name] ?: -1)
          writeShortLE(body, 0x14)
          writeShortLE(body, 0x14)
          writeShortLE(body, sortedAttrs.size)
          writeShortLE(body, 0)
          writeShortLE(body, 0)
          writeShortLE(body, 0)

          for (a in sortedAttrs) {
            val typed = parseTypedAttrValue(a.rawValue)
            val nsIdx = if (a.nsUri.isEmpty()) -1 else stringIndex[a.nsUri] ?: -1
            val nameIdx = stringIndex[a.name] ?: -1
            val rawIdx = if (typed.storeString) stringIndex[a.rawValue] ?: -1 else -1
            val data = if (typed.type == 0x03) rawIdx else typed.data

            writeIntLE(body, nsIdx)
            writeIntLE(body, nameIdx)
            writeIntLE(body, rawIdx)
            writeShortLE(body, 8)
            body.write(0)
            body.write(typed.type)
            writeIntLE(body, data)
          }
        }
        CHUNK_XML_END_TAG -> {
          writeIntLE(body, CHUNK_XML_END_TAG)
          writeIntLE(body, 24)
          writeIntLE(body, ev.line)
          writeIntLE(body, -1)
          writeIntLE(body, if (ev.nsUri.isEmpty()) -1 else stringIndex[ev.nsUri] ?: -1)
          writeIntLE(body, stringIndex[ev.name] ?: -1)
        }
        CHUNK_XML_TEXT -> {
          writeIntLE(body, CHUNK_XML_TEXT)
          writeIntLE(body, 28)
          writeIntLE(body, ev.line)
          writeIntLE(body, -1)
          writeIntLE(body, stringIndex[ev.text] ?: -1)
          writeIntLE(body, 0)
          writeIntLE(body, 0)
        }
      }
    }

    val bodyBytes = body.toByteArray()
    val totalSize = 8 + stringPoolChunk.size + resIdChunk.size + bodyBytes.size
    val out = java.io.ByteArrayOutputStream(totalSize)
    writeIntLE(out, CHUNK_AXML_FILE)
    writeIntLE(out, totalSize)
    out.write(stringPoolChunk)
    out.write(resIdChunk)
    out.write(bodyBytes)
    return out.toByteArray()
  }

  private data class TypedValue(val type: Int, val data: Int, val storeString: Boolean)

  private fun parseTypedAttrValue(raw: String): TypedValue {
    return when {
      raw.equals("true", ignoreCase = true) -> TypedValue(0x12, -1, false)
      raw.equals("false", ignoreCase = true) -> TypedValue(0x12, 0, false)
      raw.startsWith("@0x") -> {
        val v = raw.removePrefix("@0x").toUIntOrNull(16)?.toInt()
        if (v != null) TypedValue(0x01, v, false) else TypedValue(0x03, 0, true)
      }
      raw.startsWith("?0x") -> {
        val v = raw.removePrefix("?0x").toUIntOrNull(16)?.toInt()
        if (v != null) TypedValue(0x02, v, false) else TypedValue(0x03, 0, true)
      }
      raw.startsWith("#") && (raw.length == 9 || raw.length == 7) -> {
        val hex = if (raw.length == 7) "ff${raw.substring(1)}" else raw.substring(1)
        val v = hex.toUIntOrNull(16)?.toInt()
        if (v != null) TypedValue(0x1C, v, false) else TypedValue(0x03, 0, true)
      }
      raw.startsWith("0x") || raw.startsWith("0X") -> {
        val v = raw.substring(2).toUIntOrNull(16)?.toInt()
        if (v != null) TypedValue(0x11, v, false) else TypedValue(0x03, 0, true)
      }
      raw.matches(Regex("^-?\\d+$")) -> {
        val v = raw.toIntOrNull()
        if (v != null) TypedValue(0x10, v, false) else TypedValue(0x03, 0, true)
      }
      raw.matches(Regex("^-?\\d+\\.\\d+$")) -> {
        val f = raw.toFloatOrNull()
        if (f != null) TypedValue(0x04, java.lang.Float.floatToRawIntBits(f), false) else TypedValue(0x03, 0, true)
      }
      else -> TypedValue(0x03, 0, true)
    }
  }

  private fun extractOriginalResIds(bytes: ByteArray): Map<String, Int> {
    val map = LinkedHashMap<String, Int>()
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if (buf.remaining() < 8) return map
    buf.int
    buf.int
    var strings: List<String> = emptyList()
    while (buf.remaining() >= 8) {
      val start = buf.position()
      val header = buf.int
      val size = buf.int
      if (size < 8 || start + size > bytes.size) break
      if (header == CHUNK_STRING_POOL) {
        strings = parseStringPool(bytes, start, size)
      } else if (header == CHUNK_RESOURCE_IDS) {
        val count = (size - 8) / 4
        for (i in 0 until count) {
          val id = buf.int
          val name = strings.getOrNull(i)
          if (!name.isNullOrEmpty() && id != 0) map[name] = id
        }
        break
      }
      buf.position(start + size)
    }
    return map
  }

  private fun encodeAxmlResIdChunk(ids: IntArray): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    writeIntLE(out, CHUNK_RESOURCE_IDS)
    writeIntLE(out, 8 + ids.size * 4)
    ids.forEach { writeIntLE(out, it) }
    return out.toByteArray()
  }

  private fun encodeAxmlStringPool(strings: List<String>): ByteArray {
    val stringData = java.io.ByteArrayOutputStream()
    val offsets = IntArray(strings.size)
    for ((i, s) in strings.withIndex()) {
      offsets[i] = stringData.size()
      val chars = s.toCharArray()
      writeShortLE(stringData, chars.size)
      for (ch in chars) writeShortLE(stringData, ch.code)
      writeShortLE(stringData, 0)
    }
    while (stringData.size() % 4 != 0) stringData.write(0)

    val stringsOffset = 28 + strings.size * 4
    val totalSize = stringsOffset + stringData.size()
    val out = java.io.ByteArrayOutputStream(totalSize)
    writeIntLE(out, CHUNK_STRING_POOL)
    writeIntLE(out, totalSize)
    writeIntLE(out, strings.size)
    writeIntLE(out, 0)
    writeIntLE(out, 0)
    writeIntLE(out, stringsOffset)
    writeIntLE(out, 0)
    offsets.forEach { writeIntLE(out, it) }
    out.write(stringData.toByteArray())
    return out.toByteArray()
  }

  private fun writeIntLE(out: java.io.ByteArrayOutputStream, v: Int) {
    out.write(v and 0xFF)
    out.write((v ushr 8) and 0xFF)
    out.write((v ushr 16) and 0xFF)
    out.write((v ushr 24) and 0xFF)
  }

  private fun writeShortLE(out: java.io.ByteArrayOutputStream, v: Int) {
    out.write(v and 0xFF)
    out.write((v ushr 8) and 0xFF)
  }
}
