package com.tsc.flashcard.util

import android.graphics.BitmapFactory
import android.util.Xml
import com.tsc.flashcard.data.FlashCard
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin .xlsx reader and writer (no heavy Apache POI dependencies).
 * Supports Part, No., Question, Answer(A), Level (L1..L4), Answer(B), Selected,
 * AND embedded worksheet images on BOTH import and export (e.g. Part 7 4-panel picture questions).
 */
object XlsxHelper {

    private data class ExportImage(
        val index: Int,          // 1-based media index
        val row1Based: Int,      // 1-based Excel row (data starts at row 2)
        val ext: String,         // "png" or "jpg"
        val bytes: ByteArray,
        val cxEmu: Long,
        val cyEmu: Long
    )

    fun readCards(inputStream: InputStream, imageDir: File? = null): List<FlashCard> {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(inputStream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val baos = ByteArrayOutputStream()
                    zis.copyTo(baos)
                    entries[entry.name] = baos.toByteArray()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val sharedStrings = entries["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) } ?: emptyList()
        val sheetBytes = entries["xl/worksheets/sheet1.xml"]
            ?: entries.entries.firstOrNull { it.key.startsWith("xl/worksheets/sheet") && it.key.endsWith(".xml") }?.value
            ?: return emptyList()

        // Extract row -> media path mapping from xl/drawings/drawing*.xml & _rels
        val rowToMediaPath = if (imageDir != null) extractRowImageMap(entries) else emptyMap()

        val rawRows = parseSheetRows(sheetBytes, sharedStrings)
        if (rawRows.isEmpty()) return emptyList()

        var startRowIdx = 0
        var colPart = 0
        var colNo = 1
        var colQuestion = 2
        var colAnswerA = 3
        var colLevel = 4
        var colAnswerB = -1
        var colSelected = -1

        val firstRow = rawRows[0].second
        val headerLower = firstRow.mapValues { it.value.trim().lowercase() }
        val looksLikeHeader = headerLower.values.any {
            it == "part" || it == "question" || it.startsWith("answer") || it.contains("문제") || it.contains("답안")
        }
        if (looksLikeHeader) {
            startRowIdx = 1
            headerLower.forEach { (idx, name) ->
                val compact = name.replace(" ", "").replace("_", "")
                when {
                    compact == "part" || compact.contains("파트") -> colPart = idx
                    compact == "no." || compact == "no" || compact.contains("번호") -> colNo = idx
                    compact == "question" || compact.contains("문제") -> colQuestion = idx
                    compact == "answer(b)" || compact == "answerb" || compact == "답안(b)" || compact == "답안b" || compact == "b" -> colAnswerB = idx
                    compact == "answer(a)" || compact == "answera" || compact == "answer" || compact == "답안(a)" || compact == "답안a" || compact == "답안" || compact == "a" -> colAnswerA = idx
                    compact == "level" || compact.contains("레벨") -> colLevel = idx
                    compact == "selected" || compact == "choice" || compact.contains("선택") -> colSelected = idx
                }
            }
        }

        if (imageDir != null && !imageDir.exists()) {
            imageDir.mkdirs()
        }

        val cards = mutableListOf<FlashCard>()
        for (i in startRowIdx until rawRows.size) {
            val (excelRowNum, row) = rawRows[i]
            val q = row[colQuestion]?.trim().orEmpty()
            val a = row[colAnswerA]?.trim().orEmpty()
            val b = if (colAnswerB >= 0) row[colAnswerB]?.trim().orEmpty() else ""
            val mediaPath = rowToMediaPath[excelRowNum]
            if (q.isEmpty() && a.isEmpty() && b.isEmpty() && mediaPath == null) continue

            val part = parseIntFlexible(row[colPart], defaultVal = 3)
            val no = parseIntFlexible(row[colNo], defaultVal = cards.size + 1)
            val level = parseLevel(row[colLevel])
            val selRaw = if (colSelected >= 0) row[colSelected]?.trim()?.uppercase().orEmpty() else "A"
            val selected = if (selRaw == "B" && b.isNotBlank()) "B" else "A"

            var savedImgName = ""
            if (mediaPath != null && imageDir != null) {
                val imgBytes = entries[mediaPath]
                if (imgBytes != null && imgBytes.isNotEmpty()) {
                    val ext = mediaPath.substringAfterLast('.', "png").lowercase()
                    val shortId = UUID.randomUUID().toString().substring(0, 8)
                    val fileName = "img_p${part}_n${no}_$shortId.$ext"
                    try {
                        File(imageDir, fileName).writeBytes(imgBytes)
                        savedImgName = fileName
                    } catch (_: Exception) {
                    }
                }
            }

            cards.add(
                FlashCard(
                    part = part,
                    no = no,
                    question = q,
                    answer = a,
                    level = level,
                    answerB = b,
                    selectedAnswer = selected,
                    imageFile = savedImgName
                )
            )
        }
        return cards
    }

    /**
     * Parses xl/drawings/drawing*.xml and its .rels to map 1-based Excel row numbers
     * to embedded image ZIP entry paths (e.g. "xl/media/image1.png").
     */
    private fun extractRowImageMap(entries: Map<String, ByteArray>): Map<Int, String> {
        val result = mutableMapOf<Int, String>()
        val drawingEntries = entries.keys.filter {
            it.startsWith("xl/drawings/drawing") && it.endsWith(".xml")
        }
        for (drawingPath in drawingEntries) {
            val fileName = drawingPath.substringAfterLast('/')
            val relsPath = "xl/drawings/_rels/$fileName.rels"
            val relsBytes = entries[relsPath] ?: continue
            val rIdToMedia = parseDrawingRels(relsBytes)
            val drawingBytes = entries[drawingPath] ?: continue
            val rowToRId = parseDrawingAnchors(drawingBytes)
            for ((row1Based, rId) in rowToRId) {
                val mediaPath = rIdToMedia[rId]
                if (mediaPath != null) {
                    result[row1Based] = mediaPath
                }
            }
        }
        return result
    }

    private fun parseDrawingRels(bytes: ByteArray): Map<String, String> {
        val map = mutableMapOf<String, String>()
        try {
            val parser = Xml.newPullParser()
            parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name.endsWith("Relationship")) {
                    val id = parser.getAttributeValue(null, "Id") ?: ""
                    val target = parser.getAttributeValue(null, "Target") ?: ""
                    if (id.isNotEmpty() && target.isNotEmpty()) {
                        val normalized = when {
                            target.startsWith("/") -> target.removePrefix("/")
                            target.startsWith("../") -> "xl/" + target.removePrefix("../")
                            else -> "xl/drawings/$target"
                        }
                        map[id] = normalized
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {
        }
        return map
    }

    private fun parseDrawingAnchors(bytes: ByteArray): Map<Int, String> {
        val map = mutableMapOf<Int, String>()
        try {
            val parser = Xml.newPullParser()
            parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
            var inAnchor = false
            var inFrom = false
            var inRow = false
            var currentRow0 = -1
            var currentRId = ""
            val textBuf = StringBuilder()

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name
                        when {
                            name.endsWith("oneCellAnchor") || name.endsWith("twoCellAnchor") -> {
                                inAnchor = true
                                currentRow0 = -1
                                currentRId = ""
                            }
                            inAnchor && name.endsWith("from") -> inFrom = true
                            inAnchor && inFrom && name.endsWith("row") -> {
                                inRow = true
                                textBuf.setLength(0)
                            }
                            inAnchor && name.endsWith("blip") -> {
                                for (idx in 0 until parser.attributeCount) {
                                    if (parser.getAttributeName(idx).endsWith("embed")) {
                                        currentRId = parser.getAttributeValue(idx) ?: ""
                                        break
                                    }
                                }
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inRow) textBuf.append(parser.text)
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name
                        when {
                            inRow && name.endsWith("row") -> {
                                currentRow0 = textBuf.toString().trim().toIntOrNull() ?: -1
                                inRow = false
                            }
                            inFrom && name.endsWith("from") -> inFrom = false
                            inAnchor && (name.endsWith("oneCellAnchor") || name.endsWith("twoCellAnchor")) -> {
                                if (currentRow0 >= 0 && currentRId.isNotEmpty()) {
                                    map[currentRow0 + 1] = currentRId // 0-based -> 1-based Excel row
                                }
                                inAnchor = false
                            }
                        }
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {
        }
        return map
    }

    private fun parseIntFlexible(raw: String?, defaultVal: Int): Int {
        if (raw.isNullOrBlank()) return defaultVal
        val cleaned = raw.trim().replace(Regex("[^0-9.]"), "")
        return cleaned.toDoubleOrNull()?.toInt() ?: defaultVal
    }

    private fun parseLevel(raw: String?): Int {
        if (raw.isNullOrBlank()) return 1
        val num = raw.trim().uppercase().removePrefix("L").toDoubleOrNull()?.toInt() ?: 1
        return num.coerceIn(1, 4)
    }

    private fun parseSharedStrings(bytes: ByteArray): List<String> {
        val result = mutableListOf<String>()
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
        var inSi = false
        var inT = false
        val sb = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "si" -> {
                            inSi = true
                            sb.setLength(0)
                        }
                        "t" -> if (inSi) inT = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inSi && inT) sb.append(parser.text)
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "t" -> inT = false
                        "si" -> {
                            inSi = false
                            result.add(sb.toString())
                        }
                    }
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun parseSheetRows(bytes: ByteArray, sharedStrings: List<String>): List<Pair<Int, Map<Int, String>>> {
        val rows = mutableListOf<Pair<Int, Map<Int, String>>>()
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")

        var currentRow = mutableMapOf<Int, String>()
        var currentRowNum = 0
        var currentColIdx = -1
        var cellType = ""
        var inValue = false
        var inInlineT = false
        val cellText = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "row" -> {
                            currentRow = mutableMapOf()
                            currentRowNum = parser.getAttributeValue(null, "r")?.toIntOrNull() ?: (rows.size + 1)
                        }
                        "c" -> {
                            val ref = parser.getAttributeValue(null, "r") ?: ""
                            currentColIdx = colRefToIndex(ref)
                            cellType = parser.getAttributeValue(null, "t") ?: ""
                            cellText.setLength(0)
                        }
                        "v" -> inValue = true
                        "t" -> if (cellType == "inlineStr") inInlineT = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inValue || inInlineT) {
                        cellText.append(parser.text)
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "v" -> inValue = false
                        "t" -> inInlineT = false
                        "c" -> {
                            if (currentColIdx >= 0) {
                                val raw = cellText.toString()
                                val resolved = if (cellType == "s") {
                                    val idx = raw.trim().toIntOrNull()
                                    if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                                } else {
                                    raw
                                }
                                currentRow[currentColIdx] = resolved
                            }
                            currentColIdx = -1
                            cellType = ""
                        }
                        "row" -> {
                            if (currentRow.isNotEmpty()) {
                                rows.add(Pair(currentRowNum, currentRow))
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        return rows
    }

    private fun colRefToIndex(ref: String): Int {
        var col = 0
        for (ch in ref) {
            if (ch in 'A'..'Z') {
                col = col * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                col = col * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return col - 1
    }

    /**
     * Writes all cards to a valid OOXML .xlsx file, including embedded Part 7 images in Column C.
     * Returns the number of embedded images written.
     */
    fun writeCards(outputStream: OutputStream, cards: List<FlashCard>, imageDir: File? = null): Int {
        val exportImages = mutableListOf<ExportImage>()
        val imageRowSet = mutableSetOf<Int>()

        if (imageDir != null && imageDir.exists()) {
            var mediaIdx = 1
            cards.forEachIndexed { idx, card ->
                if (card.hasImage()) {
                    val file = File(imageDir, card.imageFile)
                    if (file.exists() && file.length() > 0L) {
                        try {
                            val bytes = file.readBytes()
                            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                            val origW = opts.outWidth.takeIf { it > 0 } ?: 480
                            val origH = opts.outHeight.takeIf { it > 0 } ?: 360

                            // Scale proportionally to fit cleanly inside Column C (~330x248 px)
                            val scale = minOf(330.0 / origW, 248.0 / origH)
                            val dispW = (origW * scale).toLong().coerceAtLeast(60L)
                            val dispH = (origH * scale).toLong().coerceAtLeast(60L)
                            val extRaw = file.extension.lowercase()
                            val ext = when {
                                extRaw == "jpg" || extRaw == "jpeg" -> "jpg"
                                else -> "png"
                            }
                            val excelRow = idx + 2
                            exportImages.add(
                                ExportImage(
                                    index = mediaIdx++,
                                    row1Based = excelRow,
                                    ext = ext,
                                    bytes = bytes,
                                    cxEmu = dispW * 9525L,
                                    cyEmu = dispH * 9525L
                                )
                            )
                            imageRowSet.add(excelRow)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        val hasImages = exportImages.isNotEmpty()
        ZipOutputStream(outputStream).use { zos ->
            putXml(zos, "[Content_Types].xml", buildContentTypesXml(hasImages))
            putXml(zos, "_rels/.rels", RELS_XML)
            putXml(zos, "xl/workbook.xml", WORKBOOK_XML)
            putXml(zos, "xl/_rels/workbook.xml.rels", WORKBOOK_RELS_XML)
            putXml(zos, "xl/styles.xml", STYLES_XML)
            putXml(zos, "xl/worksheets/sheet1.xml", buildSheetXml(cards, imageRowSet, hasImages))

            if (hasImages) {
                putXml(zos, "xl/worksheets/_rels/sheet1.xml.rels", SHEET1_RELS_XML)
                putXml(zos, "xl/drawings/drawing1.xml", buildDrawingXml(exportImages))
                putXml(zos, "xl/drawings/_rels/drawing1.xml.rels", buildDrawingRelsXml(exportImages))
                for (img in exportImages) {
                    putBytes(zos, "xl/media/image${img.index}.${img.ext}", img.bytes)
                }
            }
        }
        return exportImages.size
    }

    private fun putXml(zos: ZipOutputStream, name: String, xml: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(xml.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun putBytes(zos: ZipOutputStream, name: String, data: ByteArray) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(data)
        zos.closeEntry()
    }

    private fun escapeXml(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> if (ch.code >= 0x20 || ch == '\n' || ch == '\r' || ch == '\t') sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun buildSheetXml(cards: List<FlashCard>, imageRowSet: Set<Int>, hasImages: Boolean): String {
        val sb = StringBuilder(cards.size * 240 + 1024)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
        sb.append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" ")
        sb.append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">")
        sb.append("<cols>")
        sb.append("<col min=\"1\" max=\"1\" width=\"8\" customWidth=\"1\"/>")
        sb.append("<col min=\"2\" max=\"2\" width=\"8\" customWidth=\"1\"/>")
        sb.append("<col min=\"3\" max=\"3\" width=\"48\" customWidth=\"1\"/>")
        sb.append("<col min=\"4\" max=\"4\" width=\"65\" customWidth=\"1\"/>")
        sb.append("<col min=\"5\" max=\"5\" width=\"10\" customWidth=\"1\"/>")
        sb.append("<col min=\"6\" max=\"6\" width=\"65\" customWidth=\"1\"/>")
        sb.append("<col min=\"7\" max=\"7\" width=\"10\" customWidth=\"1\"/>")
        sb.append("</cols>")
        sb.append("<sheetData>")

        sb.append("<row r=\"1\" ht=\"26\" customHeight=\"1\">")
        sb.append(inlineCell("A1", "Part", 1))
        sb.append(inlineCell("B1", "No.", 1))
        sb.append(inlineCell("C1", "Question", 1))
        sb.append(inlineCell("D1", "Answer(A)", 1))
        sb.append(inlineCell("E1", "Level", 1))
        sb.append(inlineCell("F1", "Answer(B)", 1))
        sb.append(inlineCell("G1", "Selected", 1))
        sb.append("</row>")

        cards.forEachIndexed { idx, card ->
            val r = idx + 2
            val rowAttr = if (imageRowSet.contains(r)) " ht=\"205\" customHeight=\"1\"" else ""
            sb.append("<row r=\"$r\"$rowAttr>")
            sb.append("<c r=\"A$r\"><v>${card.part}</v></c>")
            sb.append("<c r=\"B$r\"><v>${card.no}</v></c>")
            sb.append(inlineCell("C$r", card.question, 0))
            sb.append(inlineCell("D$r", card.answer, 0))
            sb.append(inlineCell("E$r", card.levelLabel(), 0))
            sb.append(inlineCell("F$r", card.answerB, 0))
            sb.append(inlineCell("G$r", card.selectedAnswer, 0))
            sb.append("</row>")
        }

        sb.append("</sheetData>")
        if (hasImages) {
            sb.append("<drawing r:id=\"rId1\"/>")
        }
        sb.append("</worksheet>")
        return sb.toString()
    }

    private fun buildDrawingXml(images: List<ExportImage>): String {
        val sb = StringBuilder(images.size * 520 + 512)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
        sb.append("<xdr:wsDr xmlns:xdr=\"http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing\" ")
        sb.append("xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" ")
        sb.append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">")
        for (img in images) {
            val row0 = img.row1Based - 1
            val picId = img.index + 1
            sb.append("<xdr:oneCellAnchor>")
            sb.append("<xdr:from>")
            sb.append("<xdr:col>2</xdr:col><xdr:colOff>38100</xdr:colOff>")
            sb.append("<xdr:row>$row0</xdr:row><xdr:rowOff>38100</xdr:rowOff>")
            sb.append("</xdr:from>")
            sb.append("<xdr:ext cx=\"${img.cxEmu}\" cy=\"${img.cyEmu}\"/>")
            sb.append("<xdr:pic>")
            sb.append("<xdr:nvPicPr>")
            sb.append("<xdr:cNvPr id=\"$picId\" name=\"Picture ${img.index}\"/>")
            sb.append("<xdr:cNvPicPr><a:picLocks noChangeAspect=\"1\"/></xdr:cNvPicPr>")
            sb.append("</xdr:nvPicPr>")
            sb.append("<xdr:blipFill>")
            sb.append("<a:blip r:embed=\"rId${img.index}\"/>")
            sb.append("<a:stretch><a:fillRect/></a:stretch>")
            sb.append("</xdr:blipFill>")
            sb.append("<xdr:spPr>")
            sb.append("<a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"${img.cxEmu}\" cy=\"${img.cyEmu}\"/></a:xfrm>")
            sb.append("<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom>")
            sb.append("</xdr:spPr>")
            sb.append("</xdr:pic>")
            sb.append("<xdr:clientData/>")
            sb.append("</xdr:oneCellAnchor>")
        }
        sb.append("</xdr:wsDr>")
        return sb.toString()
    }

    private fun buildDrawingRelsXml(images: List<ExportImage>): String {
        val sb = StringBuilder(images.size * 140 + 256)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
        sb.append("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">")
        for (img in images) {
            sb.append("<Relationship Id=\"rId${img.index}\" ")
            sb.append("Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" ")
            sb.append("Target=\"../media/image${img.index}.${img.ext}\"/>")
        }
        sb.append("</Relationships>")
        return sb.toString()
    }

    private fun buildContentTypesXml(hasImages: Boolean): String {
        val extra = if (hasImages) {
            "<Default Extension=\"png\" ContentType=\"image/png\"/>" +
                "<Default Extension=\"jpg\" ContentType=\"image/jpeg\"/>" +
                "<Default Extension=\"jpeg\" ContentType=\"image/jpeg\"/>" +
                "<Override PartName=\"/xl/drawings/drawing1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.drawing+xml\"/>"
        } else {
            ""
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            extra +
            "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
            "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
            "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>" +
            "</Types>"
    }

    private fun inlineCell(ref: String, text: String, styleIdx: Int): String {
        val styleAttr = if (styleIdx > 0) " s=\"$styleIdx\"" else ""
        return "<c r=\"$ref\" t=\"inlineStr\"$styleAttr><is><t xml:space=\"preserve\">${escapeXml(text)}</t></is></c>"
    }

    private const val RELS_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
        "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>" +
        "</Relationships>"

    private const val WORKBOOK_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" " +
        "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" +
        "<sheets><sheet name=\"TSC\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"

    private const val WORKBOOK_RELS_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
        "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
        "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>" +
        "</Relationships>"

    private const val SHEET1_RELS_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
        "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/drawing\" Target=\"../drawings/drawing1.xml\"/>" +
        "</Relationships>"

    private const val STYLES_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
        "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">" +
        "<fonts count=\"2\">" +
        "<font><sz val=\"11\"/><name val=\"Calibri\"/></font>" +
        "<font><b/><sz val=\"11\"/><color rgb=\"FFFFFFFF\"/><name val=\"Calibri\"/></font>" +
        "</fonts>" +
        "<fills count=\"3\">" +
        "<fill><patternFill patternType=\"none\"/></fill>" +
        "<fill><patternFill patternType=\"gray125\"/></fill>" +
        "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF1E3A5F\"/></patternFill></fill>" +
        "</fills>" +
        "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>" +
        "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>" +
        "<cellXfs count=\"2\">" +
        "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"><alignment wrapText=\"1\" vertical=\"top\"/></xf>" +
        "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\"><alignment vertical=\"center\"/></xf>" +
        "</cellXfs>" +
        "</styleSheet>"
}
