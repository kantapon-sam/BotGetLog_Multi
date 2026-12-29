"""Fill missing cmdSet cells from a verified release. Check only unless --apply."""
import argparse
from contextlib import ExitStack
from copy import copy
from io import BytesIO
import os
from pathlib import Path
import re
import shutil
import tempfile
from xml.etree import ElementTree as ET
from xml.dom import minidom
from zipfile import ZipFile

MAIN = '{http://schemas.openxmlformats.org/spreadsheetml/2006/main}'
RID = '{http://schemas.openxmlformats.org/officeDocument/2006/relationships}id'
NAME = 'UserInterface_Input.xlsx'


def require(ok, message):
    if not ok:
        raise ValueError(message)


def text(node):
    require(node is not None, 'Missing command text')
    return ''.join(t.text or '' for t in node.iter(MAIN + 't'))


def commands(book):
    require(len(book.namelist()) == len(set(book.namelist())), 'Duplicate workbook member')
    workbook = ET.fromstring(book.read('xl/workbook.xml'))
    sheets = workbook.findall(MAIN + 'sheets/' + MAIN + 'sheet')
    sheet, = [s for s in sheets if s.get('name') == 'cmdSet']
    rels = ET.fromstring(book.read('xl/_rels/workbook.xml.rels'))
    rel, = [r for r in rels if r.get('Id') == sheet.attrib[RID]]
    member = rel.attrib['Target']
    if not member.startswith('/'):
        member = 'xl/' + member
    member = member.lstrip('/')
    require(re.fullmatch(r'xl/worksheets/sheet[0-9]+\.xml', member)
            and not rel.get('TargetMode'), 'Unexpected cmdSet relationship')
    root = ET.fromstring(book.read(member))
    require(root.tag == MAIN + 'worksheet' and root.find('.//' + MAIN + 'f') is None,
            'Expected a formula-free cmdSet worksheet')
    shared, values = None, {}
    for cell in root.iter(MAIN + 'c'):
        ref = cell.attrib['r']
        require(re.fullmatch('[A-Z]{1,3}[1-9][0-9]{0,6}', ref) and ref not in values,
                'Invalid or duplicate cell in cmdSet')
        kind = cell.get('t')
        raw = cell.findtext(MAIN + 'v')
        if kind == 'inlineStr' and cell.find(MAIN + 'is') is not None:
            value = text(cell.find(MAIN + 'is'))
        elif not raw:
            continue
        elif kind == 's' and raw.isdigit():
            if shared is None:
                shared = ET.fromstring(book.read('xl/sharedStrings.xml')).findall(MAIN + 'si')
            value = text(shared[int(raw)])
        else:
            raise ValueError('Expected plain text in cmdSet at ' + ref)
        if value.strip():
            require(not value.lstrip().startswith(('=', '+', '-', '@')), 'Formula-like command at ' + ref)
            values[ref] = value
    require(values and 'A1' in values, 'Empty cmdSet')
    return member, values


def add_missing_cells(payload, missing):
    # Keep the target's namespaces, column widths, styles and sheet settings.
    # Inline text needs no changes to the workbook's shared string table.
    def order(ref):
        letters, row = re.fullmatch('([A-Z]+)([0-9]+)', ref).groups()
        return int(row), len(letters), letters

    doc = minidom.parseString(payload)
    require(doc.documentElement.getAttribute('xmlns') == MAIN[1:-1], 'Unexpected worksheet namespace')
    data, = doc.getElementsByTagName('sheetData')
    rows = {int(r.getAttribute('r')): r for r in data.getElementsByTagName('row')}
    for ref in sorted(missing, key=order):
        number = order(ref)[0]
        if number not in rows:
            row = doc.createElement('row')
            row.setAttribute('r', str(number))
            data.insertBefore(row, rows.get(min((n for n in rows if n > number), default=None)))
            rows[number] = row
        row = rows[number]
        if row.hasAttribute('spans'):
            row.removeAttribute('spans')
        cells = row.getElementsByTagName('c')
        cell = next((c for c in cells if c.getAttribute('r') == ref), None)
        if cell is None:
            cell = doc.createElement('c')
            cell.setAttribute('r', ref)
            if cells and cells[-1].hasAttribute('s'):
                cell.setAttribute('s', cells[-1].getAttribute('s'))
            row.insertBefore(cell, next((c for c in cells if order(c.getAttribute('r')) > order(ref)), None))
        while cell.firstChild:
            cell.removeChild(cell.firstChild)
        cell.setAttribute('t', 'inlineStr')
        string = cell.appendChild(doc.createElement('is'))
        value = string.appendChild(doc.createElement('t'))
        value.setAttribute('xml:space', 'preserve')
        value.appendChild(doc.createTextNode(missing[ref]))
    # Include new columns even for readers that stop at the cached dimension.
    for dimension in doc.getElementsByTagName('dimension'):
        last = max(order(cell.getAttribute('r'))[1:] for cell in data.getElementsByTagName('c'))
        dimension.setAttribute('ref', 'A1:' + last[1] + str(max(rows)))
    return doc.toxml(encoding='utf-8')


def plan(original, approved):
    with ZipFile(BytesIO(original)) as old:
        member, existing = commands(old)
        conflicts = sorted(k for k, v in existing.items() if approved.get(k) != v)
        require(not conflicts, 'Local cmdSet differs at ' + ', '.join(conflicts[:10]))
        if existing == approved:
            return None
        output = BytesIO()
        with ZipFile(output, 'w') as new:
            new.comment = old.comment
            for entry in old.infolist():
                name = entry.filename
                payload = old.read(name)
                if name == member:
                    payload = add_missing_cells(payload, {k: v for k, v in approved.items() if k not in existing})
                new.writestr(copy(entry), payload)
        with ZipFile(output) as check:
            require(commands(check) == (member, approved), 'Invalid staged cmdSet')
            require(old.namelist() == check.namelist() and all(
                old.read(n) == check.read(n) for n in old.namelist() if n != member),
                'Unexpected workbook changes')
        return output.getvalue()


def replace(path, before, after):
    with tempfile.NamedTemporaryFile(dir=str(path.parent), delete=False) as tmp:
        scratch = Path(tmp.name)
        try:
            tmp.write(after)
            tmp.flush()
            os.fsync(tmp.fileno())
            tmp.close()
            shutil.copymode(str(path), str(scratch))
            require(not path.is_symlink() and path.read_bytes() == before, 'Workbook changed during sync')
            os.replace(str(scratch), str(path))
        finally:
            if scratch.exists():
                scratch.unlink()


def sync(template, dist, backup=None):
    paths = [dist / NAME, dist / 'defaults' / NAME]
    with ZipFile(str(template)) as source:
        _, approved = commands(source)
    with ExitStack() as locks:
        for path in paths:
            require(path.is_file() and not path.is_symlink() and not path.parent.is_symlink()
                    and not path.samefile(template), 'Expected a separate local workbook')
            if backup is not None:
                import fcntl  # POSIX record locks, compatible with Java FileChannel.lock()
                lock = locks.enter_context(open(str(path) + '.mutation.lock', 'ab'))
                fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB, 0, 0, os.SEEK_SET)
        pending = {}
        for path in paths:
            before = path.read_bytes()
            after = plan(before, approved)
            if after is not None:
                pending[path] = before, after
            print(path.relative_to(dist), 'needs update' if after else 'current', len(approved), 'cells')
        if not pending or backup is None:
            return
        require(dist.resolve() not in backup.resolve().parents, 'Backup must be outside dist')
        backup.mkdir(mode=0o700)
        for path, (before, _) in pending.items():
            saved = backup / ('active.xlsx' if path == paths[0] else 'defaults.xlsx')
            saved.write_bytes(before)
            require(saved.read_bytes() == before, 'Backup verification failed')
        done = []
        try:
            for path, (before, after) in pending.items():
                replace(path, before, after)
                done.append(path)
                require(path.read_bytes() == after, 'Installed workbook verification failed')
        except Exception:
            for path in reversed(done):
                before, after = pending[path]
                replace(path, after, before)
            raise
        print('Updated', len(done), 'workbook(s), backups in', backup)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--template', required=True, type=Path)
    parser.add_argument('--dist', required=True, type=Path)
    parser.add_argument('--backup-dir', type=Path, help='New private directory outside dist')
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    if args.apply != bool(args.backup_dir):
        parser.error('--apply and --backup-dir must be used together')
    sync(args.template, args.dist, args.backup_dir)
