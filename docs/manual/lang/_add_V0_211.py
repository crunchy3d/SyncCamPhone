"""V0.211: merge the new translations (lang/new_V0_211_<xx>.json, keyed by the string number in
strings_en.json) into lang/<xx>.json (keyed by the English string). New languages: es, ko, cs.

Usage: python docs/manual/make_manual.py extract ; python docs/manual/lang/_add_V0_211.py
Authors: Damir Vrancic and Claude
"""
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
EN = json.load(open(HERE / 'strings_en.json', encoding='utf-8'))
for lang in ['de', 'fr', 'nl', 'sl', 'zh', 'ja', 'es', 'ko', 'cs']:
    src = HERE / ('new_V0_211_%s.json' % lang)
    if not src.exists():
        print(lang, 'not translated yet')
        continue
    new = json.load(open(src, encoding='utf-8'))
    out_p = HERE / (lang + '.json')
    out = json.load(open(out_p, encoding='utf-8')) if out_p.exists() else {}
    bad = []
    for k, v in new.items():
        en = EN[int(k)]
        if en.count('<b>') != v.count('<b>') or en.count('</b>') != v.count('</b>'):
            bad.append(k)
        out[en] = v
    json.dump(out, open(out_p, 'w', encoding='utf-8'), ensure_ascii=False, indent=0)
    missing = [s for s in EN if s not in out]
    print(lang, len(new), 'merged,', len(missing), 'missing,', 'tag mismatch:', bad)
