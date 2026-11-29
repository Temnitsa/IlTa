# English vocabulary pack — sources, licences, pipeline

The IlTa app ships one offline vocabulary pack for En-En flashcards:

* **Asset:** `app/src/main/assets/data/vocabulary/words_1000.json`
* **Builder:** `tools/build_vocabulary.py`
* **Format:** UTF-8 JSON, 2-space indent, schema `version: 1`
* **Contents:** 1,000 word entries (one selected POS per entry, currently one
  generated sense per entry), En-En definitions written for A2 learners,
  En-Ru example sentences where a Tatoeba translation exists, accepted word
  forms, OEWN IPA, and knowledge-graph coordinates/links.
* **Audio:** intentionally absent (`audio` is not part of this schema); the app
  uses on-device TTS for now.

```json
{
  "version": 1,
  "sources": ["frequencywords", "simplewiktionary", "local-llm", "oewn", "tatoeba"],
  "words": [
    {
      "id": "time",
      "lemma": "time",
      "pos": "noun",
      "rank": 56,
      "band": "core",
      "forms": ["time", "times"],
      "ipa": "taɪm",
      "graphX": 0.42,
      "graphY": 0.71,
      "links": ["moment", "year"],
      "senses": [
        {
          "id": "time-noun-1",
          "definition": "What we measure with a clock.",
          "examples": [{"en": "…", "ru": "…"}]
        }
      ]
    }
  ]
}
```

**No app/Kotlin/UI code is modified by the builder**; it only writes the JSON
asset.  The knowledge-graph fields are optional in the app model and are filled
by this build.

## Why Longman is not used

Longman Dictionary of Contemporary English is a proprietary dictionary. Its
definitions may not be copied, adapted, or bundled without a licence, so the
pack does **not** use Longman (or any other proprietary learner dictionary).
Simple English Wiktionary (CC BY-SA) is used as an open style reference, and a
local open-weight LLM rewrites the definitions.

## Data sources

| # | Source | What is used | Licence |
|---|--------|--------------|---------|
| 1 | [hermitdave/FrequencyWords](https://github.com/hermitdave/FrequencyWords), 2018 English 50k (`content/2018/en/en_50k.txt`) | frequency rank/counts; word selection order | **CC BY-SA 4.0** (content), code MIT |
| 2 | [Simple English Wiktionary](https://simple.wiktionary.org) | simple-English definition drafts used as style references; the word/POS inventory is checked against it | **CC BY-SA 4.0** (Wikimedia Terms of Use) |
| 3 | [Qwen2.5-3B-Instruct](https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF) `q4_k_m` GGUF | local (on-device) generation of the final card definitions from the WordNet meaning + Simple Wiktionary style draft. No paid API is used. | **Apache 2.0** |
| 4 | [Open English WordNet 2024](https://en-word.net/) (`english-wordnet-2024.xml.gz`) | modern IPA | **CC BY 4.0** (plus Princeton WordNet licence for inherited material) |
| 5 | Princeton WordNet 3.0, via NLTK data (`wordnet.zip`) | POS/sense inventory, semantic glosses used as the *meaning* input to the LLM, irregular forms, SemCor counts, knowledge-graph relations | **Princeton WordNet License** (permissive; copyright notice required) |
| 6 | [Tatoeba](https://tatoeba.org) English and Russian sentences + `rus-eng` links | example sentences (`en`) and volunteer translations (`ru`) | **CC BY 2.0 FR** |
| 7 | Brown Corpus, via NLTK data (`brown.zip`) | build-time POS statistics only, as a fallback when SemCor has no counts | Brown Corpus terms; no corpus text is redistributed |
| 8 | NLTK (Apache 2.0), including `averaged_perceptron_tagger_eng` | tooling; build-time POS tagging of example candidates | Apache 2.0; no tagged text is redistributed |

Download URLs and cache locations are pinned in `tools/build_vocabulary.py`
(`FREQ_URL`, `OEWN_URL`, `NLTK_*`, `TATOEBA_*`, `SIMPLEWIKT_API`).  The Tatoeba
exports used are:

* `per_language/eng/eng_sentences.tsv.bz2`
* `per_language/rus/rus_sentences.tsv.bz2`
* `per_language/rus/rus-eng_links.tsv.bz2`

### Attribution to display in the app / store listing

> Word list and frequency ranks derived from FrequencyWords
> (https://github.com/hermitdave/FrequencyWords), CC BY-SA 4.0.
> Definition style references from Simple English Wiktionary
> (https://simple.wiktionary.org), CC BY-SA 4.0.
> Definitions generated locally with Qwen2.5-3B-Instruct (Apache 2.0) from
> WordNet 3.0 (Copyright 2006 by Princeton University; Princeton WordNet
> License) meanings.  IPA from Open English WordNet 2024
> (https://en-word.net), CC BY 4.0.
> Example sentences and translations from Tatoeba (https://tatoeba.org),
> CC BY 2.0 FR; each sentence remains © its Tatoeba contributor.

Because the word list/ranks come from a CC BY-SA 4.0 database and the style
references come from CC BY-SA 4.0 Wiktionary, the derived pack should be
redistributed under **CC BY-SA 4.0** as well.  The local model's output is
machine-generated; the WordNet-derived semantic material keeps its Princeton
WordNet terms and the example sentences keep their Tatoeba CC BY 2.0 FR terms.
The project source code remains under its own licence (AGPLv3 in this
repository).

## Selection rules

1. Walk `en_50k.txt` in frequency order and inspect only the first **3,000**
   tokens. Skip non-alphabetic tokens (contractions, letters, punctuation).
2. Skip function words (determiners, pronouns, prepositions, conjunctions,
   auxiliaries/modals), numerals, interjections, abbreviations, common
   profanity/offensive terms, contraction remnants and known given names.
3. Skip proper names with a data-driven test: Tatoeba English sentences are
   scanned for the word mid-sentence; if ≥95 % of ≥20 occurrences are
   capitalised, the token is treated as a name (plus a short explicit list of
   diminutives and abbreviations).
4. Resolve inflected surface forms to their base lemma using WordNet's
   irregular-form lists plus suffix rules (*teeth → tooth*, *went → go*).
   Lexicalised plurals stay as entries (*news, series, species, data, media,
   means, clothes, pants*).
5. Choose one POS per lemma using semcor sense counts, Brown Corpus tag counts
   as fallback, then the POS in which the token itself is a lemma.
6. For each candidate, take the first one or two WordNet synsets containing the
   lemma (pinned for `gay` and `van` where the PWN order is outdated).  The
   synset gloss is the semantic input to the LLM; no WordNet gloss is copied
   into the card.
7. Look up the Simple English Wiktionary definition(s) for the selected POS.
   These are cleaned (templates, links, labels, HTML) and used as *style
   drafts*, not as the final card text.
8. Ask the local Qwen2.5-3B-Instruct model to edit each style draft into one
   simple A2 sentence (≤18 words), using the WordNet meaning to check the idea
   and never using the headword or any inflected form.  Validate every output:
   no spoiler (`\b<form>\w*`), 20–160 characters, ≤18 words, readable English,
   no labels/meta phrases, one complete sentence.  Retry invalid items; drop a
   sense if it still fails.  If no sense survives, skip the word and take the
   next frequency candidate.
9. Stop when exactly 1,000 words have at least one valid generated sense.  The
   current build reaches that target inside the first 1,884 frequency
   ranks; 151 candidate words were skipped because they had no usable
   definition (missing Simple Wiktionary POS section or repeated LLM failure).

## Definition rules

* Final definitions are the local LLM's rewrite of a Simple English Wiktionary
  style draft, checked against the WordNet gloss for meaning.
* Maximum 18 words; 20–160 characters; first letter capitalised; exactly one
  sentence ending in a period.
* No labels such as `(countable)`, no example sentences, no "the word"/"means"
  phrasing, no quotes.
* **No-spoiler rule:** a definition must not contain the lemma or any accepted
  form as the start of a word (case-insensitive, `\b<form>\w*`).  This keeps
  the card answer out of its own clue (`know` vs `knowledge`, `time` vs
  `timely`, etc.).
* If all senses of a candidate fail the rules after retries, the word is
  dropped and the next eligible frequency word takes its slot.

## Quality validation and repair

Because a 3B local model can occasionally copy a wrong-sense style draft or
produce a grammatical slip, the build runs an automatic quality pass and a
targeted repair pass before the asset is written:

* every definition is checked for the no-spoiler rule, 20–160 characters,
  ≤18 words, one sentence, no "This word"/"or and" phrasing, no duplicate
  definitions and no missing graph fields;
* a sentence-embedding check (all-MiniLM-L6-v2, Apache 2.0, run locally)
  compares each definition with the WordNet gloss and with the style draft;
  definitions that match another word's draft, or that match no WordNet sense
  of their own word, are flagged;
* flagged definitions were regenerated with a gloss-explicit single-item
  prompt; the final build regenerated 13 definitions after semantic review,
  dropped 1 abbreviation (*al*), and generated 9 extra primary definitions so
  that exactly 1,000 words remained.  Definitions whose best-matching WordNet
  sense is not the first sense are aligned to that sense for review (the pack
  itself stores the definition, not the synset id).

The model cache records both successful and failed generations:
`tools/.vocab-cache/simple-defs.json` had **1,008 successful** and **149 failed**
primary definitions after retries.  The 149 failures were skipped (the next
frequency candidate took the slot); the final pack contains 1,000 of the
successful definitions.  Most failures were spoilers (77) or too-short
definitions (51).

## Forms and pronunciation

* `forms` always contains the lemma and is de-duplicated.
* Nouns: regular plural plus WordNet irregular plurals (*children, men, feet,
  teeth, knives, lives, people*); plural-only/mass lemmas such as *news, series,
  clothes, pants* keep just the lemma.
* Verbs: 3rd person singular, past, past participle and `-ing`; irregular forms
  come from WordNet's `verb.exc`; invariant verbs (*cut, put, hit, read, set,
  …*) do not get invented `-ed` forms.
* Adjectives: comparative/superlative where standard for short adjectives
  (*big → bigger/biggest, happy → happier/happiest*) plus WordNet irregulars
  (*good → better/best, bad → worse/worst*).  Long adjectives keep only the
  lemma.
* Adverbs: normally only the lemma; irregulars from WordNet (*well →
  better/best*).
* `ipa`: OEWN 2024 pronunciation, first "US" variant when several exist; left
  empty when OEWN has none.

## Example sentences

* English sentences come from the Tatoeba English export.  A sentence is a
  candidate when it contains the lemma or one of its accepted forms as a whole
  word.  Tatoeba sentence IDs are used only during the build; they are not
  stored in the asset.
* Only clean single sentences of 4–24 words are considered; the selector
  strongly prefers 5–12 words and, given the choice, prefers 1) a sentence
  where the word is used in the entry's POS (NLTK averaged-perceptron tagger),
  2) a sentence with a Russian translation, 3) a definition-word overlap.
* At most two examples per sense; sentences are not repeated within a word.
* Russian text is the Tatoeba translation linked to the English sentence when
  one exists (shortest reasonable match when several links exist).  `ru` is
  `""` when no translation exists.

## Knowledge graph

* Edges come from WordNet semantic relations (synonyms, hypernyms/hyponyms,
  `similar_to`, derivationally related forms) mapped onto selected pack words,
  plus a weaker fallback when two selected words occur in the same example
  sentence.
* Each word has **1–4 undirected, de-duplicated links**; self-links are never
  emitted.  Isolated nodes are linked to the nearest frequency neighbours and
  components are connected, so the graph is a single connected component.
* Coordinates are produced by a deterministic Fruchterman–Reingold layout
  (numpy, fixed seed `20261129`, 180 iterations), normalised to `0..1` with a
  0.04 margin.  Layout runs in about 11 seconds for 1,000 nodes.

## Reproducing the build

Requirements: Python 3.10+, `nltk` (`pip install nltk`), `numpy`, and for
definition generation `llama-cpp-python` plus the local Qwen2.5-3B-Instruct
`q4_k_m` GGUF model.  The model is downloaded once from HuggingFace into
`tools/.vocab-cache/hf/`; no paid API is used.

```bash
# build (first run downloads model/data and generates missing definitions;
# later runs reuse tools/.vocab-cache/)
python3 tools/build_vocabulary.py

# the app's schema/no-spoiler/no-long-definition unit test
./scripts/gradle.sh :app:testDebugUnitTest --tests "*VocabularyPackTest"
```

* The cache lives in `tools/.vocab-cache/` and is git-ignored (the directory
  contains its own `.gitignore`; large source files and the model never enter
  git).
* Final definitions are cached in `tools/.vocab-cache/simple-defs.json`, keyed
  by `lemma|pos|synset`; reruns with a warm cache do not call the model.
* With a warm cache the build is deterministic and takes roughly 69 seconds.
  Current SHA-256:
  `e1ae2dcb5b69b146b9aa34a22a9a424acbf8274914b6e9ccb39a88e152fc9360`.
* The script validates the pack at the end (schema shape, counts, unique IDs,
  sorted ranks, definition length/no-spoiler, example coverage/form match,
  graph fields, 1–4 symmetric links, connected graph, file size <3 MB) and
  exits non-zero on failure.

## Current build report

| Metric | Value |
|--------|-------|
| Words | 1,000 |
| Senses | 1,000 |
| Senses with at least one example | 1,000 (100 %) |
| Examples | 2,000 (1,987 with Russian) |
| Definition length | avg 46.9 chars; max 123 chars |
| Definitions with spoilers after validation | 0 |
| POS distribution | noun 507, verb 262, adjective 164, adverb 67 |
| Forms | 864 words with ≥1 inflected/accepted form |
| IPA filled | 734 / 1,000 |
| Max frequency rank | 1,884 |
| File size | 904,157 bytes |
| SHA-256 | `e1ae2dcb5b69b146b9aa34a22a9a424acbf8274914b6e9ccb39a88e152fc9360` |
| Sources recorded in JSON | `frequencywords`, `simplewiktionary`, `local-llm`, `oewn`, `tatoeba` |

## Known limitations

* The local 3B model follows the no-headword and simple-English constraints well
  but not perfectly.  Every surviving definition passed automated validation
  (spoiler, length, duplicate and embedding-based sense checks); they have not
  all been human-reviewed.  A small number of complex WordNet leftovers or
  wrong-sense definitions remain (for example *thing*, *stop*, *use*, *care*,
  *normal*, *charge*, *sign*, *right*); these are marked for a manual polish
  pass in `tools/vocabulary_overrides.json` rather than being silently
  rewritten.
* The current build keeps one generated sense per word (the primary WordNet
  sense).  The card therefore shows the most common general sense, not every
  secondary meaning.
* Examples are matched by lemma/form and POS, not by word-sense
  disambiguation; an example can illustrate a different sense of the same POS
  than the definition it is attached to.
* Tatoeba Russian translations are volunteer contributions and are not
  professionally reviewed.
* Some very common words are absent because Simple English Wiktionary files
  them only under a non-card POS (for example *now*, *away*, *next*, *ago* are
  Preposition/Determiner entries there), or because the model could not produce
  a valid definition after retries.  The next eligible frequency word fills
  the slot.
* The knowledge-graph edges are heuristic: WordNet relations are sparse, so
  co-occurrence and nearest-frequency fallbacks make up much of the graph; the
  layout is a deterministic approximation, not a semantic embedding.
* The pack contains no audio and no Russian definitions; it is En-En with En-Ru
  example translations, and on-device TTS is expected to provide audio.
