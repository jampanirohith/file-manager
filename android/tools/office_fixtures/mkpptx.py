import sys, io
from pptx import Presentation
from pptx.util import Inches, Pt, Emu
from pptx.dml.color import RGBColor
from pptx.chart.data import CategoryChartData
from pptx.enum.chart import XL_CHART_TYPE
from pptx.enum.shapes import MSO_SHAPE
from PIL import Image

prs = Presentation(); prs.slide_width = Inches(13.333); prs.slide_height = Inches(7.5)
def bg(slide, rgb):
    f = slide.background.fill; f.solid(); f.fore_color.rgb = RGBColor(*rgb)
s = prs.slides.add_slide(prs.slide_layouts[0]); bg(s, (0x1F, 0x4E, 0x79))
s.shapes.title.text = 'Annual Business Review 2026'; s.shapes.title.text_frame.paragraphs[0].font.color.rgb = RGBColor(255, 255, 255); s.shapes.title.text_frame.paragraphs[0].font.size = Pt(48)
s.placeholders[1].text = 'Finance and Operations'; s.placeholders[1].text_frame.paragraphs[0].font.color.rgb = RGBColor(0xDD, 0xE8, 0xF4)
s = prs.slides.add_slide(prs.slide_layouts[1]); s.shapes.title.text = 'Highlights'
tf = s.placeholders[1].text_frame; tf.text = 'Revenue grew 18% year over year'
for t in ['Three new regional offices opened in EMEA and APAC', 'Customer satisfaction reached an all time high of 94 percent', 'Operating margin improved by 2.3 points']:
    p = tf.add_paragraph(); p.text = t; p.level = 1 if 'margin' in t else 0
s = prs.slides.add_slide(prs.slide_layouts[5]); s.shapes.title.text = 'Quarterly revenue'
cd = CategoryChartData(); cd.categories = ['Q1', 'Q2', 'Q3', 'Q4']; cd.add_series('2025', (12.1, 13.4, 14.9, 16.2)); cd.add_series('2026', (14.2, 16.0, 17.3, 19.8))
s.shapes.add_chart(XL_CHART_TYPE.COLUMN_CLUSTERED, Inches(1), Inches(1.8), Inches(11), Inches(5), cd)
s = prs.slides.add_slide(prs.slide_layouts[5]); s.shapes.title.text = 'Regional table'
tb = s.shapes.add_table(5, 4, Inches(1), Inches(1.8), Inches(11), Inches(3)).table
for j, h in enumerate(['Region', 'Revenue', 'Growth', 'Owner']): tb.cell(0, j).text = h
rows = [('North America', '$42.1M', '+12%', 'A. Rivera'), ('EMEA', '$31.7M', '+21%', 'S. Okafor'), ('APAC', '$28.4M', '+25%', 'L. Tanaka'), ('LATAM', '$9.2M', '+9%', 'M. Duarte')]
for i, r in enumerate(rows, 1):
    for j, v in enumerate(r): tb.cell(i, j).text = v
s = prs.slides.add_slide(prs.slide_layouts[6])
img = Image.new('RGB', (800, 450), (30, 120, 200))
for x in range(800):
    for y in range(450): img.putpixel((x, y), (30 + x // 5, 120, 200 - y // 4))
bio = io.BytesIO(); img.save(bio, 'PNG'); bio.seek(0)
s.shapes.add_picture(bio, Inches(0.7), Inches(0.7), width=Inches(6))
sh = s.shapes.add_shape(MSO_SHAPE.ROUNDED_RECTANGLE, Inches(7.2), Inches(1), Inches(5.3), Inches(2)); sh.fill.solid(); sh.fill.fore_color.rgb = RGBColor(0xF4, 0xB1, 0x83); sh.text_frame.text = 'Key insight: APAC is now our fastest growing region'
sh2 = s.shapes.add_shape(MSO_SHAPE.OVAL, Inches(8), Inches(4), Inches(3), Inches(2.2)); sh2.fill.solid(); sh2.fill.fore_color.rgb = RGBColor(0x70, 0xAD, 0x47); sh2.text_frame.text = '94%'
s.notes_slide.notes_text_frame.text = 'Speaker notes: mention the pricing change.'
prs.save(sys.argv[1])
