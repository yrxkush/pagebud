"""Check 16 KiB ELF loadability for every 64-bit native library in the scanner APK."""

import struct
import sys
import zipfile


def check_apk(path):
    checked = []
    with zipfile.ZipFile(path) as apk:
        for entry in apk.infolist():
            parts = entry.filename.split("/")
            if len(parts) != 3 or parts[0] != "lib" or parts[1] not in {"arm64-v8a", "x86_64"}:
                continue
            data = apk.read(entry)
            if data[:6] != b"\x7fELF\x02\x01":
                raise ValueError(f"Expected a little-endian 64-bit ELF in {entry.filename}")
            start = struct.unpack_from("<Q", data, 32)[0]
            size, count = struct.unpack_from("<HH", data, 54)
            loads = 0
            for index in range(count):
                kind, _, offset, address, _, _, _, alignment = struct.unpack_from(
                    "<IIQQQQQQ", data, start + index * size
                )
                if kind == 1:
                    loads += 1
                    if alignment < 16384 or (address - offset) % 16384:
                        raise ValueError(f"Unaligned PT_LOAD in {entry.filename}")
            if not loads:
                raise ValueError(f"No load segments in {entry.filename}")
            checked.append(entry.filename)
    if not any(name.endswith("/libopencv_java4.so") for name in checked):
        raise ValueError("Expected OpenCV in a 64-bit ABI")
    print(f"PASS 16 KiB load segments in {len(checked)} native libraries")


if __name__ == "__main__":
    check_apk(sys.argv[1])
