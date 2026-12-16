package com.zhusijiao.app.ui.eams.rooms

import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal data class FreeRoom(
    val name: String,
    val campus: String,
    val building: String,
    val type: String,
    val seats: Int?,
    val floor: Int? = FreeRoomFloor.read("", name)
) {
    fun matches(words: List<String>, minSeats: Int, floors: Set<Int> = emptySet()): Boolean {
        val text = listOf(name, campus, building, type).joinToString(" ").lowercase(Locale.ROOT)
        return (floors.isEmpty() || floor in floors) &&
            (minSeats == 0 || (seats ?: 0) >= minSeats) && words.all(text::contains)
    }

    /** 单间教室结构化拆分：把「南（三）区教学楼205」稳健拆为前缀「南（三）区教学楼」+ 核心房号「205」。 */
    internal data class ParsedName(
        val prefix: String,
        val code: String
    )

    internal data class RoomCardDisplay(
        val code: String,
        val secondaryTag: String,
        val isCompact: Boolean
    )

    internal data class BuildingDisplaySummary(
        val dominantPrefix: String,
        val uniformType: String,
        val cards: Map<FreeRoom, RoomCardDisplay>
    )

    companion object {
        val byLocation = compareBy(FreeRoom::campus, FreeRoom::building, FreeRoom::name)

        private val TRAILING_ROOM_CODE = Regex("""(?<![0-9A-Za-z])([A-Za-z]{0,2}-?\d{2,4}[A-Za-z]?(?:机房|实验室|语音室|画室|琴房|微格|教室|室)?)$""")

        /**
         * 逐间结构化拆解前缀与核心房号，绝不因同栋内混有 1 间命名不同的教室而拖累整栋回退。
         * - 「南（三）区教学楼205」 -> prefix="南（三）区教学楼", code="205"
         * - 「南（三）区教学楼301机房」 -> prefix="南（三）区教学楼", code="301机房"
         * - 「文科楼A205室」 -> prefix="文科楼", code="A205"
         * - 「东丽新场馆」 -> prefix="", code="东丽新场馆"
         */
        fun parseName(roomName: String): ParsedName {
            val clean = roomName.trim()
            if (clean.isEmpty()) return ParsedName("", "")
            val nfkc = Normalizer.normalize(clean, Normalizer.Form.NFKC)
            val match = TRAILING_ROOM_CODE.find(nfkc) ?: return ParsedName("", clean)
            if (match.range.first <= 0) return ParsedName("", clean)
            val rawPrefix = nfkc.substring(0, match.range.first).trimEnd('-', '_', ' ', '·', '/', '—')
            var rawCode = match.groupValues[1].trimStart('-', '_', ' ')
            if (rawPrefix.length < 2 || rawCode.isEmpty()) return ParsedName("", clean)
            // 精简泛用后缀「教室」「室」，保留「机房」「实验室」「语音室」等有区分度的词
            if (rawCode.endsWith("教室") && rawCode.length > 2) rawCode = rawCode.removeSuffix("教室")
            else if (rawCode.endsWith("室") && !rawCode.endsWith("实验室") && !rawCode.endsWith("语音室") && !rawCode.endsWith("画室") && rawCode.length > 1) {
                rawCode = rawCode.removeSuffix("室")
            }
            // 从原始文本提取等价长度前缀，保留中文全角括号等原本排版观感
            val prefix = if (clean.length == nfkc.length) {
                clean.substring(0, match.range.first).trimEnd('-', '_', ' ', '·', '/', '—')
            } else {
                rawPrefix
            }
            return ParsedName(prefix = prefix, code = rawCode)
        }

        /**
         * 为整栋教学楼生成高信噪比展示摘要：
         * 1. 取高频主前缀放楼栋头；
         * 2. 若整栋楼教室类型完全一致（如 36 间全是「智慧教室」），提炼到楼栋头胶囊，卡片免重复噪音；
         * 3. 少数异类子楼仅在各自卡片角标注短差异词，绝不拖累整栋其他房号。
         */
        fun summarizeBuilding(rooms: List<FreeRoom>, building: String): BuildingDisplaySummary {
            val parsedByRoom = rooms.associateWith { parseName(it.name) }
            val prefixCounts = parsedByRoom.values
                .map { it.prefix }
                .filter { it.isNotEmpty() }
                .groupingBy { it }
                .eachCount()
            val dominantPrefix = prefixCounts.maxByOrNull { it.value }?.key.orEmpty()

            val nonBlankTypes = rooms.map { it.type.trim() }.filter { it.isNotEmpty() }.distinct()
            val uniformType = if (rooms.size >= 2 && nonBlankTypes.size == 1) nonBlankTypes.single() else ""

            val cards = rooms.associateWith { room ->
                val parsed = parsedByRoom.getValue(room)
                val diffPrefix = if (parsed.prefix.isNotEmpty() && parsed.prefix != dominantPrefix) {
                    val shared = dominantPrefix.commonPrefixWith(parsed.prefix)
                    val tail = parsed.prefix.removePrefix(shared).trimStart('(', ')', '（', '）', '-', ' ')
                    tail.ifEmpty { parsed.prefix }
                } else ""
                val secondaryTag = when {
                    diffPrefix.isNotEmpty() -> diffPrefix
                    uniformType.isEmpty() && room.type.isNotBlank() -> room.type.trim()
                    else -> ""
                }
                val code = parsed.code.ifEmpty { room.name.trim() }
                val isCompact = visualWidth(code) <= 5 && visualWidth(secondaryTag) <= 8
                RoomCardDisplay(
                    code = code,
                    secondaryTag = secondaryTag,
                    isCompact = isCompact
                )
            }
            val cleanBuilding = building.trim()
            val shownPrefix = if (dominantPrefix == cleanBuilding) "" else dominantPrefix
            return BuildingDisplaySummary(
                dominantPrefix = shownPrefix,
                uniformType = uniformType,
                cards = cards
            )
        }

        /** 兼容旧调用：返回楼栋主公共前缀。 */
        fun commonPrefix(rooms: List<FreeRoom>, building: String): String {
            val parsed = rooms.map { parseName(it.name) }
            val dominant = parsed.map { it.prefix }.filter { it.isNotEmpty() }
                .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            if (!dominant.isNullOrEmpty()) return dominant
            val b = building.trim()
            return if (b.length >= 2 && rooms.isNotEmpty() && rooms.all { it.name.trim().startsWith(b) && it.name.trim().length > b.length }) b else ""
        }

        fun stripPrefix(roomName: String, prefix: String): String {
            val clean = roomName.trim()
            if (prefix.isNotEmpty() && clean.startsWith(prefix)) {
                val stripped = clean.removePrefix(prefix).trimStart('-', '_', ' ')
                if (stripped.isNotEmpty()) return stripped
            }
            return parseName(clean).code.ifEmpty { clean }
        }

        private fun visualWidth(text: String): Int = text.sumOf { ch ->
            if (ch.code <= 0x7F) 1 else 2
        }
    }
}

internal object FreeRoomFloor {
    private val markedFloor = Regex("""(地下|负)?\s*第?([0-9]{1,2}|[一二三四五六七八九十]{1,3})\s*[楼层]""")
    private val roomNumber = Regex("""(?<![\d-])([1-9])\d{2}[A-Za-z]?(?:教室|室)?$""")
    private const val CHINESE_DIGITS = "零一二三四五六七八九"

    fun read(schoolFloor: String, roomName: String): Int? {
        val floor = normalized(schoolFloor)
        val name = normalized(roomName)
        return floor.toIntOrNull()?.takeIf { it in -99..99 }
            ?: floor.takeIf { it.startsWith("B", ignoreCase = true) }?.drop(1)?.toIntOrNull()
                ?.takeIf { it in 1..99 }?.let { -it }
            ?: chineseNumber(floor)
            ?: explicitFloor(floor)
            ?: explicitFloor(name)
            ?: roomNumber.find(name)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun normalized(text: String) = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC)

    private fun explicitFloor(text: String): Int? {
        val match = markedFloor.find(text) ?: return null
        val (belowGround, value) = match.destructured
        val amount = value.toIntOrNull() ?: chineseNumber(value) ?: return null
        return if (belowGround.isEmpty()) amount else -amount
    }

    private fun chineseNumber(value: String): Int? {
        val parts = value.split('十', limit = 2)
        if (parts.size == 1) return digit(parts.single())
        val tens = if (parts[0].isEmpty()) 1 else digit(parts[0]) ?: return null
        val units = if (parts[1].isEmpty()) 0 else digit(parts[1]) ?: return null
        return tens * 10 + units
    }

    private fun digit(value: String): Int? =
        value.singleOrNull()?.let { CHINESE_DIGITS.indexOf(it) }?.takeIf { it >= 0 }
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

    fun withChoices(choices: Map<FreeRoomField, List<FreeRoomOption>>): FreeRoomQuery {
        val valid = filters.mapNotNull { (field, current) ->
            choices[field]?.find { it.id == current.id }?.let { field to it }
        }.toMap()
        return copy(filters = if (hasCampus && FreeRoomField.CAMPUS !in valid) valid - FreeRoomField.BUILDING else valid)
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
                    seats = row.optInt("seats", -1).takeIf { it >= 0 },
                    floor = FreeRoomFloor.read(row.optString("floor"), name))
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

        fun writeChoices(choices: Map<FreeRoomField, List<FreeRoomOption>>): JSONObject {
            val options = JSONObject()
            choices.forEach { (field, entries) ->
                val rows = JSONArray()
                entries.forEach { rows.put(JSONObject().put("id", it.id).put("label", it.label)) }
                options.put(field.key, rows)
            }
            return JSONObject().put("choices", options)
        }

        private fun JSONArray.objects() = (0 until length()).mapNotNull(::optJSONObject)
    }
}
