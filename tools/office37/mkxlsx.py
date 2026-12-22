import sys, datetime, random
from openpyxl import Workbook
from openpyxl.styles import Font, PatternFill, Alignment, Border, Side
from openpyxl.utils import get_column_letter
random.seed(7)
wb = Workbook()
ws = wb.active; ws.title = 'Sales 2026'
ws.merge_cells('A1:H1')
ws['A1'] = 'Regional Sales Report 2026'; ws['A1'].font = Font(name='Calibri', size=18, bold=True, color='FFFFFF'); ws['A1'].fill = PatternFill('solid', fgColor='1F4E79'); ws['A1'].alignment = Alignment(horizontal='center', vertical='center')
ws.row_dimensions[1].height = 34
ws['A2'] = 'Figures in USD unless stated. Prepared by the finance team for the quarterly review meeting - draft, not for distribution.'
ws['A2'].font = Font(name='Calibri', italic=True, color='555555')
hdr = ['ID', 'Customer', 'Region', 'Order date', 'Units', 'Unit price', 'Revenue', 'Margin %', 'Notes', 'Status']
for i, h in enumerate(hdr, 1):
    c = ws.cell(row=4, column=i, value=h); c.font = Font(name='Calibri', bold=True, color='FFFFFF'); c.fill = PatternFill('solid', fgColor='2E75B6'); c.alignment = Alignment(horizontal='center', vertical='center', wrap_text=True)
ws.row_dimensions[4].height = 30
names = ['Acme Corporation International', 'Globex Ltd', 'Initech', 'Umbrella Holdings', 'Hooli', 'Stark Industries', 'Wayne Enterprises', 'Soylent Foods', 'Wonka Confections', 'Cyberdyne Systems']
regions = ['North America', 'EMEA', 'APAC', 'LATAM']
notes = ['Renewal signed early', 'Awaiting purchase order from the customer procurement team before shipment can be released', '', '', 'Discount approved by regional director', '']
thin = Side(style='thin', color='D0D0D0')
for r in range(5, 65):
    ws.cell(r, 1, 1000 + r)
    ws.cell(r, 2, random.choice(names))
    ws.cell(r, 3, random.choice(regions))
    d = ws.cell(r, 4, datetime.date(2026, random.randint(1, 12), random.randint(1, 28))); d.number_format = 'dd-mmm-yyyy'
    ws.cell(r, 5, random.randint(1, 5000))
    p = ws.cell(r, 6, round(random.uniform(5, 2500), 2)); p.number_format = '"$"#,##0.00'
    rev = ws.cell(r, 7, f'=E{r}*F{r}'); rev.number_format = '"$"#,##0.00'
    m = ws.cell(r, 8, random.random() * 0.4); m.number_format = '0.0%'
    n = ws.cell(r, 9, random.choice(notes)); n.alignment = Alignment(wrap_text=True, vertical='top')
    ws.cell(r, 10, random.choice(['Open', 'Shipped', 'Closed']))
    if r % 2 == 0:
        for c in range(1, 11): ws.cell(r, c).fill = PatternFill('solid', fgColor='EEF4FB')
ws.cell(66, 1, 'Totals - all regions combined for the period').font = Font(name='Calibri', bold=True)
t = ws.cell(66, 7, '=SUM(G5:G64)'); t.number_format = '"$"#,##0.00'; t.font = Font(name='Calibri', bold=True)
widths = {'A': 8, 'B': 30, 'C': 15, 'D': 13, 'E': 8, 'F': 12, 'G': 14, 'H': 10, 'I': 34, 'J': 10}
for k, v in widths.items(): ws.column_dimensions[k].width = v
ws.freeze_panes = 'C5'

# sheet 2: default widths, long text and big numbers, no sizing at all (typical export)
w2 = wb.create_sheet('Export')
w2.append(['Product name', 'Description', 'SKU', 'Quantity on hand', 'Inventory value', 'Supplier', 'Last restocked'])
for i in range(1, 40):
    w2.append([f'Widget model {i} deluxe edition', 'Hand finished steel fitting with anti-corrosion coating, suitable for outdoor use', f'SKU-{100000+i}', random.randint(0, 99999), random.random() * 1e7, random.choice(names), datetime.date(2026, 5, random.randint(1, 28))])
for row in w2.iter_rows(min_row=2, min_col=5, max_col=5):
    for c in row: c.number_format = '#,##0.00'
for row in w2.iter_rows(min_row=2, min_col=7, max_col=7):
    for c in row: c.number_format = 'yyyy-mm-dd'
w2['A1'].font = Font(name='Calibri', bold=True)

# sheet 3: small plain table with a title that spills
w3 = wb.create_sheet('Summary')
w3['A1'] = 'Quarter summary: a title that is much longer than column A and runs over the empty cells beside it'; w3['A1'].font = Font(name='Calibri', bold=True, size=14)
w3.append([]); w3.append(['Quarter', 'Revenue', 'Cost', 'Profit'])
for q in range(1, 5): w3.append([f'Q{q}', 120000 * q, 80000 * q, 40000 * q])
wb.save(sys.argv[1])
