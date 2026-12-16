"""Generates the Office fixtures used by OfficeFixtureTest. Run: python3 make_fixtures.py <outdir>
Needs python-docx, openpyxl, python-pptx, Pillow and LibreOffice (soffice) on PATH."""
import sys, os, subprocess, shutil, datetime, io
from PIL import Image, ImageDraw
out = sys.argv[1]; os.makedirs(out, exist_ok=True)

def png(path, color=(123, 63, 204), size=(240, 140)):
    im = Image.new("RGB", size, color); d = ImageDraw.Draw(im); d.rectangle([10, 10, size[0]-10, size[1]-10], outline=(255, 255, 255), width=4); im.save(path)

png(f"{out}/_pic.png")

# ---- DOCX (python-docx: Word-flavoured XML) ----
from docx import Document
from docx.shared import Pt, Inches, RGBColor
from docx.enum.text import WD_BREAK
d = Document()
d.core_properties.title = "Quarterly Report"
d.add_heading("Quarterly Report", 0)
p = d.add_paragraph("Plain paragraph with ")
r = p.add_run("bold"); r.bold = True
p.add_run(", ")
r = p.add_run("italic"); r.italic = True
p.add_run(" and ")
r = p.add_run("red text"); r.font.color.rgb = RGBColor(0xC0, 0x00, 0x00)
d.add_heading("Lists", 1)
for t in ("First bullet", "Second bullet"): d.add_paragraph(t, style="List Bullet")
for t in ("Step one", "Step two", "Step three"): d.add_paragraph(t, style="List Number")
d.add_heading("Table", 1)
t = d.add_table(rows=3, cols=3); t.style = "Table Grid"
for i in range(3):
    for j in range(3): t.cell(i, j).text = f"R{i+1}C{j+1}"
t.cell(0, 0).merge(t.cell(0, 1))
d.add_heading("Picture", 1)
d.add_picture(f"{out}/_pic.png", width=Inches(2))
d.add_paragraph("Unicode: café, Ελληνικά, 日本語, emoji 🙂 and a <tag> & ampersand.")
d.sections[0].header.paragraphs[0].text = "Header text"
d.sections[0].footer.paragraphs[0].text = "Footer text"
d.add_paragraph().add_run().add_break(WD_BREAK.PAGE)
d.add_paragraph("Last page text")
d.save(f"{out}/report.docx")

# a docx with a hyperlink, footnote-ish text box is hard in python-docx; keep hyperlink via XML
from docx.oxml.shared import OxmlElement, qn
from docx.opc.constants import RELATIONSHIP_TYPE as RT
d2 = Document(); para = d2.add_paragraph("See ")
rid = d2.part.relate_to("https://example.org/", RT.HYPERLINK, is_external=True)
h = OxmlElement("w:hyperlink"); h.set(qn("r:id"), rid)
rr = OxmlElement("w:r"); tt = OxmlElement("w:t"); tt.text = "example link"; rr.append(tt); h.append(rr); para._p.append(h)
d2.save(f"{out}/link.docx")

# ---- XLSX (openpyxl, then LibreOffice recalculation so formulas carry cached values) ----
from openpyxl import Workbook
from openpyxl.styles import Font, PatternFill, Alignment
wb = Workbook(); ws = wb.active; ws.title = "Sales"
ws.append(["Region", "Units", "Price", "Total", "Date"])
rows = [("North", 10, 2.5, None, datetime.date(2026, 1, 5)), ("South", 7, 3.25, None, datetime.date(2026, 2, 9)), ("East", 12, 1.99, None, datetime.date(2026, 3, 14))]
for i, (a, b, c, _, e) in enumerate(rows, start=2):
    ws.append([a, b, c, f"=B{i}*C{i}", e])
ws.append(["Sum", "=SUM(B2:B4)", None, "=SUM(D2:D4)", None])
for c in ws[1]:
    c.font = Font(bold=True, color="FFFFFF"); c.fill = PatternFill("solid", fgColor="7B3FCC")
for r in range(2, 6): ws.cell(r, 3).number_format = '"$"#,##0.00'; ws.cell(r, 4).number_format = "#,##0.00"
for r in range(2, 5): ws.cell(r, 5).number_format = "yyyy-mm-dd"
ws.column_dimensions["A"].width = 18; ws.column_dimensions["E"].width = 14
ws.merge_cells("A7:C7"); ws["A7"] = "Merged note"; ws["A7"].alignment = Alignment(horizontal="center")
ws2 = wb.create_sheet("Notes"); ws2.append(["Item", "Done"]); ws2.append(["Ship", True]); ws2.append(["Café ☕", False])
ws3 = wb.create_sheet("Hidden"); ws3.append(["secret"]); ws3.sheet_state = "hidden"
wb.save(f"{out}/_sales_raw.xlsx")

# ---- PPTX (python-pptx) ----
from pptx import Presentation
from pptx.util import Inches as PI, Pt as PPt
prs = Presentation()
s = prs.slides.add_slide(prs.slide_layouts[0]); s.shapes.title.text = "Launch Plan"; s.placeholders[1].text = "Subtitle goes here"
s = prs.slides.add_slide(prs.slide_layouts[1]); s.shapes.title.text = "Agenda"
tf = s.placeholders[1].text_frame; tf.text = "Goals"
for t in ("Scope", "Timeline"): tf.add_paragraph().text = t
s.notes_slide.notes_text_frame.text = "Remember to mention the budget."
s = prs.slides.add_slide(prs.slide_layouts[5]); s.shapes.title.text = "Picture slide"
s.shapes.add_picture(f"{out}/_pic.png", PI(1), PI(2), width=PI(3))
tb = s.shapes.add_textbox(PI(5), PI(2), PI(3), PI(1)); tb.text_frame.text = "Text box"
rows, cols = 2, 2
tbl = s.shapes.add_table(rows, cols, PI(1), PI(4), PI(4), PI(1)).table
for i in range(rows):
    for j in range(cols): tbl.cell(i, j).text = f"T{i+1}{j+1}"
prs.save(f"{out}/deck.pptx")

# ---- LibreOffice: recalculated xlsx, Writer-flavoured docx, and ODF versions ----
def soffice(src, fmt, dest_dir):
    subprocess.run(["soffice", "--headless", "--norestore", "--convert-to", fmt, "--outdir", dest_dir, src], check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=180)
tmp = f"{out}/_lo"; os.makedirs(tmp, exist_ok=True)
soffice(f"{out}/_sales_raw.xlsx", "xlsx", tmp); shutil.move(f"{tmp}/_sales_raw.xlsx", f"{out}/sales.xlsx")
soffice(f"{out}/report.docx", "odt", tmp); shutil.move(f"{tmp}/report.odt", f"{out}/report.odt")
soffice(f"{out}/report.odt", "docx", tmp); shutil.move(f"{tmp}/report.docx", f"{out}/report_writer.docx")
soffice(f"{out}/sales.xlsx", "ods", tmp); shutil.move(f"{tmp}/sales.ods", f"{out}/sales.ods")
soffice(f"{out}/deck.pptx", "odp", tmp); shutil.move(f"{tmp}/deck.odp", f"{out}/deck.odp")
soffice(f"{out}/deck.odp", "pptx", tmp); shutil.move(f"{tmp}/deck.pptx", f"{out}/deck_impress.pptx")
for f in ("_pic.png", "_sales_raw.xlsx"): os.remove(f"{out}/{f}")
shutil.rmtree(tmp, ignore_errors=True)
print(sorted(os.listdir(out)))
