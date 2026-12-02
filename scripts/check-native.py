#!/usr/bin/env python3
"""Verify that the packaged native library meets Android loader requirements."""
import re
import subprocess
import sys


def readelf(path, *args):
    return subprocess.check_output(['readelf', *args, path], text=True)


def require(condition, message):
    if not condition:
        sys.exit(f'native check failed: {message}')


def main(path):
    header = readelf(path, '-h')
    dynamic = readelf(path, '-dW')
    program = readelf(path, '-lW')
    require('AArch64' in header and 'DYN (Shared object file)' in header,
            'expected arm64-v8a shared library')
    require(not re.search(r'\((?:RUNPATH|RPATH|TEXTREL)\)', dynamic), 'unexpected dynamic linker tag')
    needed = set(re.findall(r'\(NEEDED\).*\[(.*?)\]', dynamic))
    require(needed <= {'libc.so', 'libdl.so', 'liblog.so', 'libm.so'}, f'unexpected dependencies: {needed}')
    require('GNU_RELRO' in program and 'BIND_NOW' in dynamic, 'full RELRO required')
    loads = [line.split() for line in program.splitlines() if line.lstrip().startswith('LOAD ')]
    require(loads and all(int(row[-1], 0) >= 16384 and
                          (int(row[1], 0) - int(row[2], 0)) % 16384 == 0 for row in loads),
            'need 16 KiB alignment')
    exports = {row[7] for line in readelf(path, '--dyn-syms', '--wide').splitlines()
               if len(row := line.split()) >= 8 and row[4:6] == ['GLOBAL', 'DEFAULT'] and row[6] != 'UND'}
    require('zygisk_module_entry' in exports, 'expected public Zygisk entry point')
    print(f'native check passed: {path}, NEEDED={sorted(needed)}')


if __name__ == '__main__':
    main(sys.argv[1])
