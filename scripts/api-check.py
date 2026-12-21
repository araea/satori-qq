#!/usr/bin/env python3
"""Reject references to Android APIs newer than minSdk 26.

Compiling against android-35 happily links java.lang.ClassValue (API 34), records,
List.of/Map.of (API 30) or Notification.Builder.setFlag (API 30); the dex then works on
the dev phone and throws NoClassDefFoundError on older devices. This scans compiled
class constant pools against the SDK's api-versions.xml.
"""
import os
import struct
import sys
import xml.etree.ElementTree as ET

MIN_API = 26


def find_api_versions():
    if os.environ.get("API_VERSIONS"):
        return os.environ["API_VERSIONS"]
    jar = os.environ.get("ANDROID_JAR", "")
    candidates = []
    if jar:
        candidates.append(os.path.join(os.path.dirname(jar), "data", "api-versions.xml"))
        # ~/dev/android/platform/android-35/android.jar -> ../../sdk/platforms/android-35/data
        candidates.append(os.path.join(os.path.dirname(jar), "..", "..", "sdk",
                                       os.path.basename(os.path.dirname(jar)), "data", "api-versions.xml"))
    home = os.path.expanduser("~")
    for ver in ("android-35", "android-36", "android-34"):
        candidates += [
            os.path.join(home, "dev", "android", "sdk", "platforms", ver, "data", "api-versions.xml"),
            os.path.join(home, "dev", "android", "platform", ver, "data", "api-versions.xml"),
            os.path.join(home, "android", "platforms", ver, "data", "api-versions.xml"),
        ]
    for path in candidates:
        if os.path.isfile(path):
            return path
    return None


def load_api(path):
    root = ET.parse(path).getroot()
    classes = {}
    for c in root.findall("class"):
        name = c.get("name")
        since = int(c.get("since", "1"))
        methods = {m.get("name"): int(m.get("since", since) or since) for m in c.findall("method")}
        fields = {f.get("name"): int(f.get("since", since) or since) for f in c.findall("field")}
        classes[name] = (since, methods, fields)
    return classes


def parse_class(path):
    data = open(path, "rb").read()
    p = 8
    count = struct.unpack_from(">H", data, p)[0]
    p += 2
    cp = [None] * count
    i = 1
    while i < count:
        tag = data[p]
        p += 1
        if tag == 1:
            n = struct.unpack_from(">H", data, p)[0]
            p += 2
            cp[i] = ("Utf8", data[p:p + n].decode("utf-8", "replace"))
            p += n
        elif tag in (7, 8, 16, 19, 20):
            cp[i] = (tag, struct.unpack_from(">H", data, p)[0])
            p += 2
        elif tag == 15:
            cp[i] = (tag, data[p], struct.unpack_from(">H", data, p + 1)[0])
            p += 3
        elif tag in (3, 4):
            cp[i] = (tag, data[p:p + 4])
            p += 4
        elif tag in (5, 6):
            cp[i] = (tag, data[p:p + 8])
            p += 8
            i += 1
        elif tag in (9, 10, 11, 12, 17, 18):
            cp[i] = (tag, struct.unpack_from(">HH", data, p))
            p += 4
        else:
            raise ValueError("bad constant pool tag %d" % tag)
        i += 1

    def utf(idx):
        return cp[idx][1]

    def cls(idx):
        return utf(cp[idx][1])

    refs = []
    for idx, val in enumerate(cp):
        if not val:
            continue
        tag = val[0]
        if tag == 7:
            refs.append(("class", cls(idx)))
        elif tag in (9, 10, 11):
            a, b = val[1]
            owner = cls(a)
            nt = cp[b]
            refs.append(("field" if tag == 9 else "method", owner, utf(nt[1][0]), utf(nt[1][1])))
    return refs


def main():
    roots = sys.argv[1:] or ["build/classes"]
    api_path = find_api_versions()
    if not api_path:
        print("   api-check skipped: api-versions.xml not found")
        return 0
    classes = load_api(api_path)
    bad = {}
    for root in roots:
        for dp, _, files in os.walk(root):
            for f in files:
                if not f.endswith(".class"):
                    continue
                path = os.path.join(dp, f)
                try:
                    refs = parse_class(path)
                except Exception as e:
                    print("api-check: cannot parse %s: %s" % (path, e))
                    continue
                for ref in refs:
                    kind, owner = ref[0], ref[1]
                    if owner not in classes:
                        continue
                    cs, methods, fields = classes[owner]
                    if kind == "class":
                        if cs > MIN_API:
                            bad.setdefault((cs, owner, "", "", "class"), set()).add(f)
                    elif kind == "method":
                        name, desc = ref[2], ref[3]
                        since = methods.get(name + desc, cs)
                        if since > MIN_API:
                            bad.setdefault((since, owner, name, desc, "method"), set()).add(f)
                    else:
                        name = ref[2]
                        since = fields.get(name, cs)
                        if since > MIN_API:
                            bad.setdefault((since, owner, name, "", "field"), set()).add(f)
    if bad:
        for (since, owner, name, desc, kind), files in sorted(bad.items(), key=lambda x: (-x[0][0], x[0][1])):
            print("API %d > %d: %s %s %s %s <- %s" % (since, MIN_API, owner, name, desc, kind,
                                                       ", ".join(sorted(files)[:5])))
        return 1
    print("   api-check OK: no API > %d references" % MIN_API)
    return 0


if __name__ == "__main__":
    sys.exit(main())
