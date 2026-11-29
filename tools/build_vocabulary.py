#!/usr/bin/env python3
"""Build the IlTa English vocabulary pack (En-En flashcards, ~1000 words).

Output
------
app/src/main/assets/data/vocabulary/words_1000.json

Sources (all free; see docs/vocabulary-sources.md for licences and attribution)
-------------------------------------------------------------------------------
* Frequency list  : hermitdave/FrequencyWords, 2018 English 50k (content CC-BY-SA-4.0)
                    https://raw.githubusercontent.com/hermitdave/FrequencyWords/master/content/2018/en/en_50k.txt
* Definitions     : generated locally by Qwen2.5-3B-Instruct (GGUF, q4_k_m,
                    Apache 2.0) from the WordNet sense gloss and a Simple English
                    Wiktionary (CC-BY-SA-4.0) style draft.  The model writes one
                    simple A2 sentence per sense and must not use the headword or
                    its forms; every output is validated by the no-spoiler rule.
                    Simple Wiktionary pages are fetched via the MediaWiki API and
                    cached in tools/.vocab-cache/simplewikt/; generated definitions
                    are cached in tools/.vocab-cache/simple-defs.json.
* Pronunciation   : Open English WordNet 2024 (CC-BY-4.0) IPA when available.
* Sense inventory : Princeton WordNet 3.0 (WordNet licence) is used for POS
                    selection, irregular forms, semantic relations for the
                    knowledge graph and frequency counts; its glosses are not
                    used for card definitions.
* Examples        : Tatoeba English sentences + English-Russian links (CC-BY-2.0-FR)
                    https://downloads.tatoeba.org/exports/
* POS statistics  : SemCor counts shipped with WordNet; Brown Corpus (NLTK data)
                    only as a fallback when SemCor has no count.

Everything is cached in tools/.vocab-cache/ (git-ignored).  Run:

    python3 tools/build_vocabulary.py

With a warm cache the build is deterministic and takes roughly one minute.
A cold build downloads ~75 MB, makes ~40 Simple English Wiktionary API
requests (in batches of 50 titles), downloads the local GGUF model once, and
generates the missing definitions on the GPU.  Warm-cache builds are offline.
"""

from __future__ import annotations

import bz2
import gzip
import hashlib
import html
import math
import os
import json
import re
import sys
import time
import urllib.parse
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
SIMPLEWIKT_CACHE = CACHE / "simplewikt"
SIMPLE_DEFS_PATH = CACHE / "simple-defs.json"
LLM_MODEL_REPO = "Qwen/Qwen2.5-3B-Instruct-GGUF"
LLM_MODEL_FILE = "qwen2.5-3b-instruct-q4_k_m.gguf"
LLM_PROMPT_VERSION = 3
MANUAL_SENSES = {("gay", "a"): ["gay.s.06"], ("van", "n"): ["van.n.05"]}
SIMPLEWIKT_API = "https://simple.wiktionary.org/w/api.php"
SIMPLEWIKT_BATCH = 50
SIMPLEWIKT_UA = "IlTa-vocab-builder/2.0 (educational flashcard app; local build)"
OUT_DIR = ROOT / "app" / "src" / "main" / "assets" / "data" / "vocabulary"
OUT_PATH = OUT_DIR / "words_1000.json"
OVERRIDES_PATH = ROOT / "tools" / "vocabulary_overrides.json"

TARGET_WORDS = 1000
MAX_RANK = 3000
MAX_SENSES = 1
MAX_EXAMPLES = 2
MAX_LINKS = 4
GRAPH_SEED = 20261129
GRAPH_MARGIN = 0.04
GRAPH_ITERATIONS = 180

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
POS_MAP = {name: code for code, name in POS_NAME.items()}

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
    log("[1/10] checking cached inputs")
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


def load_oewn() -> dict[tuple[str, str], str]:
    """Return {(lemma, pos): IPA} from Open English WordNet 2024."""
    log("  parsing Open English WordNet 2024 (IPA)")
    with gzip.open(FILES["oewn"][0], "rt", encoding="utf-8") as fh:
        data = fh.read()

    ipa: dict[tuple[str, str], str] = {}
    entries = 0
    for match in re.finditer(r'<LexicalEntry id="[^"]*">(.*?)</LexicalEntry>', data, re.S):
        body = match.group(1)
        lmatch = re.search(r'<Lemma writtenForm="([^"]+)" partOfSpeech="([nvar])"', body)
        if not lmatch:
            continue
        lemma = html.unescape(lmatch.group(1)).lower()
        pos = lmatch.group(2)
        entries += 1
        if (lemma, pos) in ipa:
            continue
        prons = re.findall(
            r'<Pronunciation(?: variety="([^"]+)")?>([^<]+)</Pronunciation>', body
        )
        if prons:
            us = [p for variety, p in prons if variety == "US"]
            ipa[(lemma, pos)] = html.unescape((us or [prons[0][1]])[0]).strip()
    log(f"  OEWN: {entries} lexical entries, {len(ipa)} with IPA")
    return ipa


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
# Simple English Wiktionary
# --------------------------------------------------------------------------- #

HEADING_TO_POS = {
    "noun": "n",
    "verb": "v",
    "adjective": "a",
    "adverb": "r",
}
NON_DEF_SUBSECTIONS = (
    "synonym", "antonym", "related", "derived", "see also", "translation",
    "reference", "anagram", "pronunciation", "usage", "etymolog", "word parts",
    "alternative forms", "homophone", "audio", "external links", "category",
)
REGISTER_SKIP = re.compile(
    r"\{\{\s*(?:vulgar|offensive|derogatory|archaic|obsolete|rare|dated|"
    r"nonstandard|proscribed|ethnic slur|religious slur|derogatory term|"
    r"offensive term)\b",
    re.I,
)
REGISTER_SOFT = re.compile(
    r"\{\{\s*(?:slang|colloquial|informal|idiomatic|figurative)\b", re.I
)
TEXT_BLOCK = re.compile(
    r"\b(?:sex|sexual|intercourse|prostitute|prostitution|penis|vagina|"
    r"fuck|shit|bitch|condom)\b",
    re.I,
)

# A few Simple Wiktionary pages order archaic or non-learner senses first.
# Skip the listed number of leading definitions for these entries.
SENSE_START = {("gay", "a"): 2}

BAD_PATTERNS = [
    r"\bto to\b", r"\bx\s*\.", r"\betc\., you need\b", r"\bmath\b",
    r"\[|\]|\{|\}", r"<|>", r"https?://", r"Category:",
    r"^Its\s+(?:very|so|too|quite|really|not)\b",
    r"^\W*$", r"\.\.\.$", r"…$",
    r"^This means you (?:do|did|use|have|get|make|take) (?:it|that|this)\.$",
    r"^This word means (?:a|an) \w+\.$",
    r"\s[-–—]\s*[,.;)]", r"[-–—]\s*\.$", r"\b(?:His|Her|Your)\s+[-–—]",
]
BAD_PREFIX = re.compile(
    r"^(?:synonym|alternative (?:form|spelling)|plural|past tense|"
    r"present participle|third-person singular|see also|see|compare|"
    r"short for|short-form for|abbreviation|initialism|acronym|or|and|but|"
    r"so|nor|yet|then|also|that means|such as|for example|for instance)\b",
    re.I,
)


def simplewikt_cache_path(title: str) -> Path:
    return SIMPLEWIKT_CACHE / (urllib.parse.quote(title, safe="") + ".json")


def fetch_simplewiktionary(titles: list[str]) -> dict[str, str | None]:
    """Fetch page wikitext for `titles`; cache one JSON file per title."""
    SIMPLEWIKT_CACHE.mkdir(parents=True, exist_ok=True)
    unique = list(dict.fromkeys(titles))
    to_fetch = [
        title
        for title in unique
        if not simplewikt_cache_path(title).is_file()
        or simplewikt_cache_path(title).stat().st_size < 2
    ]
    log(
        f"  Simple English Wiktionary: {len(unique)} titles, "
        f"{len(unique) - len(to_fetch)} cached, {len(to_fetch)} to fetch"
    )
    for offset in range(0, len(to_fetch), SIMPLEWIKT_BATCH):
        batch = to_fetch[offset : offset + SIMPLEWIKT_BATCH]
        params = {
            "action": "query",
            "format": "json",
            "formatversion": "2",
            "prop": "revisions",
            "rvprop": "content",
            "rvslots": "main",
            "redirects": "1",
            "maxlag": "5",
            "titles": "|".join(batch),
        }
        url = SIMPLEWIKT_API + "?" + urllib.parse.urlencode(params)
        request = urllib.request.Request(url, headers={"User-Agent": SIMPLEWIKT_UA})
        data = None
        for attempt in range(5):
            try:
                with urllib.request.urlopen(request, timeout=90) as response:
                    data = json.load(response)
                break
            except Exception as exc:  # network/API hiccup: retry politely
                log(f"  Simple Wiktionary request failed ({exc}); retrying")
                time.sleep(2 * (attempt + 1))
        if data is None:
            raise RuntimeError("Simple English Wiktionary API request failed")
        query = data.get("query", {})
        by_title = {page.get("title"): page for page in query.get("pages", [])}
        normalised = {
            item["from"]: item["to"] for item in query.get("normalized", [])
        }
        redirects = {
            item["from"]: item["to"] for item in query.get("redirects", [])
        }
        for title in batch:
            resolved = redirects.get(
                normalised.get(title, title), normalised.get(title, title)
            )
            page = by_title.get(resolved) or by_title.get(title)
            if page is None or page.get("missing"):
                record = {"title": title, "missing": True, "content": ""}
            else:
                record = {
                    "title": title,
                    "resolved": page.get("title"),
                    "missing": False,
                    "content": page["revisions"][0]["slots"]["main"]["content"],
                }
            simplewikt_cache_path(title).write_text(
                json.dumps(record, ensure_ascii=False), encoding="utf-8"
            )
        log(f"  fetched Simple Wiktionary batch {offset // SIMPLEWIKT_BATCH + 1}")
        time.sleep(0.2)

    pages: dict[str, str | None] = {}
    for title in unique:
        record = json.loads(simplewikt_cache_path(title).read_text(encoding="utf-8"))
        pages[title] = None if record.get("missing") else record.get("content", "")
    missing = sum(1 for content in pages.values() if content is None)
    log(f"  Simple English Wiktionary pages ready ({missing} missing)")
    return pages


def expand_math(s: str) -> str:
    """Turn <math>x</math>/<math>y</math> variables into readable nouns."""
    variables: list[str] = []

    def replace_math(match: re.Match) -> str:
        value = match.group(1)
        if value not in variables:
            variables.append(value)
        index = variables.index(value)
        if index == 0:
            return "something"
        if index == 1:
            return "something else"
        return "a value"

    s = re.sub(r"<math>\s*([A-Za-z])\s*</math>", replace_math, s, flags=re.I)

    def replace_italic(match: re.Match) -> str:
        value = match.group(1).lower()
        if value not in variables:
            variables.append(value)
        return "something" if value == variables[0] else "something else"

    s = re.sub(r"''([A-Za-z])''", replace_italic, s)
    return s


def template_content(s: str) -> str:
    """Preserve the small number of templates that carry definition text."""

    def lower_case(match: re.Match) -> str:
        word = match.group(1).strip()
        return word[0].lower() + word[1:] if word else ""

    def concatenate(match: re.Match) -> str:
        parts = [part.strip() for part in match.group(1).split("|") if part.strip()]
        if len(parts) >= 3 and re.fullmatch(r"[a-z]{2,3}", parts[0]):
            parts = parts[1:]
        return "".join(parts)

    s = re.sub(r"\{\{\s*lc\s*\|\s*([^{}|]+?)\s*\}\}", lower_case, s, flags=re.I)
    s = re.sub(r"\{\{\s*r\s*\|([^{}]+?)\s*\}\}", concatenate, s, flags=re.I)
    return s


def strip_templates(s: str) -> str:
    previous = None
    while previous != s:
        previous = s
        s = re.sub(r"\{\{[^{}]*\}\}", "", s)
    return s.replace("{{", "").replace("}}", "")


def clean_wiki(s: str) -> str:
    s = template_content(s)
    s = re.sub(r"<ref[^>]*>.*?</ref>", " ", s, flags=re.S | re.I)
    s = re.sub(r"<ref[^>]*/\s*>", " ", s, flags=re.I)
    s = re.sub(r"<[^>]+>", " ", s)
    s = re.sub(
        r"\[\[(?:file|image|category|special|wikt|wiktionary):[^\]]*\]\]",
        " ",
        s,
        flags=re.I,
    )
    s = strip_templates(s)

    def link(match: re.Match) -> str:
        target = match.group(1)
        label = match.group(2) if match.group(2) is not None else target
        target = target.split("#")[0]
        if ":" in target:
            target = target.split(":")[-1]
        label = label.split("#")[0]
        return label if label else target

    previous = None
    while previous != s:
        previous = s
        s = re.sub(r"\[\[([^\]|]*)(?:\|([^\]]*))?\]\]", link, s)
    s = re.sub(r"\[https?://[^\]]*\]", " ", s)
    s = re.sub(r"https?://\S+", " ", s)
    s = s.replace("'''", "").replace("''", "")
    s = s.replace("&nbsp;", " ").replace("&quot;", '"')
    s = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
    s = re.sub(r"__\w+__", "", s)
    s = re.sub(r"\s+", " ", s).strip()
    s = s.strip(" :;,*#")
    s = re.sub(r"^(?:\([^()]*\)\s*)+", "", s)
    s = re.sub(r"^(?:\[[^\]]*\]\s*)+", "", s)
    return s.strip(" :;,")


def source_fixes(s: str) -> str:
    """Fix a handful of unambiguous typos in the source definitions."""
    s = re.sub(r"\bmove a in very short time\b", "move in a very short time", s, flags=re.I)
    s = re.sub(
        r"\bthe sounds made by throat\b", "the sounds made by the throat", s, flags=re.I
    )
    s = re.sub(r"\bto look at it\.", "to look at.", s, flags=re.I)
    s = re.sub(r"(\w)\s+'(s|re|ve|ll|d|m|t)\b", r"\1'\2", s)
    return s


def tidy(s: str) -> str:
    s = re.sub(r"\s+", " ", s).strip()
    s = re.sub(r"^to to\b", "to", s, flags=re.I)
    s = re.sub(r"^(They|You|We|It)\s+\1\b", r"\1", s, flags=re.I)

    def dedup(match: re.Match) -> str:
        word = match.group(1)
        if word.lower() in {"ha", "ho", "hee", "bye", "no", "so", "la", "ta", "yeah", "ok", "mm"}:
            return match.group(0)
        return word

    s = re.sub(r"\b(\w+)\s+\1\b", dedup, s)
    s = re.sub(r"(\w)\s+'(s|re|ve|ll|d|m|t)\b", r"\1'\2", s)
    s = re.sub(r"\s+([.,;:!?])", r"\1", s)
    s = re.sub(r"\.{2,}", ".", s)
    s = s.strip(" :;,#*")
    if s:
        s = s[0].upper() + s[1:]
    s = re.sub(r"^They\s+([a-z]+)\s+their\b", lambda m: "To " + m.group(1) + " your", s)
    s = re.sub(r"^They\s+([a-z]+)\s+them\b", lambda m: "To " + m.group(1) + " someone", s)
    s = re.sub(r"^Person\s+is\b", "They are", s)
    s = re.sub(r"^Person\s+was\b", "They were", s)
    if s:
        s = s[0].upper() + s[1:]
    return s


def rewrite_once(s: str, forms: list[str]) -> tuple[str, bool]:
    f_sorted = sorted({f.lower() for f in forms if f}, key=len, reverse=True)
    for form in f_sorted:
        F = re.escape(form)
        patterns = [
            (rf"^(?:a|an|the)\s+{F}\s+(?:is|are|was|were)\s+", ""),
            (rf"^{F}\s+(?:is|are|was|were)\s+", ""),
            (rf"^(?:a|an|the)\s+{F}\s+\w+\s+(?:is|are|was|were)\s+", ""),
            (rf"^(?:your|my|our|their|his|her|its)\s+{F}(?:s|es)?\s+(?:is|are|was|were)\s+", ""),
            (rf"^(?:a|an|the)\s+{F}(?:s|es)?\s+of\s+[^.]{{0,90}}?\s+(?:is|are|was|were)\s+", ""),
            (rf"^(?:a|an|the)\s+{F}\s+of\s+something\s+is\s+(.+?)\s+of\s+it\.?\s*$", r"A \1 of something."),
            (rf"^something that is {F}\s+is\s+", ""),
            (rf"^two people are {F}(?:s|es)? of each other (?:if|when)\s+", ""),
            (rf"^two things are {F} (?:if|when)\s+", ""),
            (rf"^[^.;:]{{1,70}}?\b{F}\w*\s+(?:is|are|was|were)\s+(?:if|when)\s+", ""),
            (rf"^[^.;:]{{1,100}}?\s+(?:is|are|was|were)\s+{F}\b[^.]{{0,80}}?\s+(?:if|when)\s+", ""),
            (rf"^something that is\s+{F}\w*\s+[^.]{{0,50}}\s+is\s+", ""),
            (rf"^plenty\s+of\s+something\s+is\s+", ""),
            (rf"^if\s+[^.]{{0,80}}?\s+(?:is|are|was|were)\s+(?:your|my|our|their|his|her|its)\s+{F}\s+", ""),
            (rf"^(?:when|if|whenever|while|after|before|because|since|once|as|though|although)\s+[^,]{{0,110}}?\b{F}\b[^,]{{0,110}}?,\s*", ""),
            (rf"^if (?:you|we|someone|somebody|something|a person|people|it|they|he|she)\s+(?:are|is|was|were)\s+{F}\s+", ""),
            (rf"^if\s+[^.]{{0,100}}?\s+(?:are|is|was|were)\s+{F}\s*,\s*", ""),
            (rf"^if\s+[^.]{{0,100}}?\s+{F}\w*\s*,\s*", ""),
            (rf"^(?:when|if)\s+.{{0,100}}?\b{F}\b[^.;]{{0,40}}?\s+(they|you|it|he|she|we|people)\s+", ""),
            (rf"^if (?:you|we|someone|somebody|a person|people)\s+{F}\w*\s+(?:something|someone|it|them|a\s+\w+|an\s+\w+)\s+", ""),
            (rf"^(?:a|an|the)\s+{F}\s+(?=(?:consists?|contains?|includes?|has|have)\b)", "it "),
            (rf"^(?:that|this) means\s+", ""),
            (rf"^(?:then|so)\s+", ""),
            (rf"^(?:such as|for example|for instance)\s+[^,]{{1,60}},\s*", ""),
            (rf"^if\s+[^.]{{0,90}}?\s+(?:are|is|was|were)\s+{F}\s+", ""),
            (rf"^if\s+[^.]{{0,90}}?\s+{F}\w*\s+", ""),
            (rf"^[^.;:]{{1,90}}?\s+{F}\w*\s+(?:if|when)\s+", ""),
            (rf"^something\s+{F}\s+(?:is|are|was|were)\s+", ""),
            (rf"^(?:a|an|the)?\s*{F}\s+things?\s+", ""),
            (rf"^someone who has (?:good |bad )?{F}\s+is\s+", ""),
            (rf"^something that will\s+{F}\s+(\w+)\s+will\s+", r"It will \1 "),
            (rf"^you say\s+[\"“]I(?:'m| am)\s+{F}[\"”]\s+when\s+", "used when "),
            (rf"^things that happen\s+{F}\s+", ""),
            (rf"^to\s+{F}\b[^.;]{{0,80}}?\s+(?:means|is)\s+", ""),
            (rf"^to be\s+{F}\b[^.;]{{0,80}}?\s+means\s+", ""),
            (rf"^you (?:can |could )?use\s+{F}\s+(to|when|in|for|as|with|before)\s+", r"used \1 "),
            (rf"^to have (?:a|an)\s+{F}\s+of\s+[^.]{{0,80}}?\s+means\s+", ""),
            (rf"^{F}\s+(?:is|are)\s+used\s+(to|when|in|for)\s+", r"used \1 "),
            (rf"^using\s+{F}\s+", "it "),
            (rf"^someone\s+(?:is|was)\s+{F}\w*\s+(?:when|if)\s+", ""),
            (rf"^someone\s+{F}\w*(?:\s+[^,]{{0,40}}?)?\s+when\s+", ""),
            (rf"^(?:a|one|the)\s+thing\s+that\s+is\s+(.+?)\s+is\s+{F}\s*\.?\s*$", r"Something that is \1."),
            (rf"^something\s+that\s+is\s+(.+?)\s+is\s+{F}\s*\.?\s*$", r"Something that is \1."),
            (rf"^the way\s+(?:something|someone)\s+{F}\w*\s+(?:to be\s+)?is\s+", "the way it is "),
            (rf"^{F}\s+means\s+", ""),
            (rf"^{F}\s+(?:can|could|may|might)\s+mean\s+", ""),
            (rf"^{F}\s*[,;:]\s*", ""),
        ]
        for pattern, replacement in patterns:
            new = re.sub(pattern, replacement, s, count=1, flags=re.I)
            if new != s:
                return tidy(new), True
    return s, False


def cleanup_connectors(s: str) -> str:
    previous = None
    while previous != s:
        previous = s
        s = re.sub(
            r"^(?:then|so|that means|this means|that|such as|for example|for instance)\s+",
            "",
            s,
            flags=re.I,
        )
        s = re.sub(
            r"^(?:such as|for example|for instance)\s+[^,]{1,60},\s*", "", s, flags=re.I
        )
        s = tidy(s)
    return s


def split_sentences(s: str) -> list[str]:
    return [
        part
        for part in re.split(r'(?<=[.!?])\s+(?=[A-Z"\'(\[])', s)
        if part.strip()
    ]


def spoiler_match(definition: str, forms: list[str]) -> tuple[int, str] | None:
    text = definition.lower()
    best: tuple[int, str] | None = None
    for form in forms:
        if not form:
            continue
        match = re.search(r"\b" + re.escape(form.lower()) + r"\w*", text)
        if match and (best is None or match.start() < best[0]):
            best = (match.start(), form)
    return best


def trim_at_spoiler(s: str, forms: list[str]) -> str:
    match = spoiler_match(s, forms)
    if not match or match[0] == 0:
        return ""
    head = s[: match[0]]
    for separator in (". ", "; ", ", ", " — ", " - "):
        index = head.rfind(separator)
        if index >= 20:
            candidate = tidy(head[: index + len(separator)].rstrip(" ,;:-"))
            if len(candidate) >= 20 and not definition_spoils(candidate, forms):
                return candidate
    return ""


def rewrite_definition(s: str, forms: list[str]) -> str:
    s = tidy(s)
    for _ in range(3):
        if not definition_spoils(s, forms):
            break
        rewritten, changed = rewrite_once(s, forms)
        if not changed:
            break
        s = rewritten
    s = cleanup_connectors(s)
    if not definition_spoils(s, forms):
        return s
    kept: list[str] = []
    for sentence in split_sentences(s):
        sentence = tidy(sentence)
        if not sentence:
            continue
        if not definition_spoils(sentence, forms):
            kept.append(sentence)
            continue
        for _ in range(3):
            sentence, changed = rewrite_once(sentence, forms)
            if not changed:
                break
            if not definition_spoils(sentence, forms):
                break
        if sentence and not definition_spoils(sentence, forms):
            kept.append(tidy(sentence))
            continue
        if sentence:
            trimmed = trim_at_spoiler(sentence, forms)
            if trimmed:
                if not trimmed.endswith((".", "!", "?")):
                    trimmed += "."
                kept.append(trimmed)
    return cleanup_connectors(" ".join(kept).strip())


def expand_short(s: str, pos: str) -> str:
    low = s[0].lower() + s[1:]
    core = low.rstrip().rstrip(".")
    match = re.match(r"^(?:you|they|we)\s+([a-z]+)\s+it\.?$", low.strip())
    if match:
        candidate = f"To {match.group(1)} something."
        if len(candidate) >= 20:
            return candidate
    if re.match(
        r"^(you|we|they|it|he|she|someone|somebody|something|people|a person|this|that)\b",
        core,
    ):
        return f"This means {core}."
    return f"This word means {core}."


def raw_register(raw: str) -> str:
    if REGISTER_SKIP.search(raw):
        return "hard"
    if REGISTER_SOFT.search(raw):
        return "soft"
    return ""


def raw_is_bad(raw: str) -> bool:
    if REGISTER_SKIP.search(raw):
        return True
    return bool(TEXT_BLOCK.search(clean_wiki(raw)))


def acceptable_text(s: str) -> bool:
    if len(s) < 20:
        return False
    if BAD_PREFIX.match(s):
        return False
    for pattern in BAD_PATTERNS:
        if re.search(pattern, s, re.I):
            return False
    if not re.search(r"[A-Za-z]{3}", s):
        return False
    if re.match(r"^(?:if|when)\b", s, re.I):
        tail = re.split(r",\s*", s)[-1]
        if re.match(
            r"^(?:such as|for example|for instance|or|and|but|so)\b", tail, re.I
        ):
            return False
        if len(tail.split()) < 3:
            return False
    return True


def prepare_definition(raw: str, forms: list[str], pos: str) -> tuple[str, str]:
    raw = expand_math(raw)
    if raw_is_bad(raw):
        return "", "register"
    s = clean_wiki(raw)
    s = source_fixes(s)
    if not s:
        return "", "empty"
    s = tidy(s)
    if BAD_PREFIX.match(s):
        return "", "nondef"
    if definition_spoils(s, forms):
        s = rewrite_definition(s, forms)
        if not s:
            return "", "spoiler"
        if definition_spoils(s, forms):
            return "", "spoiler"
    s = cap_definition(s)
    if len(s) < 20:
        if 5 <= len(s) and not definition_spoils(s, forms):
            s = expand_short(s, pos)
        if not s or definition_spoils(s, forms):
            return "", "short"
    s = cap_definition(s)
    s = re.sub(r"\bIt is something else's\.?$", "It is owned by something else.", s)
    s = re.sub(r"\bIt is something's\.?$", "It is owned by something.", s)
    if not s.endswith((".", "!", "?")):
        s += "."
    if not acceptable_text(s):
        return "", ("short" if len(s) < 20 else "badtext")
    return s, ""


def split_sections(text: str) -> dict[str, list[str]]:
    sections: dict[str, list[str]] = {code: [] for code in POS_MAP.values()}
    current_pos: str | None = None
    skip_sub = False
    for line in text.splitlines():
        heading = re.match(r"^(={2,6})\s*([^=]+?)\s*\1\s*$", line)
        if heading:
            level = len(heading.group(1))
            title = heading.group(2).strip().lower()
            if level == 2:
                current_pos = HEADING_TO_POS.get(title)
                skip_sub = False
            elif any(title.startswith(prefix) for prefix in NON_DEF_SUBSECTIONS):
                skip_sub = True
            continue
        if current_pos is not None and not skip_sub:
            sections[current_pos].append(line)
    return sections


def extract_definitions(wikitext: str, pos_code: str) -> list[str]:
    raw_defs: list[str] = []
    for line in split_sections(wikitext).get(pos_code, []):
        if line.startswith(("#:", "##", "#*")):
            continue
        match = re.match(r"^#\s*(.+)$", line)
        if match:
            raw_defs.append(match.group(1))
    return raw_defs


def definitions_for(
    pages: dict[str, str | None], lemma: str, pos_code: str, forms: list[str]
) -> tuple[list[str], dict[str, int]]:
    content = pages.get(lemma)
    reasons: dict[str, int] = {}
    if not content:
        return [], reasons
    core: list[str] = []
    soft: list[str] = []
    start = SENSE_START.get((lemma, pos_code), 0)
    for raw in extract_definitions(content, pos_code)[start:]:
        definition, reason = prepare_definition(raw, forms, POS_NAME[pos_code])
        if reason:
            reasons[reason] = reasons.get(reason, 0) + 1
        if not definition:
            continue
        bucket = soft if raw_register(raw) == "soft" else core
        if definition.lower() not in {item.lower() for item in core + soft}:
            bucket.append(definition)
        if len(core) >= 2:
            break
    chosen = core if core else soft
    return chosen[:2], reasons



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


def collect_candidates(
    rows, rank_of, count_of, wn, exc, has_lemma, brown
) -> tuple[list[dict], dict]:
    """Walk the frequency list once and resolve each token to one lemma + POS."""
    candidates: list[dict] = []
    seen_lemmas: set[str] = set()
    semcor_cache: dict[str, dict[str, int]] = {}
    stats = {
        "stopword": 0,
        "proper": 0,
        "inflected": 0,
        "no_candidate": 0,
        "no_pos": 0,
    }
    for rank, token in rows:
        if not ALPHA_RE.match(token):
            continue
        if token in STOPWORDS or token in CONTRACTION_STEMS:
            stats["stopword"] += 1
            continue
        if is_proper_name(token):
            stats["proper"] += 1
            continue
        if is_inflected_form(wn, token, exc, has_lemma, count_of):
            stats["inflected"] += 1
            continue

        noun_bases = [
            base
            for base in noun_base_candidates(token, exc)
            if has_lemma(base, "n") and count_of.get(base, 0) > 0
        ]
        noun_bases.sort(key=lambda base: (rank_of.get(base, 10**9), base))

        candidates_for_token: list[str] = []
        plural_mode = (
            bool(noun_bases) and token not in KEEP_PLURAL and has_lemma(token, "n")
        )

        if plural_mode:
            for base in noun_bases:
                if base not in seen_lemmas:
                    candidates_for_token = [base]
                    break
        else:
            if has_lemma(token, "n"):
                candidates_for_token.append(token)
            for pos, base_fn in (("v", verb_base_candidates), ("a", adj_base_candidates)):
                bases = [
                    base
                    for base in base_fn(token, exc)
                    if has_lemma(base, pos) and count_of.get(base, 0) > 0
                ]
                if has_lemma(token, pos):
                    bases.append(token)
                if bases:
                    bases.sort(
                        key=lambda base: (
                            rank_of.get(base, 10**9),
                            0 if base == token else 1,
                            base,
                        )
                    )
                    for base in bases:
                        if base not in seen_lemmas:
                            candidates_for_token.append(base)
                            break
            adv_bases = [
                base for base in exc["adv"].get(token, []) if has_lemma(base, "r")
            ]
            if has_lemma(token, "r"):
                adv_bases.append(token)
            if adv_bases:
                adv_bases.sort(
                    key=lambda base: (
                        rank_of.get(base, 10**9),
                        0 if base == token else 1,
                        base,
                    )
                )
                for base in adv_bases:
                    if base not in seen_lemmas:
                        candidates_for_token.append(base)
                        break

        candidates_for_token = [
            candidate
            for candidate in dict.fromkeys(candidates_for_token)
            if candidate not in STOPWORDS
            and candidate not in CONTRACTION_STEMS
            and not is_proper_name(candidate)
        ]
        if not candidates_for_token:
            stats["no_candidate"] += 1
            continue

        chosen_lemma: str | None = None
        chosen_pos: str | None = None
        for candidate in candidates_for_token:
            if candidate in seen_lemmas:
                continue
            semcor = semcor_cache.get(candidate)
            if semcor is None:
                semcor = semcor_cache[candidate] = load_semcor(wn, candidate)
            pos = choose_pos(wn, has_lemma, candidate, token, semcor, brown)
            if not pos:
                continue
            chosen_lemma, chosen_pos = candidate, pos
            break
        if not chosen_lemma or not chosen_pos:
            stats["no_pos"] += 1
            continue

        forms = build_forms(chosen_lemma, POS_NAME[chosen_pos], exc)
        seen_lemmas.add(chosen_lemma)
        candidates.append(
            {
                "lemma": chosen_lemma,
                "rank": rank,
                "pos": chosen_pos,
                "forms": forms,
            }
        )
        if len(candidates) % 250 == 0:
            log(f"  candidate {len(candidates)} (rank {rank})")
    stats["candidates"] = len(candidates)
    return candidates, stats


def make_wordnet_senses(lemma: str, pos_code: str, wn) -> list:
    """Return the learner-relevant WordNet synsets for one word/pos."""
    pinned = MANUAL_SENSES.get((lemma, pos_code))
    if pinned:
        synsets = []
        for name in pinned:
            try:
                synsets.append(wn.synset(name))
            except Exception:
                pass
        if synsets:
            return synsets
    synsets = []
    for synset in wn.synsets(lemma, pos=pos_code):
        if any(
            lemma_obj.name().lower().replace("_", " ") == lemma
            for lemma_obj in synset.lemmas()
        ):
            synsets.append(synset)
    return synsets


def load_simple_defs_cache() -> dict:
    """Load the local-LLM definition cache (tools/.vocab-cache/simple-defs.json)."""
    if SIMPLE_DEFS_PATH.is_file():
        data = json.loads(SIMPLE_DEFS_PATH.read_text(encoding="utf-8"))
        if data.get("meta", {}).get("prompt_version") == LLM_PROMPT_VERSION:
            return data
    return {
        "meta": {"model": "Qwen2.5-3B-Instruct q4_k_m", "prompt_version": LLM_PROMPT_VERSION},
        "defs": {},
    }


def save_simple_defs_cache(data: dict) -> None:
    tmp = SIMPLE_DEFS_PATH.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8")
    tmp.replace(SIMPLE_DEFS_PATH)


def load_simple_defs() -> dict[str, dict]:
    return load_simple_defs_cache().get("defs", {})


LLM_SYSTEM = "You are a careful dictionary editor writing simple English definitions for beginner learners."
LLM_EXAMPLES = """Example 1:
headword: water
forms: water, waters
WordNet meaning: the clear liquid essential for life
draft: A clear liquid of the chemical compound H2O that all living things need in order to live.
improved: A clear liquid that animals and plants need to live.
Example 2:
headword: get
forms: get, gets, getting, got, gotten
WordNet meaning: come into the possession of something
draft: This word means receive or obtain.
improved: To receive or obtain something.
Example 3:
headword: happy
forms: happy, happier, happiest
WordNet meaning: feeling pleasure and enjoyment
draft: You feel good, usually because something nice has happened.
improved: You feel good because something nice has happened."""


def _clean_draft(text: str) -> str:
    if not text:
        return ""
    text = re.sub(
        r"^(?:this word means|this means|it means|meaning)\s+", "", text, flags=re.I
    ).strip()
    if text:
        text = text[0].upper() + text[1:]
    return text


def _llm_item_block(item: dict) -> str:
    return (
        f'headword: {item["lemma"]}\nforms: {", ".join(item["forms"])}\n'
        f'WordNet meaning: {item["gloss"]}\ndraft: {_clean_draft(item["style"]) or "(none)"}'
    )


def _llm_batch_prompt(batch: list[dict]) -> str:
    return (
        "Edit each draft definition into ONE simple A2 sentence, maximum 18 words. "
        "Stay as close as possible to the draft: keep its words unless a small change makes it clearer. "
        "Never add the headword or any of its forms. Use the WordNet meaning only to check the idea. "
        "Do not use labels, quotes, \"means\", \"the word\", \"this word\", \"refers to\", or examples. "
        "If the draft is empty, write a definition from the WordNet meaning. End with a period. "
        "Return only numbered lines like \"1. definition\".\n\n"
        + LLM_EXAMPLES
        + "\n\nItems:\n"
        + "\n".join(
            f"{number}. {_llm_item_block(item)}"
            for number, item in enumerate(batch, 1)
        )
    )


def _llm_retry_prompt(item: dict, reason: str) -> str:
    return (
        "Write ONE simple A2 definition sentence, maximum 18 words, ending with a period. "
        f"It must not contain the headword or any of its forms: {', '.join(item['forms'])}. "
        "Do not use labels, quotes, \"means\", \"the word\", \"this word\", \"refers to\", or examples. "
        "Start directly with the definition.\n\n"
        + _llm_item_block(item)
        + "\n\nReturn only the definition."
    )


def _parse_numbered(text: str, count: int) -> list[str]:
    found: dict[int, str] = {}
    for line in text.splitlines():
        match = re.match(r"^\s*(\d+)[.)]\s*(.+?)\s*$", line)
        if match:
            number = int(match.group(1))
            if 1 <= number <= count and number not in found:
                found[number] = match.group(2).strip()
    return [found.get(number, "") for number in range(1, count + 1)]


def _strip_llm_prefixes(definition: str) -> str:
    definition = re.sub(
        r"^\s*(?:improved\s+)?(?:definition|answer|output|result)\s*:\s*",
        "",
        definition,
        flags=re.I,
    )
    definition = re.sub(
        r"^\s*(?:this word means|this means|it means)\s+",
        "",
        definition,
        flags=re.I,
    )
    return definition.strip()


def _strip_headword_prefix(definition: str, forms: list[str]) -> str:
    definition = _strip_llm_prefixes(definition)
    for form in sorted({form.lower() for form in forms if form}, key=len, reverse=True):
        match = re.match(
            r"^\s*" + re.escape(form) + r"\s*[:：\-–—]\s*(.+)$", definition, re.I
        )
        if match:
            definition = match.group(1).strip()
            break
        match = re.match(
            r"^\s*" + re.escape(form) + r"\s+(?:is|are|means)\s+(.+)$", definition, re.I
        )
        if match:
            definition = match.group(1).strip()
            break
    if definition:
        definition = definition[0].upper() + definition[1:]
    return definition


def validate_llm_definition(definition: str, forms: list[str]) -> tuple[bool, str]:
    if not definition:
        return False, "empty"
    definition = _strip_headword_prefix(definition.strip(), forms)
    if definition.startswith('"') and definition.endswith('"'):
        definition = definition[1:-1].strip()
    if not (20 <= len(definition) <= 160):
        return False, "length"
    if len(definition.split()) > 18:
        return False, "words"
    if not re.search(r"[A-Za-z]{3}", definition):
        return False, "letters"
    if not definition.endswith((".", "!", "?")):
        return False, "period"
    if definition_spoils(definition, forms):
        return False, "spoiler"
    if re.search(
        r"\b(?:means|the word|this word|refers to|headword|definition)\b",
        definition,
        re.I,
    ):
        return False, "meta"
    if ':' in definition[:30] or '"' in definition or "\u201c" in definition or "\u201d" in definition:
        return False, "format"
    if not re.match(r"^[A-Za-z]", definition):
        return False, "format"
    return True, ""


def _ensure_llm_model() -> Path:
    matches = sorted(
        CACHE.glob(f"hf/hub/models--*/snapshots/*/{LLM_MODEL_FILE}")
    )
    if matches:
        return matches[-1]
    try:
        os.environ.setdefault("HF_HOME", str(CACHE / "hf"))
        from huggingface_hub import hf_hub_download

        return Path(
            hf_hub_download(
                LLM_MODEL_REPO,
                LLM_MODEL_FILE,
                cache_dir=str(CACHE / "hf"),
            )
        )
    except Exception as exc:  # pragma: no cover
        raise RuntimeError(
            "the local LLM model is missing; download "
            f"{LLM_MODEL_REPO}/{LLM_MODEL_FILE} into {CACHE / 'hf'} "
            "or install huggingface_hub"
        ) from exc


def generate_missing_definitions(
    candidates: list[dict],
    pages: dict[str, str | None],
    wn,
    cache: dict,
    limit: int,
) -> None:
    """Generate primary-sense definitions with a local Qwen model; cache after every batch."""
    definitions = cache.setdefault("defs", {})
    items: list[dict] = []
    for candidate in candidates[:limit]:
        lemma = candidate["lemma"]
        pos_code = POS_MAP.get(candidate["pos"], candidate["pos"])
        synsets = make_wordnet_senses(lemma, pos_code, wn)
        if not synsets:
            continue
        key = f"{lemma}|{pos_code}|{synsets[0].name()}"
        if key in definitions:
            continue
        styles, _ = definitions_for(pages, lemma, pos_code, candidate["forms"])
        items.append(
            {
                "key": key,
                "lemma": lemma,
                "pos": candidate["pos"],
                "forms": candidate["forms"],
                "gloss": synsets[0].definition(),
                "style": styles[0] if styles else "",
            }
        )
    if not items:
        return
    try:
        from llama_cpp import Llama
    except ImportError as exc:  # pragma: no cover
        raise RuntimeError(
            "llama-cpp-python is required to generate missing LLM definitions"
        ) from exc
    log(f"  generating {len(items)} local-LLM definitions")
    llm = Llama(
        model_path=str(_ensure_llm_model()),
        n_gpu_layers=-1,
        n_ctx=4096,
        n_batch=512,
        verbose=False,
        seed=42,
    )
    batch_size = 8
    for start in range(0, len(items), batch_size):
        batch = items[start : start + batch_size]
        response = llm.create_chat_completion(
            messages=[
                {"role": "system", "content": LLM_SYSTEM},
                {"role": "user", "content": _llm_batch_prompt(batch)},
            ],
            max_tokens=min(340, 24 * len(batch) + 40),
            temperature=0.0,
            repeat_penalty=1.03,
        )
        parsed = _parse_numbered(response["choices"][0]["message"]["content"], len(batch))
        for item, definition in zip(batch, parsed):
            valid, reason = validate_llm_definition(definition, item["forms"])
            if not valid:
                retry = llm.create_chat_completion(
                    messages=[
                        {"role": "system", "content": LLM_SYSTEM},
                        {
                            "role": "user",
                            "content": _llm_retry_prompt(item, reason),
                        },
                    ],
                    max_tokens=80,
                    temperature=0.25,
                    top_p=0.9,
                    repeat_penalty=1.03,
                )
                definition = retry["choices"][0]["message"]["content"].strip()
                valid, reason = validate_llm_definition(definition, item["forms"])
            if valid:
                definitions[item["key"]] = {
                    "definition": _strip_headword_prefix(definition.strip(), item["forms"]),
                    "status": "ok",
                    "lemma": item["lemma"],
                    "pos": item["pos"],
                    "synset": item["key"].split("|")[-1],
                }
            else:
                definitions[item["key"]] = {
                    "definition": "",
                    "status": "failed",
                    "reason": reason,
                    "lemma": item["lemma"],
                    "pos": item["pos"],
                    "synset": item["key"].split("|")[-1],
                }
        save_simple_defs_cache(cache)
        done = min(start + batch_size, len(items))
        log(f"  LLM definitions {done}/{len(items)}")


def llm_definition_ok(definition: str, forms: list[str]) -> bool:
    """Validate one cached LLM definition against the card rules."""
    if not definition:
        return False
    definition = definition.strip()
    if not (20 <= len(definition) <= 160):
        return False
    if definition.lower().startswith("this word"):
        return False
    if "or and" in definition.lower():
        return False
    if len(definition.split()) > 18:
        return False
    if not re.search(r"[A-Za-z]{3}", definition):
        return False
    if not definition.endswith((".", "!", "?")):
        return False
    if not re.match(r"^[A-Za-z]", definition):
        return False
    if definition_spoils(definition, forms):
        return False
    if re.search(r"\b(?:means|the word|this word|refers to|headword|definition)\b", definition, re.I):
        return False
    if '"' in definition or "\u201c" in definition or "\u201d" in definition:
        return False
    return True


def select_words(
    candidates: list[dict],
    llm_defs: dict[str, dict],
    wn,
    exc: dict[str, dict[str, list[str]]],
    ipa: dict[tuple[str, str], str],
) -> tuple[list[dict], dict]:
    """Keep the first 1000 candidates with valid local-LLM definitions."""
    selected: list[dict] = []
    stats = {"skipped": 0, "senses": 0, "failed_senses": 0}
    for candidate in candidates:
        if len(selected) >= TARGET_WORDS:
            break
        lemma = candidate["lemma"]
        pos_code = POS_MAP.get(candidate["pos"], candidate["pos"])
        synsets = make_wordnet_senses(lemma, pos_code, wn)
        definitions: list[str] = []
        for synset in synsets[:MAX_SENSES]:
            key = f"{lemma}|{pos_code}|{synset.name()}"
            record = llm_defs.get(key)
            if not record or record.get("status") != "ok":
                stats["failed_senses"] += 1
                continue
            definition = record.get("definition", "")
            if llm_definition_ok(definition, candidate["forms"]):
                definitions.append(definition.strip())
        if not definitions:
            stats["skipped"] += 1
            continue
        selected.append(
            {
                "lemma": lemma,
                "rank": candidate["rank"],
                "pos": pos_code,
                "forms": candidate["forms"],
                "senses": definitions,
                "ipa": find_ipa(ipa, lemma, pos_code),
            }
        )
        stats["senses"] += len(definitions)
        if len(selected) % 100 == 0:
            log(f"  selected {len(selected)} words (rank {candidate['rank']})")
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
# Knowledge graph
# --------------------------------------------------------------------------- #


def build_graph(words: list[dict], wn) -> tuple[list[dict[int, float]], dict]:
    """Build undirected semantic links (1-4 per word) and make the graph connected."""
    n = len(words)
    by_lemma = {word["lemma"]: index for index, word in enumerate(words)}
    candidates: list[dict[int, float]] = [dict() for _ in range(n)]

    def add_candidate(left: int, right: int, weight: float) -> None:
        if left == right:
            return
        if weight > candidates[left].get(right, 0.0):
            candidates[left][right] = weight
        if weight > candidates[right].get(left, 0.0):
            candidates[right][left] = weight

    for index, word in enumerate(words):
        pos_code = POS_MAP[word["pos"]]
        for synset in wn.synsets(word["lemma"], pos=pos_code):
            for lemma_obj in synset.lemmas():
                other = by_lemma.get(lemma_obj.name().lower().replace("_", " "))
                if other is not None:
                    add_candidate(index, other, 4.0)
            for related, weight in (
                (synset.hypernyms(), 1.0),
                (synset.hyponyms(), 1.0),
                (synset.similar_tos(), 2.0),
            ):
                for synset_relation in related:
                    for lemma_obj in synset_relation.lemmas():
                        other = by_lemma.get(
                            lemma_obj.name().lower().replace("_", " ")
                        )
                        if other is not None:
                            add_candidate(index, other, weight)
            for lemma_obj in synset.lemmas():
                if lemma_obj.name().lower().replace("_", " ") != word["lemma"]:
                    continue
                for related_lemma in lemma_obj.derivationally_related_forms():
                    other = by_lemma.get(
                        related_lemma.name().lower().replace("_", " ")
                    )
                    if other is not None:
                        add_candidate(index, other, 3.0)

    # Fallback: words that share an example sentence are weakly related.
    form_to_words: dict[str, set[int]] = defaultdict(set)
    for index, word in enumerate(words):
        for form in word["forms"]:
            form_to_words[form.lower()].add(index)
    seen_sentences: set[str] = set()
    for word in words:
        for sense in word["senses"]:
            for example in sense.get("examples", []):
                text = example.get("en", "")
                if not text or text in seen_sentences:
                    continue
                seen_sentences.add(text)
                hit: set[int] = set()
                for token in WORD_RE.findall(text):
                    hit.update(form_to_words.get(token.lower(), ()))
                hit_list = sorted(hit)
                for left in range(len(hit_list)):
                    for right in range(left + 1, len(hit_list)):
                        add_candidate(hit_list[left], hit_list[right], 0.8)

    adjacency: list[dict[int, float]] = [dict() for _ in range(n)]
    linked_pairs: set[tuple[int, int]] = set()

    def remove_link(left: int, right: int) -> None:
        adjacency[left].pop(right, None)
        adjacency[right].pop(left, None)
        linked_pairs.discard((min(left, right), max(left, right)))

    def add_link(left: int, right: int, weight: float) -> bool:
        if left == right:
            return False
        pair = (min(left, right), max(left, right))
        if pair in linked_pairs:
            return False
        if len(adjacency[left]) >= MAX_LINKS or len(adjacency[right]) >= MAX_LINKS:
            return False
        adjacency[left][right] = weight
        adjacency[right][left] = weight
        linked_pairs.add(pair)
        return True

    order = sorted(range(n), key=lambda i: words[i]["rank"])

    def best_candidates(index: int):
        return sorted(
            candidates[index].items(),
            key=lambda item: (-item[1], words[item[0]]["rank"]),
        )

    # First pass: fill at most three links per word, keeping one slot for
    # connectivity/isolated-node repair.
    for index in order:
        for other, weight in best_candidates(index):
            if len(adjacency[index]) >= MAX_LINKS - 1:
                break
            if len(adjacency[other]) >= MAX_LINKS - 1:
                continue
            add_link(index, other, weight)

    def components() -> list[list[int]]:
        seen: set[int] = set()
        result: list[list[int]] = []
        for start in range(n):
            if start in seen:
                continue
            stack = [start]
            seen.add(start)
            component: list[int] = []
            while stack:
                node = stack.pop()
                component.append(node)
                for neighbour in adjacency[node]:
                    if neighbour not in seen:
                        seen.add(neighbour)
                        stack.append(neighbour)
            result.append(component)
        return result

    def nearest(index: int, pool, capacity: int) -> int | None:
        best: int | None = None
        best_score: tuple[int, int] | None = None
        for other in pool:
            if other == index or len(adjacency[other]) >= capacity:
                continue
            score = (abs(words[index]["rank"] - words[other]["rank"]), words[other]["rank"])
            if best_score is None or score < best_score:
                best, best_score = other, score
        return best

    # Connect components, and repair any isolated node.
    for _ in range(n * 2):
        parts = components()
        if len(parts) <= 1:
            break
        parts.sort(key=len)
        small, large = parts[0], parts[-1]
        left = min(small, key=lambda i: (len(adjacency[i]), words[i]["rank"]))
        right = nearest(left, large, MAX_LINKS) or nearest(left, range(n), MAX_LINKS)
        if right is None:
            right = nearest(left, range(n), 10**9)
        if right is None:
            break
        if len(adjacency[left]) >= MAX_LINKS:
            weakest = min(adjacency[left], key=lambda key: adjacency[left][key])
            remove_link(left, weakest)
        if len(adjacency[right]) >= MAX_LINKS:
            weakest = min(adjacency[right], key=lambda key: adjacency[right][key])
            remove_link(right, weakest)
        add_link(left, right, 0.5)

    for index in order:
        if adjacency[index]:
            continue
        other = nearest(index, range(n), MAX_LINKS)
        if other is None:
            other = nearest(index, range(n), 10**9)
        if other is None:
            continue
        if len(adjacency[other]) >= MAX_LINKS:
            weakest = min(adjacency[other], key=lambda key: adjacency[other][key])
            remove_link(other, weakest)
        add_link(index, other, 0.5)

    # Second pass: use any remaining link budget on the strongest candidates.
    for index in order:
        for other, weight in best_candidates(index):
            if len(adjacency[index]) >= MAX_LINKS:
                break
            if len(adjacency[other]) >= MAX_LINKS:
                continue
            add_link(index, other, weight)

    degrees = [len(neighbours) for neighbours in adjacency]
    parts = components()
    graph_stats = {
        "nodes": n,
        "edges": sum(degrees) // 2,
        "isolated": sum(1 for degree in degrees if degree == 0),
        "components": len(parts),
        "min_degree": min(degrees) if degrees else 0,
        "max_degree": max(degrees) if degrees else 0,
        "avg_degree": (sum(degrees) / n) if n else 0.0,
    }
    return adjacency, graph_stats


def compute_layout(words: list[dict], adjacency: list[dict[int, float]]) -> list[tuple[float, float]]:
    """Deterministic Fruchterman-Reingold layout with numpy, normalised to 0..1."""
    try:
        import numpy as np
    except ImportError as exc:  # pragma: no cover
        raise SystemExit(
            "numpy is required for the knowledge-graph layout.\n"
            "Install it with: pip install numpy"
        ) from exc

    n = len(words)
    rng = np.random.default_rng(GRAPH_SEED)
    positions = rng.uniform(-0.5, 0.5, (n, 2))
    k = math.sqrt(1.0 / n)
    edges = [
        (left, right, adjacency[left][right])
        for left in range(n)
        for right in adjacency[left]
        if left < right
    ]
    temperature = 0.10
    for _ in range(GRAPH_ITERATIONS):
        delta = positions[:, None, :] - positions[None, :, :]
        distance_squared = (delta * delta).sum(axis=2) + 1e-9
        distance = np.sqrt(distance_squared)
        repulsion = (k * k / distance_squared)[:, :, None] * (delta / distance[:, :, None])
        displacement = repulsion.sum(axis=1)
        for left, right, weight in edges:
            difference = positions[left] - positions[right]
            edge_distance = float(np.sqrt((difference * difference).sum())) + 1e-9
            force = (edge_distance * edge_distance / k) * (1.0 + 0.15 * (weight - 1.0))
            direction = difference / edge_distance
            displacement[left] -= direction * force
            displacement[right] += direction * force
        length = np.sqrt((displacement * displacement).sum(axis=1)) + 1e-9
        scale = np.minimum(length, temperature) / length
        positions += displacement * scale[:, None]
        temperature *= 0.985

    positions -= positions.mean(axis=0)
    for dimension in range(2):
        low = float(positions[:, dimension].min())
        high = float(positions[:, dimension].max())
        if high - low < 1e-12:
            positions[:, dimension] = 0.5
        else:
            positions[:, dimension] = (
                GRAPH_MARGIN
                + (positions[:, dimension] - low) / (high - low) * (1.0 - 2.0 * GRAPH_MARGIN)
            )
    if not np.isfinite(positions).all():
        raise RuntimeError("knowledge-graph layout produced non-finite coordinates")
    return [(float(x), float(y)) for x, y in positions]


# --------------------------------------------------------------------------- #
# Validation / output
# --------------------------------------------------------------------------- #


def validate(pack: dict, path: Path) -> list[str]:
    errors: list[str] = []
    words = pack.get("words", [])
    if not (TARGET_WORDS - 20 <= len(words) <= TARGET_WORDS + 20):
        errors.append(f"word count {len(words)} outside {TARGET_WORDS}±20")
    if "simplewiktionary" not in pack.get("sources", []):
        errors.append("sources is missing simplewiktionary")

    ids = [word["id"] for word in words]
    if len(ids) != len(set(ids)):
        errors.append("duplicate word ids")
    ranks = [word["rank"] for word in words]
    if ranks != sorted(ranks):
        errors.append("words are not sorted by rank")
    if any(rank < 1 or rank > MAX_RANK for rank in ranks):
        errors.append(f"rank outside 1..{MAX_RANK}")
    pairs = [(word["lemma"], word["pos"]) for word in words]
    if len(pairs) != len(set(pairs)):
        errors.append("duplicate (lemma, pos) pairs")
    words_by_id = {word["id"]: word for word in words}

    total_senses = 0
    senses_with_examples = 0
    all_definitions: list[str] = []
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

        graph_x = word.get("graphX")
        graph_y = word.get("graphY")
        if not isinstance(graph_x, (int, float)) or not isinstance(graph_y, (int, float)):
            errors.append(f"missing graph coordinates for {word['id']}")
        else:
            if not (math.isfinite(graph_x) and math.isfinite(graph_y)):
                errors.append(f"non-finite graph coordinates for {word['id']}")
            elif not (0.0 <= graph_x <= 1.0 and 0.0 <= graph_y <= 1.0):
                errors.append(f"graph coordinates outside 0..1 for {word['id']}")
        links = word.get("links", [])
        if not (1 <= len(links) <= MAX_LINKS):
            errors.append(f"word {word['id']} has {len(links)} links (expected 1..{MAX_LINKS})")
        if len(links) != len(set(links)):
            errors.append(f"duplicate links for {word['id']}")
        for link in links:
            if link == word["id"]:
                errors.append(f"self link for {word['id']}")
            elif link not in words_by_id:
                errors.append(f"unknown link {link!r} for {word['id']}")
            elif word["id"] not in words_by_id[link].get("links", []):
                errors.append(f"asymmetric link {word['id']} -> {link}")

        for sense in word["senses"]:
            total_senses += 1
            if len(sense["definition"]) < 20:
                errors.append(f"short definition for {sense['id']}")
            if len(sense["definition"]) > 160:
                errors.append(f"long definition for {sense['id']}")
            if sense["definition"].lower().startswith("this word"):
                errors.append(f"definition starts with 'This word' for {sense['id']}")
            if "or and" in sense["definition"].lower():
                errors.append(f"definition contains 'or and' for {sense['id']}")
            all_definitions.append(sense["definition"])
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

    if len(all_definitions) != len(set(all_definitions)):
        errors.append("duplicate definitions across senses")
    if total_senses and senses_with_examples / total_senses < 0.70:
        errors.append(
            f"only {senses_with_examples}/{total_senses} senses have examples (<70%)"
        )

    # The knowledge graph must be connected.
    if words:
        graph: dict[str, set[str]] = {word["id"]: set(word.get("links", [])) for word in words}
        start = words[0]["id"]
        seen = {start}
        stack = [start]
        while stack:
            node = stack.pop()
            for neighbour in graph.get(node, ()):
                if neighbour in graph and neighbour not in seen:
                    seen.add(neighbour)
                    stack.append(neighbour)
        if len(seen) != len(words):
            errors.append(f"graph has {len(seen)}/{len(words)} connected nodes")

    size = path.stat().st_size
    if size >= 3 * 1024 * 1024:
        errors.append(f"file is {size / 1e6:.2f} MB (>= 3 MB)")
    return errors


def apply_definition_overrides(pack: dict) -> int:
    """Apply the hand-polished definitions from tools/vocabulary_overrides.json."""
    if not OVERRIDES_PATH.is_file():
        return 0
    overrides = json.loads(OVERRIDES_PATH.read_text(encoding="utf-8"))
    applied = 0
    for word in pack.get("words", []):
        definition = overrides.get(word["lemma"])
        if definition and word.get("senses"):
            word["senses"][0]["definition"] = definition
            applied += 1
    return applied


def main() -> int:
    started = time.time()
    ensure_inputs()

    log("[2/10] loading frequency list")
    rows, rank_of, count_of = load_frequency()

    log("[3/10] loading WordNet")
    wn = load_wordnet()
    exc = load_exceptions()
    has_lemma = make_has_lemma(wn)

    log("[4/10] loading Open English WordNet IPA")
    ipa = load_oewn()

    log("[5/10] loading Brown Corpus POS fallback")
    brown = load_brown_counts()

    log("[6/10] capitalisation statistics (proper-name filter)")
    global _CAP_STATS
    tokens = {word for _, word in rows if ALPHA_RE.match(word)}
    _CAP_STATS = compute_cap_stats(tokens)

    log("[7/10] collecting candidate words")
    candidates, candidate_stats = collect_candidates(
        rows, rank_of, count_of, wn, exc, has_lemma, brown
    )
    log(f"  candidates: {len(candidates)} ({candidate_stats})")

    log("[8/10] fetching Simple English Wiktionary definitions")
    pages = fetch_simplewiktionary([candidate["lemma"] for candidate in candidates])

    log("[9/10] selecting words with local-LLM definitions")
    cache = load_simple_defs_cache()
    llm_defs = cache.get("defs", {})
    log(f"  cached LLM definitions: {len(llm_defs)}")
    selected, select_stats = select_words(candidates, llm_defs, wn, exc, ipa)
    limit = 1400
    while len(selected) < TARGET_WORDS and limit <= len(candidates):
        generate_missing_definitions(candidates, pages, wn, cache, limit)
        llm_defs = cache.get("defs", {})
        selected, select_stats = select_words(candidates, llm_defs, wn, exc, ipa)
        limit += 200
    log(
        f"  selected {len(selected)} words "
        f"(skipped {select_stats['skipped']}, senses {select_stats['senses']})"
    )
    if len(selected) < TARGET_WORDS - 20:
        raise RuntimeError(
            f"only {len(selected)} words selected; expected ~{TARGET_WORDS}"
        )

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
                "ipa": item["ipa"],
                "graphX": 0.0,
                "graphY": 0.0,
                "links": [],
                "senses": [
                    {
                        "id": f"{lemma}-{POS_NAME[pos]}-{number}",
                        "definition": definition,
                    }
                    for number, definition in enumerate(item["senses"], 1)
                ],
            }
        )

    log("[10/10] collecting Tatoeba examples")
    pools = collect_sentence_pool(words)
    english_ids = {sid for bucket in pools.values() for sid, _, _ in bucket}
    links, russian = load_translations(english_ids)
    attach_examples(words, pools, links, russian)

    log("[graph] building semantic links and layout")
    adjacency, graph_stats = build_graph(words, wn)
    layout_started = time.time()
    positions = compute_layout(words, adjacency)
    for index, word in enumerate(words):
        word["graphX"] = round(positions[index][0], 6)
        word["graphY"] = round(positions[index][1], 6)
        word["links"] = [
            words[neighbour]["id"]
            for neighbour in sorted(adjacency[index], key=lambda n: words[n]["rank"])
        ]
    log(
        f"  graph: {graph_stats['nodes']} nodes, {graph_stats['edges']} edges, "
        f"{graph_stats['isolated']} isolated, {graph_stats['components']} components "
        f"(layout {time.time() - layout_started:.1f}s)"
    )

    log("[write] writing JSON")
    pack = {
        "version": 1,
        "sources": ["frequencywords", "simplewiktionary", "local-llm", "oewn", "tatoeba"],
        "words": words,
    }
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    with open(OUT_PATH, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(pack, fh, ensure_ascii=False, indent=2)
        fh.write("\n")

    overridden = apply_definition_overrides(pack)
    if overridden:
        with open(OUT_PATH, "w", encoding="utf-8", newline="\n") as fh:
            json.dump(pack, fh, ensure_ascii=False, indent=2)
            fh.write("\n")
        log(f"[override] applied {overridden} hand-polished definitions")

    log("[validate] validating pack")
    errors = validate(pack, OUT_PATH)
    definitions = [sense["definition"] for word in words for sense in word["senses"]]
    senses_with_examples = sum(
        1 for word in words for sense in word["senses"] if sense["examples"]
    )
    examples = [example for word in words for sense in word["senses"] for example in sense["examples"]]
    pos_counts: dict[str, int] = defaultdict(int)
    for word in words:
        pos_counts[word["pos"]] += 1
    wrapped = sum(
        1 for definition in definitions if definition.startswith(("This word means", "This means"))
    )
    digest = hashlib.sha256(OUT_PATH.read_bytes()).hexdigest()
    print()
    print("=" * 64)
    print("IlTa vocabulary pack build report")
    print("=" * 64)
    print(f"words                 : {len(words)}")
    print(f"senses                : {len(definitions)}")
    print(f"senses with examples  : {senses_with_examples} "
          f"({senses_with_examples / len(definitions) * 100:.1f}%)")
    print(f"examples              : {len(examples)} "
          f"({sum(1 for example in examples if example['ru'])} with Russian)")
    print(f"definition length     : avg {sum(map(len, definitions)) / len(definitions):.1f}, "
          f"min {min(map(len, definitions))}, max {max(map(len, definitions))}")
    print(f"wrapped short defs    : {wrapped}")
    print(f"pos                   : {dict(pos_counts)}")
    print(f"words with forms      : {sum(1 for word in words if len(word['forms']) > 1)}")
    print(f"ipa filled            : {sum(1 for word in words if word['ipa'])}/{len(words)}")
    print(f"max rank              : {max(word['rank'] for word in words)}")
    print(f"candidates            : {len(candidates)} ({candidate_stats})")
    print(f"selection             : skipped {select_stats['skipped']}, "
          f"senses {select_stats['senses']}")
    llm_ok = sum(1 for record in llm_defs.values() if record.get("status") == "ok")
    llm_failed = sum(1 for record in llm_defs.values() if record.get("status") == "failed")
    print(f"LLM cache             : {llm_ok} ok, {llm_failed} failed")
    print(f"graph                 : {graph_stats['nodes']} nodes, {graph_stats['edges']} edges, "
          f"{graph_stats['isolated']} isolated, {graph_stats['components']} components, "
          f"degree {graph_stats['min_degree']}..{graph_stats['max_degree']} "
          f"(avg {graph_stats['avg_degree']:.2f})")
    print(f"file size             : {OUT_PATH.stat().st_size / 1024:.1f} KiB")
    print(f"sha256                : {digest}")
    print(f"output                : {OUT_PATH.relative_to(ROOT)}")
    print(f"build time            : {time.time() - started:.1f}s")
    if errors:
        print(f"VALIDATION: FAILED ({len(errors)} errors)")
        for error in errors[:40]:
            print(f"  - {error}")
        return 1
    print("VALIDATION: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
