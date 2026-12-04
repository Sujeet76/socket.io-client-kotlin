#!/usr/bin/env python3
"""Flags every Java/Android platform API a set of compiled classes calls that needs a newer
Android API level than --min-sdk. Reads the constant pool of each .class (in jars, aars or
directories), resolves each referenced class, method and field against the SDK's
api-versions.xml (walking superclasses and interfaces), and prints the ones added after
--min-sdk or missing from Android altogether. Platform types that appear only in descriptors
and generic signatures (a parameter or field of type java.time.Instant) are checked too.
Not covered: a platform method called through a non-platform owner (a library subclass of a
platform class), whose reference names the subclass. Exit code 1 when anything is found, 2 when
an input holds no class files."""
import argparse, io, re, struct, sys, zipfile, xml.etree.ElementTree as ET
from pathlib import Path

def level(v):
    """`since` is "26", or "37.0" for minor SDK releases."""
    return int(float(v))

def load_api(path):
    classes = {}
    for c in ET.parse(path).getroot().iter("class"):
        since = level(c.get("since", "1"))
        # A superclass or interface can be added after the class itself: its own `since`.
        supers = [(e.get("name"), level(e.get("since", str(since)))) for e in c if e.tag in ("extends", "implements") and not e.get("removed")]
        members = {}
        for m in c:
            if m.tag in ("method", "field") and not m.get("removed"):
                members[m.get("name")] = level(m.get("since", str(since)))
        classes[c.get("name")] = (since, supers, members)
    return classes

def refs(data):
    """(kind, class, name, descriptor) for every Class/Field/Method ref in a class file."""
    if data[:4] != b"\xca\xfe\xba\xbe":
        return []
    count = struct.unpack(">H", data[8:10])[0]
    pool, i, idx = {}, 10, 1
    while idx < count:
        tag = data[i]
        if tag == 1:
            n = struct.unpack(">H", data[i + 1:i + 3])[0]
            pool[idx] = ("utf8", data[i + 3:i + 3 + n].decode("utf-8", "replace")); i += 3 + n
        elif tag in (7, 8, 16, 19, 20):
            pool[idx] = (tag, struct.unpack(">H", data[i + 1:i + 3])[0]); i += 3
        elif tag in (9, 10, 11, 12, 17, 18):
            pool[idx] = (tag, struct.unpack(">HH", data[i + 1:i + 5])); i += 5
        elif tag in (3, 4):
            i += 5
        elif tag in (5, 6):
            i += 9; idx += 1
        elif tag == 15:
            i += 4
        else:
            raise ValueError(f"bad constant tag {tag}")
        idx += 1
    utf = lambda k: pool[k][1]
    out = []
    # Types named in descriptors and signatures: `Ljava/time/Instant;` or `Ljava/util/List<`.
    for kind, val in pool.values():
        if kind == "utf8":
            for t in DESCRIPTOR_TYPE.findall(val):
                out.append(("type", t, None, None))
    for kind, val in pool.values():
        if kind == 7:
            name = utf(val)
            while name.startswith("["):
                name = name[1:]
            if name.startswith("L") and name.endswith(";"):
                name = name[1:-1]
            out.append(("class", name, None, None))
        elif kind in (9, 10, 11):
            cls_i, nt_i = val
            cls = utf(pool[cls_i][1])
            n_i, d_i = pool[nt_i][1]
            out.append(("field" if kind == 9 else "method", cls, utf(n_i), utf(d_i)))
    return out

DESCRIPTOR_TYPE = re.compile(r"L((?:java|javax|android|dalvik)/[\w/$]+)[;<]")

# invokedynamic bootstraps that D8 always rewrites (lambda and string-concat desugaring), whatever the minSdk.
D8_DESUGARED = ("java/lang/invoke/LambdaMetafactory", "java/lang/invoke/StringConcatFactory")

def class_files(path):
    p = Path(path)
    if p.is_dir():
        for f in p.rglob("*.class"):
            yield str(f), f.read_bytes()
    elif p.suffix in (".jar", ".aar", ".zip"):
        with zipfile.ZipFile(p) as z:
            for n in z.namelist():
                if n.endswith(".class"):
                    yield f"{p.name}!{n}", z.read(n)
                elif n.endswith(".jar"):
                    with zipfile.ZipFile(io.BytesIO(z.read(n))) as inner:
                        for m in inner.namelist():
                            if m.endswith(".class"):
                                yield f"{p.name}!{n}!{m}", inner.read(m)

def member_since(api, cls, key, seen=None):
    """The level a member is reachable on `cls`: through an inherited relation, the later of the
    relation's level and the member's. The lowest such level over all paths, or None."""
    seen = seen or set()
    if cls in seen or cls not in api:
        return None
    seen.add(cls)
    since, supers, members = api[cls]
    if key in members:
        return members[key]
    best = None
    for s, edge in supers:
        r = member_since(api, s, key, set(seen))
        if r is not None:
            r = max(r, edge)
            best = r if best is None else min(best, r)
    return best

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--api", required=True, help="platforms/android-NN/data/api-versions.xml")
    ap.add_argument("--min-sdk", type=int, default=24)
    ap.add_argument("inputs", nargs="+")
    a = ap.parse_args()
    api = load_api(a.api)
    found = {}
    for inp in a.inputs:
        classes = 0
        for where, data in class_files(inp):
            classes += 1
            for kind, cls, name, desc in refs(data):
                if cls in D8_DESUGARED:
                    continue
                # Bootstrap descriptors name java.lang.invoke types (MethodHandles$Lookup, API 26);
                # D8 desugars those call sites, and a real use is caught by its method refs.
                if kind == "type" and cls.startswith("java/lang/invoke/"):
                    continue
                # Hidden platform annotations (`android.annotation.Nullable`) in annotation attributes:
                # ART ignores an annotation whose class is missing.
                if kind == "type" and cls.startswith("android/annotation/"):
                    continue
                if not (cls.startswith("java/") or cls.startswith("javax/") or cls.startswith("android/") or cls.startswith("dalvik/")):
                    continue
                if cls not in api:
                    problem = "class missing on Android"
                elif api[cls][0] > a.min_sdk:
                    problem = f"class needs API {api[cls][0]}"
                elif kind in ("class", "type"):
                    continue
                else:
                    key = f"{name}{desc}" if kind == "method" else name
                    since = member_since(api, cls, key)
                    if since is None:
                        problem = "member missing on Android"
                    elif since > a.min_sdk:
                        problem = f"member needs API {since}"
                    else:
                        continue
                label = f"{cls}" + (f".{name}{desc if kind == 'method' else ''}" if name else "") + (" (in a descriptor)" if kind == "type" else "")
                found.setdefault((problem, label), set()).add(where.split("!")[-1])
        if classes == 0:
            print(f"no class files in {inp} (a .class directory, .jar or .aar)", file=sys.stderr)
            sys.exit(2)
    for (problem, label), wheres in sorted(found.items()):
        print(f"{problem:28} {label}")
        for w in sorted(wheres)[:4]:
            print(f"{'':28}   in {w}")
    print(f"{len(found)} finding(s) above API {a.min_sdk}", file=sys.stderr)
    sys.exit(1 if found else 0)

if __name__ == "__main__":
    main()
