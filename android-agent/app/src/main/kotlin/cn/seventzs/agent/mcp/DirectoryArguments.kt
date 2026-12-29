package cn.seventzs.agent.mcp

import cn.seventzs.agent.Problem
import dev.xiaoman.api.ToolSpec
import kotlinx.serialization.json.*
import java.math.BigDecimal

private val fieldName = Regex("""[\p{L}\p{N}_.-]{1,128}""")
private val decimal = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")
private val bounds = setOf("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf")
private val lengths = setOf("minLength", "maxLength")
private val common = setOf("type", "enum", "description", "default", "title", "examples")
private val rootKeywords = setOf("type", "properties", "required", "additionalProperties",
    "description", "title", "\$schema")

private fun reject(): Nothing = throw Problem("工具参数类型、格式或取值范围不符。")
private fun unsupported(): Nothing = throw Problem("工具参数定义不受支持，需要扁平对象和可校验的字段约束。")

internal fun JsonElement?.stringValue(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

// JSON primitives retain their original spelling. Decimal comparisons must not round through Double.
private fun JsonElement.number(): BigDecimal {
    val value = (this as? JsonPrimitive)?.takeUnless { it.isString }?.content ?: reject()
    if (value.length > 128 || !decimal.matches(value)) reject()
    return value.toBigDecimalOrNull()?.takeIf {
        it.scale() in -308..436 && it.toDouble().isFinite() &&
            (it.signum() == 0 || it.toDouble() != 0.0)
    } ?: reject()
}

private fun JsonElement.lengthLimit(): Int {
    val n = number()
    if (n.signum() < 0 || n.stripTrailingZeros().scale() > 0 || n > BigDecimal(Int.MAX_VALUE)) reject()
    return n.toInt()
}

private fun JsonObject.numeric(key: String) = get(key)?.number()

private fun validateScalar(field: JsonObject, value: JsonElement) {
    when (val type = field["type"].stringValue()) {
        "string" -> {
            val text = value.stringValue() ?: reject()
            if (text.codePoints().anyMatch { it in 0xd800..0xdfff }) reject()
            val size = text.codePointCount(0, text.length)
            if (size !in (field["minLength"]?.lengthLimit() ?: 0)..(field["maxLength"]?.lengthLimit() ?: Int.MAX_VALUE))
                reject()
        }
        "boolean" -> if (value !is JsonPrimitive || value.isString || value.content !in setOf("true", "false")) reject()
        "number", "integer" -> {
            val n = value.number()
            if (type == "integer" && n.stripTrailingZeros().scale() > 0) reject()
            if (field.numeric("minimum")?.let { n < it } == true ||
                field.numeric("maximum")?.let { n > it } == true ||
                field.numeric("exclusiveMinimum")?.let { n <= it } == true ||
                field.numeric("exclusiveMaximum")?.let { n >= it } == true ||
                field.numeric("multipleOf")?.let { n.remainder(it).signum() != 0 } == true) reject()
        }
        else -> unsupported()
    }
}

private fun validateValue(field: JsonObject, value: JsonElement) {
    validateScalar(field, value)
    val options = field["enum"] as? JsonArray ?: return
    val numeric = field["type"].stringValue() in setOf("integer", "number")
    if (options.none { if (numeric) it.number().compareTo(value.number()) == 0 else it == value }) reject()
}

private fun checkedField(field: JsonObject): JsonObject {
    val constraints = when (field["type"].stringValue()) {
        "string" -> {
            val min = field["minLength"]?.lengthLimit() ?: 0
            if (min > (field["maxLength"]?.lengthLimit() ?: Int.MAX_VALUE)) unsupported()
            lengths
        }
        "integer", "number" -> {
            val lower = listOfNotNull(field.numeric("minimum"), field.numeric("exclusiveMinimum")).maxOrNull()
            val upper = listOfNotNull(field.numeric("maximum"), field.numeric("exclusiveMaximum")).minOrNull()
            if (lower != null && upper != null && (lower > upper || lower.compareTo(upper) == 0 &&
                    (field.numeric("exclusiveMinimum")?.compareTo(lower) == 0 ||
                        field.numeric("exclusiveMaximum")?.compareTo(upper) == 0))) unsupported()
            if (field.numeric("multipleOf")?.signum()?.let { it <= 0 } == true) unsupported()
            bounds
        }
        "boolean" -> emptySet()
        else -> unsupported()
    }
    if (field.keys.any { it !in common && it !in constraints }) unsupported()
    field["description"]?.let { if ((it.stringValue()?.length ?: Int.MAX_VALUE) > 1024) unsupported() }
    field["enum"]?.let {
        val options = it as? JsonArray ?: unsupported()
        if (options.size !in 1..64) unsupported()
        options.forEach { value -> validateScalar(field, value) }
    }
    // Strip non-binding metadata. Unknown constraints above fail closed instead of being dropped.
    return JsonObject(field.filterKeys { it !in setOf("title", "examples", "default") })
}

internal fun checkedSchema(schema: JsonObject): JsonObject {
    if (schema["type"].stringValue() != "object" || schema.keys.any { it !in rootKeywords }) unsupported()
    if (schema["additionalProperties"]?.let { it !is JsonPrimitive || it.isString ||
            it.content !in setOf("true", "false") } == true) unsupported()
    val fields = (schema["properties"] ?: JsonObject(emptyMap())) as? JsonObject ?: unsupported()
    val required = (schema["required"] ?: JsonArray(emptyList())) as? JsonArray ?: unsupported()
    if (fields.size > 32 || fields.keys.any { !fieldName.matches(it) } ||
        required.any { it.stringValue() !in fields } || required.distinct().size != required.size) unsupported()
    return buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(fields.mapValues { checkedField(it.value as? JsonObject ?: unsupported()) }))
        put("required", required)
        put("additionalProperties", false)
    }
}

// Parsing to a map alone would silently accept duplicate names, including escaped spellings.
// Count separators outside strings before decoding and reject nested containers before recursion.
private fun flatObject(raw: String): JsonObject {
    if (raw.length > 16_384) reject()
    var quoted = false
    var escaped = false
    var opened = false
    var count = 0
    for (c in raw) {
        if (quoted) {
            if (c.code < 32) reject()
            if (escaped) escaped = false
            else if (c == '\\') escaped = true
            else if (c == '"') quoted = false
        } else when (c) {
            '"' -> quoted = true
            '{' -> if (opened) reject() else opened = true
            '[', ']' -> reject()
            ':' -> if (++count > 32) reject()
        }
    }
    val args = try { Json.parseToJsonElement(raw) as? JsonObject } catch (_: IllegalArgumentException) { null }
    if (args == null || args.size != count) reject()
    return args
}

fun validatedArguments(spec: ToolSpec, raw: String): JsonObject {
    val schema = checkedSchema(spec.parameters)
    val fields = schema.getValue("properties").jsonObject
    val args = flatObject(raw)
    if (schema.getValue("required").jsonArray.any { it.stringValue() !in args } ||
        args.keys.any { it !in fields }) throw Problem("工具参数不完整或包含多余字段。")
    for ((key, value) in args) validateValue(fields.getValue(key).jsonObject, value)
    return args
}
