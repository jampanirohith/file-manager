package com.personalserver.app.scan

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.Result
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.GenericMultipleBarcodeReader

/** One code found in a picture: what kind it is (QR code, EAN-13 ...) and the text it holds. */
class ScanHit(val format: String, val text: String)

/**
 * Finds QR codes and barcodes in a picture's pixels with ZXing. It tries the picture as it is, then with light and dark swapped (some codes
 * are printed white on black), and reads every code in the picture, not only the first. Runs entirely on the phone; nothing is uploaded.
 * Pure Kotlin on ZXing, so it is unit tested with codes ZXing itself draws.
 */
object BarcodeScan {

    private val hints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to listOf(
            BarcodeFormat.QR_CODE, BarcodeFormat.AZTEC, BarcodeFormat.DATA_MATRIX, BarcodeFormat.PDF_417,
            BarcodeFormat.EAN_13, BarcodeFormat.EAN_8, BarcodeFormat.UPC_A, BarcodeFormat.UPC_E,
            BarcodeFormat.CODE_128, BarcodeFormat.CODE_39, BarcodeFormat.CODE_93, BarcodeFormat.ITF, BarcodeFormat.CODABAR
        )
    )

    /** Every code in [pixels] (ARGB, row by row, [width] by [height]); empty when there is none. */
    fun find(pixels: IntArray, width: Int, height: Int): List<ScanHit> {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return emptyList()
        val source: LuminanceSource = RGBLuminanceSource(width, height, pixels)
        var results = read(source)
        if (results.isEmpty()) results = read(source.invert())
        // The same code twice (both readers can report it) is shown once.
        val seen = LinkedHashSet<String>()
        return results.mapNotNull { r -> if (seen.add(r.barcodeFormat.name + "|" + r.text)) ScanHit(name(r.barcodeFormat), r.text) else null }
    }

    private fun read(source: LuminanceSource): List<Result> {
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        return try {
            GenericMultipleBarcodeReader(MultiFormatReader()).decodeMultiple(bitmap, hints).toList()
        } catch (_: NotFoundException) {
            single(bitmap)
        } catch (_: ReaderException) {
            single(bitmap)
        }
    }

    private fun single(bitmap: BinaryBitmap): List<Result> = try { listOf(MultiFormatReader().decode(bitmap, hints)) } catch (_: ReaderException) { emptyList() }

    fun name(format: BarcodeFormat): String = when (format) {
        BarcodeFormat.QR_CODE -> "QR code"
        BarcodeFormat.AZTEC -> "Aztec code"
        BarcodeFormat.DATA_MATRIX -> "Data Matrix"
        BarcodeFormat.PDF_417 -> "PDF417"
        BarcodeFormat.EAN_13 -> "EAN-13 barcode"
        BarcodeFormat.EAN_8 -> "EAN-8 barcode"
        BarcodeFormat.UPC_A -> "UPC-A barcode"
        BarcodeFormat.UPC_E -> "UPC-E barcode"
        BarcodeFormat.CODE_128 -> "Code 128 barcode"
        BarcodeFormat.CODE_39 -> "Code 39 barcode"
        BarcodeFormat.CODE_93 -> "Code 93 barcode"
        BarcodeFormat.ITF -> "ITF barcode"
        BarcodeFormat.CODABAR -> "Codabar barcode"
        else -> format.name.lowercase().replace('_', ' ')
    }
}

/** What the text of a code means, so the right action can be offered. Nothing is ever opened by itself. */
sealed class ScanContent {
    abstract val label: String
    class Link(val url: String) : ScanContent() { override val label get() = "Web address" }
    class Phone(val number: String) : ScanContent() { override val label get() = "Phone number" }
    class Email(val address: String, val raw: String) : ScanContent() { override val label get() = "Email" }
    class Sms(val number: String, val body: String?) : ScanContent() { override val label get() = "Text message" }
    class Place(val raw: String) : ScanContent() { override val label get() = "Location" }
    class Wifi(val ssid: String, val password: String?, val security: String, val hidden: Boolean) : ScanContent() { override val label get() = "Wi-Fi network" }
    class Contact(val raw: String) : ScanContent() { override val label get() = "Contact" }
    class Plain(val text: String) : ScanContent() { override val label get() = "Text" }

    companion object {
        /** Works out what [text] is. Only web addresses of http and https count as links; any other scheme stays plain text. */
        fun classify(text: String): ScanContent {
            val t = text.trim()
            val lower = t.lowercase()
            return when {
                lower.startsWith("http://") || lower.startsWith("https://") -> if (t.contains(' ') || t.contains('\n')) Plain(t) else Link(t)
                lower.startsWith("tel:") -> Phone(t.substring(4).trim())
                lower.startsWith("mailto:") -> Email(t.substring(7).substringBefore('?').trim(), t)
                lower.startsWith("smsto:") || lower.startsWith("sms:") -> {
                    val rest = t.substring(t.indexOf(':') + 1)
                    Sms(rest.substringBefore(':').substringBefore('?').trim(), if (rest.contains(':')) rest.substringAfter(':') else null)
                }
                lower.startsWith("geo:") -> Place(t)
                lower.startsWith("wifi:") -> wifi(t) ?: Plain(t)
                lower.startsWith("begin:vcard") || lower.startsWith("mecard:") -> Contact(t)
                else -> Plain(t)
            }
        }

        /** `WIFI:T:WPA;S:name;P:secret;H:true;;` with `\` escaping `;` `,` `:` and `\`. */
        fun wifi(text: String): Wifi? {
            val body = text.substring(5)
            val fields = HashMap<String, String>()
            val cur = StringBuilder()
            var key: String? = null
            var i = 0
            fun flush() { val k = key; if (k != null) fields[k.uppercase()] = cur.toString(); key = null; cur.setLength(0) }
            while (i < body.length) {
                val c = body[i]
                when {
                    c == '\\' && i + 1 < body.length -> { cur.append(body[i + 1]); i++ }
                    c == ':' && key == null -> { key = cur.toString(); cur.setLength(0) }
                    c == ';' -> flush()
                    else -> cur.append(c)
                }
                i++
            }
            flush()
            val ssid = fields["S"] ?: return null
            val security = (fields["T"] ?: "nopass").ifBlank { "nopass" }
            return Wifi(ssid, fields["P"]?.takeIf { it.isNotEmpty() }, security, fields["H"].equals("true", ignoreCase = true))
        }
    }
}
