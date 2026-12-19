package app.notly

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ClassifierTest {
    private val clf = Classifier(
        Classifier.Taxonomy.parse(File("src/main/assets/categories.json").readText()),
        Classifier.Lexicon.parse(File("src/main/assets/lexicon.json").readText()),
    )
    private fun assigned(s: Classifier.Signals, rejected: Set<String> = emptySet()) =
        clf.classify(s, rejected = rejected).picks.filter { it.state == "assigned" }.map { it.categoryId }

    @Test fun mlTutorialLandsInMachineLearning() {
        val s = Classifier.Signals(
            title = "Neural networks from scratch: gradient descent and backpropagation explained",
            texts = listOf("In this deep learning tutorial we build a neural network in PyTorch, train it on a dataset and look at gradient descent step by step."),
        )
        val picks = assigned(s)
        assertEquals("tech.ai.ml", picks.first())
        assertEquals("tech", clf.taxonomy.top(picks.first()))
        assertEquals("Technology › Artificial Intelligence › Machine Learning", clf.taxonomy.path(picks.first()))
    }

    @Test fun filmReviewLandsInMovies() {
        val s = Classifier.Signals(
            title = "Movie review: a slow, beautiful sequel",
            texts = listOf("The director returns with stunning cinematography, though the screenplay drags in the middle and the box office numbers tell their own story."),
        )
        assertEquals(listOf("ent.movies"), assigned(s))
    }

    /** Plan 5: a Reel's caption says nothing; its transcript (stored as extracted text) carries the topic. */
    @Test fun reelTranscriptSortsAThinCaption() {
        val caption = "must watch 🔥 https://www.instagram.com/reel/C1a2B3c4D5e/"
        val transcript = "In this deep learning tutorial we build a neural network in PyTorch, train it on a dataset and look at gradient descent step by step."
        assertTrue(assigned(Classifier.Signals(texts = listOf(caption))).isEmpty())
        assertEquals("tech.ai.ml", assigned(Classifier.Signals(texts = listOf(caption, transcript))).first())
    }

    @Test fun thinReelStaysUnsorted() {
        val s = Classifier.Signals(texts = listOf("wait for it 😂 https://www.instagram.com/reel/C1a2B3c4D5e/"))
        val r = clf.classify(s)
        assertTrue(r.picks.isEmpty())
        assertFalse(r.evidence)
    }

    @Test fun urlWordsAreNotEvidence() {
        // "youtube com watch" from a URL must not count toward the 12-word gate or match lexicon words.
        val r = clf.classify(Classifier.Signals(texts = listOf("https://www.youtube.com/watch?v=abc&list=ai-tools-cooking-recipe-movie")))
        assertTrue(r.picks.isEmpty())
    }

    @Test fun wholeWordsOnly() {
        // "ai" must not match inside "said", nor "tv" inside "tvs".
        val r = clf.classify(Classifier.Signals(title = "She said the tvs were cheap"))
        assertTrue(r.picks.none { clf.taxonomy.top(it.categoryId) == "tech" })
    }

    @Test fun youtubeCategoryMapsToMusic() {
        val r = clf.classify(Classifier.Signals(title = "Live at the arena", ytCategoryId = 10))
        assertEquals("ent.music", r.picks.first().categoryId)
        assertEquals("yt_category", r.picks.first().source)
    }

    @Test fun singleAmbiguousWordIsOnlySuggestedAtMost() {
        val r = clf.classify(Classifier.Signals(title = "python"))
        assertTrue(r.picks.none { it.state == "assigned" })
    }

    @Test fun hintIsStrongEvidence() {
        val r = clf.classify(Classifier.Signals(title = "wait for it 😂", hint = "paneer recipe"))
        assertEquals("food.recipes", r.picks.first().categoryId)
        assertEquals("assigned", r.picks.first().state)
    }

    @Test fun rejectedCategoryIsNeverSuggestedAgain() {
        val s = Classifier.Signals(title = "Movie review: a slow, beautiful sequel", texts = listOf("box office cinematography screenplay"))
        val r = clf.classify(s, rejected = setOf("ent.movies"))
        assertTrue(r.picks.none { it.categoryId == "ent.movies" })
        assertTrue(r.ranked.none { it.first == "ent.movies" })
    }

    @Test fun learnedRuleAssigns() {
        val r = clf.classify(Classifier.Signals(title = "Episode 12", sourceKey = "yt:some channel"), rules = mapOf("yt:some channel" to "money.investing"))
        assertEquals("money.investing", r.picks.first().categoryId)
        assertEquals("rule", r.picks.first().source)
    }

    @Test fun secondCategoryComesFromAnotherTopLevel() {
        val s = Classifier.Signals(
            title = "Machine learning for stock market investing",
            texts = listOf("deep learning neural network pytorch model predicts nifty sensex stocks mutual fund portfolio dividend returns"),
        )
        val tops = assigned(s).map { clf.taxonomy.top(it) }
        assertEquals(tops.distinct(), tops)
        assertTrue(tops.size <= 2)
    }

    @Test fun tagsAreNormalizedAndCapped() {
        val r = clf.classify(Classifier.Signals(texts = listOf("#ML #Recipes #a #one #two #three #four"), hint = "Pasta night"))
        val tags = r.tags.map { it.first }
        assertEquals("pasta-night", tags.first())
        assertTrue("machine-learning" in tags)
        assertTrue("recipe" in tags)
        assertTrue(tags.size <= 5)
    }

    @Test fun aiVoteAloneOnThinTextIsOnlySuggested() {
        // Acceptance #7: a confident AI guess is a vote, not evidence.
        val r = clf.classify(Classifier.Signals(title = "wait for it 😂", aiVotes = listOf("ent.comedy" to 0.95)))
        assertTrue(r.picks.isNotEmpty())
        assertTrue(r.picks.none { it.state == "assigned" })
        assertEquals("ai", r.picks.first().source)
    }

    @Test fun aiVoteWithEvidenceCanAssign() {
        val s = Classifier.Signals(
            title = "Two ingredient flatbread",
            texts = listOf("Mix flour and yogurt into a soft dough, rest ten minutes, roll thin and cook on a hot pan until puffed and golden on both sides."),
            aiVotes = listOf("food.recipes" to 0.9),
        )
        assertEquals("food.recipes", assigned(s).first())
    }

    @Test fun shortCaptionFilesWhenAiAndWordListAgree() {
        val caption = "20 Angel Investors for Your Startup"
        assertEquals("money.startups", assigned(Classifier.Signals(texts = listOf(caption), aiVotes = listOf("money.startups" to 0.8))).first())
        assertTrue(assigned(Classifier.Signals(texts = listOf(caption))).isEmpty()) // word list alone: only suggested
        assertTrue(assigned(Classifier.Signals(texts = listOf(caption), aiVotes = listOf("food.recipes" to 0.9))).isEmpty()) // they disagree
    }

    @Test fun aiVoteWithUnknownIdIsIgnored() {
        val r = clf.classify(Classifier.Signals(title = "wait for it", aiVotes = listOf("made.up" to 1.0)))
        assertTrue(r.picks.isEmpty())
    }
}
