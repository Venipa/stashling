package net.venipa.stashling.core.whisp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Whisp stores some texts (state messages, rejection reasons) as a Msg, `{"key","params"}` or a list of them, so each reader can
 * translate. The catalogue is not in the payload, so a Msg reads as its key and plain parameters; anything else shows as is.
 */
internal fun whispReason(raw: String): String {
    if (!raw.trimStart().let { it.startsWith("{") || it.startsWith("[") }) return raw
    val v = runCatching { whispJson.parseToJsonElement(raw) }.getOrNull() ?: return raw
    val msgs = (v as? JsonArray)?.toList() ?: listOf(v)
    return if (msgs.isNotEmpty() && msgs.all { it.isMsg() }) msgs.joinToString("; ") { render(it.jsonObject) } else raw
}

private fun JsonElement.isMsg() = this is JsonObject && (this["key"] as? JsonPrimitive)?.isString == true

private fun render(m: JsonObject): String {
    val key = m.getValue("key").jsonPrimitive.content
    val params = (m["params"] as? JsonObject)?.values.orEmpty().mapNotNull { p ->
        when {
            p.isMsg() -> render(p.jsonObject)
            p is JsonPrimitive && p !is JsonNull -> p.content
            else -> null
        }
    }
    return if (params.isEmpty()) key else "$key (${params.joinToString(", ")})"
}
