#!/usr/bin/env python3
"""Adds one file to an existing zip (APK) archive with a fixed reproducible timestamp.

Usage: scripts/add-to-zip.py <archive> <source-file> <name-in-archive>
"""

import sys
import zipfile

ZIP_EPOCH = (1980, 1, 1, 0, 0, 0)


def main(argv):
    if len(argv) != 4:
        print(__doc__.strip(), file=sys.stderr)
        return 2
    archive, source, name = argv[1], argv[2], argv[3]
    info = zipfile.ZipInfo(filename=name, date_time=ZIP_EPOCH)
    info.compress_type = zipfile.ZIP_DEFLATED
    info.external_attr = 0o644 << 16
    with open(source, "rb") as f:
        data = f.read()
    with zipfile.ZipFile(archive, "a", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr(info, data)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
