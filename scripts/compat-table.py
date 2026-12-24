#!/usr/bin/env python3
"""让 qq/Compat 的自检表跟上源码真正点名的内核类型和入口。

    scripts/compat-table.py --check   # test.sh 跑这个；表与源码对不上就退出 1
    scripts/compat-table.py --write   # 就地重新生成 TYPES

TYPES 覆盖完整类名字面量、内部类以及命名空间常量拼接出来的类名。
CALLBACKS 与 STRUCT_FIELDS 仍是手写（参数个数与字段名要看 dex），但每一项都必须是源码在用的
类型，源码用到的每个 `I…Callback` 也必须列进 CALLBACKS。QQ_SIDE 里的类名同样要在源码出现过。
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
COMPAT = ROOT / 'src/com/satori/qq/qq/Compat.java'
NS = r'com\.tencent\.qqnt\.kernel(?:public)?\.nativeinterface\.'
KERNEL_NAME = r'[A-Za-z_$][\w$]*'
LITERAL = re.compile(r'"(' + NS + KERNEL_NAME + r')"')
PREFIX = re.compile(r'\bfinal\s+String\s+(\w+)\s*=\s*"(' + NS + r')"')
TYPES_BLOCK = re.compile(r'(private static final String\[\] TYPES = \{\n)(.*?)(\n    \};)', re.S)


def used_types(source):
    names = set(LITERAL.findall(source))
    for var, prefix in set(PREFIX.findall(source)):
        pattern = r'\b' + re.escape(var) + r'\s*\+\s*"(' + KERNEL_NAME + r')"'
        names.update(prefix + name for name in re.findall(pattern, source))
    return names


def table(src, name):
    block = re.search(r'private static final String\[\]\[\] ' + name + r' = \{\n(.*?)\n    \};', src, re.S)
    return [re.findall(r'"([^"]+)"', row) for row in re.findall(r'\{([^{}]+)\}', block.group(1))]


def check_bindings(extra, client, methods):
    """核对 ExtraSvc.call/fire 实际传给内核的代理，避免只验证接口却漏掉调用方传错类型。"""
    callback = re.compile(r'\bString\s+(\w+)\s*=\s*"' + NS + r'(I\w+Callback)"')
    constants = dict(callback.findall(extra))
    constants.update(('QQClient.' + key, name) for key, name in callback.findall(client))
    expected = {(owner.lower(), method, params[-1]) for owner, method, *params in methods if params}
    calls = re.compile(r'\b(?:call|fire)\(\s*(?:s\.)?svc\("(\w+)"\),\s*([\w.$"]+),\s*"(\w+)"')
    for service, expr, method in calls.findall(extra):
        owner = 'ikernel' + service.lower() + 'service'
        actual = constants.get(expr, expr.strip('"').rsplit('.', 1)[-1])
        if (owner, method, actual) not in expected:
            yield f'ExtraSvc {service}.{method} passes {actual}, no matching METHODS entry'


def render(types):
    rows = []
    for i in range(0, len(types), 2):
        rows.append('            ' + ' '.join('"%s",' % t for t in types[i:i + 2]))
    return '\n'.join(rows)


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else '--check'
    src = COMPAT.read_text(encoding='utf-8')
    sources = [p.read_text(encoding='utf-8') for p in (ROOT / 'src').rglob('*.java') if p != COMPAT]
    types = sorted(set().union(*(used_types(text) for text in sources)))
    simple = {t.rsplit('.', 1)[1] for t in types}
    block = TYPES_BLOCK.search(src)
    if mode == '--write':
        COMPAT.write_text(src[:block.start(2)] + render(types) + src[block.end(2):], encoding='utf-8')
        print('TYPES: %d' % len(types))
        return 0
    problems = []
    listed = re.findall(r'"([^"]+)"', block.group(2))
    for t in sorted(set(types) - set(listed)):
        problems.append('TYPES missing ' + t)
    for t in sorted(set(listed) - set(types)):
        problems.append('TYPES lists unused ' + t)
    callbacks = {row[0] for row in table(src, 'CALLBACKS')}
    for c in sorted(s for s in simple if s.startswith('I') and s.endswith('Callback')):
        if c not in callbacks:
            problems.append('CALLBACKS missing ' + c)
    for name in ('CALLBACKS', 'STRUCT_FIELDS'):
        for c, *_ in table(src, name):
            if c not in simple:
                problems.append('%s lists unused %s' % (name, c))
    qside = table(src, 'QQ_SIDE')
    literals = set(re.findall(r'"([\w.$]+)"', '\n'.join(sources)))
    for cls, *_ in qside:
        if cls not in literals:
            problems.append('QQ_SIDE lists unused ' + cls)
    services = table(src, 'SERVICES')
    for getter, _ in services:
        if getter not in literals:
            problems.append('SERVICES lists unused ' + getter)
    methods = table(src, 'METHODS')
    owners = simple | {owner for _, owner in services}
    for owner, method, *_ in methods:
        if owner not in owners or method not in literals:
            problems.append('METHODS lists unused ' + owner + '.' + method)
    if len(set(map(tuple, methods))) != len(methods):
        problems.append('METHODS lists duplicate signatures')
    problems.extend(check_bindings(COMPAT.with_name('ExtraSvc.java').read_text(encoding='utf-8'),
                                   COMPAT.with_name('QQClient.java').read_text(encoding='utf-8'), methods))
    for p in problems:
        print('   ' + p)
    if problems:
        print('   run scripts/compat-table.py --write for TYPES, then check hand-written entries')
        return 1
    print('   %d types, %d callbacks, %d structs, %d QQ entries, %d services, %d methods in step'
          % (len(types), len(callbacks), len(table(src, 'STRUCT_FIELDS')), len(qside), len(services), len(methods)))
    return 0


if __name__ == '__main__':
    sys.exit(main())
