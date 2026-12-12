# Design decisions

## Settled

| Decision | Choice | Why |
|---|---|---|
| Purpose | Confirm documented enforcement vehicles for rapid-response networks | Watching operations, not tracking individuals |
| Watchlist owner | The network; Silbato only reads an export | The app holds no more than it needs |
| Platform | Android first, native; iOS and dashcams later | Fastest path to a working live reader; core is portable Java |
| Test device | Pixel on GrapheneOS | Forces no Play Services, fully offline |
| Spreadsheet format | Any; columns auto-detected and confirmed by the user | Networks nationwide keep lists differently |
| Non-matching plates | Never stored. **Fixed.** | A toggle would turn the app into a general plate logger, the thing ALPR law regulates and the thing that endangers bystanders if a phone is seized |
| Location precision | Toggle: none / ~1 km / exact | Networks differ |
| Alert destination | Toggle: driver / verifier / both | Networks differ |
| Driver alert | Sound + vibration + banner | No reading required while driving |
| Name | Silbato | Community warning, not surveillance |
| License | AGPL-3.0-only | Every version stays open, including hosted ones |
| Multiple lists | Named lists, each on or off, all active lists checked together | Networks often keep separate lists by region or source |
| Versions | Same name = new version; keep current plus 3 older; rollback; added/removed counts shown | Lists get corrected and refreshed |
| Export | CSV of confirmed matches only; offer to clear after export | A longer match history on a phone is more to lose if seized |
| Authorship | Pseudonymous; private repo first | Maintainer safety |

## Made while building (review these)

1. **No internet permission.** The app cannot send anything on its own. Verifier reports go out by handing text to Signal.
2. **Verifier hand-off needs one tap.** Android does not allow sending a Signal message silently. Matches queue on the phone and the driver or a passenger sends them when safe. A near-live option would need either a passenger, or a self-hosted relay (which means adding internet permission).
3. **False-alarm rule.** Alert on one exact read at 95%+ OCR confidence, or 3 matching reads within 3 seconds (4 for "one character off"). 10-minute cooldown per vehicle.
4. **Look-alike characters folded together:** 0/O/Q/D, 1/I/L, 8/B, 5/S, 2/Z, 6/G. "One character off" only applies to plates of 5+ characters.
5. **Duplicates in the sheet:** the first row wins.
6. **Retention default:** pending matches deleted after 24 hours.
7. **Spanish and English header words** recognized; others fall back to recognizing plate-shaped values.

## Open

- Distribution: F-Droid, direct APK from GitHub releases, or both
- Whether a stale "date confirmed" column should lower match priority or be ignored
- Vehicle make/model/color recognition from rear photos (version two; should only flag for review)
- Abuse resistance for an open, anyone-can-load-a-list app beyond the defaults above
