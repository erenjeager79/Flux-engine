# BUILD PROMPT — "Guess the Person: 4-Player Championship" (Web, Xiaomi Pad 6)

Copy-paste this entire document as a build prompt. It specifies every point of the game.

---

## 1. Mission
Build a **single-file HTML game** (no dependencies, works fully offline, opens in any browser)
recreating "Guess the Person" (4-players style) with a **much harder, larger, richer** design.

## 2. Target device — Xiaomi Pad 6
- 11" tablet, 2880×1800 (16:10), high-DPI. **Landscape-first** layout, but must also work in portrait.
- Large touch targets (≥56px), no zoom (`user-scalable=no`), safe-area padding.
- Installable feel: `theme-color`, `apple-mobile-web-app-capable`, standalone-capable meta tags.
- No server needed after delivery: one `index.html` file.

## 3. Players — 4-player hotseat
- Choose **2 / 3 / 4 players** (default 4), editable names.
- **Pass-the-device privacy screen** before every turn: shows "Pass to <name>" until that player taps.
- Each player sees **only their own** secret character and only their own eliminations/notes.
- Turn = Ask questions and/or Guess, then explicit **"End Turn"** button → next handoff.

## 4. Character system — non-repeatable, more persons
- **180 unique characters total**, split into 4 disjoint level sets: **30 / 40 / 50 / 60**.
- Uniqueness rules (hard requirements):
  1. **No duplicate characters within a set** (every trait-combination is globally unique).
  2. **No character repeats across levels** (sets are disjoint by construction).
  3. **No duplicate names anywhere** in a game session (name pool ≥ 210 unique names, popped without replacement).
  4. **Player secrets never repeat**: the 4 (or fewer) secret characters are dealt from the same level set without replacement.
- Characters are drawn as **flat vector SVG avatars** (like the reference app: bust, white card, name label) — NOT emoji — so every trait below is **visually verifiable on the board**.

## 5. Characteristics — 17 trait axes (all visible)
| Axis | Values |
|---|---|
| gender | male, female (visual: eyelashes + hair rules; facial hair male-only) |
| age | adult, senior (seniors have visible wrinkles) |
| skin | light, tan, brown, dark, deep |
| eye color | brown, blue, green, hazel, gray, amber (visible iris) |
| hair color | black, dark brown, light brown, blonde, red, gray, white, pink, blue, green, purple |
| hair length | bald, buzz, short, medium, long |
| hair style | straight, wavy, curly, bun, ponytail, braids, mohawk, afro |
| facial hair | none, stubble, mustache, goatee, beard |
| glasses | none, round, square, sunglasses |
| headwear | none, cap, beanie, fedora, bowler, beret, headband, bandana |
| earrings | none, studs, hoops, dangles |
| necklace | none, gold chain, pearls, pendant |
| extra | none, scarf, bow tie |
| freckles | yes / no |
| rosy cheeks | yes / no |
| top color | red, blue, green, yellow, purple, orange, pink, teal |
| top pattern | plain, stripes, dots, check |

Constraints enforced by the generator: no bald/buzz/long-rule violations, females have no facial hair,
bald/buzz ⇒ no hair style.

## 6. Questions — 70+ (auto-generated from real traits)
- Every question is a **yes/no** question generated from an actual trait value, so answers always
  correspond to something visible on the board (≈73 questions: eye colors, hair colors/lengths/styles,
  facial hair, glasses types, all headwear, earrings, necklaces, scarf/bow tie, freckles, cheeks,
  top colors, patterns, skin, gender, senior).
- Asking a question **auto-eliminates** every non-matching character on the asker's own board.
- The asker picks **which player to ask**; the answer is truthfully computed from that player's secret.

## 7. Four HARD levels (no easy mode)
| Level | Board size | Question budget per player | Character similarity |
|---|---|---|---|
| 1 · Hard | 30 | 12 | characters share many traits (trait families of 3–5, siblings differ by 2 traits) |
| 2 · Expert | 40 | 10 | larger families (3–6), siblings differ by 2 traits |
| 3 · Master | 50 | 8 | families of 4–6, siblings differ by **1 trait** |
| 4 · Impossible | 60 | 6 | families of 4–6, siblings differ by **1 trait** → many near-identical "twins" |

- Question budget counts down; **0 questions left ⇒ you must guess**.
- Difficulty comes from: big boards + tight budgets + twin characters that differ in exactly one
  trait (e.g., only eye color).

## 8. Guessing, scoring, winning
- Guess = tap a remaining character card + choose the target player.
- **Correct** (+3 points, +2 bonus if you used ≤ half your question budget) — secrets marked solved.
- **Wrong** (−1 point **and** burns 1 remaining question).
- Non-repeatable: a solved secret can't be guessed again.
- **Win:** first player to correctly guess **all** opponents' secrets ends the game.
  Final screen: rankings, all secrets revealed, "Play again" (same level) / "New setup".

## 9. UI requirements
- Landscape: left sidebar (secret card with **blur-peek**, players/scores, question budget, game log)
  + main board grid (auto-fit tiles) + Ask/Guess tabs.
- Portrait: sidebar stacks above the board.
- Eliminated tiles: grayscale + red ✕ overlay. Remaining counter always visible.
- Answer feedback: big YES / NO flash, elimination count, colored log entries.
- Overlays for handoff and game-over; no browser alerts.

## 10. Tech constraints
- One self-contained `index.html` (HTML+CSS+JS, zero dependencies, offline-capable).
- Deterministic uniqueness engine; game state in memory only.
- Must run flawlessly in Chrome on Android (Xiaomi Pad 6) from a local file.

## 11. Acceptance checklist
- [ ] 4 level buttons visible; each starts a game with the exact board size above.
- [ ] All 4 players' secrets are distinct characters from the same level set.
- [ ] Two random boards never contain a duplicate character; name pool never repeats.
- [ ] ~73 questions available; budget countdown and forced-guess at 0.
- [ ] Auto-elimination matches the true answer exactly.
- [ ] Scoring, wrong-guess penalty, bonus, winner screen with reveal all work.
- [ ] Comfortable on a Xiaomi Pad 6 in landscape (and usable in portrait).
