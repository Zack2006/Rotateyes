# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

"""Check APK ZIP data offsets and ELF load segments using only Python 3's standard library."""

import struct
import sys
import zipfile

PAGE = 16 * 1024
LOCAL_HEADER = struct.Struct("<4s4xH16xHH")  # signature, compression, name length, extra length


def check_elf(name, data):
    # Both Android ARM ABIs are little endian. ELF32 and ELF64 have different field offsets.
    if len(data) < 52 or data[:4] != b"\x7fELF" or data[4] not in (1, 2) or data[5] != 1:
        raise ValueError(f"{name}: invalid ELF identification")
    is64 = data[4] == 2
    table, = struct.unpack_from("<Q" if is64 else "<I", data, 32 if is64 else 28)
    stride, count = struct.unpack_from("<HH", data, 54 if is64 else 42)
    header = struct.Struct("<IIQQQQQQ" if is64 else "<IIIIIIII")
    if stride < header.size or table + stride * count > len(data):
        raise ValueError(f"{name}: invalid ELF program header table")

    has_load = False
    for i in range(count):
        fields = header.unpack_from(data, table + stride * i)
        if fields[0] != 1:  # PT_LOAD
            continue
        has_load = True
        offset, vaddr = fields[2:4] if is64 else fields[1:3]
        align = fields[-1]
        # Individual offsets may be nonzero within a page, but the two residues must match.
        if align < PAGE or align & (align - 1) or (vaddr - offset) % align:
            raise ValueError(
                f"{name}: PT_LOAD #{i} incompatible with 16 KiB pages "
                f"(align={align:#x}, offset={offset:#x}, vaddr={vaddr:#x})"
            )
    if not has_load:
        raise ValueError(f"{name}: no ELF load segments")


def check_apk(path):
    libraries = 0
    with open(path, "rb") as raw, zipfile.ZipFile(raw) as apk:
        for entry in apk.infolist():
            if entry.is_dir():
                continue
            name = entry.filename
            native = name.startswith("lib/") and name.endswith(".so")
            if entry.compress_type != zipfile.ZIP_STORED:
                if native:  # useLegacyPackaging=false requires direct mapping from the APK.
                    raise ValueError(f"{name}: native library is compressed")
                continue
            # ZIP central-directory extra data can differ from the local header's padding.
            raw.seek(entry.header_offset)
            sig, method, name_len, extra_len = LOCAL_HEADER.unpack(raw.read(LOCAL_HEADER.size))
            if sig != b"PK\x03\x04" or method != entry.compress_type:
                raise ValueError(f"{name}: invalid ZIP local header")
            offset = raw.tell() + name_len + extra_len
            required = PAGE if name.endswith(".so") else 4
            if offset % required:
                raise ValueError(f"{name}: ZIP data offset {offset} is not aligned to {required} bytes")
            if native:
                check_elf(name, apk.read(entry))
                libraries += 1
    if not libraries:
        raise ValueError("no native libraries")
    print(f"{path}: 16 KiB ZIP and ELF alignment verified for {libraries} native libraries")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: python3 scripts/check_apk_alignment.py APK")
    try:
        check_apk(sys.argv[1])
    except (OSError, ValueError, RuntimeError, struct.error, zipfile.BadZipFile) as error:
        sys.exit(f"{sys.argv[1]}: {error}")
