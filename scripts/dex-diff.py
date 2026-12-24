#!/usr/bin/env python3
"""比较两个 QQ 安装包里、模块用得到的类的签名。

    scripts/dex-diff.py [--no-cache] <旧 base.apk> <新 base.apk>

`internal/compat` 只能在已经装上新 QQ 的手机上核对表里的东西；这个脚本在升级前后都能跑，
覆盖面也更大：kernel / kernelpublic 的 nativeinterface 全包，加上源码里点名的其他 QQ 类。
输出三段：源码点名的类在新版里没了的；类的增删数目；源码提到的类里成员的增删。
诸如 an、at 的混淆短名只认完整类名。方法以 dex 描述符比较，参数类型变了也算一增一删。

只读安装包、不执行其中任何代码；纯 Python，不需要 jadx / baksmali。
与 dex-sig.py 共用 ~/.cache/satori-qq/ 中的索引，可用 --no-cache 跳过读写。
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import pathlib
import re
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from dexlib import kernel_index  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent
QQ_LITERAL = re.compile(r'"((?:com\.tencent|mqq|oicq)\.[A-Za-z0-9_.$]+)"')
SHORT = re.compile(r'[a-z]{1,3}(?:\$.*)?')


def short_name(cls):
    return cls.rsplit('/', 1)[1].rstrip(';')


def report(old, new, named, words):
    print('== 源码点名、新版没有的类')
    for c in sorted(named):
        if c in old and c not in new:
            print('   ' + c)
    # 混淆出来的短名（a、ab$c…）每版都会重排，删增只看有意义的名字。
    gone = sorted(c for c in old.keys() - new.keys() if not SHORT.fullmatch(short_name(c)))
    added = sorted(c for c in new.keys() - old.keys() if not SHORT.fullmatch(short_name(c)))
    print('== 类：删 %d，增 %d（不计混淆短名）' % (len(gone), len(added)))
    for c in gone:
        print('   - ' + c)
    print('== 源码提到的类的成员变化')
    for c in sorted(old.keys() & new.keys()):
        simple = short_name(c)
        # 保留全名点名的短类（含内部类），普通英文单词或局部变量不算引用。
        if c not in named and (SHORT.fullmatch(simple) or simple.split('$')[0] not in words):
            continue
        if old[c] == new[c]:
            continue
        print(c)
        before, after = set(old[c]), set(new[c])
        for m in sorted(before - after):
            print('   - ' + m)
        for m in sorted(after - before):
            print('   + ' + m)


def main():
    ap = argparse.ArgumentParser(description=__doc__.strip().splitlines()[0])
    ap.add_argument('old', help='旧安装包')
    ap.add_argument('new', help='新安装包')
    ap.add_argument('--no-cache', action='store_true', help='直接读取安装包，不读写索引')
    args = ap.parse_args()
    sources = '\n'.join(p.read_text(encoding='utf-8') for p in (ROOT / 'src').rglob('*.java'))
    named = {'L' + n.replace('.', '/') + ';' for n in QQ_LITERAL.findall(sources)}
    words = set(re.findall(r'[A-Za-z_][A-Za-z0-9_]*', sources))
    # 大半时间花在解压 classes*.dex；两个包可并行解压，单包仍逐个 dex 解析。
    with ThreadPoolExecutor(max_workers=2) as pool:
        old, new = pool.map(lambda apk: kernel_index(apk, named, cache=not args.no_cache),
                            [args.old, args.new])
    report(old, new, named, words)
    return 0


if __name__ == '__main__':
    sys.exit(main())
