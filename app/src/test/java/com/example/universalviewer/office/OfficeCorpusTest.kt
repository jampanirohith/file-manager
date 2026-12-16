package com.example.universalviewer.office

import com.example.universalviewer.io.BytesRandomAccess
import com.example.universalviewer.zip.ZipArchive
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Optional wide check: renders every document found in the folder named by the OFFICE_CORPUS environment variable (any mix of
 * docx/xlsx/pptx/odt/ods/odp and templates) and fails if the engine ever throws something other than a deliberate, typed
 * failure, or silently produces a page with no text at all for a document that contains text.
 *
 * Skipped when the variable is not set, so normal builds are unaffected. A per-file report is written to
 * build/office-corpus-report.txt.
 */
class OfficeCorpusTest {

    private val encoder = ImageEncoder { _, bytes -> if (bytes.size > 8) "data:image/png;base64,AAAA" else null }

    private fun visibleText(html: String): String =
        html.replace(Regex("(?s)<style.*?</style>"), " ").replace(Regex("(?s)<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()

    @Test fun everyDocumentRendersOrFailsInATypedWay() {
        val dir = System.getenv("OFFICE_CORPUS")
        assumeTrue("OFFICE_CORPUS not set", !dir.isNullOrBlank())
        val files = File(dir!!).walkTopDown().filter { it.isFile }.sortedBy { it.name }.toList()
        assumeTrue("no files in $dir", files.isNotEmpty())
        val report = StringBuilder()
        var ok = 0
        val problems = ArrayList<String>()
        for (f in files) {
            val ext = f.extension.lowercase().let { if (it == "ott") "odt" else if (it == "ots") "ods" else if (it == "otp") "odp" else if (it == "pot") "ppt" else it }
            try {
                val zip = ZipArchive.open(BytesRandomAccess(f.readBytes()), maxEntries = 100_000)
                val doc = OfficeEngine.open(ZipOfficePackage(zip), ext, encoder)
                var chars = 0
                for (layout in OfficeLayout.values()) {
                    val units = if (doc.kind == OfficeKind.DOCUMENT || (doc.kind == OfficeKind.SLIDES && layout == OfficeLayout.PAGE)) 1 else doc.unitCount
                    for (u in 0 until units) {
                        val html = doc.html(u, layout, OfficeTheme.LIGHT)
                        chars += visibleText(html).length
                    }
                }
                report.appendLine("OK    ${f.name}  kind=${doc.kind} units=${doc.unitCount} chars=$chars")
                if (chars == 0) problems += "${f.name}: rendered but no visible text"
                ok++
            } catch (e: OfficeEngine.UnsupportedFormat) {
                report.appendLine("UNSUP ${f.name}  ${e.message}")
            } catch (e: java.io.IOException) {
                report.appendLine("TYPED ${f.name}  ${e.javaClass.simpleName}: ${e.message}")
            } catch (t: Throwable) {
                report.appendLine("DEFECT ${f.name}  ${t.javaClass.name}: ${t.message}  @ ${t.stackTrace.firstOrNull { it.className.contains("universalviewer") }}")
                problems += "${f.name}: ${t.javaClass.simpleName}: ${t.message}"
            }
        }
        File("build").mkdirs()
        File("build/office-corpus-report.txt").writeText(report.toString())
        println("Office corpus: $ok of ${files.size} rendered; ${problems.size} problems")
        assertTrue("Problems:\n" + problems.joinToString("\n"), problems.isEmpty())
    }
}
