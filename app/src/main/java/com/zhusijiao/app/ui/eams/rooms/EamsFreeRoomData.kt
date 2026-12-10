package com.zhusijiao.app.ui.eams.rooms

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal data class FreeRoom(
    val name: String,
    val campus: String,
    val building: String,
    val type: String,
    val seats: Int?
) {
    fun matches(words: List<String>, minSeats: Int): Boolean {
        val text = listOf(name, campus, building, type).joinToString(" ").lowercase(Locale.ROOT)
        return (minSeats == 0 || (seats ?: 0) >= minSeats) && words.all(text::contains)
    }

    companion object {
        val byLocation = compareBy(FreeRoom::campus, FreeRoom::building, FreeRoom::name)
    }
}

internal data class FreeRoomOption(val id: String, val label: String)

internal enum class FreeRoomField(val key: String) { CAMPUS("campus"), BUILDING("building"), TYPE("type") }

internal data class FreeRoomQuery(
    val date: String,
    val start: Int,
    val end: Int,
    val filters: Map<FreeRoomField, FreeRoomOption> = emptyMap()
) {
    val hasCampus: Boolean get() = !filters[FreeRoomField.CAMPUS]?.id.isNullOrBlank()

    fun toJson(): JSONObject = JSONObject().put("date", date).put("start", clock(start)).put("end", clock(end)).also { json ->
        filters.forEach { (field, option) -> json.put(field.key, option.id) }
    }

    companion object {
        fun clock(minutes: Int) = String.format(Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60)
    }
}

internal data class FreeRoomSnapshot(
    val rooms: List<FreeRoom>,
    val choices: Map<FreeRoomField, List<FreeRoomOption>>
) {
    companion object {
        fun fromJson(json: JSONObject): FreeRoomSnapshot {
            val array = json.getJSONArray("rooms")
            val rooms = array.objects().mapNotNull { row ->
                val name = row.optString("name").trim().takeIf(String::isNotBlank) ?: return@mapNotNull null
                FreeRoom(name, row.optString("campus"), row.optString("building"), row.optString("type"),
                    row.optInt("seats", -1).takeIf { it >= 0 })
            }.distinct()
            return FreeRoomSnapshot(rooms, readChoices(json))
        }

        fun readChoices(json: JSONObject): Map<FreeRoomField, List<FreeRoomOption>> {
            val options = json.getJSONObject("choices")
            return FreeRoomField.entries.associateWith { field ->
                options.optJSONArray(field.key)?.objects().orEmpty().map { option ->
                    FreeRoomOption(option.optString("id"), option.optString("label"))
                }.filter { it.id.isNotBlank() && it.label.isNotBlank() }.distinctBy { it.id }
            }
        }

        private fun JSONArray.objects() = (0 until length()).mapNotNull(::optJSONObject)
    }
}
