#!/usr/bin/env python3
"""
Writes CompactCast's words for the Light Phone (tool/src/main/kotlin/.../Txt.kt) from the Kompakt app's English
strings (android/app/src/main/res/values/strings_*.xml in the Clearcast project) and this tool's own
(scripts/light_words.xml), which add sentences and change a few. Run it again whenever either changes:

    python3 scripts/make_words.py [path to the Clearcast project]

Every sentence a listener sees is named here, so the other eight languages can follow later by the same names.
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)
CLEARCAST = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("CLEARCAST", "")
if not CLEARCAST:
    sys.exit("Give the Clearcast project's folder: python3 scripts/make_words.py <folder> (or set CLEARCAST)")
KOMPAKT = os.path.join(CLEARCAST, "android/app/src/main/res/values")
LIGHT = os.path.join(HERE, "light_words.xml")
OUT = os.path.join(REPO, "tool/src/main/kotlin/com/slowpixels/compactcast/Txt.kt")


def plain(s):
    """Android's escapes undone, as Android itself reads a string resource."""
    s = s.strip()
    if len(s) >= 2 and s[0] == '"' and s[-1] == '"':
        s = s[1:-1]
    out, i = [], 0
    while i < len(s):
        c = s[i]
        if c == "\\" and i + 1 < len(s):
            n = s[i + 1]
            out.append({"n": "\n", "t": "\t"}.get(n, n))
            i += 2
        else:
            out.append(c)
            i += 1
    return "".join(out)


def read(path, strings, plurals):
    root = ET.parse(path).getroot()
    for e in root:
        name = e.get("name")
        if e.tag == "string":
            strings[name] = plain("".join(e.itertext()))
        elif e.tag == "plurals":
            forms = {i.get("quantity"): plain("".join(i.itertext())) for i in e}
            plurals[name] = (forms.get("one", forms.get("other", "")), forms.get("other", ""))


def kt(s):
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n").replace("\t", "\\t").replace("$", "\\$") + '"'


def main():
    strings, plurals = {}, {}
    for f in sorted(os.listdir(KOMPAKT)):
        if f.startswith("strings_") and f.endswith(".xml"):
            read(os.path.join(KOMPAKT, f), strings, plurals)
    kompakt = len(strings) + len(plurals)
    if os.path.exists(LIGHT):
        read(LIGHT, strings, plurals)
    s_names, p_names = sorted(strings), sorted(plurals)
    lines = [
        "// Made by scripts/make_words.py from the Kompakt app's English words and scripts/light_words.xml. Don't edit.",
        "package com.slowpixels.compactcast",
        "",
        "/** Every sentence, by the Kompakt's name for it: `Words.of(S.app_downloading)`. */",
        "object S {",
    ]
    lines += [f"    const val {n} = {i}" for i, n in enumerate(s_names)]
    lines += ["}", "", "/** Every sentence that changes with a number: `Words.many(P.home_episodes, n, Words.number(n))`. */", "object P {"]
    lines += [f"    const val {n} = {i}" for i, n in enumerate(p_names)]
    lines += ["}", "", "/** The English words, by those numbers. */", "internal object En {"]
    # Split the tables so no one method grows past what the JVM allows.
    chunk = 200
    parts = [s_names[i:i + chunk] for i in range(0, len(s_names), chunk)]
    for k, part in enumerate(parts):
        lines.append(f"    private fun s{k}() = arrayOf(")
        lines += [f"        {kt(strings[n])}," for n in part]
        lines.append("    )")
    lines.append("    val strings: Array<String> = arrayOf(" + ", ".join(f"*s{k}()" for k in range(len(parts))) + ")")
    lines.append("    val plurals: Array<Array<String>> = arrayOf(")
    lines += [f"        arrayOf({kt(plurals[n][0])}, {kt(plurals[n][1])})," for n in p_names]
    lines += ["    )", "}", ""]
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print(f"{len(s_names)} sentences, {len(p_names)} with a number ({kompakt} from the Kompakt) -> {os.path.relpath(OUT, REPO)}")


if __name__ == "__main__":
    main()
