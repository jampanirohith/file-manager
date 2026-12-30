package com.personalserver.app.office

/** A parsed Office / OpenDocument file that can render itself as HTML for the in-app viewer. */
abstract class OfficeDocument {
    abstract val kind: OfficeKind
    abstract val title: String
    /** Pages (1 for documents), slides or sheets. */
    abstract val unitCount: Int
    abstract fun unitName(index: Int): String

    /**
     * Full HTML page. DOCUMENT: unit is ignored. SLIDES: [OfficeLayout.PAGE] = every slide in a column, [OfficeLayout.ALT] =
     * only slide [unit]. SHEETS: sheet [unit]. With [fit] fixed-size layouts (printed pages, slides) are scaled to that screen.
     */
    abstract fun html(unit: Int, layout: OfficeLayout, theme: OfficeTheme, fit: Fit? = null): String

    /** Speaker notes for a slide, if any. */
    open fun notes(index: Int): String? = null

    /** Slides in a column: CSS pixels from the top of one slide to the top of the next, and the gap above the first. */
    open val slideStridePx: Double get() = 0.0
    open val slideTopPx: Double get() = 0.0

    /** Layout names for the dock's layout button, per kind. */
    open fun layoutLabel(layout: OfficeLayout): String = layout.label

    /** Short notes about what could not be shown faithfully (shown once, in the file information). */
    open val limitations: List<String> get() = emptyList()
}

object OfficeEngine {

    private val SUPPORTED = setOf("docx", "docm", "dotx", "dotm", "pptx", "pptm", "ppsx", "ppsm", "potx", "potm", "xlsx", "xlsm", "xltx", "xltm", "odt", "ott", "odm", "ods", "ots", "odp", "otp")

    /** Extensions the layout-preserving renderer can open. */
    fun supports(extension: String): Boolean = extension.lowercase() in SUPPORTED

    /** Opens [pkg] as whatever it really is: see [OfficeFormats.sniff]. [hint] is the extension chosen from the name / MIME type. */
    fun openSniffed(pkg: OfficePackage, hint: String, images: ImageEncoder): OfficeDocument =
        open(pkg, OfficeFormats.sniff(pkg, hint), images)

    class UnsupportedFormat(message: String) : java.io.IOException(message)

    /** A valid package with nothing to show (for example an OpenDocument style template with no body). */
    class EmptyDocument(message: String) : java.io.IOException(message)

    /** A part is beyond what can be shown safely (element count, size). */
    class TooLarge(message: String) : java.io.IOException(message)

    /** Opens by extension. Throws [UnsupportedFormat] for binary legacy formats and java.io.IOException for damaged files. */
    fun open(pkg: OfficePackage, extension: String, images: ImageEncoder): OfficeDocument {
        return when (extension.lowercase()) {
            "docx", "docm", "dotx", "dotm" -> DocxDocument(pkg, images)
            "pptx", "pptm", "ppsx", "ppsm", "potx", "potm" -> PptxDocument(pkg, images)
            "xlsx", "xlsm", "xltx", "xltm" -> XlsxDocument(pkg, images)
            "odt", "ott", "odm" -> OdtDocument(pkg, images)
            "ods", "ots" -> OdsDocument(pkg, images)
            "odp", "otp" -> OdpDocument(pkg, images)
            else -> throw UnsupportedFormat("This format cannot be displayed with its layout.")
        }
    }
}

private class DocxDocument(pkg: OfficePackage, images: ImageEncoder) : OfficeDocument() {
    private val r = DocxRenderer(pkg, images)
    override val kind = OfficeKind.DOCUMENT
    override val title: String get() = r.title
    override val unitCount = 1
    override fun unitName(index: Int) = r.title
    override fun html(unit: Int, layout: OfficeLayout, theme: OfficeTheme, fit: Fit?): String = r.render(theme, layout == OfficeLayout.ALT, fit)
    override fun layoutLabel(layout: OfficeLayout) = if (layout == OfficeLayout.ALT) "Reading layout" else "Page layout"
    override val limitations = listOf("Page breaks are worked out on this device with its own fonts, so they can fall in slightly different places than in Word. Documents with several text columns are shown as one sheet.")
}

private class PptxDocument(pkg: OfficePackage, images: ImageEncoder) : OfficeDocument() {
    private val r = PptxRenderer(pkg, images)
    override val kind = OfficeKind.SLIDES
    override val title: String get() = r.title
    override val unitCount: Int get() = r.slideCount
    override fun unitName(index: Int) = "Slide ${index + 1}"
    override fun html(unit: Int, layout: OfficeLayout, theme: OfficeTheme, fit: Fit?): String = r.render(theme, layout == OfficeLayout.PAGE, unit, fit)
    override fun notes(index: Int): String? = r.notes(index)
    override val slideStridePx: Double get() = r.strideValue
    override val slideTopPx: Double get() = r.topValue
    override fun layoutLabel(layout: OfficeLayout) = if (layout == OfficeLayout.ALT) "One slide at a time" else "All slides"
    override val limitations = listOf("Animations, transitions, videos and some effects are not shown.")
}

private class XlsxDocument(pkg: OfficePackage, images: ImageEncoder) : OfficeDocument() {
    private val r = XlsxReader(pkg, images)
    private val visible = r.sheets.indices.filter { !r.sheets[it].hidden }.ifEmpty { r.sheets.indices.toList() }
    override val kind = OfficeKind.SHEETS
    override val title: String get() = r.title
    override val unitCount: Int get() = visible.size
    override fun unitName(index: Int) = r.sheets[visible[index.coerceIn(0, visible.size - 1)]].name
    override fun html(unit: Int, layout: OfficeLayout, theme: OfficeTheme, fit: Fit?): String {
        val m = r.sheet(visible[unit.coerceIn(0, visible.size - 1)])
        return SheetHtml.render(m, theme, layout == OfficeLayout.ALT, m.name, fit)
    }
    override fun layoutLabel(layout: OfficeLayout) = if (layout == OfficeLayout.ALT) "Fit columns to width" else "Actual column widths"
    override val limitations = listOf("Formulas show their last saved result. Conditional formatting and sparklines are not shown.")
}

private class OdtDocument(pkg: OfficePackage, images: ImageEncoder) : OfficeDocument() {
    private val r = OdtRenderer(pkg, images)
    override val kind = OfficeKind.DOCUMENT
    override val title: String get() = r.title
    override val unitCount = 1
    override fun unitName(index: Int) = r.title
    override fun html(unit: Int, layout: OfficeLayout, theme: OfficeTheme, fit: Fit?): String = r.render(theme, layout == OfficeLayout.ALT, fit)
    override fun layoutLabel(layout: OfficeLayout) = if (layout == OfficeLayout.ALT) "Reading layout" else "Page layout"
    override val limitations = listOf("Page breaks are worked out on this device with its own fonts, so they can fall in slightly different places than in LibreOffice. Headers and footers are not shown, and embedded charts are shown as placeholders.")
}

private class OdsDocument(pkg: OfficePackage, images: ImageEncoder) : OfficeDocument() {
    private val r = OdsReader(pkg, images)
    override val kind = OfficeKind.SHEETS
    override val title = "Spreadsheet"
    override val unitCount: Int get() = r.count.coerceAtLeast(1)
    override fun unitName(index: Int) = r.names.getOrElse(index) { "Sheet" }
    override fun html(unit: Int, layout: OfficeLayout, theme: OfficeTheme, fit: Fit?): String {
        if (r.count == 0) return Html.page(title, theme, null, "", "<p style=\"padding:24px\">This spreadsheet has no sheets.</p>")
        val m = r.sheet(unit.coerceIn(0, r.count - 1))
        return SheetHtml.render(m, theme, layout == OfficeLayout.ALT, m.name, fit)
    }
    override fun layoutLabel(layout: OfficeLayout) = if (layout == OfficeLayout.ALT) "Fit columns to width" else "Actual column widths"
    override val limitations = listOf("Cells show their saved display text. Charts and conditional formatting are not shown.")
}

private class OdpDocument(pkg: OfficePackage, images: ImageEncoder) : OfficeDocument() {
    private val r = OdpRenderer(pkg, images)
    override val kind = OfficeKind.SLIDES
    override val title: String get() = r.title
    override val unitCount: Int get() = r.slideCount
    override fun unitName(index: Int) = "Slide ${index + 1}"
    override fun html(unit: Int, layout: OfficeLayout, theme: OfficeTheme, fit: Fit?): String = r.render(theme, layout == OfficeLayout.PAGE, unit, fit)
    override fun notes(index: Int): String? = r.notes(index)
    override val slideStridePx: Double get() = r.strideValue
    override val slideTopPx: Double get() = r.topValue
    override fun layoutLabel(layout: OfficeLayout) = if (layout == OfficeLayout.ALT) "One slide at a time" else "All slides"
    override val limitations = listOf("Animations, transitions and charts are not shown.")
}
