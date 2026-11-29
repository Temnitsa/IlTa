#!/usr/bin/env python3
"""Build the IlTa English vocabulary pack (En-En flashcards, ~1000 words).

Output
------
app/src/main/assets/data/vocabulary/words_1000.json

Sources (all free; see docs/vocabulary-sources.md for licences and attribution)
-------------------------------------------------------------------------------
* Frequency list  : hermitdave/FrequencyWords, 2018 English 50k (content CC-BY-SA-4.0)
                    https://raw.githubusercontent.com/hermitdave/FrequencyWords/master/content/2018/en/en_50k.txt
* Definitions/POS : Open English WordNet 2024 (CC-BY-4.0) for pronunciation and,
                    where the gloss is unchanged, for definitions; Princeton WordNet 3.0
                    (WordNet licence) is used for sense ordering/frequency counts and as
                    the definition fallback.  OEWN does not carry PWN sense numbers, so the
                    canonical WordNet sense order/frequency is taken from PWN 3.0.
* Examples        : Tatoeba English sentences + English-Russian links (CC-BY-2.0-FR)
                    https://downloads.tatoeba.org/exports/
* POS stats       : SemCor counts shipped with WordNet; Brown Corpus (NLTK data) only as
                    a fallback for words that have no SemCor count.  No corpus text is
                    redistributed.

Everything is cached in tools/.vocab-cache/ (git-ignored).  Run:

    python3 tools/build_vocabulary.py

The build is deterministic.  It downloads ~71 MB on the first run and takes
roughly 2-3 minutes.
"""

from __future__ import annotations

import bz2
import gzip
import html
import json
import re
import sys
import time
import urllib.request
import zipfile
from collections import defaultdict
from pathlib import Path

# --------------------------------------------------------------------------- #
# Configuration
# --------------------------------------------------------------------------- #

ROOT = Path(__file__).resolve().parent.parent
TOOLS = Path(__file__).resolve().parent
CACHE = TOOLS / ".vocab-cache"
OUT_DIR = ROOT / "app" / "src" / "main" / "assets" / "data" / "vocabulary"
OUT_PATH = OUT_DIR / "words_1000.json"

TARGET_WORDS = 1000
MAX_RANK = 2500
MAX_SENSES = 2
MAX_EXAMPLES = 2

FREQ_URL = "https://raw.githubusercontent.com/hermitdave/FrequencyWords/master/content/2018/en/en_50k.txt"
OEWN_URL = "https://en-word.net/static/english-wordnet-2024.xml.gz"
NLTK_WORDNET_ZIP = "https://raw.githubusercontent.com/nltk/nltk_data/gh-pages/packages/corpora/wordnet.zip"
NLTK_BROWN_ZIP = "https://raw.githubusercontent.com/nltk/nltk_data/gh-pages/packages/corpora/brown.zip"
TATOEBA_ENG = "https://downloads.tatoeba.org/exports/per_language/eng/eng_sentences.tsv.bz2"
TATOEBA_RUS = "https://downloads.tatoeba.org/exports/per_language/rus/rus_sentences.tsv.bz2"
TATOEBA_LINKS = "https://downloads.tatoeba.org/exports/per_language/rus/rus-eng_links.tsv.bz2"

FILES = {
    "frequency": (CACHE / "en_50k.txt", FREQ_URL, 300_000),
    "oewn": (CACHE / "english-wordnet-2024.xml.gz", OEWN_URL, 8_000_000),
    "tatoeba_eng": (CACHE / "eng_sentences.tsv.bz2", TATOEBA_ENG, 20_000_000),
    "tatoeba_rus": (CACHE / "rus_sentences.tsv.bz2", TATOEBA_RUS, 12_000_000),
    "tatoeba_links": (CACHE / "rus-eng_links.tsv.bz2", TATOEBA_LINKS, 4_000_000),
}
NLTK_DIR = CACHE / "nltk_data"
NLTK_ZIPS = {
    "wordnet": (CACHE / "wordnet.zip", NLTK_WORDNET_ZIP, 9_000_000),
    "brown": (CACHE / "brown.zip", NLTK_BROWN_ZIP, 2_500_000),
}
NLTK_TAGGER = (
    CACHE / "averaged_perceptron_tagger_eng.zip",
    "https://raw.githubusercontent.com/nltk/nltk_data/gh-pages/packages/taggers/averaged_perceptron_tagger_eng.zip",
    1_000_000,
)

POS_LIST = ["n", "v", "a", "r"]
POS_NAME = {"n": "noun", "v": "verb", "a": "adjective", "r": "adverb"}

# Frequency-list tokens that are function words, numerals, interjections,
# abbreviations, profanity or name remnants.  WordNet has entries for many of
# them, but they are not vocabulary in the sense of this pack.
STOPWORDS = set(
    """
    a an the and or but nor for so yet if then than because since while though although
    unless until when where which who whom whose what why how that this these those there here
    i you he she it we they me him her us them my your his its our their mine yours hers ours
    theirs myself yourself himself herself itself ourselves yourselves themselves oneself
    someone somebody anyone anybody everyone everybody something anything everything nothing
    none nobody
    be am is are was were been being have has had having do does did doing done
    will would shall should can could may might must ought
    not no
    does did done has had having is are was were been being am
    of in on at to from by with without about against between among through during before after
    above below under over across behind beside besides near inside outside onto into upon off
    out up down past throughout till toward towards within via per along alongside amid amidst
    around beyond despite except regarding concerning versus
    and or but nor so yet because although though since unless until while whereas whether if
    than as when where once whenever wherever however according plus
    all any some every each both either neither few several many much more most less least
    enough another such
    zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen
    fifteen sixteen seventeen eighteen nineteen twenty thirty forty fifty sixty seventy
    eighty ninety hundred thousand million billion trillion dozen
    first second third fourth fifth sixth seventh eighth ninth tenth
    mr mrs ms dr prof st jr sr vs etc eg ie tv dvd cd pc ok id ip usa uk un eu dna rna fbi
    cia gps atm faq ceo mph km kg lb oz ft jan feb mar apr jun jul aug sep oct nov dec
    oh ah aha eh hey hi hello yeah yep yes yay wow oops ouch ugh huh um hmm mm shh bye
    goodbye okay alas please thanks congratulations cheers aah er la ha ow aw aww yuck
    hooray ooh nah nope duh meh phew whoa yippee
    de la le el los las del di du des da dos das der die und et en un une il elle je tu que
    qui dans pour avec sur pas moi toi nous vous ils elles ce cette ces mon ton son notre
    votre leur est sont avoir etre fait faire dit comme mais ou si non oui ne rien tout
    tous toute tres bien mal aussi encore toujours jamais deja ici la maintenant alors donc car
    em ma mil doc ho lab ga max mum
    bobby jimmy billy tommy danny johnny charlie jackie mickey nicky jim bob tom john james
    mary david michael robert william richard thomas charles joseph daniel matthew anthony
    donald steven andrew kenneth joshua kevin brian george edward ronald timothy jason
    jeffrey ryan jacob gary nicholas eric jonathan stephen larry justin scott brandon
    benjamin samuel gregory alexander patrick raymond dennis jerry tyler aaron jose adam
    nathan douglas zachary peter kyle walter ethan jeremy harold keith sean arthur austin
    noah lawrence jesse joe bryan jordan albert dylan bruce willie gabriel alan juan logan
    wayne ralph roy eugene randy vincent russell elijah louis philip
    fuck fucking fucker motherfucker shit shitty bitch bastard ass arse crap piss dick cock
    whore slut nigger nigga fag faggot retard retarded porn pussy tits boobs cum damn damned goddamn
    asshole bullshit prick cunt twat bollocks wank turd douche jackass
    """
    .split()
)

# Tokens that are really contracted auxiliaries ("don't" -> "don", ...).
CONTRACTION_STEMS = set(
    "don won haven hadn hasn doesn didn isn aren wasn weren wouldn shouldn couldn mustn needn shan mightn ain".split()
)

# Plural-only / mass / lexicalised plural lemmas that must stay as they are.
DOUBLE_PAST = {
    "learn", "dream", "burn", "spell", "spill", "spoil", "smell", "leap", "shine",
    "speed", "wed", "lean", "kneel", "light", "prove", "dive", "plead", "show",
    "sew", "sow", "mow", "hew",
}

MANUAL_PLURALS = {
    "person": ["people"],
    "bus": ["buses"],
}

INVARIANT_VERBS = {
    "cut", "put", "hit", "set", "let", "bet", "cost", "hurt", "shut", "spread",
    "burst", "cast", "rid", "split", "quit", "read", "shed", "thrust", "upset",
    "beware", "offset", "outsource",
}

KEEP_PLURAL = {
    "data", "media", "news", "series", "species", "means", "clothes", "pants",
    "jeans", "shorts", "glasses", "scissors", "premises", "headquarters", "goods",
    "savings", "earnings", "belongings", "surroundings", "congratulations", "thanks",
}

WORD_RE = re.compile(r"[A-Za-z]+(?:'[A-Za-z]+)?")
ALPHA_RE = re.compile(r"^[a-z]{2,}$")
UPPER_START_RE = re.compile(r"^[\"'(]?[A-Z]")
SENT_END_RE = re.compile(r"[.!?][\"')]?$")

# --------------------------------------------------------------------------- #
# Small helpers
# --------------------------------------------------------------------------- #


def log(msg: str) -> None:
    print(msg, flush=True)


def norm_gloss(text: str) -> str:
    """Normalise a gloss for matching NLTK/PWN and OEWN glosses."""
    text = html.unescape(text).lower()
    text = re.sub(r"[^a-z0-9]+", " ", text)
    return " ".join(text.split())


def download(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + ".part")
    req = urllib.request.Request(url, headers={"User-Agent": "IlTa-vocab-builder/1.0"})
    log(f"  downloading {url}")
    with urllib.request.urlopen(req, timeout=120) as resp, open(tmp, "wb") as fh:
        total = 0
        while True:
            chunk = resp.read(1 << 20)
            if not chunk:
                break
            fh.write(chunk)
            total += len(chunk)
    tmp.replace(dest)
    log(f"  saved {dest.name} ({total / 1e6:.1f} MB)")


def ensure_inputs() -> None:
    log("[1/9] checking cached inputs")
    for key, (path, url, min_size) in FILES.items():
        if path.exists() and path.stat().st_size >= min_size:
            log(f"  cached {path.name} ({path.stat().st_size / 1e6:.1f} MB)")
            continue
        download(url, path)
        if path.stat().st_size < min_size:
            raise RuntimeError(f"{path} is suspiciously small after download")

    for name, (path, url, min_size) in NLTK_ZIPS.items():
        target = NLTK_DIR / "corpora" / name
        if target.is_dir() and any(target.iterdir()):
            continue
        if not path.exists() or path.stat().st_size < min_size:
            download(url, path)
        target.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(path) as zf:
            zf.extractall(NLTK_DIR / "corpora")
        log(f"  extracted NLTK {name}")

    tagger_path, tagger_url, tagger_min = NLTK_TAGGER
    tagger_dir = NLTK_DIR / "taggers" / "averaged_perceptron_tagger_eng"
    if not (tagger_dir.is_dir() and any(tagger_dir.iterdir())):
        if not tagger_path.exists() or tagger_path.stat().st_size < tagger_min:
            download(tagger_url, tagger_path)
        (NLTK_DIR / "taggers").mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(tagger_path) as zf:
            zf.extractall(NLTK_DIR / "taggers")
        log("  extracted NLTK averaged_perceptron_tagger_eng")


# --------------------------------------------------------------------------- #
# Source loading
# --------------------------------------------------------------------------- #


def load_frequency() -> tuple[list[tuple[int, str]], dict[str, int], dict[str, int]]:
    rows: list[tuple[int, str]] = []
    rank_of: dict[str, int] = {}
    count_of: dict[str, int] = {}
    with open(FILES["frequency"][0], encoding="utf-8") as fh:
        for i, line in enumerate(fh):
            parts = line.split()
            if len(parts) != 2:
                continue
            word, count = parts[0], int(parts[1])
            rank_of[word] = i + 1
            count_of[word] = count
            if i + 1 <= MAX_RANK:
                rows.append((i + 1, word))
    log(f"  frequency list: {len(rows)} tokens in top {MAX_RANK}")
    return rows, rank_of, count_of


def load_wordnet():
    try:
        import nltk
    except ImportError as exc:  # pragma: no cover
        raise SystemExit(
            "nltk is required for WordNet sense order/POS counts.\nInstall it with: pip install nltk"
        ) from exc
    if str(NLTK_DIR) not in nltk.data.path:
        nltk.data.path.insert(0, str(NLTK_DIR))
    from nltk.corpus import wordnet as wn

    # Warm up + make sure the data is actually readable.
    wn.ensure_loaded()
    return wn


def load_exceptions() -> dict[str, dict[str, list[str]]]:
    """WordNet morphological exception files: form -> [base, ...]."""
    out: dict[str, dict[str, list[str]]] = {}
    wn_dir = NLTK_DIR / "corpora" / "wordnet"
    for name in ["verb", "noun", "adj", "adv"]:
        mapping: dict[str, list[str]] = defaultdict(list)
        for line in (wn_dir / f"{name}.exc").read_text(encoding="utf-8").splitlines():
            parts = line.split()
            if len(parts) >= 2:
                for base in parts[1:]:
                    mapping[parts[0]].append(base)
        out[name] = dict(mapping)
    return out


def load_brown_counts() -> dict[str, dict[str, int]]:
    """Brown Corpus POS counts: word -> {n/v/a/r: count}.  Used only as a
    fallback when SemCor gives no signal for a word."""
    counts: dict[str, dict[str, int]] = defaultdict(lambda: defaultdict(int))
    brown_dir = NLTK_DIR / "corpora" / "brown"
    files = sorted(p for p in brown_dir.iterdir() if re.fullmatch(r"[a-z]{2}\d{2}", p.name))
    for path in files:
        text = path.read_text(encoding="latin-1")
        for token in text.split():
            if "/" not in token:
                continue
            word, tag = token.rsplit("/", 1)
            if not re.fullmatch(r"[A-Za-z][A-Za-z'\-]*", word):
                continue
            tag = tag.lower()
            if tag.startswith(("nn", "nr")):
                cls = "n"
            elif tag.startswith("vb"):
                cls = "v"
            elif tag.startswith("jj"):
                cls = "a"
            elif tag.startswith("rb"):
                cls = "r"
            else:
                continue
            counts[word.lower()][cls] += 1
    log(f"  Brown Corpus POS counts: {len(counts)} word types")
    return {w: dict(c) for w, c in counts.items()}


def load_oewn() -> tuple[dict[tuple[str, str], dict[str, str]], dict[tuple[str, str], str]]:
    """Return ({ (lemma, pos): {normalised_gloss: raw_gloss} }, {(lemma,pos): ipa})."""
    log("  parsing Open English WordNet 2024")
    with gzip.open(FILES["oewn"][0], "rt", encoding="utf-8") as fh:
        data = fh.read()

    synset_defs: dict[str, str] = {}
    for match in re.finditer(r'<Synset id="([^"]+)"[^>]*>(.*?)</Synset>', data, re.S):
        synset_id, body = match.group(1), match.group(2)
        dmatch = re.search(r"<Definition>(.*?)</Definition>", body, re.S)
        if dmatch:
            synset_defs[synset_id] = html.unescape(dmatch.group(1)).strip()

    glosses: dict[tuple[str, str], dict[str, str]] = defaultdict(dict)
    ipa: dict[tuple[str, str], str] = {}
    entries = 0
    for match in re.finditer(r"<LexicalEntry id=\"[^\"]*\">(.*?)</LexicalEntry>", data, re.S):
        body = match.group(1)
        lmatch = re.search(r'<Lemma writtenForm="([^"]+)" partOfSpeech="([nvar])"', body)
        if not lmatch:
            continue
        lemma = html.unescape(lmatch.group(1)).lower()
        pos = lmatch.group(2)
        entries += 1
        if (lemma, pos) not in ipa:
            prons = re.findall(
                r'<Pronunciation(?: variety="([^"]+)")?>([^<]+)</Pronunciation>', body
            )
            if prons:
                us = [p for variety, p in prons if variety == "US"]
                ipa[(lemma, pos)] = html.unescape((us or [prons[0][1]])[0]).strip()
        for smatch in re.finditer(r'<Sense [^>]*synset="([^"]+)"', body):
            raw = synset_defs.get(smatch.group(1))
            if raw:
                glosses[(lemma, pos)][norm_gloss(raw)] = raw
    log(f"  OEWN: {entries} lexical entries, {len(synset_defs)} synsets, {len(ipa)} with IPA")
    return dict(glosses), ipa


def load_semcor(wn, lemma: str) -> dict[str, int]:
    totals = {}
    for pos in POS_LIST:
        total = 0
        for synset in wn.synsets(lemma, pos=pos):
            for lemma_obj in synset.lemmas():
                if lemma_obj.name().lower().replace("_", " ") == lemma:
                    total += max(lemma_obj.count(), 0)
        totals[pos] = total
    return totals


# --------------------------------------------------------------------------- #
# Word selection
# --------------------------------------------------------------------------- #


def make_has_lemma(wn):
    cache: dict[tuple[str, str], bool] = {}

    def has_lemma(word: str, pos: str) -> bool:
        key = (word, pos)
        if key in cache:
            return cache[key]
        found = False
        if word:
            for synset in wn.synsets(word, pos=pos):
                for lemma_obj in synset.lemmas():
                    if lemma_obj.name().lower().replace("_", " ") == word:
                        found = True
                        break
                if found:
                    break
        cache[key] = found
        return found

    return has_lemma


def noun_base_candidates(token: str, exc: dict[str, dict[str, list[str]]]) -> list[str]:
    bases = list(exc["noun"].get(token, []))
    if token.endswith("ies") and len(token) > 4:
        bases.append(token[:-3] + "y")
    if token.endswith("ves") and len(token) > 4:
        bases.extend([token[:-3] + "f", token[:-3] + "fe"])
    if token.endswith("es"):
        bases.extend([token[:-2], token[:-1]])
    if token.endswith("s") and not token.endswith("ss"):
        bases.append(token[:-1])
    if token.endswith("i"):
        bases.append(token[:-1] + "us")
    seen, out = set(), []
    for base in bases:
        if base and base != token and base not in seen:
            seen.add(base)
            out.append(base)
    return out


def verb_base_candidates(token: str, exc: dict[str, dict[str, list[str]]]) -> list[str]:
    bases = list(exc["verb"].get(token, []))
    if token.endswith("ing") and len(token) > 4:
        stem = token[:-3]
        bases.extend([stem, stem + "e"])
        if len(stem) > 2 and stem[-1] == stem[-2] and stem[-1] not in "aeiou":
            bases.append(stem[:-1])
    if token.endswith("ied") and len(token) > 4:
        bases.append(token[:-3] + "y")
    if token.endswith("ed") and len(token) > 3:
        stem = token[:-2]
        bases.extend([stem, stem + "e"])
        if len(stem) > 2 and stem[-1] == stem[-2] and stem[-1] not in "aeiou":
            bases.append(stem[:-1])
    if token.endswith("ies") and len(token) > 4:
        bases.append(token[:-3] + "y")
    if token.endswith("es"):
        bases.extend([token[:-2], token[:-1]])
    if token.endswith("s") and not token.endswith("ss"):
        bases.append(token[:-1])
    seen, out = set(), []
    for base in bases:
        if base and base != token and base not in seen:
            seen.add(base)
            out.append(base)
    return out


def adj_base_candidates(token: str, exc: dict[str, dict[str, list[str]]]) -> list[str]:
    bases = list(exc["adj"].get(token, []))
    if token.endswith("er") and len(token) > 4:
        bases.extend([token[:-2], token[:-1]])
    if token.endswith("est") and len(token) > 5:
        bases.extend([token[:-3], token[:-2]])
    if token.endswith("ier") and len(token) > 4:
        bases.append(token[:-3] + "y")
    if token.endswith("iest") and len(token) > 5:
        bases.append(token[:-4] + "y")
    seen, out = set(), []
    for base in bases:
        if base and base != token and base not in seen:
            seen.add(base)
            out.append(base)
    return out


def clean_definition(raw: str) -> str:
    """Turn a WordNet gloss into readable card text."""
    s = html.unescape(raw)
    s = re.sub(r"\s+", " ", s).strip()

    # Drop trailing usage notes such as "(`whole' is often used informally ...)".
    while True:
        match = re.search(r"\(([^()]*)\)\s*$", s)
        if not match:
            break
        inner = match.group(1).lower()
        if any(
            marker in inner
            for marker in (
                "`", "\u2018", "\u2019", "informal", "nonstandard", "colloquial",
                "obsolete", "dialectal", "e.g.", "i.e.",
            )
        ):
            s = s[: match.start()].strip(" ;,")
        else:
            break

    s = s.replace("``", '"').replace("''", '"').replace("`", "'").strip()

    # Strip leading domain/usage labels: "(physics) ...", "(criminal law) ...".
    for _ in range(2):
        match = re.match(r"^\(([^()]{1,70})\)\s*", s)
        if not match:
            break
        s = s[match.end() :].strip()

    # "used of physical heat; having ..." -> "having ..."
    match = re.match(r"^used of [^;]{1,90};\s*", s, re.I)
    if match:
        s = s[match.end() :].strip()

    # PWN glosses sometimes carry empty segments and lexicographer attributions.
    kept = []
    for part in s.split(";"):
        part = part.strip()
        if not part:
            continue
        if re.match(r"^-{1,2}\s*[A-Za-z. ]{1,40}$", part):
            continue
        if re.match(r"^(used|often|usually|especially|typically|e\.g\.|i\.e\.|cf\.)\b", part, re.I):
            continue
        kept.append(part)
    s = "; ".join(kept)
    s = re.sub(r"\s*[;,]\s*$", "", s).strip()
    s = re.sub(r"\s+", " ", s)

    if not s:
        return ""
    s = s[0].upper() + s[1:]
    if not s.endswith((".", "!", "?")):
        s += "."
    return s


# A handful of core WordNet glosses are too short for the >=20 character rule.
# They are expanded minimally, preserving the WordNet meaning.
SHORT_GLOSS_FIXES = {
    "a human being": "A human being; an individual man, woman, or child.",
    "the organ of sight": "The organ of sight; the part of the body used for seeing.",
}

# WordNet's PWN era sense list puts archaic/technical senses first for a few
# words.  Pin the learner-relevant sense(s) explicitly (synset names are checked
# against the loaded WordNet so a missing one is simply skipped).
MANUAL_SENSES = {
    ("gay", "a"): ["gay.s.06"],
    ("van", "n"): ["van.n.05"],
}


def cap_definition(text: str, limit: int = 200) -> str:
    """Cap a gloss at `limit` characters, cutting at a clause boundary."""
    if len(text) <= limit:
        return text
    head = text[:limit]
    best = -1
    for sep in (". ", "; ", ", ", " \u2014 "):
        index = head.rfind(sep)
        if index > best:
            best = index
    if best >= 60:
        cut = head[: best + len(sep)].rstrip()
    else:
        index = head.rfind(" ")
        cut = head[: index if index > 0 else limit].rstrip()
    cut = cut.rstrip(" ,;:")
    if not cut.endswith((".", "!", "?")):
        cut += "."
    return cut


def definition_spoils(definition: str, forms: list[str]) -> bool:
    """True if the definition starts any word with the lemma or an inflected form."""
    text = definition.lower()
    for form in forms:
        if re.search(r"\b" + re.escape(form.lower()) + r"\w*", text):
            return True
    return False


def build_senses(
    wn,
    lemma: str,
    pos: str,
    oewn_glosses: dict[tuple[str, str], dict[str, str]],
) -> list[dict]:
    senses = []
    seen_defs = set()
    oewn_lookup = oewn_glosses.get((lemma, pos), {})
    manual = MANUAL_SENSES.get((lemma, pos))
    if manual:
        synsets = []
        for name in manual:
            try:
                synsets.append(wn.synset(name))
            except Exception:
                pass
    else:
        synsets = wn.synsets(lemma, pos=pos)
    for synset in synsets:
        if not any(
            lemma_obj.name().lower().replace("_", " ") == lemma for lemma_obj in synset.lemmas()
        ):
            continue
        raw = synset.definition()
        candidates = []
        if norm_gloss(raw) in oewn_lookup:
            candidates.append(oewn_lookup[norm_gloss(raw)])
        candidates.append(raw)
        definition = ""
        fixed = SHORT_GLOSS_FIXES.get(norm_gloss(raw))
        if fixed:
            definition = fixed
        else:
            for candidate in candidates:
                definition = clean_definition(candidate)
                if len(definition) >= 20:
                    break
        definition = cap_definition(definition)
        if len(definition) < 20:
            continue
        key = definition.lower()
        if key in seen_defs:
            continue
        seen_defs.add(key)
        senses.append({"definition": definition, "synset": synset.name()})
        if len(senses) >= MAX_SENSES:
            break
    return senses


def choose_pos(
    wn,
    has_lemma,
    lemma: str,
    token: str,
    semcor: dict[str, int],
    brown: dict[str, dict[str, int]],
) -> str | None:
    if max(semcor.values()) > 0:
        return max(POS_LIST, key=lambda p: (semcor[p], -POS_LIST.index(p)))
    brown_counts = brown.get(lemma, {})
    if brown_counts and max(brown_counts.values()) > 0:
        return max(POS_LIST, key=lambda p: (brown_counts.get(p, 0), -POS_LIST.index(p)))
    # Last resort: prefer the POS in which the surface token itself is a lemma.
    for pos in POS_LIST:
        if has_lemma(token, pos):
            return pos
    for pos in POS_LIST:
        if has_lemma(lemma, pos):
            return pos
    return None


# Forms that look inflected but are lexicalised words learners need as entries.
LEXICALIZED = {
    # nouns
    "morning", "evening", "meeting", "building", "wedding", "beginning", "feeling",
    "living", "thought", "shot", "bit", "ground", "rose", "business", "news",
    "means", "clothes", "pants", "clothing", "meaning", "hearing",
    # verbs / adjectives that are also base forms
    "lay", "left", "lost", "born", "broken", "drunk", "known", "written",
    # common participial adjectives
    "interested", "interesting", "excited", "exciting", "tired", "scared",
    "worried", "surprising", "surprised", "amazing", "boring", "bored",
    "married", "used", "prepared", "concerned", "crowded", "pleased",
    "satisfied", "disappointed", "embarrassed", "confused", "frightened",
    "talented", "moving", "missing", "willing", "following", "finished",
    "closed",
}


def is_inflected_form(wn, token, exc, has_lemma, count_of) -> bool:
    """True for regular/irregular verb forms and comparatives.

    Plural nouns are deliberately *not* handled here: they are mapped to their
    singular lemma by the noun branch of select_words().
    """
    if token in LEXICALIZED:
        return False

    for base in exc["verb"].get(token, []):
        if (
            base != token
            and base not in STOPWORDS
            and has_lemma(base, "v")
            and count_of.get(base, 0) > 0
        ):
            return True

    for name, pos in (("adj", "a"), ("adv", "r")):
        for base in exc[name].get(token, []):
            if (
                base != token
                and base not in STOPWORDS
                and has_lemma(base, pos)
                and count_of.get(base, 0) > 0
            ):
                return True

    if token.endswith("ing"):
        for base in verb_base_candidates(token, exc):
            if (
                base not in STOPWORDS
                and has_lemma(base, "v")
                and count_of.get(base, 0) > 0
            ):
                return True
    if token.endswith("ed") and not token.endswith("eed"):
        for base in verb_base_candidates(token, exc):
            if (
                base not in STOPWORDS
                and has_lemma(base, "v")
                and count_of.get(base, 0) > 0
            ):
                return True

    # Regular comparative/superlative of a short adjective (older, easier), but
    # never a noun that merely ends in -er (number, owner, water).
    if token.endswith(("er", "est")):
        noun_count = 0
        for synset in wn.synsets(token, pos="n"):
            for lemma_obj in synset.lemmas():
                if lemma_obj.name().lower() == token:
                    noun_count += max(lemma_obj.count(), 0)
        if noun_count < 10:
            for base in adj_base_candidates(token, exc):
                if (
                    base not in STOPWORDS
                    and has_lemma(base, "a")
                    and count_of.get(base, 0) > 0
                ):
                    return True
    return False


def select_words(
    rows, rank_of, count_of, wn, exc, has_lemma, oewn_glosses, brown
) -> tuple[list[dict], dict]:
    selected: list[dict] = []
    seen_lemmas: set[str] = set()
    semcor_cache: dict[str, dict[str, int]] = {}
    stats = {"words_dropped_spoiler": 0, "senses_dropped_spoiler": 0}

    for rank, token in rows:
        if len(selected) >= TARGET_WORDS:
            break
        if not ALPHA_RE.match(token):
            continue
        if token in STOPWORDS or token in CONTRACTION_STEMS:
            continue
        if is_proper_name(token):
            continue
        if is_inflected_form(wn, token, exc, has_lemma, count_of):
            continue

        noun_bases = [
            b
            for b in noun_base_candidates(token, exc)
            if has_lemma(b, "n") and count_of.get(b, 0) > 0
        ]
        noun_bases.sort(key=lambda b: (rank_of.get(b, 10**9), b))

        candidates: list[str] = []
        plural_mode = bool(noun_bases) and token not in KEEP_PLURAL and has_lemma(token, "n")

        # 1) Noun plurals are mapped to their singular lemma (teeth -> tooth),
        #    except for lexicalised plurals (data, news, clothes, ...).  Once a
        #    token is treated as a plural, it must not leak back in via another
        #    POS (lots/arms/eyes are all covered by their singular).
        if plural_mode:
            for base in noun_bases:
                if base not in seen_lemmas:
                    candidates = [base]
                    break
        else:
            # 2) Exact token lemma (still a content word after filtering).
            if has_lemma(token, "n"):
                candidates.append(token)

            # 3) Verb / adjective / adverb lemmas and their irregular or
            #    comparative bases, chosen by first appearance in the frequency
            #    list.
            for pos, base_fn in (("v", verb_base_candidates), ("a", adj_base_candidates)):
                bases = [
                    b
                    for b in base_fn(token, exc)
                    if has_lemma(b, pos) and count_of.get(b, 0) > 0
                ]
                if has_lemma(token, pos):
                    bases.append(token)
                if bases:
                    bases.sort(
                        key=lambda b: (rank_of.get(b, 10**9), 0 if b == token else 1, b)
                    )
                    for base in bases:
                        if base not in seen_lemmas:
                            candidates.append(base)
                            break

            # Adverbs: only irregular forms (well -> better/best).
            adv_bases = [b for b in exc["adv"].get(token, []) if has_lemma(b, "r")]
            if has_lemma(token, "r"):
                adv_bases.append(token)
            if adv_bases:
                adv_bases.sort(
                    key=lambda b: (rank_of.get(b, 10**9), 0 if b == token else 1, b)
                )
                for base in adv_bases:
                    if base not in seen_lemmas:
                        candidates.append(base)
                        break

        candidates = [
            candidate
            for candidate in dict.fromkeys(candidates)
            if candidate not in STOPWORDS
            and candidate not in CONTRACTION_STEMS
            and not is_proper_name(candidate)
        ]

        lemma = None
        chosen_pos = None
        chosen_senses = None
        for candidate in candidates:
            if candidate in seen_lemmas:
                continue
            semcor = semcor_cache.get(candidate)
            if semcor is None:
                semcor = semcor_cache[candidate] = load_semcor(wn, candidate)
            pos = choose_pos(wn, has_lemma, candidate, token, semcor, brown)
            if not pos:
                continue
            senses = build_senses(wn, candidate, pos, oewn_glosses)
            if not senses:
                continue
            lemma, chosen_pos, chosen_senses = candidate, pos, senses
            break

        if not lemma:
            continue
        forms = build_forms(lemma, POS_NAME[chosen_pos], exc)
        kept_senses = []
        for sense in chosen_senses:
            if definition_spoils(sense["definition"], forms):
                stats["senses_dropped_spoiler"] += 1
            else:
                kept_senses.append(sense)
        if not kept_senses:
            stats["words_dropped_spoiler"] += 1
            continue
        seen_lemmas.add(lemma)
        selected.append(
            {
                "lemma": lemma,
                "rank": rank,
                "pos": chosen_pos,
                "forms": forms,
                "senses": kept_senses,
            }
        )
        if len(selected) % 100 == 0:
            log(f"  selected {len(selected)} words (rank {rank})")

    return selected, stats


# --------------------------------------------------------------------------- #
# Proper-name detection (Tatoeba capitalisation signal)
# --------------------------------------------------------------------------- #


def compute_cap_stats(tokens: set[str]) -> dict[str, tuple[int, int]]:
    """Return token -> (capitalised mid-sentence, lowercase mid-sentence)."""
    log("  scanning Tatoeba English sentences for capitalisation statistics")
    cap: dict[str, int] = defaultdict(int)
    low: dict[str, int] = defaultdict(int)
    with bz2.open(FILES["tatoeba_eng"][0], "rt", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            parts = line.rstrip("\n").split("\t", 2)
            if len(parts) != 3:
                continue
            text = parts[2]
            words = WORD_RE.findall(text)
            for index, word in enumerate(words):
                if index == 0:
                    continue
                lowered = word.lower()
                if lowered in tokens:
                    if word[0].isupper():
                        cap[lowered] += 1
                    else:
                        low[lowered] += 1
    return {token: (cap[token], low[token]) for token in tokens}


_CAP_STATS: dict[str, tuple[int, int]] = {}


def is_proper_name(word: str) -> bool:
    cap, low = _CAP_STATS.get(word, (0, 0))
    total = cap + low
    return total >= 20 and cap / total >= 0.95


# --------------------------------------------------------------------------- #
# Forms and pronunciation
# --------------------------------------------------------------------------- #


def count_syllables(word: str) -> int:
    groups = re.findall(r"[aeiouy]+", word.lower())
    count = len(groups)
    if word.lower().endswith("e") and count > 1 and not word.lower().endswith(("le", "ee")):
        count -= 1
    return max(count, 1)


def build_forms(lemma: str, pos: str, exc: dict[str, dict[str, list[str]]]) -> list[str]:
    forms = {lemma}
    if pos == "noun":
        irregular = {
            form
            for form, bases in exc["noun"].items()
            if lemma in bases and form != lemma
        }
        forms.update(irregular)
        forms.update(MANUAL_PLURALS.get(lemma, []))
        if not irregular and lemma not in KEEP_PLURAL:
            if lemma.endswith(("s", "x", "z", "ch", "sh")):
                forms.add(lemma + "es")
            elif lemma.endswith("y") and len(lemma) > 1 and lemma[-2] not in "aeiou":
                forms.add(lemma[:-1] + "ies")
            elif lemma in {"potato", "tomato", "hero", "echo", "veto", "embargo"}:
                forms.add(lemma + "es")
            else:
                forms.add(lemma + "s")
    elif pos == "verb":
        irregular = {
            form
            for form, bases in exc["verb"].items()
            if lemma in bases and form != lemma
        }
        forms.update(irregular)
        if lemma.endswith(("s", "x", "z", "ch", "sh", "o")):
            forms.add(lemma + "es")
        elif lemma.endswith("y") and len(lemma) > 1 and lemma[-2] not in "aeiou":
            forms.add(lemma[:-1] + "ies")
        else:
            forms.add(lemma + "s")

        if lemma.endswith("e"):
            past = lemma + "d"
        elif lemma.endswith("y") and len(lemma) > 1 and lemma[-2] not in "aeiou":
            past = lemma[:-1] + "ied"
        elif (
            len(lemma) >= 3
            and lemma[-1] not in "aeiouwxy"
            and lemma[-2] in "aeiou"
            and lemma[-3] not in "aeiou"
            and count_syllables(lemma) == 1
        ):
            past = lemma + lemma[-1] + "ed"
        else:
            past = lemma + "ed"

        if lemma not in INVARIANT_VERBS:
            if lemma in DOUBLE_PAST or not irregular:
                forms.add(past)

        if lemma.endswith("ie"):
            forms.add(lemma[:-2] + "ying")
        elif lemma.endswith("e") and not lemma.endswith("ee"):
            forms.add(lemma[:-1] + "ing")
        elif (
            len(lemma) >= 3
            and lemma[-1] not in "aeiouwxy"
            and lemma[-2] in "aeiou"
            and lemma[-3] not in "aeiou"
            and count_syllables(lemma) == 1
        ):
            forms.add(lemma + lemma[-1] + "ing")
        else:
            forms.add(lemma + "ing")
    elif pos == "adjective":
        irregular = {
            form
            for form, bases in exc["adj"].items()
            if lemma in bases and form != lemma
        }
        forms.update(irregular)
        if not irregular:
            syllables = count_syllables(lemma)
            if syllables == 1 and len(lemma) >= 3 and not lemma.endswith(("ed", "ing")):
                if lemma.endswith("e"):
                    forms.update({lemma + "r", lemma + "st"})
                elif (
                    lemma[-1] not in "aeiouwxy"
                    and lemma[-2] in "aeiou"
                    and lemma[-3] not in "aeiou"
                ):
                    forms.update({lemma + lemma[-1] + "er", lemma + lemma[-1] + "est"})
                else:
                    forms.update({lemma + "er", lemma + "est"})
            elif (
                syllables == 2
                and lemma.endswith("y")
                and lemma[-2] not in "aeiou"
                and not lemma.endswith(("ed", "ing"))
            ):
                forms.update({lemma[:-1] + "ier", lemma[:-1] + "iest"})
            elif syllables == 2 and lemma.endswith("le") and len(lemma) > 3:
                forms.update({lemma[:-1] + "er", lemma[:-1] + "est"})
    elif pos == "adverb":
        for form, bases in exc["adv"].items():
            if lemma in bases and form != lemma:
                forms.add(form)

    ordered = [lemma] + sorted(f for f in forms if f != lemma)
    return ordered


def find_ipa(ipa: dict[tuple[str, str], str], lemma: str, pos: str) -> str:
    value = ipa.get((lemma, pos), "")
    value = value.strip().strip("/")
    return value


# --------------------------------------------------------------------------- #
# Tatoeba examples
# --------------------------------------------------------------------------- #


def collect_sentence_pool(words: list[dict]) -> dict[int, list[tuple[str, str, int]]]:
    """Scan English sentences once and keep up to 60 candidates per word.

    Returns word_index -> [(sentence_id, text, word_count)].
    """
    form_to_words: dict[str, set[int]] = defaultdict(set)
    for index, word in enumerate(words):
        for form in word["forms"]:
            form_to_words[form].add(index)

    log(f"  indexing {len(form_to_words)} word forms against Tatoeba English sentences")
    pools: dict[int, list[tuple[str, str, int]]] = defaultdict(list)
    seen_ids: dict[int, set[str]] = defaultdict(set)
    CAP = 80

    with bz2.open(FILES["tatoeba_eng"][0], "rt", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            parts = line.rstrip("\n").split("\t", 2)
            if len(parts) != 3:
                continue
            sentence_id, text = parts[0], parts[2].strip()
            if not (20 <= len(text) <= 150):
                continue
            if not UPPER_START_RE.match(text) or not SENT_END_RE.search(text):
                continue
            if re.search(r"\d", text) or "://" in text or "@" in text or "\t" in text:
                continue
            tokens = [t.lower() for t in WORD_RE.findall(text)]
            count = len(tokens)
            if not (4 <= count <= 24):
                continue
            hit_words = set()
            for token in tokens:
                for index in form_to_words.get(token, ()):
                    hit_words.add(index)
            if not hit_words:
                continue
            for index in hit_words:
                bucket = pools[index]
                if len(bucket) < CAP and sentence_id not in seen_ids[index]:
                    bucket.append((sentence_id, text, count))
                    seen_ids[index].add(sentence_id)
    return dict(pools)


def load_translations(english_ids: set[str]) -> tuple[dict[str, list[str]], dict[str, str]]:
    log("  joining Tatoeba English-Russian links")
    links: dict[str, list[str]] = defaultdict(list)
    with bz2.open(FILES["tatoeba_links"][0], "rt", encoding="utf-8") as fh:
        for line in fh:
            parts = line.rstrip("\n").split("\t")
            if len(parts) != 2:
                continue
            rus_id, eng_id = parts
            if eng_id in english_ids and len(links[eng_id]) < 4:
                links[eng_id].append(rus_id)

    needed_rus = {rid for ids in links.values() for rid in ids}
    log(f"  collecting Russian translations ({len(needed_rus)} sentences)")
    russian: dict[str, str] = {}
    with bz2.open(FILES["tatoeba_rus"][0], "rt", encoding="utf-8") as fh:
        for line in fh:
            parts = line.rstrip("\n").split("\t", 2)
            if len(parts) != 3:
                continue
            if parts[0] in needed_rus:
                russian[parts[0]] = parts[2]
    return dict(links), russian


def pick_translation(
    english: str, ids: list[str], russian: dict[str, str]
) -> str:
    choices = [russian[rid] for rid in ids if rid in russian]
    if not choices:
        return ""
    english_length = ensured_length = len(english)
    return min(
        choices,
        key=lambda ru: (
            0 if 0.5 * english_length <= len(ru) <= 2.2 * english_length else 1,
            abs(len(ru) - ensured_length),
            len(ru),
        ),
    )


TAG_CLASS = {
    "noun": ("NN",),
    "verb": ("VB",),
    "adjective": ("JJ",),
    "adverb": ("RB",),
}


def load_pos_tagger():
    """Return a cached POS-tagging function, or None if the tagger is absent."""
    try:
        import nltk
        from nltk import pos_tag

        nltk.data.path.insert(0, str(NLTK_DIR))
        pos_tag(["test"])
    except Exception:
        return None

    cache: dict[str, list[tuple[str, str]]] = {}

    def tags_for(text: str) -> list[tuple[str, str]]:
        tagged = cache.get(text)
        if tagged is None:
            words = WORD_RE.findall(text)
            try:
                tagged = [(w.lower(), tag) for w, tag in pos_tag(words)]
            except Exception:
                tagged = []
            cache[text] = tagged
        return tagged

    return tags_for


def attach_examples(
    words: list[dict],
    pools: dict[int, list[tuple[str, str, int]]],
    links: dict[str, list[str]],
    russian: dict[str, str],
) -> None:
    tags_for = load_pos_tagger()
    pos_prefixes = TAG_CLASS
    for index, word in enumerate(words):
        form_set = set(word["forms"])
        pos_class = word["pos"]
        word_definition_words = [
            set(token.lower() for token in WORD_RE.findall(sense["definition"])) - STOPWORDS
            for sense in word["senses"]
        ]
        used_ids: set[str] = set()
        for sense_index, sense in enumerate(word["senses"]):
            scored = []
            for sentence_id, text, count in pools.get(index, []):
                if sentence_id in used_ids:
                    continue
                words_in_sentence = set(token.lower() for token in WORD_RE.findall(text))
                overlap = len(words_in_sentence & word_definition_words[sense_index])
                has_ru = 1 if links.get(sentence_id) else 0
                pos_ok = 0
                if tags_for is not None:
                    prefixes = pos_prefixes.get(pos_class, ())
                    for token, tag in tags_for(text):
                        if token in form_set and tag.startswith(prefixes):
                            pos_ok = 1
                            break
                scored.append(
                    (
                        (
                            pos_ok,
                            1 if 5 <= count <= 12 else 0,
                            has_ru,
                            overlap,
                            -abs(count - 8),
                            -len(text),
                        ),
                        sentence_id,
                        text,
                    )
                )
            scored.sort(key=lambda item: item[0], reverse=True)
            examples = []
            for _, sentence_id, text in scored[:MAX_EXAMPLES]:
                used_ids.add(sentence_id)
                ru = pick_translation(text, links.get(sentence_id, []), russian)
                examples.append({"en": text, "ru": ru})
            sense["examples"] = examples


# --------------------------------------------------------------------------- #
# Validation / output
# --------------------------------------------------------------------------- #


def validate(pack: dict, path: Path) -> list[str]:
    errors: list[str] = []
    words = pack.get("words", [])
    if not (TARGET_WORDS - 20 <= len(words) <= TARGET_WORDS + 20):
        errors.append(f"word count {len(words)} outside {TARGET_WORDS}±20")

    ids = [word["id"] for word in words]
    if len(ids) != len(set(ids)):
        errors.append("duplicate word ids")
    sense_ids: list[str] = []
    ranks = [word["rank"] for word in words]
    if ranks != sorted(ranks):
        errors.append("words are not sorted by rank")
    if any(rank < 1 or rank > MAX_RANK for rank in ranks):
        errors.append("rank outside 1..2500")
    pairs = [(word["lemma"], word["pos"]) for word in words]
    if len(pairs) != len(set(pairs)):
        errors.append("duplicate (lemma, pos) pairs")

    total_senses = 0
    senses_with_examples = 0
    for word in words:
        if word["id"] != word["lemma"] or word["id"] != word["id"].lower():
            errors.append(f"bad id/lemma for {word['id']!r}")
        if word["pos"] not in POS_NAME.values():
            errors.append(f"bad pos {word['pos']!r} for {word['id']}")
        if word["band"] != "core":
            errors.append(f"bad band for {word['id']}")
        if not word["forms"] or word["lemma"] not in word["forms"]:
            errors.append(f"forms missing lemma for {word['id']}")
        if len(word["forms"]) != len(set(word["forms"])):
            errors.append(f"duplicate forms for {word['id']}")
        if not word["senses"]:
            errors.append(f"no senses for {word['id']}")
            continue
        for sense in word["senses"]:
            total_senses += 1
            sense_ids.append(sense["id"])
            if len(sense["definition"]) < 20:
                errors.append(f"short definition for {sense['id']}")
            if len(sense["definition"]) > 200:
                errors.append(f"long definition for {sense['id']}")
            if definition_spoils(sense["definition"], word["forms"]):
                errors.append(f"definition spills the answer for {sense['id']}")
            if not sense["examples"]:
                continue
            senses_with_examples += 1
            for example in sense["examples"]:
                if not example["en"]:
                    errors.append(f"empty example for {sense['id']}")
                    continue
                matched = False
                for form in word["forms"]:
                    if re.search(
                        r"(?<![A-Za-z])" + re.escape(form) + r"(?![A-Za-z])",
                        example["en"],
                        re.IGNORECASE,
                    ):
                        matched = True
                        break
                if not matched:
                    errors.append(f"example does not contain a form for {sense['id']}")

    if len(sense_ids) != len(set(sense_ids)):
        errors.append("duplicate sense ids")
    if total_senses and senses_with_examples / total_senses < 0.80:
        errors.append(
            f"only {senses_with_examples}/{total_senses} senses have examples (<80%)"
        )

    size = path.stat().st_size
    if size >= 3 * 1024 * 1024:
        errors.append(f"file is {size / 1e6:.2f} MB (>= 3 MB)")
    return errors


def main() -> int:
    started = time.time()
    ensure_inputs()

    log("[2/9] loading frequency list")
    rows, rank_of, count_of = load_frequency()

    log("[3/9] loading WordNet / OEWN")
    wn = load_wordnet()
    exc = load_exceptions()
    oewn_glosses, ipa = load_oewn()
    has_lemma = make_has_lemma(wn)

    log("[4/9] loading Brown Corpus POS fallback")
    brown = load_brown_counts()

    log("[5/9] capitalisation statistics (proper-name filter)")
    global _CAP_STATS
    tokens = {word for _, word in rows if ALPHA_RE.match(word)}
    _CAP_STATS = compute_cap_stats(tokens)

    log("[6/9] selecting words and senses")
    selected, select_stats = select_words(
        rows, rank_of, count_of, wn, exc, has_lemma, oewn_glosses, brown
    )
    log(
        f"  selected {len(selected)} words "
        f"(dropped {select_stats['words_dropped_spoiler']} words / "
        f"{select_stats['senses_dropped_spoiler']} senses for spilling the answer)"
    )
    if len(selected) < TARGET_WORDS - 20:
        raise RuntimeError(f"only {len(selected)} words selected; expected ~{TARGET_WORDS}")

    # Finalise word records: id/lemma/pos/rank/band/forms/ipa/senses.
    words: list[dict] = []
    for item in selected:
        lemma = item["lemma"]
        pos = item["pos"]
        words.append(
            {
                "id": lemma,
                "lemma": lemma,
                "pos": POS_NAME[pos],
                "rank": item["rank"],
                "band": "core",
                "forms": item["forms"],
                "ipa": find_ipa(ipa, lemma, pos),
                "senses": [
                    {"id": f"{lemma}-{POS_NAME[pos]}-{n}", "definition": sense["definition"]}
                    for n, sense in enumerate(item["senses"], 1)
                ],
            }
        )

    log("[7/9] collecting Tatoeba examples")
    pools = collect_sentence_pool(words)
    english_ids = {sid for bucket in pools.values() for sid, _, _ in bucket}
    links, russian = load_translations(english_ids)
    attach_examples(words, pools, links, russian)

    log("[8/9] writing JSON")
    pack = {"version": 1, "sources": ["frequencywords", "oewn", "tatoeba"], "words": words}
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    with open(OUT_PATH, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(pack, fh, ensure_ascii=False, indent=2)
        fh.write("\n")

    log("[9/9] validating")
    errors = validate(pack, OUT_PATH)
    total_senses = sum(len(word["senses"]) for word in words)
    senses_with_examples = sum(
        1 for word in words for sense in word["senses"] if sense["examples"]
    )
    pos_counts = defaultdict(int)
    for word in words:
        pos_counts[word["pos"]] += 1
    print()
    print("=" * 64)
    print("IlTa vocabulary pack build report")
    print("=" * 64)
    print(f"words                 : {len(words)}")
    print(f"senses                : {total_senses}")
    print(f"senses with examples  : {senses_with_examples} "
          f"({senses_with_examples / total_senses * 100:.1f}%)")
    print(f"words with >=1 example: {sum(1 for w in words if any(s['examples'] for s in w['senses']))}")
    print(f"max rank              : {max(word['rank'] for word in words)}")
    print(f"words with real forms : {sum(1 for w in words if len(w['forms']) > 1)}")
    print(f"spoiler drops         : {select_stats['words_dropped_spoiler']} words / "
          f"{select_stats['senses_dropped_spoiler']} senses")
    print(f"pos                   : {dict(pos_counts)}")
    print(f"file size             : {OUT_PATH.stat().st_size / 1024:.1f} KiB")
    print(f"output                : {OUT_PATH.relative_to(ROOT)}")
    print(f"build time            : {time.time() - started:.1f}s")
    if errors:
        print(f"VALIDATION: FAILED ({len(errors)} errors)")
        for error in errors[:30]:
            print(f"  - {error}")
        return 1
    print("VALIDATION: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
