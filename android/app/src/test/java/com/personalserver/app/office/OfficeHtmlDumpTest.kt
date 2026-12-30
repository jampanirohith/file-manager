package com.personalserver.app.office

import com.personalserver.app.io.BytesRandomAccess
import com.personalserver.app.zip.ZipArchive
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Developer aid, not an assertion: with OFFICE_HTML_DUMP=<dir> set (and optionally OFFICE_DUMP_EXTRA=<file>,...), writes the HTML the viewer would load for every fixture so it can be
 * opened in a desktop browser at phone width and inspected. Skipped in normal runs.
 */
class OfficeHtmlDumpTest {
    @Test fun dumpFixtureHtml() {
        val dir = System.getenv("OFFICE_HTML_DUMP")
        assumeTrue("OFFICE_HTML_DUMP not set", !dir.isNullOrBlank())
        val out = File(dir!!).also { it.mkdirs() }
        val encoder = ImageEncoder { _, bytes -> if (bytes.size > 8) "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==" else null }
        val names = listOf("rich_deck.pptx", "wide_report.xlsx", "long_report.docx", "report.docx", "report_writer.docx", "report.odt", "sales.xlsx", "sales.ods", "deck.pptx", "deck_impress.pptx", "deck.odp")
        // OFFICE_DUMP_EXTRA=<file>[,<file>...] adds files from disk (a big or odd document under investigation)
        val extra = System.getenv("OFFICE_DUMP_EXTRA")?.split(',')?.filter { it.isNotBlank() }?.map { File(it) } ?: emptyList()
        for (name in names + extra.map { it.name }) {
            val bytes = extra.firstOrNull { it.name == name }?.readBytes() ?: javaClass.getResourceAsStream("/office/$name")!!.use { it.readBytes() }
            val zip = ZipArchive.open(BytesRandomAccess(bytes), maxEntries = 10_000)
            val doc = OfficeEngine.open(ZipOfficePackage(zip), name.substringAfterLast('.'), encoder)
            for (theme in listOf(OfficeTheme.LIGHT, OfficeTheme.DARK)) {
                val t = if (theme === OfficeTheme.LIGHT) "light" else "dark"
                // the screens the viewer scales to: a phone upright, a phone on its side, a tablet
                val screens = listOf("p360" to Fit(360, 690), "l780" to Fit(780, 330), "t900" to Fit(900, 1200))
                when (doc.kind) {
                    OfficeKind.DOCUMENT -> {
                        for ((tag, fit) in screens) File(out, "$name.page.$tag.$t.html").writeText(doc.html(0, OfficeLayout.PAGE, theme, fit))
                        File(out, "$name.page.$t.html").writeText(doc.html(0, OfficeLayout.PAGE, theme))
                        File(out, "$name.reflow.$t.html").writeText(doc.html(0, OfficeLayout.ALT, theme))
                    }
                    OfficeKind.SLIDES -> {
                        File(out, "$name.all.$t.html").writeText(doc.html(0, OfficeLayout.PAGE, theme))
                        File(out, "$name.one.$t.html").writeText(doc.html(1.coerceAtMost(doc.unitCount - 1), OfficeLayout.ALT, theme))
                        for ((tag, fit) in screens) File(out, "$name.one.$tag.$t.html").writeText(doc.html(1.coerceAtMost(doc.unitCount - 1), OfficeLayout.ALT, theme, fit))
                    }
                    OfficeKind.SHEETS -> {
                        for (u in 0 until doc.unitCount) File(out, "$name.sheet$u.$t.html").writeText(doc.html(u, OfficeLayout.PAGE, theme, Fit(360, 690)))
                        File(out, "$name.fit.$t.html").writeText(doc.html(0, OfficeLayout.ALT, theme))
                    }
                }
            }
        }
    }
}
