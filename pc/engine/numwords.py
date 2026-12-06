#!/usr/bin/env python3
"""DubVault Phase 6.5 — digit normalisation for TTS input.

WHY (Phase 6, measured): XTTS Hindi generation crashes deterministically
on Latin digits inside Devanagari text ("45", "800", "49" in the whale
dub — units 2/6/10 failed identically twice; the same sentence with the
digits spelled out in Devanagari generated fine). TTS engines generally
handle number WORDS far more reliably than raw digit strings, and the
spoken form IS the words — so digits are converted to number-words in
the target language/script BEFORE any TTS (XTTS or Piper) sees the
text, and the same converted text is what lands in the SRT/script
(captions must match speech).

Converter preference:
  1. num2words, if importable (broad language coverage).
  2. Built-in converters below for hi / ur / es / en (the proven
     languages where a hand converter is reliable) — Hindi and Urdu
     use the South-Asian grouping (hazaar / lakh / crore).
If neither covers a language, the text is returned unchanged and the
caller logs it — never a silent fake conversion.
"""
import re

try:
    from num2words import num2words as _n2w
except Exception:  # pragma: no cover - depends on environment
    _n2w = None

# num2words language codes for our language set (only used if the lib
# accepts them at call time; failures fall through to built-ins).
_N2W_LANG = {
    "en": "en", "es": "es", "fr": "fr", "de": "de", "it": "it",
    "pt": "pt", "ru": "ru", "ja": "ja", "ko": "ko", "zh": "zh_CN",
    "pl": "pl", "nl": "nl", "cs": "cs", "hu": "hu", "tr": "tr",
    "ar": "ar", "ur": "ur", "hi": "hi",
}

# ---------------------------------------------------------------- Hindi
_HI_0_99 = [
    "शून्य", "एक", "दो", "तीन", "चार", "पाँच", "छह", "सात", "आठ", "नौ", "दस",
    "ग्यारह", "बारह", "तेरह", "चौदह", "पंद्रह", "सोलह", "सत्रह", "अठारह", "उन्नीस", "बीस",
    "इक्कीस", "बाईस", "तेईस", "चौबीस", "पच्चीस", "छब्बीस", "सत्ताईस", "अट्ठाईस", "उनतीस", "तीस",
    "इकतीस", "बत्तीस", "तैंतीस", "चौंतीस", "पैंतीस", "छत्तीस", "सैंतीस", "अड़तीस", "उनतालीस", "चालीस",
    "इकतालीस", "बयालीस", "तैंतालीस", "चौवालीस", "पैंतालीस", "छियालीस", "सैंतालीस", "अड़तालीस", "उनचास", "पचास",
    "इक्यावन", "बावन", "तिरपन", "चौवन", "पचपन", "छप्पन", "सत्तावन", "अट्ठावन", "उनसठ", "साठ",
    "इकसठ", "बासठ", "तिरसठ", "चौंसठ", "पैंसठ", "छियासठ", "सड़सठ", "अड़सठ", "उनहत्तर", "सत्तर",
    "इकहत्तर", "बहत्तर", "तिहत्तर", "चौहत्तर", "पचहत्तर", "छिहत्तर", "सतहत्तर", "अठहत्तर", "उनासी", "अस्सी",
    "इक्यासी", "बयासी", "तिरासी", "चौरासी", "पचासी", "छियासी", "सत्तासी", "अट्ठासी", "नवासी", "नब्बे",
    "इक्यानवे", "बानवे", "तिरानवे", "चौरानवे", "पचानवे", "छियानवे", "सत्तानवे", "अट्ठानवे", "निन्यानवे",
]

# ----------------------------------------------------------------- Urdu
_UR_0_99 = [
    "صفر", "ایک", "دو", "تین", "چار", "پانچ", "چھ", "سات", "آٹھ", "نو", "دس",
    "گیارہ", "بارہ", "تیرہ", "چودہ", "پندرہ", "سولہ", "سترہ", "اٹھارہ", "انیس", "بیس",
    "اکیس", "بائیس", "تئیس", "چوبیس", "پچیس", "چھبیس", "ستائیس", "اٹھائیس", "انتیس", "تیس",
    "اکتیس", "بتیس", "تینتیس", "چونتیس", "پینتیس", "چھتیس", "سینتیس", "اڑتیس", "انتالیس", "چالیس",
    "اکتالیس", "بیالیس", "تینتالیس", "چوالیس", "پینتالیس", "چھیالیس", "سینتالیس", "اڑتالیس", "انچاس", "پچاس",
    "اکیاون", "باون", "ترپن", "چون", "پچپن", "چھپن", "ستاون", "اٹھاون", "انسٹھ", "ساٹھ",
    "اکسٹھ", "باسٹھ", "ترسٹھ", "چونسٹھ", "پینسٹھ", "چھیاسٹھ", "سڑسٹھ", "اڑسٹھ", "انہتر", "ستر",
    "اکہتر", "بہتر", "تہتر", "چوہتر", "پچہتر", "چھہتر", "ستہتر", "اٹھہتر", "اناسی", "اسی",
    "اکیاسی", "بیاسی", "تراسی", "چوراسی", "پچاسی", "چھیاسی", "ستاسی", "اٹھاسی", "نواسی", "نوے",
    "اکیانوے", "بانوے", "ترانوے", "چورانوے", "پچانوے", "چھیانوے", "ستانوے", "اٹھانوے", "ننانوے",
]


def _indic_words(n, table, hundred, thousand, lakh, crore):
    """South-Asian grouping converter shared by Hindi and Urdu."""
    if n == 0:
        return table[0]
    parts = []
    cr, n = divmod(n, 10_000_000)
    if cr:
        parts.append(_indic_words(cr, table, hundred, thousand, lakh, crore) + " " + crore)
    lk, n = divmod(n, 100_000)
    if lk:
        parts.append(_indic_words(lk, table, hundred, thousand, lakh, crore) + " " + lakh)
    th, n = divmod(n, 1_000)
    if th:
        parts.append(_indic_words(th, table, hundred, thousand, lakh, crore) + " " + thousand)
    hu, n = divmod(n, 100)
    if hu:
        parts.append(table[hu] + " " + hundred)
    if n:
        parts.append(table[n])
    return " ".join(parts)


def _hi_int(n):
    return _indic_words(n, _HI_0_99, "सौ", "हज़ार", "लाख", "करोड़")


def _ur_int(n):
    return _indic_words(n, _UR_0_99, "سو", "ہزار", "لاکھ", "کروڑ")


# -------------------------------------------------------------- Spanish
_ES_SMALL = ["cero", "uno", "dos", "tres", "cuatro", "cinco", "seis", "siete",
             "ocho", "nueve", "diez", "once", "doce", "trece", "catorce",
             "quince", "dieciséis", "diecisiete", "dieciocho", "diecinueve",
             "veinte", "veintiuno", "veintidós", "veintitrés", "veinticuatro",
             "veinticinco", "veintiséis", "veintisiete", "veintiocho", "veintinueve"]
_ES_TENS = {30: "treinta", 40: "cuarenta", 50: "cincuenta", 60: "sesenta",
            70: "setenta", 80: "ochenta", 90: "noventa"}
_ES_HUND = {1: "ciento", 2: "doscientos", 3: "trescientos", 4: "cuatrocientos",
            5: "quinientos", 6: "seiscientos", 7: "setecientos",
            8: "ochocientos", 9: "novecientos"}


def _es_under_1000(n):
    if n == 100:
        return "cien"
    parts = []
    h, n = divmod(n, 100)
    if h:
        parts.append(_ES_HUND[h])
    if n < 30:
        if n or not parts:
            parts.append(_ES_SMALL[n])
    else:
        t, u = divmod(n, 10)
        parts.append(_ES_TENS[t * 10] + (f" y {_ES_SMALL[u]}" if u else ""))
    return " ".join(parts)


def _es_int(n):
    if n == 0:
        return "cero"
    parts = []
    mil, n = divmod(n, 1_000_000)
    if mil:
        parts.append(("un millón" if mil == 1 else _es_under_1000(mil) + " millones"))
    th, n = divmod(n, 1_000)
    if th:
        parts.append(("mil" if th == 1 else _es_under_1000(th) + " mil"))
    if n:
        parts.append(_es_under_1000(n))
    return " ".join(parts)


# -------------------------------------------------------------- English
_EN_SMALL = ["zero", "one", "two", "three", "four", "five", "six", "seven",
             "eight", "nine", "ten", "eleven", "twelve", "thirteen",
             "fourteen", "fifteen", "sixteen", "seventeen", "eighteen",
             "nineteen"]
_EN_TENS = {20: "twenty", 30: "thirty", 40: "forty", 50: "fifty",
            60: "sixty", 70: "seventy", 80: "eighty", 90: "ninety"}


def _en_under_1000(n):
    parts = []
    h, n = divmod(n, 100)
    if h:
        parts.append(_EN_SMALL[h] + " hundred")
    if n < 20:
        if n or not parts:
            parts.append(_EN_SMALL[n])
    else:
        t, u = divmod(n, 10)
        parts.append(_EN_TENS[t * 10] + (f"-{_EN_SMALL[u]}" if u else ""))
    return " ".join(parts)


def _en_int(n):
    if n == 0:
        return "zero"
    parts = []
    for scale, name in ((1_000_000_000, "billion"), (1_000_000, "million"), (1_000, "thousand")):
        q, n = divmod(n, scale)
        if q:
            parts.append(_en_under_1000(q) + " " + name)
    if n:
        parts.append(_en_under_1000(n))
    return " ".join(parts)


# --------------------------------------------------------------- French
_FR_SMALL = ["zéro", "un", "deux", "trois", "quatre", "cinq", "six", "sept",
             "huit", "neuf", "dix", "onze", "douze", "treize", "quatorze",
             "quinze", "seize", "dix-sept", "dix-huit", "dix-neuf"]
_FR_TENS = {20: "vingt", 30: "trente", 40: "quarante", 50: "cinquante", 60: "soixante"}


def _fr_under_100(n):
    if n < 20:
        return _FR_SMALL[n]
    if n < 70:
        t, u = divmod(n, 10)
        base = _FR_TENS[t * 10]
        if u == 0:
            return base
        if u == 1:
            return base + " et un"
        return base + "-" + _FR_SMALL[u]
    if n < 80:  # 70s = soixante + 10..19
        r = n - 60
        if r == 11:
            return "soixante et onze"
        return "soixante-" + _FR_SMALL[r]
    if n == 80:
        return "quatre-vingts"
    # 80s/90s = quatre-vingt + 1..19
    return "quatre-vingt-" + _fr_under_100(n - 80) if n > 90 or n == 90 else "quatre-vingt-" + _FR_SMALL[n - 80]


def _fr_under_1000(n):
    parts = []
    h, n = divmod(n, 100)
    if h:
        parts.append("cent" if h == 1 else _FR_SMALL[h] + " cents")
    if n:
        parts.append(_fr_under_100(n))
    return " ".join(parts) if parts else "zéro"


def _fr_int(n):
    if n == 0:
        return "zéro"
    parts = []
    mil, n = divmod(n, 1_000_000)
    if mil:
        parts.append("un million" if mil == 1 else _fr_under_1000(mil) + " millions")
    th, n = divmod(n, 1_000)
    if th:
        parts.append("mille" if th == 1 else _fr_under_1000(th) + " mille")
    if n:
        parts.append(_fr_under_1000(n))
    return " ".join(parts)


# -------------------------------------------------------------- Turkish
_TR_SMALL = ["sıfır", "bir", "iki", "üç", "dört", "beş", "altı", "yedi",
             "sekiz", "dokuz"]
_TR_TENS = {10: "on", 20: "yirmi", 30: "otuz", 40: "kırk", 50: "elli",
            60: "altmış", 70: "yetmiş", 80: "seksen", 90: "doksan"}


def _tr_under_1000(n):
    parts = []
    h, n = divmod(n, 100)
    if h:
        parts.append(("yüz" if h == 1 else _TR_SMALL[h] + " yüz"))
    t, u = divmod(n, 10)
    if t:
        parts.append(_TR_TENS[t * 10])
    if u:
        parts.append(_TR_SMALL[u])
    return " ".join(parts) if parts else "sıfır"


def _tr_int(n):
    if n == 0:
        return "sıfır"
    parts = []
    mil, n = divmod(n, 1_000_000)
    if mil:
        parts.append(_tr_under_1000(mil) + " milyon")
    th, n = divmod(n, 1_000)
    if th:
        parts.append("bin" if th == 1 else _tr_under_1000(th) + " bin")
    if n:
        parts.append(_tr_under_1000(n))
    return " ".join(parts)


# --------------------------------------------------------------- Arabic
_AR_UNITS = ["", "واحد", "اثنان", "ثلاثة", "أربعة", "خمسة", "ستة", "سبعة",
             "ثمانية", "تسعة", "عشرة", "أحد عشر", "اثنا عشر", "ثلاثة عشر",
             "أربعة عشر", "خمسة عشر", "ستة عشر", "سبعة عشر", "ثمانية عشر",
             "تسعة عشر"]
_AR_TENS = {20: "عشرون", 30: "ثلاثون", 40: "أربعون", 50: "خمسون",
            60: "ستون", 70: "سبعون", 80: "ثمانون", 90: "تسعون"}
_AR_HUND = {1: "مائة", 2: "مائتان", 3: "ثلاثمائة", 4: "أربعمائة",
            5: "خمسمائة", 6: "ستمائة", 7: "سبعمائة", 8: "ثمانمائة",
            9: "تسعمائة"}


def _ar_under_100(n):
    if n < 20:
        return _AR_UNITS[n]
    t, u = divmod(n, 10)
    if u:
        return _AR_UNITS[u] + " و" + _AR_TENS[t * 10]
    return _AR_TENS[t * 10]


def _ar_under_1000(n):
    parts = []
    h, n = divmod(n, 100)
    if h:
        parts.append(_AR_HUND[h])
    if n:
        parts.append(_ar_under_100(n))
    return " و".join(parts) if parts else "صفر"


def _ar_int(n):
    if n == 0:
        return "صفر"
    parts = []
    mil, n = divmod(n, 1_000_000)
    if mil:
        parts.append(_ar_under_1000(mil) + " مليون")
    th, n = divmod(n, 1_000)
    if th:
        if th == 1:
            parts.append("ألف")
        elif th == 2:
            parts.append("ألفان")
        else:
            parts.append(_ar_under_1000(th) + " ألف")
    if n:
        parts.append(_ar_under_1000(n))
    return " و".join(parts)


_BUILTIN_INT = {"hi": _hi_int, "ur": _ur_int, "es": _es_int, "en": _en_int,
                "fr": _fr_int, "tr": _tr_int, "ar": _ar_int}
_POINT_WORD = {"hi": "दशमलव", "ur": "اعشاریہ", "es": "punto", "en": "point",
               "fr": "virgule", "de": "Komma", "tr": "nokta", "ar": "نقطة"}
_DIGIT_WORD = {"hi": _HI_0_99, "ur": _UR_0_99}  # per-digit tables for decimals

# Native digit blocks seen in Argos output -> ASCII
_DIGIT_TRANSLATE = {}
for _base in (0x0660, 0x06F0, 0x0966, 0x09E6, 0x0A66, 0x0AE6, 0x0B66,
              0x0BE6, 0x0C66, 0x0CE6, 0x0D66, 0x0DE6, 0x0E50, 0x0ED0,
              0x1040, 0x17E0, 0x1810, 0xFF10):
    for _i in range(10):
        _DIGIT_TRANSLATE[_base + _i] = str(_i)


def _int_to_words(n, lang):
    """Integer -> words in lang, or None if no reliable converter."""
    if _n2w is not None and lang in _N2W_LANG:
        try:
            return _n2w(n, lang=_N2W_LANG[lang])
        except Exception:
            pass
    fn = _BUILTIN_INT.get(lang)
    return fn(n) if fn else None


def _num_to_words(numstr, lang):
    """One numeric token ('1,234', '3.5', '800') -> words, or None."""
    s = numstr.replace(",", "")
    if "." in s:
        ip, fp = s.split(".", 1)
        whole = _int_to_words(int(ip) if ip else 0, lang)
        if whole is None:
            return None
        point = _POINT_WORD.get(lang, "point")
        if lang in _DIGIT_WORD:
            frac = " ".join(_DIGIT_WORD[lang][int(d)] for d in fp)
        elif _n2w is not None:
            try:
                frac = " ".join(_n2w(int(d), lang=_N2W_LANG.get(lang, "en")) for d in fp)
            except Exception:
                frac = " ".join(_EN_SMALL[int(d)] for d in fp)
        else:
            frac = " ".join(_EN_SMALL[int(d)] for d in fp)
        return f"{whole} {point} {frac}"
    return _int_to_words(int(s), lang)


_NUM_RE = re.compile(r"\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?")


def normalize_digits(text, lang):
    """Replace every digit string in `text` with number-words in the
    target language/script. Returns (new_text, n_replacements).
    Languages with no reliable local converter return the text
    unchanged with 0 replacements (caller logs it)."""
    if not text:
        return text, 0
    text = text.translate(_DIGIT_TRANSLATE)
    count = [0]

    def repl(m):
        words = _num_to_words(m.group(0), lang)
        if words is None:
            return m.group(0)
        count[0] += 1
        return words

    return _NUM_RE.sub(repl, text), count[0]


def has_converter(lang):
    return (_n2w is not None and lang in _N2W_LANG) or lang in _BUILTIN_INT


if __name__ == "__main__":  # quick self-check
    for lang, txt in [("hi", "व्हेल 45 फीट लंबा था, विस्फोट 800 फीट, 49 साल बाद"),
                      ("es", "La ballena tenía 45 pies y 800 más"),
                      ("ur", "49 سال بعد اور 800 فٹ"),
                      ("en", "45 feet and 1,250 people")]:
        out, n = normalize_digits(txt, lang)
        print(f"{lang}: {n} -> {out}")
