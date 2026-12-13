package com.spacemusic.data.smartplaylist

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * A smart playlist's rules — the JSON object Navidrome stores under a
 * playlist's `rules`, modelled whole rather than as an opaque string.
 *
 * The server has two ways to learn what a smart playlist holds: this object,
 * and nothing. So a playlist made in another client (Feishin, Symfonium, a
 * hand-written `.nsp`) arrives here as whatever that client chose to write,
 * and has to survive a round trip through this app unchanged — the surest
 * way to break a listener's playlist is to re-save it from a model that only
 * understood most of it. Hence: every expression the server's grammar has is
 * representable, values are kept verbatim as [JsonElement], and whatever
 * top-level keys this version doesn't know are carried in [SmartRules.extra]
 * and written back.
 *
 * The grammar, in the server's own terms:
 *
 * - the root is one group — `all` (every rule must hold) or `any` (at least
 *   one) — of expressions;
 * - a nested group is `{"all": [...]}` / `{"any": [...]}`;
 * - a condition is `{"<operator>": {"<field>": <value>}}`;
 * - beside the group: `sort` (one field or several, `-` for descending),
 *   `order` (a global direction), `limit`, `limitPercent`, `offset` and
 *   `refreshDelay`.
 *
 * Field names and operator keys are case-insensitive on the way in — the
 * server lowercases both — and written out lowercase and in the server's own
 * spelling on the way out.
 */
sealed interface RuleExpression {

    /** Rules joined by [match]. An empty `all` holds for every track; an empty `any` for none. */
    data class Group(val match: RuleMatch, val items: List<RuleExpression>) : RuleExpression

    /**
     * One field compared one way. [value] is the JSON as stored: a string,
     * number or boolean for most operators; a two-item array for a range; and
     * for `inPlaylist` the argument itself, with [field] being `id` or `path`.
     */
    data class Condition(val operator: RuleOperator, val field: String, val value: JsonElement) : RuleExpression {

        /** The value as text, for the operators that take text. */
        val text: String? get() = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** The value as a number — a quoted `"12"` reads as 12, as it does to the server. */
        val number: Double? get() = (value as? JsonPrimitive)?.doubleOrNull

        /** The value as a flag — a boolean, or 1 / 0, as the server coerces them. */
        val flag: Boolean? get() = (value as? JsonPrimitive)?.let { primitive ->
            primitive.booleanOrNull ?: when (primitive.doubleOrNull) {
                1.0 -> true
                0.0 -> false
                else -> null
            }
        }

        /** A range's two bounds, `[low, high]`, as numbers or dates. */
        val range: List<JsonElement> get() = (value as? JsonArray)?.toList().orEmpty()
    }
}

/** How a group's rules are joined. [wire] is the JSON key. */
enum class RuleMatch(val wire: String) {
    ALL("all"),
    ANY("any");

    companion object {
        fun of(wire: String): RuleMatch? = entries.firstOrNull { it.wire.equals(wire, ignoreCase = true) }
    }
}

/** Every comparison the server's grammar has. [wire] is the JSON key it is written as. */
enum class RuleOperator(val wire: String) {
    IS("is"),
    IS_NOT("isNot"),
    GREATER_THAN("gt"),
    LESS_THAN("lt"),
    BEFORE("before"),
    AFTER("after"),
    CONTAINS("contains"),
    DOES_NOT_CONTAIN("notContains"),
    STARTS_WITH("startsWith"),
    ENDS_WITH("endsWith"),
    BETWEEN("inTheRange"),
    IN_THE_LAST("inTheLast"),
    NOT_IN_THE_LAST("notInTheLast"),
    IN_PLAYLIST("inPlaylist"),
    NOT_IN_PLAYLIST("notInPlaylist"),
    IS_MISSING("isMissing"),
    IS_PRESENT("isPresent");

    companion object {
        /** The operator a JSON key names, or null for a key that is neither this nor a group. */
        fun of(wire: String): RuleOperator? = entries.firstOrNull { it.wire.equals(wire, ignoreCase = true) }
    }
}

/** One key of a multi-field sort. [descending] is the `-` prefix. */
data class SortKey(val field: String, val descending: Boolean)

/** A rules object that could not be read — see [SmartRules.parse]. */
class RuleFormatException(message: String) : Exception(message)

/**
 * The whole rules object: a root group, how the matches are ordered, and how
 * many of them the playlist keeps.
 */
data class SmartRules(
    val root: RuleExpression.Group,
    /**
     * The sort, decoded. Empty means the server's default, which is title
     * ascending — see [SmartRules.parse].
     */
    val sort: List<SortKey> = emptyList(),
    /**
     * The sort and order exactly as they were stored, kept until the listener
     * edits the order. A playlist whose rules say `"sort": "playcount",
     * "order": "desc"` keeps saying so through a rename, rather than coming
     * back as the equivalent `"-playcount"` — the same order to the server,
     * but a visible change to whoever compares the two in another client.
     * Null means "write [sort] out" — see [ordered].
     */
    val sortStored: String? = null,
    val orderStored: String? = null,
    /** How many matches to keep; 0 is no limit. Wins over [limitPercent]. */
    val limit: Int = 0,
    /** A share of the matches to keep, 1–100; 0 is unused. */
    val limitPercent: Int = 0,
    /** Matches skipped before the limit is applied. */
    val offset: Int = 0,
    /**
     * How long the server keeps one evaluation before re-running the rules —
     * a duration such as `"1d"`. Null or blank leaves the server's own
     * default in force. Meaningless to a playlist the device evaluates
     * itself, which is instant.
     */
    val refreshDelay: String? = null,
    /** Keys this version doesn't read, kept so a save doesn't drop them. */
    val extra: Map<String, JsonElement> = emptyMap(),
) {

    /** The same rules ordered by [keys] — see [sortStored]. */
    fun ordered(keys: List<SortKey>): SmartRules = copy(sort = keys, sortStored = null, orderStored = null)

    /** The sort as the page shows it: the stored one, or the server's default. */
    val effectiveSort: List<SortKey> get() = sort.ifEmpty { listOf(DEFAULT_SORT) }

    /** The rules as the server stores them, ready for its `rules` field. */
    fun toJson(): JsonObject = SmartRulesJson.encode(this)

    /** How many of [matches] the rules keep, the server's own arithmetic. */
    fun countKept(matches: Int): Int {
        if (limit > 0) return limit
        if (limitPercent !in 1..100 || matches <= 0) return 0
        return (matches * limitPercent / 100).coerceAtLeast(1)
    }

    companion object {
        /** What the server orders by when a playlist's rules say nothing: title, ascending. */
        val DEFAULT_SORT = SortKey("title", descending = false)

        /**
         * Reads a stored rules object, or null when [json] is no rules at all
         * — absent, null, or carrying no group. Throws [RuleFormatException]
         * for something that claims to be rules and can't be read, which on
         * this server cannot happen: it refuses to store those.
         */
        fun parse(json: JsonElement?): SmartRules? = SmartRulesJson.decode(json)

        /** Rules with no conditions and the server's default order — the editor's blank page. */
        fun empty(): SmartRules = SmartRules(root = RuleExpression.Group(RuleMatch.ALL, emptyList()))
    }
}

/** [SmartRules] to and from the server's JSON. */
object SmartRulesJson {

    fun encode(rules: SmartRules): JsonObject = buildJsonObject {
        put(rules.root.match.wire, JsonArray(rules.root.items.map { encodeExpression(it) }))
        val sort = rules.sortStored
            ?: rules.sort.joinToString(",") { if (it.descending) "-${it.field}" else it.field }
        if (sort.isNotBlank()) put("sort", sort)
        rules.orderStored?.takeIf { it.isNotBlank() }?.let { put("order", it) }
        if (rules.limit > 0) put("limit", rules.limit)
        if (rules.limitPercent > 0) put("limitPercent", rules.limitPercent)
        if (rules.offset > 0) put("offset", rules.offset)
        rules.refreshDelay?.takeIf { it.isNotBlank() }?.let { put("refreshDelay", it) }
        rules.extra.forEach { (key, value) -> put(key, value) }
    }

    fun decode(json: JsonElement?): SmartRules? {
        if (json == null || json is JsonNull) return null
        val root = json as? JsonObject ?: throw RuleFormatException("rules are not an object")
        // Every key is matched without regard to case, as the server reads them.
        val all = root.member("all")
        val any = root.member("any")
        // The server refuses both keys at once, even with one of them empty —
        // it would have to silently drop one.
        if (all != null && any != null) {
            throw RuleFormatException("'all' and 'any' cannot both be used at the top level")
        }
        val group = all ?: any ?: return null
        val match = if (any != null) RuleMatch.ANY else RuleMatch.ALL
        val items = group as? JsonArray ?: throw RuleFormatException("the top-level group is not a list")
        if (items.isEmpty()) throw RuleFormatException("missing rules (key 'all' or 'any')")

        val order = root.text("order")
        // Only these two spellings reverse anything on the server; anything
        // else is logged and ignored there, so it reverses nothing here either.
        val reverseAll = order != null && order.equals("desc", ignoreCase = true)
        val sort = root.text("sort").orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { part ->
                val descending = part.startsWith("-")
                val field = part.removePrefix("+").removePrefix("-").trim()
                SortKey(field, descending xor reverseAll)
            }

        return SmartRules(
            root = RuleExpression.Group(match, items.map { decodeExpression(it) }),
            sort = sort,
            sortStored = root.text("sort"),
            orderStored = order,
            limit = root.whole("limit"),
            // The server clamps the share to 0–100 and warns; reading it as
            // clamped keeps the editor's own arithmetic in step with its.
            limitPercent = root.whole("limitPercent").coerceIn(0, 100),
            offset = root.whole("offset"),
            refreshDelay = root.text("refreshDelay"),
            extra = root.filterKeys { it.lowercase() !in KNOWN_KEYS },
        )
    }

    private val KNOWN_KEYS = setOf(
        "all", "any", "sort", "order", "limit", "limitPercent", "offset", "refreshDelay",
    )

    private fun encodeExpression(expression: RuleExpression): JsonElement = when (expression) {
        is RuleExpression.Group -> buildJsonObject {
            put(expression.match.wire, JsonArray(expression.items.map { encodeExpression(it) }))
        }

        is RuleExpression.Condition -> buildJsonObject {
            put(expression.operator.wire, buildJsonObject { put(expression.field, expression.value) })
        }
    }

    private fun decodeExpression(json: JsonElement): RuleExpression {
        val entry = json as? JsonObject ?: throw RuleFormatException("a rule is not an object")
        // One key per object is how they are written. An object carrying two
        // is read by the server as two rules joined by "and", so that is what
        // it becomes here — and a lone rule stays the rule it is, rather than
        // a group holding one, which is not how it was stored.
        val rules = entry.flatMap { (key, value) -> decodeEntry(key, value) }
        return when (rules.size) {
            1 -> rules.single()
            else -> RuleExpression.Group(RuleMatch.ALL, rules)
        }
    }

    /** One `key: value` of a rule object: a nested group, or a condition per field. */
    private fun decodeEntry(key: String, value: JsonElement): List<RuleExpression> {
        val match = RuleMatch.of(key)
        if (match != null) {
            val list = value as? JsonArray ?: throw RuleFormatException("'$key' is not a list")
            return listOf(RuleExpression.Group(match, list.map { decodeExpression(it) }))
        }
        val operator = RuleOperator.of(key) ?: throw RuleFormatException("invalid expression key '$key'")
        // {"operator": {field: value, field: value}} is two conditions
        // server-side, one per field.
        val fields = value as? JsonObject ?: throw RuleFormatException("'$key' has no field")
        return fields.entries.map { (field, argument) -> RuleExpression.Condition(operator, field, argument) }
    }

    /** The member named [key], however it is cased. */
    private fun JsonObject.member(key: String): JsonElement? =
        entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

    /** A text member, or null when it is absent or is not text. */
    private fun JsonObject.text(key: String): String? =
        (member(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * A whole-number member, or 0 when absent. One stored as something that
     * isn't a number is a rules object the server would have refused, so it
     * is refused here too.
     */
    private fun JsonObject.whole(key: String): Int {
        val value = member(key) ?: return 0
        val number = (value as? JsonPrimitive)?.doubleOrNull ?: throw RuleFormatException("'$key' is not a number")
        return number.toInt()
    }
}
