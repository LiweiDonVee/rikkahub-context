package me.rerere.rikkahub.data.tavern

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.TavernProfile
import me.rerere.rikkahub.data.tavern.TavernWorldInfo.Position
import me.rerere.rikkahub.data.tavern.TavernWorldInfo.Reason
import me.rerere.rikkahub.data.tavern.TavernWorldInfo.ScanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TavernWorldInfoTest {
    @Test
    fun selectsRegexAndSelectiveModesFromTheChosenHistory() = runBlocking {
        val profile = profile(
            """
            "regex":{"key":["/CODE-[0-9]+\\/A/i"],"caseSensitive":true,"content":"regex"},
            "unicode":{"key":["/\\u{1F680}/u"],"content":"ECMAScript Unicode escape"},
            "word":{"key":["den"],"content":"whole word guarded"},
            "substring":{"key":["den"],"matchWholeWords":false,"content":"substring"},
            "case":{"key":["crown"],"caseSensitive":true,"content":"case guarded"},
            "defaultCase":{"key":["crown"],"content":"default case"},
            "macro":{"key":["{{char}}"],"content":"{{char}} is the trigger"},
            "any":{"key":["garden"],"keysecondary":["blue","green"],"selective":true,"selectiveLogic":0,"content":"any"},
            "notAll":{"key":["garden"],"keysecondary":["blue","green"],"selective":true,"selectiveLogic":1,"content":"not all"},
            "notAny":{"key":["garden"],"keysecondary":["yellow","green"],"selective":true,"selectiveLogic":2,"content":"not any"},
            "all":{"key":["garden"],"keysecondary":["blue","red"],"selective":true,"selectiveLogic":3,"content":"all"},
            "blockedAll":{"key":["garden"],"keysecondary":["blue","green"],"selective":true,"selectiveLogic":3,"content":"blocked"},
            "blockedNone":{"key":["garden"],"keysecondary":["blue","green"],"selective":true,"selectiveLogic":2,"content":"blocked"},
            "old":{"key":["archive"],"content":"out of range"},
            "deeper":{"key":["archive"],"scanDepth":3,"content":"deep"},
            "persona":{"key":["astronomer"],"matchPersonaDescription":true,"content":"persona"},
            "noPersona":{"key":["astronomer"],"content":"not scanned"},
            "filtered":{"constant":true,"characterFilter":{"names":["other.png"]},"content":"not this card"},
            "wrongTrigger":{"constant":true,"triggers":["continue"],"content":"not on send"}
            """,
        )
        val result = TavernWorldInfo.activate(
            profile,
            history = listOf("archive", "garden, blue and red", "CROWN, code-014/A, and Mira 🚀"),
            context = ScanContext(personaDescription = "An astronomer", characterNames = setOf("mira.png")),
            resolve = { it.replace("{{char}}", "Mira") },
        )

        assertEquals(
            setOf("regex", "unicode", "substring", "defaultCase", "macro", "any", "notAll", "notAny", "all", "deeper", "persona"),
            result.events.map { it.entryId }.toSet(),
        )
        assertTrue(result.placements.any { it.text == "Mira is the trigger" })
        assertEquals("{{char}}", result.events.single { it.entryId == "macro" }.matchedKey)
    }

    @Test
    fun wholeWordsMatchLiteralKeysAtAsciiBoundariesIncludingOverlaps() = runBlocking {
        val result = TavernWorldInfo.activate(
            profile(
                """
                "underscore":{"key":["cat"],"content":"blocked"},
                "digit":{"key":["dog"],"content":"blocked"},
                "bothBlocked":{"key":["-a-"],"content":"blocked"},
                "overlap":{"key":["b-b"],"content":"overlap"},
                "literal":{"key":["a.b"],"content":"blocked"},
                "brackets":{"key":["[x]"],"content":"literal brackets"},
                "phrase":{"key":["two words"],"content":"substring"},
                "unicode":{"key":["seed"],"content":"unicode boundaries"}
                """,
            ),
            listOf("_cat cat_ dog2 1dog x-a-a- xb-b-b aXb [x] xtwo wordsy 水SEED🌱"),
        )
        assertEquals(setOf("overlap", "brackets", "phrase", "unicode"), result.events.map { it.entryId }.toSet())
    }

    @Test
    fun convertsCardAndStandalonePositionsAndKeepsPlacementOrder() = runBlocking {
        val card = doc(
            """
            {"spec":"chara_card_v2","data":{"name":"Mira","character_book":{"name":"Card Book","entries":[
                {"id":14,"keys":[],"enabled":true,"constant":true,"content":"before high","position":"before_char","insertion_order":80,"extensions":{"position":null}},
                {"id":15,"keys":[],"enabled":true,"constant":true,"content":"user depth","position":"before_char","insertion_order":40,"extensions":{"position":4,"depth":2,"role":1}},
                {"id":16,"keys":[],"enabled":false,"constant":true,"content":"disabled"}
            ]}}}
            """,
        )
        val standalone = doc(
            """
            {"spec":"lorebook_v3","data":{"name":"V3 Book","entries":[
                {"id":14,"keys":[],"enabled":true,"constant":true,"content":"before low","position":"before_char","insertion_order":10},
                {"id":20,"keys":[],"enabled":true,"constant":true,"content":"after","position":"after_char","insertion_order":99}
            ]}}
            """,
        )
        val native = profile(
            """
            "0":{"content":"note top","position":2,"constant":true},
            "1":{"content":"note bottom","position":3,"constant":true},
            "2":{"content":"example top","position":5,"constant":true},
            "3":{"content":"example bottom","position":6,"constant":true},
            "4":{"content":"outlet low","position":7,"outletName":"summary","order":10,"constant":true},
            "5":{"content":"outlet high","position":7,"outletName":"summary","order":50,"constant":true},
            "6":{"content":"@@activate\nforced","position":1},
            "7":{"content":"@@dont_activate\nexcluded","position":1,"constant":true}
            """,
            settings = """{"world_info_settings":{"world_info_include_names":false}}""",
        )
        val imported = native.copy(card = card, worldBooks = listOf(standalone) + native.worldBooks)
        val result = TavernWorldInfo.activate(imported, emptyList())

        assertFalse(TavernWorldInfo.includeNames(imported))
        assertEquals("before low\nbefore high", result.textAt(Position.BEFORE_CHARACTER))
        assertEquals(setOf("after", "forced"), result.textAt(Position.AFTER_CHARACTER).lines().toSet())
        assertEquals("note top", result.textAt(Position.AUTHOR_NOTE_TOP))
        assertEquals("note bottom", result.textAt(Position.AUTHOR_NOTE_BOTTOM))
        assertEquals("example top", result.textAt(Position.EXAMPLES_TOP))
        assertEquals("example bottom", result.textAt(Position.EXAMPLES_BOTTOM))
        assertEquals("outlet high\noutlet low", result.outlets["summary"])
        val depth = result.placements.single { it.position == Position.AT_DEPTH }
        assertEquals(2, depth.depth)
        assertEquals(MessageRole.USER, depth.role)
        assertEquals("user depth", depth.text)
        assertEquals(setOf("Card Book", "V3 Book"), result.events.filter { it.entryId == "14" }.map { it.bookName }.toSet())
        assertEquals(Reason.DECORATOR, result.events.single { it.entryId == "6" }.reason)
        assertTrue(result.events.none { it.entryId in setOf("7", "16") })
    }

    @Test
    fun boundsRecursionAndOpensExplicitDelayedLevels() = runBlocking {
        val fields = """
            "seed":{"key":["seed"],"content":"bridge plus gate","order":100},
            "bridge":{"key":["bridge"],"content":"endpoint","order":90},
            "endpoint":{"key":["endpoint"],"delayUntilRecursion":true,"content":"resolved","order":90},
            "later":{"key":["gate"],"delayUntilRecursion":2,"content":"later","order":90},
            "excluded":{"key":["bridge"],"excludeRecursion":true,"content":"excluded"},
            "shield":{"key":["seed"],"preventRecursion":true,"content":"secret","order":80},
            "secret":{"key":["secret"],"content":"must not load"},
            "chance":{"key":["bridge"],"useProbability":true,"probability":20.5,"content":"chance"}
        """
        var rolls = 0
        val result = TavernWorldInfo.activate(profile(fields), listOf("seed"), random = {
            rolls++
            0.5
        })
        val byId = result.events.associate { it.entryId to it.pass }

        assertEquals(mapOf("seed" to 1, "shield" to 1, "bridge" to 2, "endpoint" to 3, "later" to 5), byId)
        assertEquals(1, rolls)
        val bounded = TavernWorldInfo.activate(
            profile(fields, """{"world_info_max_recursion_steps":2}"""),
            listOf("seed"),
            random = { 0.5 },
        )
        assertEquals(setOf("seed", "shield", "bridge"), bounded.events.map { it.entryId }.toSet())
    }

    @Test
    fun extendsMinimumActivationDepthAndHonorsEntryOverride() = runBlocking {
        val result = TavernWorldInfo.activate(
            profile(
                """
                "global":{"key":["oldestone"],"content":"found deeper"},
                "fixed":{"key":["oldestone"],"scanDepth":1,"content":"entry depth is fixed"}
                """,
                """{"world_info_depth":1,"world_info_min_activations":1,"world_info_min_activations_depth_max":3}""",
            ),
            listOf("oldestone", "second", "latest"),
        )
        assertEquals("global", result.events.single().entryId)
        assertEquals(3, result.events.single().pass)
    }

    @Test
    fun usesCharacterFirstBudgetAndKeepsIgnoreBudgetEntries() = runBlocking {
        val card = doc(
            """
            {"name":"Mira","character_book":{"entries":[
                {"id":1,"keys":[],"constant":true,"enabled":true,"content":"abc","insertion_order":1}
            ]}}
            """,
        )
        val imported = profile(
            """
            "0":{"constant":true,"order":100,"content":"D"},
            "2":{"constant":true,"order":90,"content":"length does not matter","ignoreBudget":true},
            "3":{"constant":true,"order":2,"content":"later ordinary"}
            """,
            """{"world_info_budget":100,"world_info_budget_cap":5}""",
        ).copy(card = card)
        val result = TavernWorldInfo.activate(imported, emptyList(), maxContextTokens = 1024, countTokens = String::length)

        assertTrue(result.budgetExceeded)
        assertEquals(listOf("1", "2"), result.events.map { it.entryId })
    }

    @Test
    fun choosesGroupsByScoreOverrideAndWeights() = runBlocking {
        val result = TavernWorldInfo.activate(
            profile(
                """
                "scored":{"key":["spark","wind"],"group":"scored group","content":"score winner raises flame"},
                "lowScore":{"key":["spark"],"group":"scored group","groupOverride":true,"content":"low score"},
                "later":{"key":["flame"],"group":"scored group","groupOverride":true,"content":"group used already"},
                "override":{"key":["spark"],"group":"override group","groupOverride":true,"order":10,"content":"override winner"},
                "highOrder":{"key":["spark"],"group":"override group","order":500,"content":"high order without override"},
                "light":{"key":["spark"],"group":"weighted group","groupWeight":1,"order":10,"content":"light member"},
                "heavy":{"key":["spark"],"group":"weighted group","groupWeight":99,"order":5,"content":"heavy member"}
                """,
                """{"world_info_use_group_scoring":true}""",
            ),
            listOf("spark and wind"),
            random = { 0.5 },
        )
        assertEquals(setOf("scored", "override", "heavy"), result.events.map { it.entryId }.toSet())
    }

    @Test
    fun stickyAndCooldownAdvanceWithCallerOwnedBranchState() = runBlocking {
        val imported = profile(
            """
            "effect":{"key":["signal"],"sticky":2,"cooldown":2,"content":"sticky memory"},
            "delay":{"key":["signal"],"delay":3,"content":"delayed memory"}
            """,
        )
        suspend fun turn(text: String, count: Int, state: TavernWorldInfo.State = TavernWorldInfo.State()) =
            TavernWorldInfo.activate(imported, listOf(text), state = state, messageCount = count)

        val first = turn("signal", 1)
        val retained = turn("quiet", 2, first.state)
        val otherPath = turn("quiet", 2)
        val expired = turn("signal", 3, retained.state)
        val blocked = turn("signal", 4, expired.state)
        val restarted = turn("signal", 5, blocked.state)

        assertEquals("effect", first.events.single().entryId)
        assertEquals(Reason.STICKY, retained.events.single().reason)
        assertTrue(otherPath.events.isEmpty())
        assertEquals("delay", expired.events.single().entryId)
        assertEquals("delay", blocked.events.single().entryId)
        assertEquals(setOf("effect", "delay"), restarted.events.map { it.entryId }.toSet())
    }

    private fun profile(entries: String, settings: String = "{}") = TavernProfile(
        card = doc("""{"name":"Mira"}"""),
        preset = doc(settings),
        worldBooks = listOf(doc("""{"name":"Native","entries":{${entries.trimIndent()}}}""")),
    )

    private fun doc(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
