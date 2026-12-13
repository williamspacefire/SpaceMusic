package com.spacemusic.data.smartplaylist

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmartRulesTest {

    private fun parse(text: String): SmartRules? = SmartRules.parse(Json.parseToJsonElement(text))

    @Test
    fun noRulesAtAllReadAsNone() {
        assertNull(SmartRules.parse(null))
        assertNull(parse("null"))
        // Rules with no group in them are no rules to the server either.
        assertNull(parse("""{"sort":"title"}"""))
    }

    @Test
    fun theStoredFormsOtherClientsWriteRoundTrip() {
        // Four spellings seen on a real server, each back to itself.
        listOf(
            """{"all":[{"contains":{"artist":"2Pac"}},{"is":{"loved":true}}],"sort":"-playcount"}""",
            """{"all":[{"contains":{"artist":"Five Finger Death Punch"}},{"is":{"loved":true}}],"sort":"playcount","order":"desc"}""",
            """{"all":[{"is":{"genre":"Rock"}},{"gt":{"year":1959}},{"lt":{"year":2000}},{"is":{"loved":true}}],"sort":"playcount","order":"desc"}""",
            """{"all":[{"is":{"loved":true}},{"is":{"artist":"Tool"}}],"sort":"playcount","order":"desc"}""",
        ).forEach { text ->
            val rules = parse(text)!!
            assertEquals(Json.parseToJsonElement(text), rules.toJson(), text)
        }
    }

    @Test
    fun aNestedGroupSurvivesTheRoundTrip() {
        val text = """{"all":[{"any":[{"contains":{"artist":"A"}},{"is":{"loved":true}}]},{"lt":{"year":2000}}]}"""
        assertEquals(Json.parseToJsonElement(text), parse(text)!!.toJson())
    }

    @Test
    fun anUnknownTopLevelKeyIsKept() {
        val rules = parse("""{"all":[{"is":{"loved":true}}],"limit":25,"somethingNew":{"a":1}}""")!!
        val encoded = rules.toJson()
        assertEquals(Json.parseToJsonElement("""{"a":1}"""), encoded["somethingNew"])
        assertEquals(25, (encoded["limit"] as JsonPrimitive).jsonPrimitive.content.toInt())
    }

    @Test
    fun aRenameKeepsTheSortAsItWasSpelled() {
        val rules = parse("""{"all":[{"is":{"loved":true}}],"sort":"playcount","order":"desc"}""")!!
        assertEquals("playcount", rules.toJson()["sort"]!!.jsonPrimitive.content)
        assertEquals("desc", rules.toJson()["order"]!!.jsonPrimitive.content)
        // …and editing the order is what rewrites it.
        val edited = rules.ordered(listOf(SortKey("playcount", descending = true)))
        assertEquals("-playcount", edited.toJson()["sort"]!!.jsonPrimitive.content)
        assertNull(edited.toJson()["order"])
    }

    @Test
    fun theGlobalOrderBendsEverySortKey() {
        val rules = parse("""{"all":[{"is":{"loved":true}}],"sort":"-year,rating,title","order":"desc"}""")!!
        assertEquals(
            listOf(SortKey("year", false), SortKey("rating", true), SortKey("title", true)),
            rules.sort,
        )
    }

    @Test
    fun noSortIsTheServersDefault() {
        val rules = parse("""{"all":[{"is":{"loved":true}}]}""")!!
        assertTrue(rules.sort.isEmpty())
        assertEquals(listOf(SmartRules.DEFAULT_SORT), rules.effectiveSort)
    }

    @Test
    fun bothGroupsAtOnceIsRefusedAsTheServerRefusesIt() {
        assertFailsWith<RuleFormatException> {
            parse("""{"all":[{"is":{"loved":true}}],"any":[{"is":{"loved":false}}]}""")
        }
    }

    @Test
    fun anEmptyGroupIsMissingRules() {
        assertFailsWith<RuleFormatException> { parse("""{"all":[]}""") }
        assertFailsWith<RuleFormatException> { parse("""{"any":[]}""") }
    }

    @Test
    fun anUnknownOperatorKeyIsNotARule() {
        assertFailsWith<RuleFormatException> { parse("""{"all":[{"matches":{"loved":true}}]}""") }
    }

    @Test
    fun operatorKeysAndFieldsAreCaseInsensitiveOnTheWayIn() {
        val rules = parse("""{"ALL":[{"IS":{"Loved":true}},{"InTheLast":{"LastPlayed":30}}]}""")!!
        assertEquals(RuleMatch.ALL, rules.root.match)
        assertEquals(
            Json.parseToJsonElement("""{"all":[{"is":{"Loved":true}},{"inTheLast":{"LastPlayed":30}}]}"""),
            rules.toJson(),
        )
    }

    @Test
    fun twoFieldsUnderOneOperatorAreTwoConditions() {
        val rules = parse("""{"all":[{"gt":{"year":1999,"playcount":5}}]}""")!!
        val group = rules.root.items.single() as RuleExpression.Group
        assertEquals(RuleMatch.ALL, group.match)
        assertEquals(
            listOf("year" to "1999", "playcount" to "5"),
            group.items.map { it as RuleExpression.Condition }.map { it.field to it.value.toString() },
        )
    }

    @Test
    fun aPlaylistReferenceIsItsOwnKindOfCondition() {
        val rules = parse("""{"all":[{"inPlaylist":{"id":"dVX0hgcj4JJFjTs66xpEqI"}},{"notInPlaylist":{"path":"../other.nsp"}}]}""")!!
        val (inside, outside) = rules.root.items.map { it as RuleExpression.Condition }
        assertEquals(RuleOperator.IN_PLAYLIST, inside.operator)
        assertEquals("id", inside.field)
        assertEquals("dVX0hgcj4JJFjTs66xpEqI", inside.text)
        assertEquals("../other.nsp", outside.text)
    }

    @Test
    fun aConditionReadsItsValueTheWayTheServerDoes() {
        fun number(json: String) = (parse("""{"all":[$json]}""")!!.root.items.single() as RuleExpression.Condition).number
        fun flag(json: String) = (parse("""{"all":[$json]}""")!!.root.items.single() as RuleExpression.Condition).flag
        assertEquals(1959.0, number("""{"gt":{"year":1959}}"""))
        assertEquals(1959.0, number("""{"gt":{"year":"1959"}}"""))
        assertEquals(true, flag("""{"is":{"loved":true}}"""))
        assertEquals(true, flag("""{"is":{"loved":1}}"""))
        assertEquals(false, flag("""{"isMissing":{"genre":false}}"""))
    }

    @Test
    fun theLimitIsTheServersArithmetic() {
        fun kept(limit: Int, percent: Int, matches: Int) =
            SmartRules(SmartRules.empty().root, limit = limit, limitPercent = percent).countKept(matches)
        assertEquals(0, kept(0, 0, 300))
        assertEquals(25, kept(25, 50, 300))
        // A fixed limit wins over a share.
        assertEquals(25, kept(25, 50, 300))
        assertEquals(30, kept(0, 10, 309))
        // A share always keeps one of anything it has.
        assertEquals(1, kept(0, 10, 4))
        assertEquals(0, kept(0, 10, 0))
    }

    @Test
    fun sizeAndRefreshAreWrittenOnlyWhenSet() {
        val empty = SmartRules.empty().toJson()
        assertTrue(empty.containsKey("all"))
        listOf("sort", "order", "limit", "limitPercent", "offset", "refreshDelay").forEach {
            assertTrue(!empty.containsKey(it), "$it should be left out when unset")
        }

        val full = SmartRules(
            SmartRules.empty().root,
            limitPercent = 10,
            offset = 5,
            refreshDelay = "1d",
        ).toJson()
        assertEquals(Json.parseToJsonElement("""{"all":[],"limitPercent":10,"offset":5,"refreshDelay":"1d"}"""), full)
    }

    @Test
    fun aShareIsClampedAsTheServerClampsIt() {
        assertEquals(100, parse("""{"all":[{"is":{"loved":true}}],"limitPercent":140}""")!!.limitPercent)
    }

    @Test
    fun everyOperatorWritesUnderItsOwnName() {
        RuleOperator.entries.forEach { operator ->
            val condition = RuleExpression.Condition(operator, "title", JsonPrimitive("x"))
            val encoded = buildJsonObject {
                put("all", JsonArray(listOf(buildJsonObject { put(operator.wire, buildJsonObject { put("title", "x") }) })))
            }
            assertEquals(encoded, SmartRules(RuleExpression.Group(RuleMatch.ALL, listOf(condition))).toJson())
        }
    }

    @Test
    fun theFieldCatalogCoversTheServersGrammar() {
        // The keys a device can evaluate are the ones the evaluator answers for.
        val onDevice = RuleFields.all.filter { it.onDevice }.map { it.id }.toSet()
        assertTrue(
            onDevice.containsAll(listOf("title", "artist", "genre", "year", "loved", "playcount", "lastplayed", "dateadded")),
            "$onDevice",
        )
        assertTrue("random" in RuleFields.all.map { it.id })
        assertNull(RuleFields.of("nosuchfield"))
        assertEquals("loved", RuleFields.of("LOVED")!!.id)
    }

    @Test
    fun aFieldOffersTheOperatorsItsKindMakesSenseOf() {
        val loved = RuleFields.of("loved")!!
        assertEquals(listOf(RuleOperator.IS, RuleOperator.IS_NOT), loved.operators)

        val year = RuleFields.of("year")!!
        assertTrue(RuleOperator.GREATER_THAN in year.operators)
        assertTrue(RuleOperator.IN_THE_LAST !in year.operators)
        assertTrue(RuleOperator.IS_MISSING !in year.operators, "a year isn't nullable")

        val genre = RuleFields.of("genre")!!
        assertTrue(RuleOperator.CONTAINS in genre.operators)
        assertTrue(RuleOperator.IS_MISSING in genre.operators, "a tag may be absent")

        val lovedOnDevice = RuleFields.of("rating")!!.onDeviceOperators
        assertTrue(lovedOnDevice.isEmpty(), "a field the device can't read offers nothing there")

        val lastPlayed = RuleFields.of("lastplayed")!!
        assertEquals(
            listOf(RuleOperator.AFTER, RuleOperator.BEFORE, RuleOperator.IN_THE_LAST, RuleOperator.NOT_IN_THE_LAST),
            lastPlayed.operators,
        )
    }
}
