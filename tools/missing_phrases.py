"""Lists the interface's phrases (T("...") in the app's screens) that none of the shared core's
dictionaries for this app has, for a language (default: ar). The dictionaries are all in
vi-translator-client-core (the desktop's web/i18n/<code>.js, the phone apps' phrases/phone/ and this
app's phrases/android/): add a missing phrase there.

  python tools/missing_phrases.py <path to vi-translator-client-core> [code]
"""
import glob
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def js_object(text: str) -> dict:
    """The object literal of `I18N.add("xx", {...});`: JSON once whole-line comments and trailing commas are gone."""
    body = text[text.index("{") : text.rindex("}") + 1]
    body = "\n".join(l for l in body.splitlines() if not l.lstrip().startswith("//"))
    return json.loads(re.sub(r",(\s*[}\]])", r"\1", body))


def main() -> None:
    core = Path(sys.argv[1])
    code = sys.argv[2] if len(sys.argv) > 2 else "ar"
    have = js_object((core / "web" / "i18n" / f"{code}.js").read_text(encoding="utf-8"))
    for d in ("phone", "android"):
        f = core / "phrases" / d / f"{code}.json"
        if f.exists():
            have.update(json.loads(f.read_text(encoding="utf-8")))
    src = "".join(Path(f).read_text(encoding="utf-8") for f in glob.glob(str(ROOT / "app/src/main/kotlin/app/vitranslator/phone/ui/*.kt")))
    phrases = set()
    for m in re.finditer(r'T\(\s*"((?:[^"\\]|\\.)*)"', src):
        phrases.add(m.group(1).encode().decode("unicode_escape").encode("latin-1").decode("utf-8"))
    missing = sorted(p for p in phrases if p not in have)
    print(json.dumps(missing, ensure_ascii=False, indent=1))
    print(f"{len(phrases)} phrases, {len(missing)} missing for {code}", file=sys.stderr)


if __name__ == "__main__":
    main()
