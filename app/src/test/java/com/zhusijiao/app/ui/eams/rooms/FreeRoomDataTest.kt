package com.zhusijiao.app.ui.eams.rooms

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeRoomDataTest {
    @Test
    fun `关键词可跨字段匹配并与最低容量组合`() {
        val room = FreeRoom("A302", "东区", "第一教学楼", "普通教室", 40)
        val words = listOf("a302", "东区", "普通")

        assertTrue(room.matches(words, 40))
        assertFalse(room.matches(words, 41))
        assertFalse(room.matches(words + "西区", 0))
        assertTrue(room.copy(seats = null).matches(words, 0))
        assertFalse(room.copy(seats = null).matches(words, 1))
    }

    @Test
    fun `多选楼层取并集并与容量和关键词组合`() {
        val room = FreeRoom("A302", "东区", "第一教学楼", "普通教室", 40)
        assertTrue(room.matches(listOf("东区"), 40, setOf(1, 3)))
        assertFalse(room.matches(listOf("东区"), 40, setOf(1, 2)))
        assertFalse(room.matches(listOf("东区"), 41, setOf(1, 3)))
        assertFalse(room.copy(floor = null).matches(emptyList(), 0, setOf(1, 3)))
        assertTrue(room.copy(floor = null).matches(emptyList(), 0))
    }

    @Test
    fun `楼层优先采用学校字段并兼容教室编号与明示楼层`() {
        assertEquals(2, FreeRoomFloor.read("2", "A302"))
        assertEquals(2, FreeRoomFloor.read("2 层", "A302"))
        assertEquals(-2, FreeRoomFloor.read("B2", "A302"))
        assertEquals(3, FreeRoomFloor.read("", "文科楼Ａ３０２室"))
        assertEquals(2, FreeRoomFloor.read("", "教学楼二层实验室"))
        assertEquals(12, FreeRoomFloor.read("", "教学楼十二层"))
        assertEquals(-1, FreeRoomFloor.read("", "地下一层音乐教室"))
        assertNull(FreeRoomFloor.read("", "西点实验室"))
        assertNull(FreeRoomFloor.read("", "A1203"))
    }

    @Test
    fun `学校查询只发送选项编号与时段`() {
        val query = FreeRoomQuery("2026-12-09", 9 * 60, 10 * 60 + 5,
            mapOf(FreeRoomField.BUILDING to FreeRoomOption("12", "第一教学楼")))
        assertFalse(query.hasCampus)
        assertTrue(query.copy(filters = query.filters + (FreeRoomField.CAMPUS to FreeRoomOption("1", "东区"))).hasCampus)

        val payload = query.toJson()
        assertEquals("2026-12-09", payload.getString("date"))
        assertEquals("09:00", payload.getString("start"))
        assertEquals("10:05", payload.getString("end"))
        assertEquals("12", payload.getString("building"))
        assertFalse(payload.has("type"))
        assertFalse(payload.has("minSeats"))
        assertFalse(payload.has("floor"))
    }

    @Test
    fun `教务结果去重并保留未知容量和选项`() {
        val snapshot = FreeRoomSnapshot.fromJson(JSONObject("""
            {"rooms":[{"name":"A302","seats":null},{"name":"A302","seats":null}],
             "choices":{"type":[{"id":"1","label":"普通教室"}]}}
        """.trimIndent()))

        assertEquals(1, snapshot.rooms.size)
        assertNull(snapshot.rooms.single().seats)
        assertEquals(listOf(FreeRoomOption("1", "普通教室")), snapshot.choices[FreeRoomField.TYPE])
    }

    @Test
    fun `缓存保留学校选项编号并用新标签校验旧选择`() {
        val campus = FreeRoomOption("1", "东区")
        val building = FreeRoomOption("12", "第一教学楼")
        val choices = mapOf(FreeRoomField.CAMPUS to listOf(campus), FreeRoomField.BUILDING to listOf(building),
            FreeRoomField.TYPE to emptyList())
        assertEquals(choices, FreeRoomSnapshot.readChoices(FreeRoomSnapshot.writeChoices(choices)))
        val query = FreeRoomQuery("2026-12-09", 540, 600,
            mapOf(FreeRoomField.CAMPUS to campus, FreeRoomField.BUILDING to building))
        val renamed = campus.copy(label = "东区校区")
        assertEquals(renamed, query.withChoices(choices + (FreeRoomField.CAMPUS to listOf(renamed))).filters[FreeRoomField.CAMPUS])
        assertTrue(query.withChoices(choices - FreeRoomField.CAMPUS).filters.isEmpty())
    }

    @Test
    fun `同一楼栋提取公共前缀突出教室号`() {
        val rooms = listOf(
            FreeRoom("南（三）区教学楼601", "南（三）区", "南三区教学实验楼", "智慧教室", 98),
            FreeRoom("南（三）区教学楼302", "南（三）区", "南三区教学实验楼", "智慧教室", 140),
            FreeRoom("南（三）区教学楼301机房", "南（三）区", "南三区教学实验楼", "机房", 60)
        )
        val prefix = FreeRoom.commonPrefix(rooms, "南三区教学实验楼")
        assertEquals("南（三）区教学楼", prefix)
        assertEquals("601", FreeRoom.stripPrefix(rooms[0].name, prefix))
        assertEquals("302", FreeRoom.stripPrefix(rooms[1].name, prefix))
        assertEquals("301机房", FreeRoom.stripPrefix(rooms[2].name, prefix))

        val single = listOf(FreeRoom("文科楼205", "中区", "文科楼", "普通教室", 50))
        val singlePrefix = FreeRoom.commonPrefix(single, "文科楼")
        assertEquals("文科楼", singlePrefix)
        assertEquals("205", FreeRoom.stripPrefix(single[0].name, singlePrefix))
    }

    @Test
    fun `混有异类子楼或无数字场地时不拖累整栋核心房号提取`() {
        val rooms = listOf(
            FreeRoom("南（三）区教学楼205", "南（三）区", "南三区教学实验楼", "智慧教室", 140),
            FreeRoom("南（三）区教学楼206", "南（三）区", "南三区教学实验楼", "智慧教室", 60),
            FreeRoom("南（三）区实验楼301", "南（三）区", "南三区教学实验楼", "智慧教室", 80),
            FreeRoom("东丽新场馆", "南（三）区", "南三区教学实验楼", "智慧教室", 100)
        )
        val summary = FreeRoom.summarizeBuilding(rooms, "南三区教学实验楼")
        assertEquals("南（三）区教学楼", summary.dominantPrefix)
        assertEquals("智慧教室", summary.uniformType)
        assertEquals("205", summary.cards[rooms[0]]?.code)
        assertEquals("", summary.cards[rooms[0]]?.secondaryTag)
        assertTrue(summary.cards[rooms[0]]?.isCompact == true)
        assertEquals("301", summary.cards[rooms[2]]?.code)
        assertEquals("实验楼", summary.cards[rooms[2]]?.secondaryTag)
        assertEquals("东丽新场馆", summary.cards[rooms[3]]?.code)
        assertFalse(summary.cards[rooms[3]]?.isCompact == true)
    }
}
