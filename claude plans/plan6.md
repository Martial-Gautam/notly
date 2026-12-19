# Plan 6: LinkedIn posts, image posts and document carousels

## Today

LinkedIn links go through the generic web extractor (title/description tags), and
`categories.json` gives `linkedin.com` a domain rule to Career & Jobs: every LinkedIn
post is filed under Career, whatever it's about. Fix that first: drop the domain
rule, keep "linkedin" as a weak word in the Career lexicon.

## Step 0: spike (owner's links)

With 3 public LinkedIn links (text post, image post, document/PDF carousel), check
what a logged-out page load gives, the way any link preview does: full post text or
a truncated description, author, image URLs, document page images. A sign-in wall
("authwall") means caption-only from the share text.

## Step 1 (shape depends on step 0)

- Post text and author → stored as the item's text; sorted like any article.
- Images and document pages (cap 20) → ML Kit OCR on the phone.
- Comments: only if the logged-out page includes them.
- Fallback when blocked: Android's share text from LinkedIn usually carries the post's
  first lines; keep that.

## Verify

- [ ] Step 0 findings written here
- [ ] Unit test: a LinkedIn post about AI is not filed under Career
- [ ] On the phone: share each kind of post → text (and slide text) in the item
