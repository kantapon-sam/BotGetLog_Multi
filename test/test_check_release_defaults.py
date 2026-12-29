import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "scripts/check_release_defaults.py"
TEMPLATE = ROOT / "defaults/release/UserInterface_Input.xlsx"
HEADER = "OLD Site,REF LOC_ID,New Site\n"
MARKER = "DO_NOT_PRINT_TEST_MARKER"


class ReleaseDefaultsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.workbook = Path(temp.name) / "template.xlsx"
        self.site = Path(temp.name) / "site.csv"
        with ZipFile(TEMPLATE) as archive:
            self.parts = {name: archive.read(name) for name in archive.namelist()}

    def run_check(self, success, *args):
        result = subprocess.run([sys.executable, "-B", str(SCRIPT), *args],
                                capture_output=True, text=True)
        self.assertNotIn(MARKER, result.stdout + result.stderr)
        self.assertEqual(result.returncode, 0 if success else 1)
        if not success:
            self.assertIn("Release blocked", result.stderr)

    def reject_change(self, part, before, after):
        content = self.parts.get(part, b"")
        self.assertIn(before, content)
        with ZipFile(self.workbook, "w") as archive:
            for name, data in self.parts.items():
                if name != part:
                    archive.writestr(name, data)
            archive.writestr(part, content.replace(before, after, 1))
        self.run_check(False, "--workbook", self.workbook)

    def test_public_defaults(self):
        self.run_check(True, "--site", TEMPLATE.with_name("NEW_Site.csv"))

    def test_reject_all_login_cells(self):
        for sheet, rows in [(1, (3, 4, 5, 6)), (3, (1, 2))]:
            for row in rows:
                with self.subTest(sheet=sheet, row=row):
                    cell = ('<c r="B%d" t="inlineStr"><is><t>%s</t></is></c>' %
                            (row, MARKER)).encode()
                    part = "xl/worksheets/sheet%d.xml" % sheet
                    start = self.parts[part].index(('<row r="%d"' % row).encode())
                    row_xml = self.parts[part][start:self.parts[part].index(b"</row>", start)]
                    self.reject_change(part, row_xml, row_xml + cell)

    def test_reject_device_rows(self):
        for sheet in (2, 4):
            self.reject_change("xl/worksheets/sheet%d.xml" % sheet, b"</sheetData>",
                               b'<row r="2"><c r="A2"><v>1</v></c></row></sheetData>')

    def test_reject_unsafe_content(self):
        self.reject_change("xl/workbook.xml", b"</sheets>", b'<sheet name="hidden"/></sheets>')
        self.reject_change("xl/worksheets/sheet5.xml", b"</c>", b"<f>1+1</f></c>")
        self.reject_change("xl/embeddings/hidden.xlsx", b"", MARKER.encode())
        self.reject_change("xl/_rels/workbook.xml.rels", b"<Relationship ",
                           b'<Relationship TargetMode="External" ')
        self.reject_change("xl/sharedStrings.xml", b"</sst>",
                           b"<si><t>" + MARKER.encode() + b"</t></si></sst>")
        self.reject_change("xl/worksheets/sheet1.xml", b"<worksheet", b"<" + MARKER.encode())

    def test_site_csv(self):
        self.site.write_text(HEADER + 'A,"location, one",B\n', encoding="utf-8-sig")
        self.run_check(True, "--site", self.site)
        for invalid in ["other,header,here\n", HEADER + "A,B\n", HEADER + "A,B,C,D\n",
                        HEADER + 'A,B," =' + MARKER + '"\n', HEADER + "A,@B,C\n"]:
            self.site.write_text(invalid, encoding="utf-8")
            self.run_check(False, "--site", self.site)


if __name__ == "__main__":
    unittest.main()
