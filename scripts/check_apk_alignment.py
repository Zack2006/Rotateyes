# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

"""Check APK ZIP data offsets, ELF 16 KiB load segments, and optional ABI isolation."""

import argparse
import struct
import sys
import zipfile

PAGE = 16 * 1024
LOCAL_HEADER = struct.Struct("<4s4xH16xHH")  # signature, compression, name length, extra length
ABI_ELF_SPEC = {
    "arm64-v8a": (2, 183),    # ELFCLASS64, EM_AARCH64
    "armeabi-v7a": (1, 40),   # ELFCLASS32, EM_ARM
}


def check_elf(name, data, expected_abi=None):
    # Both Android ARM ABIs are little endian. ELF32 and ELF64 have different field offsets.
    if len(data) < 52 or data[:4] != b"\x7fELF" or data[4] not in (1, 2) or data[5] != 1:
        raise ValueError(f"{name}: invalid ELF identification")
    elf_class = data[4]
    e_machine, = struct.unpack_from("<H", data, 18)
    if expected_abi is not None:
        want_class, want_machine = ABI_ELF_SPEC[expected_abi]
        if elf_class != want_class or e_machine != want_machine:
            raise ValueError(
                f"{name}: ELF arch mismatch for {expected_abi} "
                f"(got class={elf_class} machine={e_machine}, expected class={want_class} machine={want_machine})"
            )
    is64 = elf_class == 2
    if is64 and len(data) < 64:
        raise ValueError(f"{name}: truncated ELF64 header")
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


def check_apk(path, expected_abi=None):
    if expected_abi is not None and expected_abi not in ABI_ELF_SPEC:
        raise ValueError(f"unsupported expected ABI: {expected_abi}")
    libraries = []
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
                parts = name.split("/")
                if len(parts) != 3:
                    raise ValueError(f"{name}: unexpected native library path layout")
                lib_abi = parts[1]
                if expected_abi is not None and lib_abi != expected_abi:
                    raise ValueError(f"{name}: cross-ABI contamination (expected only {expected_abi})")
                check_elf(name, apk.read(entry), expected_abi=expected_abi or (lib_abi if lib_abi in ABI_ELF_SPEC else None))
                libraries.append(name)
    if not libraries:
        raise ValueError("no native libraries")
    if expected_abi is not None:
        for req_lib in ("librotateyes_vision.so", "libtensorflowlite_jni.so"):
            expected_path = f"lib/{expected_abi}/{req_lib}"
            if expected_path not in libraries:
                raise ValueError(f"missing {expected_path}")
    abi_note = f" [{expected_abi}]" if expected_abi else ""
    print(f"{path}{abi_note}: 16 KiB ZIP and ELF alignment verified for {len(libraries)} native libraries")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Verify APK 16 KiB ZIP/ELF alignment and optional ABI isolation.")
    parser.add_argument("apk", help="Path to APK file")
    parser.add_argument("--abi", choices=sorted(ABI_ELF_SPEC.keys()), default=None, help="Enforce single-ABI isolation & ELF machine")
    args = parser.parse_args()
    try:
        check_apk(args.apk, expected_abi=args.abi)
    except (OSError, ValueError, RuntimeError, struct.error, zipfile.BadZipFile) as error:
        sys.exit(f"{args.apk}: {error}")
