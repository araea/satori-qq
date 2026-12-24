"""读 QQ 安装包里的 dex：类定义的父类、接口、字段与方法签名。

纯 Python、只读、不执行包里任何代码。dex-diff.py 与 dex-sig.py 共用。
"""
import hashlib
import json
import os
import pathlib
import re
import struct
import tempfile
import zipfile
import zlib

KERNEL = ('Lcom/tencent/qqnt/kernel/nativeinterface/', 'Lcom/tencent/qqnt/kernelpublic/nativeinterface/')
CACHE = pathlib.Path.home() / '.cache/satori-qq'


def uleb(b, o):
    r = s = 0
    while True:
        x = b[o]
        o += 1
        r |= (x & 0x7f) << s
        s += 7
        if x < 0x80:
            return r, o


def parse(b, wanted, out):
    """把 dex 里 wanted(类描述符) 为真的类定义收进 out：{类: {成员行}}。"""
    u = lambda o: struct.unpack_from('<I', b, o)[0]
    _, _, tid_n, tid_o, pid_n, pid_o, fid_n, fid_o, mid_n, mid_o, cd_n, cd_o = \
        [u(0x38 + 4 * i) for i in range(12)]
    sid_o = u(0x3c)

    def string(i):
        o = u(sid_o + 4 * i)
        _, o = uleb(b, o)
        return b[o:b.index(0, o)].decode('utf-8', 'replace')

    def typ(i):
        return string(u(tid_o + 4 * i))

    def proto(i):
        o = pid_o + 12 * i
        args, po = [], u(o + 8)
        if po:
            args = [typ(struct.unpack_from('<H', b, po + 4 + 2 * k)[0]) for k in range(u(po))]
        return '(' + ''.join(args) + ')' + typ(u(o + 4))

    def field(i):
        _, t, n = struct.unpack_from('<HHI', b, fid_o + 8 * i)
        return string(n) + ':' + typ(t)

    def method(i):
        _, p, n = struct.unpack_from('<HHI', b, mid_o + 8 * i)
        return string(n) + proto(p)

    for c in range(cd_n):
        o = cd_o + 32 * c
        cls = typ(u(o))
        if not wanted(cls):
            continue
        lines = out.setdefault(cls, set())
        sup, itf, data = u(o + 8), u(o + 12), u(o + 24)
        if sup != 0xffffffff:
            lines.add('extends ' + typ(sup))
        if itf:
            for k in range(u(itf)):
                lines.add('implements ' + typ(struct.unpack_from('<H', b, itf + 4 + 2 * k)[0]))
        if not data:
            continue
        p = data
        sf, p = uleb(b, p)
        inf, p = uleb(b, p)
        dm, p = uleb(b, p)
        vm, p = uleb(b, p)
        idx = 0
        for k in range(sf + inf):
            if k == sf:
                idx = 0
            d, p = uleb(b, p)
            _, p = uleb(b, p)
            idx += d
            lines.add('F ' + field(idx))
        idx = 0
        for k in range(dm + vm):
            if k == dm:
                idx = 0
            d, p = uleb(b, p)
            _, p = uleb(b, p)
            _, p = uleb(b, p)
            idx += d
            lines.add('M ' + method(idx))


def load(apk, wanted):
    out = {}
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            if re.fullmatch(r'classes\d*\.dex', name):
                parse(z.read(name), wanted, out)
    return out


def _stamp(apk):
    st = apk.stat()
    return [st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns]


def kernel_index(apk, named=(), *, cache=True):
    """两个工具共用已排序的内核签名。外部类按需补齐，不把源码筛选结果存进索引。"""
    apk = pathlib.Path(apk).resolve()
    extra = {c for c in named if not c.startswith(KERNEL)}

    def wanted(c):
        return c.startswith(KERNEL) or c in extra

    if cache:
        # 不同目录下的 base.apk 可以同名、大小相同。原路径替换文件也要失效。
        key = hashlib.sha256(os.fsencode(apk)).hexdigest()
        path = CACHE / ('dex-v1-' + key + '.json.z')
        stamp = _stamp(apk)
        try:
            saved, names, index = json.loads(zlib.decompress(path.read_bytes()))
            if stamp == saved and extra.issubset(names):
                return {c: rows for c, rows in index.items() if wanted(c)}
        except (OSError, ValueError, TypeError, AttributeError, zlib.error):
            pass  # 首次运行、旧格式或缓存受损，直接读安装包。

    index = {c: sorted(rows) for c, rows in load(apk, wanted).items()}
    if cache and _stamp(apk) == stamp:
        # 只存数据，不反序列化可执行对象。并发检查时读者只能看到完整文件。
        try:
            data = json.dumps([stamp, sorted(extra), index], separators=(',', ':')).encode()
            CACHE.mkdir(parents=True, exist_ok=True)
            with tempfile.TemporaryDirectory(dir=CACHE) as temp:
                tmp = pathlib.Path(temp) / path.name
                tmp.write_bytes(zlib.compress(data, 1))
                tmp.replace(path)
        except OSError:
            pass  # 只读或空间不足也能核对。
    return index
