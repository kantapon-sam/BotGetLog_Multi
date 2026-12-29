import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'scripts'))
import sync_release_cmdset as tool


def fixture(path, extra='', marker='local'):
    with ZipFile(str(path), 'w') as z:
        ns = tool.MAIN[1:-1]
        rid = tool.RID[1:-3]
        z.writestr('xl/workbook.xml', f'<workbook xmlns="{ns}" xmlns:r="{rid}"><sheets>'
                   '<sheet name="cmdSet" r:id="rId7"/></sheets></workbook>')
        z.writestr('xl/_rels/workbook.xml.rels', '<Relationships><Relationship Id="rId7" '
                   'Target="worksheets/sheet7.xml"/></Relationships>')
        z.writestr('xl/sharedStrings.xml', f'<sst xmlns="{ns}"><si><t>name</t></si></sst>')
        z.writestr('xl/worksheets/sheet7.xml', f'<worksheet xmlns="{ns}"><dimension ref="A1:A1"/><sheetData>'
                   '<row r="1" ht="16.5"><c r="A1" t="s"><v>0</v></c>' + extra + '</row></sheetData></worksheet>')
        z.writestr('xl/worksheets/sheet1.xml', marker)


class SyncTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.dist, self.template, self.backup = root / 'dist', root / 'source.xlsx', root / 'backup'
        (self.dist / 'defaults').mkdir(parents=True)
        self.active = self.dist / tool.NAME
        self.defaults = self.dist / 'defaults' / tool.NAME
        fixture(self.active)
        fixture(self.defaults)
        fixture(self.template, '<c r="U1" t="inlineStr"><is><t>show &amp; test</t></is></c>', 'private')
        if os.name == 'nt':
            patch = mock.patch.dict(sys.modules, fcntl=mock.MagicMock())
            patch.start()
            self.addCleanup(patch.stop)

    def test_check_apply_and_repeat(self):
        before = self.active.read_bytes()
        tool.sync(self.template, self.dist)
        self.assertEqual(before, self.active.read_bytes())
        self.assertFalse(list(self.dist.rglob('*.lock')))
        tool.sync(self.template, self.dist, self.backup)
        self.assertEqual(before, (self.backup / 'active.xlsx').read_bytes())
        for path in (self.active, self.defaults):
            with ZipFile(str(path)) as book:
                self.assertEqual(tool.commands(book)[1], {'A1': 'name', 'U1': 'show & test'})
                self.assertEqual(book.read('xl/worksheets/sheet1.xml'), b'local')
                sheet = book.read('xl/worksheets/sheet7.xml')
                self.assertIn(b'ht="16.5"', sheet)
                self.assertIn(b'ref="A1:U1"', sheet)
        after = self.active.read_bytes()
        tool.sync(self.template, self.dist, self.backup)
        self.assertEqual(after, self.active.read_bytes())

    def test_preflight_rejects_local_edits_and_formulas(self):
        before = self.active.read_bytes()
        for cell in ('<c r="U1" t="inlineStr"><is><t>custom</t></is></c>', '<c r="U1"><f>1</f></c>'):
            fixture(self.defaults, cell)
            with self.assertRaises(ValueError):
                tool.sync(self.template, self.dist, self.backup)
            self.assertEqual(before, self.active.read_bytes())
            self.assertFalse(self.backup.exists())

    def test_rollback_if_second_workbook_changes(self):
        before = self.active.read_bytes()
        replace = tool.replace

        def concurrent_edit(path, old, new):
            if path == self.defaults:
                path.write_bytes(b'new local edit')
            replace(path, old, new)

        with mock.patch.object(tool, 'replace', concurrent_edit), self.assertRaises(ValueError):
            tool.sync(self.template, self.dist, self.backup)
        self.assertEqual(before, self.active.read_bytes())
        self.assertEqual(self.defaults.read_bytes(), b'new local edit')
