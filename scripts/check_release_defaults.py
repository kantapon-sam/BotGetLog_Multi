"""Fail closed on unsafe public Bot defaults. Never echo input data or parser errors."""
import argparse
import csv
from pathlib import Path
import sys
from xml.etree import ElementTree as ET
from zipfile import ZipFile


TEMPLATE = Path(__file__).resolve().parents[1] / "defaults/release/UserInterface_Input.xlsx"
SHEETS = ("_setting_TRUE", "deviceList_TRUE", "_setting_DTAC", "deviceList_DTAC", "cmdSet")
SHEET_FILES = tuple("xl/worksheets/sheet%d.xml" % i for i in range(1, 6))
PARTS = {"[Content_Types].xml", "_rels/.rels", "docProps/app.xml", "docProps/core.xml",
         "xl/sharedStrings.xml", "xl/styles.xml", "xl/theme/theme1.xml",
         "xl/workbook.xml", "xl/_rels/workbook.xml.rels", *SHEET_FILES}
RID = "{http://schemas.openxmlformats.org/officeDocument/2006/relationships}id"
COMMON = ("deviceSelectMode", "deviceRowStart", "deviceRowEnd", "threadPoolSize")
# The shipped header contains cmdSet-10 twice (N1 and O1).
DEVICE_HEADER = ["run", "group", "device-name", "loopback-ip"] + [
    "cmdset-%d" % i for i in (*range(1, 11), 10)]
AUTH = {"_setting_TRUE": ("gatewayHost", "gatewayPort", "gatewayUsername", "gatewayPassword",
                           "cllsUsername", "cllsPassword"),
        "_setting_DTAC": ("Username", "Password")}


class UnsafeDefault(Exception):
    pass


def require(condition, message):
    if not condition:
        raise UnsafeDefault(message)


def check_settings(name, cells):
    keys = {ref[1:]: value.strip() for ref, value in cells.items() if ref.startswith("A")}
    allowed = AUTH[name] + COMMON
    require(len(keys) == len(allowed) and set(keys.values()) == set(allowed),
            "Unexpected settings keys")
    require(set(cells) <= {col + row for col in "AB" for row in keys},
            "Unexpected settings cells")
    for row, key in keys.items():
        value = cells.get("B" + row, "")
        if key == "deviceSelectMode":
            require(value == "Manual", "Unexpected selection mode")
        elif key == "gatewayPort" or key in COMMON:
            require(value.isascii() and value.isdigit(), "Expected a numeric setting")
        else:
            require(not value, "Gateway host and all login fields must be empty")


def check_workbook(path):
    # Only the reviewed XLSX layout is supported. Reject hidden extra parts, macros,
    # embedded documents, external links and duplicate ZIP entries.
    with ZipFile(path) as archive:
        require(len(archive.namelist()) == len(PARTS) and set(archive.namelist()) == PARTS,
                "Unexpected workbook parts")
        require(sum(i.file_size for i in archive.infolist()) <= 4 * 1024 * 1024,
                "Oversized template")
        roots = {part: ET.fromstring(archive.read(part)) for part in PARTS}
    for root in roots.values():
        for elem in root.iter():
            require(elem.tag.split("}")[-1] not in
                    {"f", "formula", "formula1", "formula2", "definedName", "externalReference"}
                    and elem.get("TargetMode", "Internal") == "Internal",
                    "Unexpected formula or external link")
    rels = {e.get("Id"): e.get("Target") for e in roots["xl/_rels/workbook.xml.rels"]}
    sheets = roots["xl/workbook.xml"].findall(".//{*}sheet")
    require(tuple(s.get("name") for s in sheets) == SHEETS and
            tuple("xl/" + rels[s.get(RID)] for s in sheets) == SHEET_FILES,
            "Unexpected sheet names or relationships")
    strings = ["".join(item.itertext()) for item in roots["xl/sharedStrings.xml"]]
    used = set()
    for name, part in zip(SHEETS, SHEET_FILES):
        cells = {}
        for cell in roots[part].findall(".//{*}c"):
            ref = cell.attrib["r"]
            require(ref not in cells, "Duplicate cell")
            value = "".join(cell.itertext())
            if cell.get("t") == "s":
                index = int(value)
                used.add(index)
                value = strings[index]
            cells[ref] = value
        if name in AUTH:
            check_settings(name, cells)
        elif name.startswith("deviceList"):
            require(len(roots[part].findall(".//{*}row")) == 1 and len(cells) == len(DEVICE_HEADER)
                    and [cells.get(c + "1", "").lower() for c in "ABCDEFGHIJKLMNO"] == DEVICE_HEADER,
                    "Device lists must contain only the header")
    require(used == set(range(len(strings))), "Unreferenced workbook strings")


def check_site(path):
    with path.open(encoding="utf-8-sig", newline="") as stream:
        rows = csv.reader(stream, strict=True)
        require(next(rows, None) == ["OLD Site", "REF LOC_ID", "New Site"], "Invalid CSV header")
        for row in rows:
            require(len(row) == 3 and not any(s.lstrip().startswith(("=", "+", "-", "@")) for s in row),
                    "Unexpected CSV columns or formula")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workbook", type=Path, default=TEMPLATE)
    parser.add_argument("--site", type=Path)
    args = parser.parse_args()
    try:
        check_workbook(args.workbook)
        if args.site:
            check_site(args.site)
    except UnsafeDefault as exc:
        print("Release blocked:", exc, file=sys.stderr)
        return 1
    except Exception:
        print("Release blocked: unreadable or malformed defaults", file=sys.stderr)
        return 1
    print("Release defaults checked")
    return 0


if __name__ == "__main__":
    sys.exit(main())
