#!/usr/bin/env bash
# Regenerates app/src/test/resources/seven_z/*.7z, the archives SevenZBackendTest / ArchiveExtractorTest read.
# Needs: 7z (p7zip-full / 7-Zip 23.01), python3 with `py7zr` (pip install py7zr). Output is committed; run this only to change a fixture.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
dest="$here/../app/src/test/resources/seven_z"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
mkdir -p "$dest" "$work/src/docs/sub" "$work/src/img" "$work/src/emptydir" "$work/out"
cd "$work/src"

python3 - << 'PY'
import random, struct, zlib
random.seed(5)
open('docs/readme.txt','w').write('Hello from the 7z fixture.\nSecond line.\n' * 20)
open('docs/sub/data.csv','w').write('id,name\n' + ''.join(f'{i},name{i}\n' for i in range(200)))
open('empty.txt','w').write('')
open('ünï-cödé 文件.txt','w').write('unicode name content')
open('big_random.bin','wb').write(bytes(random.getrandbits(8) for _ in range(40000)))
def png():
    w = h = 8
    raw = b''.join(b'\x00' + bytes([i*30 % 256, 100, 200] * w) for i in range(h))
    def chunk(t, d): c = struct.pack('>I', len(d)) + t + d; return c + struct.pack('>I', zlib.crc32(t + d) & 0xffffffff)
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(raw)) + chunk(b'IEND', b'')
open('img/pixel.png','wb').write(png())
PY

A="$work/out"
7z a -t7z -mx=5 "$A/plain_lzma2.7z" docs img emptydir empty.txt "ünï-cödé 文件.txt" big_random.bin >/dev/null
7z a -t7z -ms=off "$A/non_solid.7z" docs img emptydir empty.txt big_random.bin >/dev/null
for m in copy lzma bzip2 deflate ppmd; do 7z a -t7z -m0=$m "$A/$m.7z" docs img empty.txt >/dev/null; done
7z a -t7z -mf=BCJ -m1=lzma2 "$A/bcj.7z" docs empty.txt >/dev/null 2>&1
7z a -t7z -psecret "$A/enc_content.7z" docs img empty.txt >/dev/null
7z a -t7z -psecret -mhe=on "$A/enc_header.7z" docs img empty.txt >/dev/null

python3 - << 'PY'
import py7zr, struct, zlib, os, subprocess
out = '../out'
with py7zr.SevenZipFile(f'{out}/unsupported_zstd.7z', 'w', filters=[{'id': py7zr.FILTER_ZSTD, 'level': 3}]) as z:
    z.writestr(b'zstd compressed content ' * 50, 'zstd.txt')
with py7zr.SevenZipFile(f'{out}/big_dictionary.7z', 'w', filters=[{'id': py7zr.FILTER_LZMA2, 'preset': 1, 'dict_size': 192 * 1024 * 1024}]) as z:
    z.writestr(b'needs a huge dictionary ' * 10, 'dict.txt')
with py7zr.SevenZipFile(f'{out}/zeros64m.7z', 'w') as z:
    z.writestr(bytes(64 * 1024 * 1024), 'zeros.bin'); z.writestr(b'small', 'small.txt')
with py7zr.SevenZipFile(f'{out}/many_entries.7z', 'w') as z:
    for i in range(300): z.writestr(f'file{i}'.encode(), f'dir{i % 7}/f{i:04d}.txt')
with py7zr.SevenZipFile(f'{out}/hostile_names.7z', 'w') as z:
    for n in ['..\\evil2.txt', 'C:/windows/x.txt', 'safe/fine.txt', 'dup.txt', 'dup.txt']: z.writestr(b'data ' + n.encode(), n)
PY

# Hostile paths py7zr refuses to write: store "XX/evil.txt" and "Zabs.txt", then patch the (uncompressed) header to
# "../evil.txt" and "/abs.txt" (same length in UTF-16) and fix the two CRCs.
mkdir -p hs/XX && cd hs && echo evil > XX/evil.txt && echo abs > Zabs.txt && echo fine > fine.txt
7z a -t7z -mhc=off -m0=copy "$A/hostile_patch_src.7z" XX Zabs.txt fine.txt >/dev/null && cd ..
python3 - << 'PY'
import struct, zlib
b = bytearray(open('../out/hostile_patch_src.7z', 'rb').read())
off, size, crc = struct.unpack('<QQI', b[12:32]); start = 32 + off
def patch(old, new):
    o, n = old.encode('utf-16le'), new.encode('utf-16le'); assert len(o) == len(n)
    i = b.find(o, start, start + size); assert i >= 0; b[i:i + len(o)] = n
patch('XX/evil.txt', '../evil.txt'); patch('Zabs.txt', '/abs.txt')
b[28:32] = struct.pack('<I', zlib.crc32(bytes(b[start:start + size])) & 0xffffffff)
b[8:12] = struct.pack('<I', zlib.crc32(bytes(b[12:32])) & 0xffffffff)
open('../out/hostile_paths.7z', 'wb').write(b)
PY
rm "$A/hostile_patch_src.7z"

python3 - << 'PY'
b = bytearray(open('../out/copy.7z', 'rb').read()); b[40] ^= 0xFF
open('../out/corrupt_data.7z', 'wb').write(b)
p = open('../out/plain_lzma2.7z', 'rb').read(); open('../out/truncated.7z', 'wb').write(p[:len(p) // 2])
open('../out/not_7z.7z', 'wb').write(b'This is plain text, not a 7z archive at all.' * 10)
PY
mkdir -p sl && cd sl && echo target > real.txt && ln -sf real.txt link.txt && 7z a -t7z -snl "$A/symlink.7z" real.txt link.txt >/dev/null && cd ..

cp "$A"/*.7z "$dest"/
echo "Wrote $(ls "$dest" | wc -l) fixtures to $dest"
