# English vocabulary pack — sources, licences, pipeline

The IlTa app ships one offline vocabulary pack for En-En flashcards:

* **Asset:** `app/src/main/assets/data/vocabulary/words_1000.json`
* **Builder:** `tools/build_vocabulary.py`
* **Format:** UTF-8 JSON, 2-space indent, schema `version: 1`
* **Contents:** exactly 1,000 word entries (strictly one POS per entry, 1–2 senses
  per word), 1,688 senses, En-En definitions, En-Ru example sentences where a
  Tatoeba translation exists, accepted word forms and OEWN IPA.
* **Audio:** intentionally absent (`audio` is not part of this schema); the app
  uses on-device TTS for now.

```json
{
  "version": 1,
  "sources": ["frequencywords", "oewn", "tatoeba"],
  "words": [
    {
      "id": "time",
      "lemma": "time",
      "pos": "noun",
      "rank": 56,
      "band": "core",
      "forms": ["time", "times"],
      "ipa": "taɪm",
      "senses": [
        {
          "id": "time-noun-1",
          "definition": "An instance or single occasion for some event.",
          "examples": [{"en": "…", "ru": "…"}]
        }
      ]
    }
  ]
}
```

All `sources` entries above are used by this build. **No app/Kotlin/UI code is
modified by the builder**; it only writes the JSON asset.

## Data sources

| # | Source | What is used | Licence |
|---|--------|--------------|---------|
| 1 | [hermitdave/FrequencyWords](https://github.com/hermitdave/FrequencyWords), 2018 English 50k list (`content/2018/en/en_50k.txt`) | frequency rank/counts; word selection order | **CC BY-SA 4.0** (content), code MIT |
| 2 | [Open English WordNet 2024](https://en-word.net/) (`english-wordnet-2024.xml.gz`) | modern IPA; modern glosses where they match the Princeton WordNet gloss after normalisation | **CC BY 4.0** (plus Princeton WordNet licence for material inherited from PWN) |
| 3 | Princeton WordNet 3.0, via NLTK data (`wordnet.zip`) | sense inventory/order, SemCor sense counts, definitions fallback, IPA fallback (none) | **Princeton WordNet License** (permissive; copyright notice required) |
| 4 | [Tatoeba](https://tatoeba.org) English and Russian sentences + `rus-eng` links | example sentences (`en`) and volunteer translations (`ru`) | **CC BY 2.0 FR** |
| 5 | Brown Corpus, via NLTK data (`brown.zip`) | build-time POS statistics only, as a fallback when SemCor has no counts | Brown Corpus terms; no corpus text is redistributed |
| 6 | NLTK (Apache 2.0) incl. `averaged_perceptron_tagger_eng` | tooling; build-time POS tagging of example candidates to prefer sentences where the word is used in the entry's POS | Apache 2.0; no tagged text is redistributed |

Download URLs are pinned in `tools/build_vocabulary.py` (`FREQ_URL`, `OEWN_URL`,
`NLTK_*`, `TATOEBA_*`). The Tatoeba exports used are:

* `per_language/eng/eng_sentences.tsv.bz2`
* `per_language/rus/rus_sentences.tsv.bz2`
* `per_language/rus/rus-eng_links.tsv.bz2`

### Attribution to display in the app / store listing

> Word list and frequency ranks derived from FrequencyWords
> (https://github.com/hermitdave/FrequencyWords), CC BY-SA 4.0.
> Definitions and IPA from Open English WordNet 2024 (https://en-word.net),
> CC BY 4.0, and from WordNet 3.0, Copyright 2006 by Princeton University,
> used under the Princeton WordNet License.
> Example sentences and translations from Tatoeba (https://tatoeba.org),
> CC BY 2.0 FR; each sentence remains © its Tatoeba contributor.

Because the word selection and ranks are derived from a CC BY-SA 4.0 database,
the derived pack should be redistributed under **CC BY-SA 4.0** as well, while
the embedded definitions keep their OEWN/PWN terms and the example sentences
keep their Tatoeba CC BY 2.0 FR terms. The project source code itself remains
under its own licence (AGPLv3 in this repository).

## Selection rules

1. Walk `en_50k.txt` in frequency order and inspect only the first **2,500**
   tokens. Skip non-alphabetic tokens (contractions, letters, punctuation).
2. Skip function words (determiners, pronouns, prepositions, conjunctions,
   auxiliaries/modals), numerals, interjections, abbreviations, common
   profanity/offensive terms, contractions remnants and known given names.
3. Skip proper names with a data-driven test: Tatoeba English sentences are
   scanned for the word mid-sentence; if ≥95 % of ≥20 occurrences are
   capitalised, the token is treated as a name (plus an explicit short list of
   diminutives such as *bobby/jimmy/billy* and abbreviations such as *lab/ga*).
4. Resolve inflected surface forms to their base lemma using WordNet's
   irregular-form lists plus suffix rules (*teeth → tooth*, *children → child*,
   *shoes → shoe*, *went → go*). Lexicalised plurals stay as entries
   (*news, series, species, data, media, means, clothes, pants*).
5. Skip regular verb/gerund/adjective inflections unless they are lexicalised
   words a learner needs as entries; a curated allow-list covers *building,
   meeting, morning, evening, wedding, beginning, feeling, living, thought,
   interested, interesting, tired, scared, worried, married, used, missing,
   willing, following, lost, left, born, broken, drunk, known, written* and a
   few others.
6. Choose one POS per lemma using SemCor sense counts summarised per POS; if
   all counts are zero, use Brown Corpus tag counts; if still zero, prefer the
   POS in which the surface token itself is a lemma.
7. Keep at most two senses, in Princeton WordNet sense order, skipping glosses
   that clean to fewer than 20 characters or would spill the answer word.

If every sense of the selected word spills the answer (see below), the word is
dropped and the next eligible word further down the frequency list takes its
slot. This is why exactly 1,000 words are produced although the loop visits
ranks up to 1,744: 49 words / 278 senses were discarded by the spoiler rule
during the current build.

## Definition rules

* Gloss source order: OEWN 2024 gloss when its normalised text equals the PWN
  3.0 gloss; otherwise the PWN 3.0 gloss. Plain WordNet glosses are already
  learner-readable; no example sentence is ever inserted into a definition.
* Leading domain labels (`(physics)`, `(criminal law)`, `(usually plural)`, …)
  and trailing usage notes (`(… `'whole'` is informal …)`) are removed.
  Lexicographer attributions (`; - Galsworthy`) and PWN `;` artefacts are
  stripped.
* First letter capitalised, final period added, whitespace collapsed.
* Minimum 20 characters, maximum 200 characters. Longer glosses are cut at the
  last sentence/clause boundary before 200 characters (`. `, `; `, `, `) so the
  meaning stays clear.
* **No-spoiler rule:** a definition must not contain the lemma or any accepted
  form as the start of a word (case-insensitive, `\b<form>\w*`). This prevents
  the card answer from appearing in its own clue (`know` vs `knowledge`,
  `time` vs `timely`, etc.). If all senses of a word violate the rule, the
  word is not included.
* Two small manual readability fixes are applied in the builder:
  * `person` — “A human being; an individual man, woman, or child.”
  * `eye` — “The organ of sight; the part of the body used for seeing.”
  and two WordNet sense pinning fixes (`gay` → modern sense `gay.s.06`,
  `van` → `van.n.05`) because PWN order puts archaic/technical senses first.

## Forms and pronunciation

* `forms` always contains the lemma and is de-duplicated.
* Nouns: regular plural plus WordNet irregular plurals (*children, men, feet,
  teeth, knives, lives, people*); plural-only/mass lemmas such as *news, series,
  clothes, pants* keep just the lemma.
* Verbs: 3rd person singular, past, past participle and `-ing`; irregular
  forms come from WordNet's `verb.exc`; invariant verbs (*cut, put, hit, read,
  set, …*) do not get invented `-ed` forms. Regular and irregular pasts are
  both listed for double-form verbs (*learn → learned/learnt*).
* Adjectives: comparative/superlative where standard for short adjectives
  (*big → bigger/biggest, happy → happier/happiest*) plus WordNet irregulars
  (*good → better/best, bad → worse/worst*). Long adjectives keep only the
  lemma (English uses *more/most*).
* Adverbs: normally only the lemma; irregulars from WordNet (*well →
  better/best*).
* 857 of 1,000 words have more than one accepted form; the remaining 143 are
  adverbs, long adjectives, or plural-only nouns with no standard inflection.
* `ipa`: OEWN 2024 pronunciation, first "US" variant when several exist
  (725/1,000 entries have IPA; the rest are left `""`, which the app renders
  empty).

## Example sentences

* English sentences come from the Tatoeba English export. A sentence is a
  candidate when it contains the lemma or one of its accepted forms as a whole
  word. Tatoeba sentence IDs are used only during the build; they are not stored
  in the asset.
* Only clean single sentences of 4–24 words are considered; the selector
  strongly prefers 5–12 words and, given the choice, prefers 1) a sentence where
  the word is used in the entry's POS (NLTK averaged-perceptron tagger),
  2) a sentence with a Russian translation, 3) a definition-word overlap.
* At most two examples per sense; sentences are not repeated within a word.
* Russian text is the Tatoeba translation linked to the English sentence when
  one exists (shortest reasonable match when several links exist). The current
  build has 3,376 examples, 3,336 of them with `ru`; every sense has at least
  one example. `ru` is `""` when no translation exists.

## Reproducing the build

Requirements: Python 3.10+, `nltk` installed (`pip install nltk`). Pillow,
numpy and Android tooling are not needed.

```bash
# build (downloads ~75 MB into tools/.vocab-cache on the first run, then uses the cache)
python3 tools/build_vocabulary.py

# the app's schema/no-spoiler/no-long-definition unit test
./scripts/gradle.sh :app:testDebugUnitTest --tests "*VocabularyPackTest"
```

* The cache lives in `tools/.vocab-cache/` and is git-ignored (the directory
  contains its own `.gitignore`; large source files never enter git). Delete the
  directory to force a fresh download.
* The build is deterministic: two consecutive builds (same cache) produced
  byte-identical output. Current SHA-256:
  `27cc1b6fc2c4706cdc3315cebb1abef275988161e6a2c295c067f38a576e3696`.
* Build time is ~60 s with a warm cache on the development machine.
* The script validates the pack at the end (JSON schema shape, counts, unique
  IDs, sorted ranks, definition length, spoiler rule, example coverage, example
  form match, duplicate `(lemma, pos)`, file size < 3 MB) and exits non-zero on
  failure.

## Current build report

| Metric | Value |
|--------|-------|
| Words | 1,000 (1,000 ± 20 target) |
| Senses | 1,688 |
| Definitions passing ≥20 / ≤200 chars and no-spoiler | 1,688 / 1,688 |
| Senses with at least one example | 1,688 (100 %) |
| Examples | 3,376 (3,336 with Russian) |
| POS distribution | noun 513, verb 234, adjective 187, adverb 66 |
| Forms | 857 words with ≥1 inflected/accepted form |
| IPA filled | 725 / 1,000 |
| Max frequency rank | 1,744 (first word rank 39) |
| File size | 1,147,660 bytes (1.09 MiB, well under 3 MB) |
| Spoiler drops during selection | 49 words / 278 senses replaced by later words |
| Sources recorded in JSON | `frequencywords`, `oewn`, `tatoeba` |

## Known limitations

* Princeton WordNet sense order is only roughly frequency-ordered; for a few
  common words the first sense is technical or old-fashioned (e.g. *thing* “a
  special situation”, *now* “in the historical present”). The app shows the
  first sense as the primary card, so these are documented rather than
  hand-edited except for the two cases listed above.
* Examples are matched by lemma/form and POS, not by word-sense
  disambiguation; an example can illustrate a different sense of the same POS
  than the definition it is attached to.
* Tatoeba Russian translations are volunteer contributions and are not
  professionally reviewed.
* A small number of very common words are missing because every WordNet sense
  would print the answer in its own definition (for example *know*); the next
  eligible frequency word fills the slot.
* The pack contains no audio and no Russian definitions; it is En-En with En-Ru
  example translations, and on-device TTS is expected to provide audio.
