package com.nuvio.app.features.livetv.sync

import com.nuvio.app.features.livetv.data.liveTvJson
import com.nuvio.app.features.livetv.model.ChannelPlacement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Channels in your own groups, copied channels and their saved order, as the cloud copy keeps them.
 *
 * On this device each of those spots has its own tag ("<channel>\ncopy:<group>", see
 * [ChannelPlacement]). Released apps that share the same cloud copy only know the plain channel
 * tag, and found nothing in those groups when they read the new tags. So the cloud copy keeps the
 * plain tags, and they are turned back into spot tags when read here. Nothing is lost: a spot's
 * tag is always "<channel>\ncopy:<group>", and the group is right there in the list.
 * Same as the TV app's CloudSpotTags.
 */
internal object CloudSpotTags {
    private val SUFFIX = Regex("""(_p\d+|_all)$""")
    private const val CUSTOM = "custom_groups"
    private const val COPIES = "channel_copies"
    private const val ORDER = "channel_order"

    private fun baseName(key: String) = key.replace(SUFFIX, "")
    private fun suffixOf(key: String) = SUFFIX.find(key)?.value ?: ""

    /** [data] with plain channel tags, for saving to the cloud. */
    fun toCloud(data: JsonObject): JsonObject {
        val out = data.toMutableMap()
        data.keys.forEach { k ->
            when (baseName(k)) {
                CUSTOM -> rewrite(out, k) { raw -> mapGroups(raw) { _, keys -> keys.map(ChannelPlacement::baseKeyOf).distinct() } }
                COPIES, ORDER -> rewrite(out, k) { raw -> mapListMap(raw) { _, keys -> keys.map(ChannelPlacement::baseKeyOf).distinct() } }
            }
        }
        return JsonObject(out)
    }

    /** [data] from the cloud with this device's spot tags. */
    fun toLocal(data: JsonObject): JsonObject {
        val out = data.toMutableMap()
        data.keys.forEach { k ->
            when (baseName(k)) {
                CUSTOM -> rewrite(out, k) { raw -> mapGroups(raw) { id, list -> list.map { ChannelPlacement.keyFor(it, id) }.distinct() } }
                COPIES -> rewrite(out, k) { raw -> mapListMap(raw) { g, list -> list.map { ChannelPlacement.keyFor(it, g) }.distinct() } }
            }
        }
        // A saved order lists a copy under its plain tag: it's the copy's spot when that group
        // has the copy (or is one of your own groups), the channel itself otherwise.
        data.keys.filter { baseName(it) == ORDER }.forEach { k ->
            val suffix = suffixOf(k)
            val spots = HashSet<String>()
            readValue(out, COPIES + suffix)?.let { raw -> runCatching { listMap(raw).values.forEach { spots += it } } }
            readValue(out, CUSTOM + suffix)?.let { raw -> runCatching { groups(raw).forEach { spots += it.second } } }
            rewrite(out, k) { raw ->
                mapListMap(raw) { g, list ->
                    list.map { key ->
                        if (ChannelPlacement.isPlacement(key)) key
                        else ChannelPlacement.keyFor(key, g).takeIf { it in spots } ?: key
                    }.distinct()
                }
            }
        }
        return JsonObject(out)
    }

    // ---------------------------------------------------------------- helpers

    private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun readValue(data: Map<String, JsonElement>, key: String): String? {
        val entry = data[key] as? JsonObject ?: return null
        if (str(entry["t"]) != "str") return null
        return str(entry["v"])
    }

    /** Replaces the text value of [key] (a typed "str" entry); left alone if it can't be read. */
    private fun rewrite(data: MutableMap<String, JsonElement>, key: String, change: (String) -> String) {
        val entry = data[key] as? JsonObject ?: return
        if (str(entry["t"]) != "str") return
        val raw = str(entry["v"]) ?: return
        if (raw.isBlank()) return
        runCatching { change(raw) }.getOrNull()?.let { v ->
            data[key] = JsonObject(entry.toMutableMap().apply { this["v"] = JsonPrimitive(v) })
        }
    }

    private fun strings(e: JsonElement?): List<String> = (e as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()

    private fun groups(raw: String): List<Pair<String, List<String>>> =
        (liveTvJson.parseToJsonElement(raw) as JsonArray).mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            (str(o["id"]) ?: "") to strings(o["keys"])
        }

    /** Changes each group's channel list, keeping everything else about the group. */
    private fun mapGroups(raw: String, change: (String, List<String>) -> List<String>): String {
        val arr = liveTvJson.parseToJsonElement(raw) as JsonArray
        return JsonArray(arr.map { e ->
            val o = e as? JsonObject ?: return@map e
            val keys = o["keys"] as? JsonArray ?: return@map e
            JsonObject(o.toMutableMap().apply {
                this["keys"] = JsonArray(change(str(o["id"]) ?: "", strings(keys)).map { JsonPrimitive(it) })
            })
        }).toString()
    }

    private fun listMap(raw: String): Map<String, List<String>> =
        (liveTvJson.parseToJsonElement(raw) as JsonObject).mapValues { (_, v) -> strings(v) }

    private fun mapListMap(raw: String, change: (String, List<String>) -> List<String>): String {
        val o = liveTvJson.parseToJsonElement(raw) as JsonObject
        return JsonObject(o.mapValues { (g, v) ->
            if (v is JsonArray) JsonArray(change(g, strings(v)).map { JsonPrimitive(it) }) else v
        }).toString()
    }
}
