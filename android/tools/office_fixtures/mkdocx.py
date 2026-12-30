import sys
from docx import Document
from docx.shared import Pt, Inches, RGBColor
from docx.enum.text import WD_BREAK
from docx.oxml.ns import qn
from docx.oxml import OxmlElement
from PIL import Image
import io, random

random.seed(4)
doc = Document()
sec = doc.sections[0]
sec.page_width = Inches(8.5); sec.page_height = Inches(11)
sec.left_margin = sec.right_margin = Inches(1); sec.top_margin = Inches(1); sec.bottom_margin = Inches(1)

def field(par, instr):
    r = par.add_run()
    b = OxmlElement('w:fldChar'); b.set(qn('w:fldCharType'), 'begin'); r._r.append(b)
    r2 = par.add_run(); it = OxmlElement('w:instrText'); it.set(qn('xml:space'), 'preserve'); it.text = instr; r2._r.append(it)
    r3 = par.add_run(); s = OxmlElement('w:fldChar'); s.set(qn('w:fldCharType'), 'separate'); r3._r.append(s)
    r4 = par.add_run('1')
    r5 = par.add_run(); e = OxmlElement('w:fldChar'); e.set(qn('w:fldCharType'), 'end'); r5._r.append(e)

hp = sec.header.paragraphs[0]; hp.text = 'Quarterly Operations Report  -  Confidential'
fp = sec.footer.paragraphs[0]; fp.text = 'Page '
field(fp, ' PAGE '); fp.add_run(' of '); field(fp, ' NUMPAGES ')

doc.core_properties.title = 'Quarterly Operations Report'
t = doc.add_heading('Quarterly Operations Report', 0)
doc.add_paragraph('Prepared for the leadership team. This document is generated to exercise the page layout of the viewer: headings, long paragraphs, lists, tables, pictures and explicit page breaks.')

lorem = ("Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt ut labore et dolore magna aliqua. "
 "Ut enim ad minim veniam, quis nostrud exercitation ullamco laboris nisi ut aliquip ex ea commodo consequat. Duis aute irure dolor in "
 "reprehenderit in voluptate velit esse cillum dolore eu fugiat nulla pariatur. Excepteur sint occaecat cupidatat non proident, sunt in culpa "
 "qui officia deserunt mollit anim id est laborum. ")
for h in range(1, 7):
    doc.add_heading(f'{h}. Section number {h}', 1)
    for k in range(4):
        p = doc.add_paragraph(lorem * random.randint(1, 3))
        p.paragraph_format.space_after = Pt(8)
        if k == 1:
            r = p.add_run(' Important bold remark here. '); r.bold = True
            r2 = p.add_run('And some superscript'); r2.font.superscript = True
            p.add_run(' then plain text again to follow.')
    if h == 2:
        for i in range(6): doc.add_paragraph(f'Bullet item {i+1} with a bit more text to make it wrap across the line if needed on small screens', style='List Bullet')
    if h == 3:
        tb = doc.add_table(rows=1, cols=4); tb.style = 'Light Grid Accent 1'
        for i, c in enumerate(['Region', 'Q1', 'Q2', 'Q3']): tb.rows[0].cells[i].text = c
        for i in range(45):
            row = tb.add_row().cells
            row[0].text = f'Region {i+1}'
            for j in range(1, 4): row[j].text = f'{random.randint(100, 9999):,}'
        doc.add_paragraph('Table 1: results by region.')
    if h == 4:
        img = Image.new('RGB', (640, 360), (60, 120, 200))
        for x in range(640):
            for y in range(0, 360, 4): img.putpixel((x, y), (255, 200, (x // 3) % 255))
        bio = io.BytesIO(); img.save(bio, 'PNG'); bio.seek(0)
        doc.add_picture(bio, width=Inches(5.5))
        doc.add_paragraph('Figure 1: a generated picture.')
    if h == 5:
        doc.add_paragraph().add_run().add_break(WD_BREAK.PAGE)
        doc.add_paragraph('This paragraph follows an explicit page break.')
doc.save(sys.argv[1])
