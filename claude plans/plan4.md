# Plan 4: file short captions when the AI and the word list agree

## Problem

"20 Angel Investors for Your Startup" (a Reel sent by DM) scored above ASSIGN
(lexicon "startup" + AI vote for money.startups) but was only *suggested*: the
evidence gate wants 12+ meaningful words or a strong signal (hint, hashtag, learned
rule, YouTube category, domain). DM Reels have no creator, so a ✓ never becomes a
learned rule for them: every short-caption Reel would ask.

## Change (`Classifier.kt`, `lexicon.json`)

1. Evidence also counts when one category gets both an AI vote and a lexicon hit
   (two independent signals agreeing). AI alone, or the lexicon alone, still only
   suggests: "wait for it 😂" and acceptance #7 are unchanged.
2. Lexicon `money.startups`: add "angel investor", "angel investors" (0.85).
   Skipped plain "investors": it would pull SIP / stock-market Reels into Startups.

## Verify

- [x] New tests: the Angel Investors caption + AI vote for Startups → assigned
      money.startups; same caption without AI → not assigned; AI voting a different
      category than the lexicon → not assigned
- [x] Whole unit suite green: 21/21 (ClassifierTest 16, CanonicalTest 5)
- [x] Installed on the phone (03:57)
- [ ] Next short-caption Reel files itself (owner to test)
