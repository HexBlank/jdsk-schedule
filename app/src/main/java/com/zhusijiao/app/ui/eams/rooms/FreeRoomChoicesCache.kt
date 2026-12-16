package com.zhusijiao.app.ui.eams.rooms

import android.content.Context
import org.json.JSONException
import org.json.JSONObject

/** 保存最近一次学校提供的有效筛选项以及用户上次选中的校区。 */
internal class FreeRoomChoicesCache(context: Context) {
    private val prefs = context.getSharedPreferences("eams_free_room_choices", Context.MODE_PRIVATE)

    fun read(): Map<FreeRoomField, List<FreeRoomOption>> {
        val saved = prefs.getString(CHOICES, null) ?: return emptyMap()
        return try {
            FreeRoomSnapshot.readChoices(JSONObject(saved))
        } catch (_: JSONException) {
            emptyMap()
        }
    }

    fun save(choices: Map<FreeRoomField, List<FreeRoomOption>>) {
        if (choices[FreeRoomField.CAMPUS].isNullOrEmpty()) return
        prefs.edit().putString(CHOICES, FreeRoomSnapshot.writeChoices(choices).toString()).apply()
    }

    fun readLastCampusId(): String? = prefs.getString(LAST_CAMPUS_ID, null)?.takeIf { it.isNotBlank() }

    fun saveLastCampusId(id: String) {
        if (id.isBlank()) return
        prefs.edit().putString(LAST_CAMPUS_ID, id).apply()
    }

    private companion object {
        const val CHOICES = "choices"
        const val LAST_CAMPUS_ID = "lastCampusId"
    }
}
