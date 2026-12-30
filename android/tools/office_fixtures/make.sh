#!/bin/sh
# Regenerates the extra Office test fixtures (app/src/test/resources/office/).
# Needs python3 with python-docx, openpyxl, python-pptx and Pillow, and LibreOffice (soffice) on PATH.
# The XLSX goes through LibreOffice once so its formulas carry stored results (openpyxl writes none).
# Usage: sh tools/office_fixtures/make.sh <output folder>
set -e
OUT="${1:?usage: make.sh <output folder>}"
HERE="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$OUT" "$OUT/.lo"
python3 "$HERE/mkdocx.py" "$OUT/long_report.docx"
python3 "$HERE/mkpptx.py" "$OUT/rich_deck.pptx"
python3 "$HERE/mkxlsx.py" "$OUT/.lo/wide_report.xlsx"
soffice --headless --convert-to xlsx --outdir "$OUT" "$OUT/.lo/wide_report.xlsx" >/dev/null
rm -r "$OUT/.lo"
echo "written to $OUT"
