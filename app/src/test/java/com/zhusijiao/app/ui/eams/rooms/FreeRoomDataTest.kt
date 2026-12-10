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
}
