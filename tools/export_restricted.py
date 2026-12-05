"""
Export the RESTRICTED version of SyncCamPhone as a self-contained Android project (no build flavors),
for apps that include SyncCamPhone on Google Play (3DDualCam).

    python tools/export_restricted.py <out_dir> <readme.md>

The project has two flavors: "full" (src/full: remote trigger + read permissions) and "re"
(restricted). The export = src/main only, with:
  - app/build.gradle without productFlavors,
  - the manifest label "SyncCamPhone" (no "RE_", no ${appLabel}),
  - Flavor.java with TITLE_PREFIX "" in src/main,
  - no local.properties / build.ps1 / build outputs; LICENSE (MIT) and the given README added.
Authors: Damir Vrancic and Claude.
"""
import io
import os
import re
import shutil
import sys

# project root: ../CamSyncProbe (development folder) or .. (GitHub repository, tools/ next to app/)
_HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.join(_HERE, "..", "CamSyncProbe")
if not os.path.isdir(ROOT):
    ROOT = os.path.join(_HERE, "..")
COPY = [".gitignore", "build.gradle", "gradle.properties", "settings.gradle", "gradlew", "gradlew.bat", "gradle"]

LICENSE = """MIT License

Copyright (c) 2026 Damir Vrancic

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
"""


def read(p):
    return io.open(p, encoding="utf-8").read()


def write(p, s):
    os.makedirs(os.path.dirname(p), exist_ok=True)
    io.open(p, "w", encoding="utf-8", newline="\n").write(s)


def main(out, readme):
    if os.path.exists(out):
        shutil.rmtree(out)
    os.makedirs(out)
    for name in COPY:
        src = os.path.join(ROOT, name)
        if os.path.isdir(src):
            shutil.copytree(src, os.path.join(out, name))
        else:
            shutil.copy2(src, os.path.join(out, name))
    shutil.copytree(os.path.join(ROOT, "app", "src", "main"), os.path.join(out, "app", "src", "main"))

    g = read(os.path.join(ROOT, "app", "build.gradle"))
    a = g.index("    // V0.109 (user 2026-12-05): two versions from one source.")
    b = g.index("    buildTypes {")
    g = g[:a] + "    // Restricted version (Google Play rules): no remote trigger, no photo / video read permission.\n\n" + g[b:]
    assert "productFlavors" not in g
    write(os.path.join(out, "app", "build.gradle"), g)

    m = os.path.join(out, "app", "src", "main", "AndroidManifest.xml")
    s = read(m)
    assert s.count('android:label="${appLabel}"') == 1
    write(m, s.replace('android:label="${appLabel}"', 'android:label="SyncCamPhone"'))

    f = read(os.path.join(ROOT, "app", "src", "full", "java", "com", "crunchy3d", "synccamphone", "Flavor.java"))
    f = re.sub(r'/\*\* V0\.109: build variant "full" - [^*]*\*/',
               '/** V0.109: restricted version (exported from the "re" variant, without the "RE_" title). */', f)
    assert 'TITLE_PREFIX = ""' in f
    write(os.path.join(out, "app", "src", "main", "java", "com", "crunchy3d", "synccamphone", "Flavor.java"), f)

    write(os.path.join(out, "LICENSE"), LICENSE)
    shutil.copy2(readme, os.path.join(out, "README_restricted.md"))
    for bad in ("local.properties", "build.ps1"):
        assert not os.path.exists(os.path.join(out, bad))
    print("exported to", out)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
