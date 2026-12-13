package com.spacemusic.data.smartplaylist

import com.spacemusic.data.smartplaylist.RuleExpression.Condition
import com.spacemusic.data.smartplaylist.RuleExpression.Group

/**
 * The pure operations on a rules tree — the whole vocabulary the editor's
 * screen and its host need, each restating the tree immutably and typed to
 * the root, so assignments keep their kind.
 */
object SmartRuleTree {

    fun at(node: RuleExpression, path: List<Int>): RuleExpression = when {
        path.isEmpty() -> node
        node is Group -> at(node.items[path.first()], path.drop(1))
        else -> node
    }

    /** Restates [node] with [value] at [path]. The root keeps its kind. */
    fun <T : RuleExpression> setAt(node: T, path: List<Int>, value: RuleExpression): T = when {
        path.isEmpty() -> @Suppress("UNCHECKED_CAST") value as T
        node is Group -> {
            val index = path.first()
            @Suppress("UNCHECKED_CAST")
            node.copy(items = node.items.mapIndexed { i, item -> if (i == index) setAt(item, path.drop(1), value) else item }) as T
        }

        else -> node
    }

    /** Restates [node] without the rule at [path]. Its root keeps its kind. */
    fun <T : RuleExpression> removeAt(node: T, path: List<Int>): T {
        if (path.size < 2) return node
        val parent = path.dropLast(1)
        val index = path.last()
        val parentNode = at(node, parent) as? Group ?: return node
        return setAt(node, parent, parentNode.copy(items = parentNode.items.filterIndexed { i, _ -> i != index }))
    }

    /** How many groups a branch descends through. */
    fun depth(node: RuleExpression): Int = when (node) {
        is Group -> 1 + (node.items.maxOfOrNull { child ->
            (child as? Group)?.let { depth(it) - 1 } ?: 0
        } ?: 0)

        else -> 0
    }

    /** Every condition in the tree, in order. */
    fun conditions(node: RuleExpression): List<Condition> = when (node) {
        is Group -> node.items.flatMap(::conditions)
        is Condition -> listOf(node)
    }

    /** The rule a "Add rule" tap starts: the field most rules ask about first. */
    fun defaultCondition(): Condition = Condition(
        RuleOperator.CONTAINS,
        "artist",
        kotlinx.serialization.json.JsonPrimitive(""),
    )

    /** What a value starts as, for an operator — empty where empty is a valid ask. */
    fun defaultValueFor(operator: RuleOperator, field: RuleField?): kotlinx.serialization.json.JsonElement = when (operator) {
        RuleOperator.IS_MISSING, RuleOperator.IS_PRESENT -> kotlinx.serialization.json.JsonPrimitive(true)
        RuleOperator.BETWEEN -> kotlinx.serialization.json.JsonArray(
            listOf(
                kotlinx.serialization.json.JsonPrimitive(""),
                kotlinx.serialization.json.JsonPrimitive(""),
            ),
        )

        RuleOperator.IN_PLAYLIST, RuleOperator.NOT_IN_PLAYLIST -> kotlinx.serialization.json.JsonPrimitive("")
        else -> when (field?.kind) {
            RuleValueKind.BOOLEAN -> kotlinx.serialization.json.JsonPrimitive(true)
            RuleValueKind.DATE -> kotlinx.serialization.json.JsonPrimitive(
                java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE),
            )

            else -> kotlinx.serialization.json.JsonPrimitive("")
        }
    }

    /** One half of a range, written as `[low, high]` around whatever the other half holds. */
    fun rangeValue(low: String?, high: String?) = kotlinx.serialization.json.JsonArray(
        listOf(
            kotlinx.serialization.json.JsonPrimitive(low.orEmpty()),
            kotlinx.serialization.json.JsonPrimitive(high.orEmpty()),
        ),
    )

    /** Every rule has the value its operator reads — nothing left blank. */
    fun valuesComplete(node: RuleExpression): Boolean = when (node) {
        is Group -> node.items.all(::valuesComplete)
        is Condition -> when (node.operator) {
            RuleOperator.IS_MISSING, RuleOperator.IS_PRESENT -> true
            RuleOperator.IN_PLAYLIST, RuleOperator.NOT_IN_PLAYLIST -> !node.text.isNullOrBlank()
            RuleOperator.IN_THE_LAST, RuleOperator.NOT_IN_THE_LAST -> node.number != null
            RuleOperator.BETWEEN -> node.range.size == 2 && node.range.all { bound ->
                (bound as? kotlinx.serialization.json.JsonPrimitive)?.content?.isNotBlank() == true
            }

            else -> when (RuleFields.of(node.field)?.kind) {
                RuleValueKind.BOOLEAN -> node.flag != null
                else -> !(node.value as? kotlinx.serialization.json.JsonPrimitive)?.content.isNullOrBlank()
            }
        }
    }

    /** The dates a rule names are dates. The server would refuse these; so does the editor. */
    fun datesValid(node: RuleExpression): Boolean = when (node) {
        is Group -> node.items.all(::datesValid)
        is Condition -> {
            val field = RuleFields.of(node.field) ?: return true
            val asked = when (node.operator) {
                RuleOperator.BEFORE, RuleOperator.AFTER -> listOf(node.value)
                RuleOperator.BETWEEN -> node.range
                else -> emptyList()
            }
            // A date-typed field reads its bounds as days; a numeric one does not.
            val readsDays = field.kind == RuleValueKind.DATE || field.id.endsWith("played") ||
                field.id.endsWith("loved") || field.id.endsWith("added") ||
                field.id.endsWith("modified") || field.id.endsWith("rated")
            if (!readsDays) {
                true
            } else {
                asked.all { bound ->
                    val content = (bound as? kotlinx.serialization.json.JsonPrimitive)?.content
                    content.isNullOrBlank() || runCatching { java.time.LocalDate.parse(content.take(10)) }.isSuccess
                }
            }
        }
    }
}
