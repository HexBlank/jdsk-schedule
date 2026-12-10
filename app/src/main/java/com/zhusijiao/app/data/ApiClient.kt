package com.zhusijiao.app.data

import android.net.Uri
import com.zhusijiao.app.AppConfig
import com.zhusijiao.app.domain.ParsedSchedule
import com.zhusijiao.app.domain.CoupleInvite
import com.zhusijiao.app.domain.CoupleNotice
import com.zhusijiao.app.domain.CoupleState
import com.zhusijiao.app.domain.CourseAdjustmentDraft
import com.zhusijiao.app.domain.DayHolidayDraft
import com.zhusijiao.app.domain.DayMakeupDraft
import com.zhusijiao.app.domain.Schedule
import com.zhusijiao.app.domain.ScheduleTime
import com.zhusijiao.app.domain.SharePreview
import com.zhusijiao.app.domain.export.ScheduleBackup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 统一的接口异常，message 即用户可读文案；status 为 HTTP 状态码（非 HTTP 错误为 0）。 */
class ApiException(
    message: String,
    val networkFailure: Boolean = false,
    val status: Int = 0,
    /** 排查用的原始信息（请求、状态码、截断后的响应体），只进诊断日志，不给用户看。 */
    val detail: String? = null
) : Exception(message)

/** 本机待同步写入推送失败；message 已是完整的用户可读句子。 */
private class SyncPushException(message: String) : Exception(message)

/**
 * 本地优先的数据入口。课表始终先写入本机；配置后端只会增加分享和同步能力。
 * 身份：匿名设备 id → /api/v1/auth/device → 30 天 JWT；401 时自动重登一次重试。
 */
object ApiClient {

    val isLocalMode: Boolean get() = AppConfig.isLocalMode
    @Volatile var lastReadWasOffline: Boolean = false
        private set

    /** 最近一次同步失败的原因（非网络问题，用户可读）；同步完全成功后清空。 */
    @Volatile var lastSyncError: String? = null
        private set

    /**
     * 服务器地址变更（设置页切换/恢复默认）后调用：
     * 丢弃旧服务器的登录态，下一次请求会在新服务器重新设备登录。
     * 同步绑定（本机课表 ↔ 远端课表映射）由调用方按需 [ScheduleSyncStore.clear] 清理。
     */
    fun resetSession() {
        Prefs.removeToken()
    }

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val loginMutex = Mutex()
    private val migrationMutex = Mutex()
    private val syncMutex = Mutex()
    @Volatile private var cacheMigrated = false

    // ===== 业务接口 =====

    suspend fun healthCheck(): Boolean {
        if (isLocalMode) return true
        return runCatching {
            val (code, text) = call("GET", "/healthz", null, null)
            code == 200 && parseOrEmpty(text).optBoolean("ok")
        }.getOrDefault(false)
    }

    suspend fun listSchedules(): List<Schedule> {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) { LocalScheduleStore.listSchedules() }
    }

    suspend fun getSchedule(id: String): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) { LocalScheduleStore.getSchedule(id) }
    }

    suspend fun saveSchedule(input: ParsedSchedule, id: String?, expectedRevision: Int? = null): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = id?.let(LocalScheduleStore::getScheduleOrNull)
            val saved = LocalScheduleStore.saveSchedule(input, id, expectedRevision)
            before?.let { markDirtyIfShared(it) }
            saved
        }
    }

    /**
     * 从 JSON 备份还原成一份新的本机课表，连同它名下自己加的课、日程，以及（全局的）请假。
     * 返回新课表和被跳过（不合法、超出学期范围、超出条数上限）的条数。
     */
    suspend fun restoreBackup(input: ParsedSchedule, backup: ScheduleBackup.Backup): ScheduleBackup.Restored<Schedule> {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val restored = LocalScheduleStore.restoreBackup(input, backup)
            val schedule = restored.items
            val extras = ScheduleBackup.restoreExtras(backup, schedule.totalWeeks)
            ExtraCourseStore.putAll(schedule.id, extras.items)
            val events = ScheduleBackup.restoreEvents(
                backup,
                schedule.totalWeeks,
                ScheduleTime.slotsOf(schedule.timeSlots),
                PersonalEventStore.MAX_PER_SCHEDULE
            )
            PersonalEventStore.putAll(schedule.id, events.items)
            val leaves = ScheduleBackup.restoreLeaves(backup, LeaveStore.list(), LeaveStore.MAX_LEAVES)
            LeaveStore.addAll(leaves.items)
            ScheduleBackup.Restored(schedule, restored.skipped + extras.skipped + events.skipped + leaves.skipped)
        }
    }

    suspend fun previewShareCode(code: String): SharePreview {
        requireOnlineSharing()
        val r = request("POST", "/api/v1/share/preview", JSONObject().put("code", code))
        val preview = SharePreview.fromJson(r.optJSONObject("schedule") ?: JSONObject())
        // 服务端认为已加入/已拥有，但本机没有可用副本（例如已在本机移除、退出请求还没同步上去）：
        // 此时「打开课表」会指向不存在的课表而回退到别的课表，必须按未加入处理，走一次加入把副本落回本机。
        val present = withContext(Dispatchers.IO) { hasLocalCopy(preview.id) }
        return if ((preview.joined || preview.owned) && !present) {
            preview.copy(joined = false, owned = false)
        } else preview
    }

    /** 本机是否有指向该远端课表、且没有待删除/待退出的副本。 */
    private fun hasLocalCopy(remoteId: String): Boolean {
        val record = ScheduleSyncStore.findByRemoteId(remoteId)
        if (record != null) {
            return record.pendingAction == null && LocalScheduleStore.getScheduleOrNull(record.localId) != null
        }
        return LocalScheduleStore.getScheduleOrNull(remoteId) != null
    }

    suspend fun joinShareCode(code: String): Schedule {
        requireOnlineSharing()
        val r = request("POST", "/api/v1/share/join", JSONObject().put("code", code))
        val remote = Schedule.fromJson(r.optJSONObject("schedule") ?: JSONObject())
        return withContext(Dispatchers.IO) {
            // 已有指向同一远端课表的本地副本（例如自己分享过这份课表）时，
            // 更新原副本而不是再添加一份，避免课表库出现两张相同的课表。
            val existing = ScheduleSyncStore.findByRemoteId(remote.id)
            val localId = existing?.localId
                ?.takeIf { LocalScheduleStore.getScheduleOrNull(it) != null }
                ?: remote.id
            LocalScheduleStore.putRemoteSchedule(remote, localId)
            ScheduleSyncStore.link(localId, remote.id, remote.revision)
            remote.copy(id = localId)
        }
    }

    suspend fun rotateShareCode(id: String): String {
        requireOnlineSharing()
        val record = withContext(Dispatchers.IO) { ScheduleSyncStore.get(id) }
            ?: throw ApiException("请先联网发布这份课表")
        val r = request("POST", "/api/v1/schedules/${enc(record.remoteId)}/share-code")
        val code = r.optString("shareCode")
        withContext(Dispatchers.IO) {
            LocalScheduleStore.getScheduleOrNull(id)?.let { LocalScheduleStore.putSchedule(it.copy(shareCode = code)) }
        }
        return code
    }

    suspend fun leaveSchedule(id: String) {
        migrateReadOnlyCache()
        withContext(Dispatchers.IO) {
            val schedule = LocalScheduleStore.getScheduleOrNull(id)
            val record = syncRecordFor(schedule)
            LocalScheduleStore.deleteSchedule(id)
            PersonalEventStore.removeSchedule(id)
            ExtraCourseStore.removeSchedule(id)
            when {
                record == null -> Unit
                // 服务端已经没有这份课表（或已不是成员）：退出请求没有意义，直接丢掉映射，
                // 不留一条注定失败的待同步写入。
                record.remoteGone != null -> {
                    ScheduleSyncStore.remove(record.localId)
                    SyncLog.log("移除已失效的订阅", "local=${record.localId} remote=${record.remoteId} gone=${record.remoteGone}")
                }
                else -> ScheduleSyncStore.markPending(record, ScheduleSyncStore.PendingAction.LEAVE)
            }
        }
    }

    suspend fun deleteSchedule(id: String) {
        migrateReadOnlyCache()
        withContext(Dispatchers.IO) {
            val schedule = LocalScheduleStore.getScheduleOrNull(id)
            val record = syncRecordFor(schedule)
            LocalScheduleStore.deleteSchedule(id)
            PersonalEventStore.removeSchedule(id)
            ExtraCourseStore.removeSchedule(id)
            if (record != null) ScheduleSyncStore.markPending(record, ScheduleSyncStore.PendingAction.DELETE)
        }
    }

    suspend fun deleteAccount() {
        withContext(Dispatchers.IO) {
            LocalScheduleStore.deleteAll()
            PersonalEventStore.clear()
            ExtraCourseStore.clear()
            LeaveStore.clear()
        }
        if (!isLocalMode) {
            // 删除本机数据绝不依赖网络；服务端删除只做短时尽力尝试。
            withTimeoutOrNull(2_000) { runCatching { request("DELETE", "/api/v1/me") } }
        }
        withContext(Dispatchers.IO) {
            ScheduleSyncStore.clear()
            CoupleStore.clear()
            ScheduleCache.clear()
            cacheMigrated = true
            Prefs.clearAllIdentityAndData()
        }
    }

    /** 上报教务导入诊断日志，返回后端生成的唯一编号（用户可凭此编号反馈或随时删除）。 */
    suspend fun uploadImportDiagnostic(payload: JSONObject): EamsImportLog.UploadedRecord {
        if (isLocalMode) throw ApiException("未配置数据服务，请改用「导出日志文件」")
        val response = request("POST", "/api/v1/diagnostics/eams-import", payload)
        val diag = response.optJSONObject("diagnostic") ?: JSONObject()
        val id = diag.optString("id")
        if (id.isBlank()) throw ApiException("上报失败，未返回日志编号")
        val record = EamsImportLog.UploadedRecord(
            id = id,
            createdAt = diag.optString("createdAt"),
            errorMessage = payload.optString("errorMessage")
        )
        withContext(Dispatchers.IO) { EamsImportLog.saveUploaded(record) }
        return record
    }

    /** 删除本人之前上报的教务导入诊断日志（云端不存在时也视为已删除）。 */
    suspend fun deleteImportDiagnostic(id: String) {
        if (isLocalMode) throw ApiException("未配置数据服务，无法删除云端日志")
        requestIgnoringNotFound("DELETE", "/api/v1/diagnostics/eams-import/${enc(id)}")
        withContext(Dispatchers.IO) { EamsImportLog.removeUploaded(id) }
    }

    /** 分享页调用：首次分享会发布本机课表，之后先同步本机修改再显示分享码。 */
    suspend fun prepareShare(localId: String): Schedule = syncMutex.withLock {
        requireOnlineSharing()
        migrateReadOnlyCache()
        publishLocked(localId)
    }

    /**
     * 首次发布本机课表，已发布的先推送本机修改、再拉回最新；调用方必须已持有 [syncMutex]。
     * 分享页和情侣同步（当前课表只在本机时自动上传，TA 才看得到）共用。
     */
    private suspend fun publishLocked(localId: String): Schedule {
        val local = withContext(Dispatchers.IO) { LocalScheduleStore.getSchedule(localId) }
        if (!local.isOwner) throw ApiException("只有课表发布者可以分享")
        var record = withContext(Dispatchers.IO) { ScheduleSyncStore.get(localId) }
        if (record == null) {
            val created = scheduleFrom(
                request("POST", "/api/v1/schedules", local.toParsedSchedule().toJson())
            )
            val hasPostCreateData = local.adjustments.isNotEmpty() ||
                local.holidays.isNotEmpty() || local.makeups.isNotEmpty() || local.courseColors.isNotEmpty()
            withContext(Dispatchers.IO) {
                ScheduleSyncStore.link(
                    localId,
                    created.id,
                    created.revision,
                    dirty = hasPostCreateData
                )
            }
            record = withContext(Dispatchers.IO) { ScheduleSyncStore.get(localId) }
            if (!hasPostCreateData) {
                return storeRemote(created, localId, expectedLocal = local)
            }
        }
        val linked = requireNotNull(record)
        return if (linked.dirty) syncOwner(localId, linked)
        else {
            val remote = scheduleFrom(request("GET", "/api/v1/schedules/${enc(linked.remoteId)}"))
            storeRemote(remote, localId)
        }
    }

    /**
     * 尝试同步，不成功只更新状态并返回 false；调用方已经在使用本机数据，不能转入错误页。
     */
    suspend fun syncSchedules(): Boolean {
        if (isLocalMode) return false
        migrateReadOnlyCache()
        return syncMutex.withLock {
            lastReadWasOffline = false
            try {
                val pendingError = processPendingWrites()
                // 必须在拉列表之前取快照：拉取期间新加入的课表不在快照里，不会被误清理。
                val knownBefore = withContext(Dispatchers.IO) { ScheduleSyncStore.all() }
                val response = request("GET", "/api/v1/schedules")
                val array = response.optJSONArray("schedules")
                val summaries = (0 until (array?.length() ?: 0)).map {
                    Schedule.fromJson(array?.optJSONObject(it) ?: JSONObject())
                }
                withContext(Dispatchers.IO) { ScheduleCache.putList(summaries) }
                detectRemovedSubscriptions(knownBefore, summaries.map { it.id }.toSet())
                for (summary in summaries) {
                    val record = withContext(Dispatchers.IO) { ScheduleSyncStore.findByRemoteId(summary.id) }
                    if (record?.dirty == true || record?.pendingAction != null) continue
                    // 版本号没变、本机副本也在：不必每次都把整份课表重拉一遍
                    val unchanged = record != null && record.remoteRevision == summary.revision &&
                        withContext(Dispatchers.IO) { LocalScheduleStore.getScheduleOrNull(record.localId) != null }
                    if (unchanged) continue
                    val remote = scheduleFrom(request("GET", "/api/v1/schedules/${enc(summary.id)}"))
                    storeRemote(remote, record?.localId ?: remote.id)
                }
                // 情侣数据出错不影响课表同步本身；网络断了照常按离线处理
                try {
                    syncCoupleLocked()
                } catch (error: Exception) {
                    if (error is ApiException && error.networkFailure) throw error
                    SyncLog.log("情侣同步失败", "${error.message} | ${errorDetail(error)}")
                }
                if (pendingError != null) throw pendingError
                lastSyncError = null
                true
            } catch (error: Exception) {
                lastReadWasOffline = error is ApiException && error.networkFailure
                SyncLog.log("同步失败", "${error.message} | ${errorDetail(error)}")
                // 网络不通是常态（离线可用），不算需要提示的失败，保留上一次的失败原因。
                if (!lastReadWasOffline) {
                    lastSyncError = if (error is SyncPushException) error.message
                    else "同步失败：${error.message?.takeIf { it.isNotBlank() } ?: "未知错误"}"
                }
                false
            }
        }
    }

    fun isShared(id: String): Boolean = ScheduleSyncStore.get(id) != null

    fun isSyncPending(id: String): Boolean = ScheduleSyncStore.get(id)?.let {
        it.dirty || it.pendingAction != null
    } == true

    /** 这份本机课表最近一次推送失败的原因；没有失败返回 null。 */
    fun syncError(id: String): String? = ScheduleSyncStore.get(id)?.lastError

    /** 这份本机课表在服务端是否已失效（发布者删除 / 已不是成员）；正常返回 null。 */
    fun remoteGone(id: String): ScheduleSyncStore.RemoteGone? = ScheduleSyncStore.get(id)?.remoteGone

    /** 失效且用户尚未在课表页表态过（需要弹窗询问是否移除）。 */
    fun needsGonePrompt(id: String): Boolean =
        ScheduleSyncStore.get(id)?.let { it.remoteGone != null && !it.goneAcknowledged } == true

    /** 用户选择「暂不移除」：之后不再弹窗追问，课表库里的标识仍保留。 */
    fun acknowledgeGone(id: String) = ScheduleSyncStore.acknowledgeGone(id)

    @Volatile private var reportedSyncError: String? = null

    /**
     * 最近一次同步失败的原因，同一原因只返回一次：同步在每次进入页面时都会跑，
     * 失败原因不变就不重复打扰用户（课表库卡片上仍会持续显示）。
     */
    fun takeNewSyncError(): String? {
        val error = lastSyncError ?: run { reportedSyncError = null; return null }
        if (error == reportedSyncError) return null
        reportedSyncError = error
        return error
    }

    // ===== 情侣课表 =====

    /** 本机记住的绑定状态（叠加了还没推送上去的名字/颜色修改）；本机模式下恒为未绑定。 */
    fun coupleState(): CoupleState = if (isLocalMode) CoupleState.UNBOUND else CoupleStore.effectiveState()

    /** 对方当前课表的本机缓存（离线也能看）；没有绑定或对方还没有课表时为 null。 */
    fun partnerSchedule(): Schedule? = if (isLocalMode) null else CoupleStore.snapshot().partnerSchedule

    /** 最近一次成功从服务端拉到情侣状态的时间（毫秒），0 表示从没成功过。 */
    fun coupleSyncedAt(): Long = CoupleStore.snapshot().syncedAt

    suspend fun createCoupleInvite(): CoupleInvite {
        requireOnlineSharing()
        val json = request("POST", "/api/v1/couple/invites").optJSONObject("invite") ?: JSONObject()
        val invite = CoupleInvite(json.optString("code"), json.optString("expiresAt"))
        if (invite.code.isBlank()) throw ApiException("邀请码生成失败，请稍后重试")
        withContext(Dispatchers.IO) { CoupleStore.saveState(CoupleState(bound = false, invite = invite)) }
        return invite
    }

    /** 接受邀请：绑定成功后立刻上报当前课表、拉取对方课表（失败也不影响绑定本身）。 */
    suspend fun acceptCoupleInvite(code: String): CoupleState {
        requireOnlineSharing()
        val state = coupleFrom(request("POST", "/api/v1/couple/accept", JSONObject().put("code", code)))
        withContext(Dispatchers.IO) { CoupleStore.saveState(state) }
        syncCoupleNow()
        return coupleState()
    }

    /** 解绑必须联网：双方要立刻读不到对方，不能只在本机假装解除。 */
    suspend fun unbindCouple() {
        requireOnlineSharing()
        requestIgnoringNotFound("DELETE", "/api/v1/couple")
        withContext(Dispatchers.IO) { CoupleStore.clear() }
        SyncLog.log("已解除情侣绑定", "")
    }

    /**
     * 改名字或颜色（[who] = "me" / "partner"，双方都能改双方）。本机立即生效，随后尽力推送；
     * 断网时留作待推送，下次同步再发。改的是自己的，顺带记为「已看过」，不会提示自己。
     */
    suspend fun updateCoupleMember(who: String, nickname: String?, color: String?) {
        withContext(Dispatchers.IO) {
            CoupleStore.putPendingProfile(who, nickname, color)
            if (who == "me") CoupleStore.effectiveState().me?.let { CoupleStore.markSeen(it.nickname, it.color) }
        }
        syncCoupleNow()
    }

    /** 「TA 把你的名字改成了…」提示；没有需要提示的修改时为 null。 */
    fun coupleNoticeText(): String? {
        if (isLocalMode) return null
        val snapshot = CoupleStore.snapshot()
        return CoupleNotice.text(CoupleStore.effectiveState(), snapshot.seenNickname, snapshot.seenColor)
    }

    /** 「TA 改了你的名字」提示关掉后调用。 */
    fun markCoupleNoticeSeen() {
        CoupleStore.effectiveState().me?.let { CoupleStore.markSeen(it.nickname, it.color) }
    }

    /** 只同步情侣数据：「我们」页定时刷新、改名后推送用。不成功只返回 false。 */
    suspend fun syncCoupleNow(): Boolean {
        if (isLocalMode) return false
        return syncMutex.withLock {
            try {
                syncCoupleLocked()
                true
            } catch (error: Exception) {
                SyncLog.log("情侣同步失败", "${error.message} | ${errorDetail(error)}")
                false
            }
        }
    }

    /**
     * 情侣同步的全部步骤，调用方必须已持有 [syncMutex]：
     * 推送名字/颜色修改 → 上报当前课表（只在本机的先自动上传）→ 拉最新状态 → 对方课表版本变了才重拉。
     * 没绑定也没发出邀请时什么都不做：接受邀请会直接拿到结果，不必每次同步都问服务端。
     */
    private suspend fun syncCoupleLocked() {
        val snapshot = withContext(Dispatchers.IO) { CoupleStore.snapshot() }
        val known = snapshot.state
        if (!known.bound && known.invite == null) return

        var latest: CoupleState? = null
        for ((who, pending) in snapshot.pendingProfiles) {
            val body = JSONObject()
            pending.nickname?.let { body.put("nickname", it) }
            pending.color?.let { body.put("color", it) }
            try {
                latest = coupleFrom(request("PUT", "/api/v1/couple/members/${enc(who)}", body))
                withContext(Dispatchers.IO) { CoupleStore.removePendingProfile(who, pending) }
            } catch (error: ApiException) {
                if (error.networkFailure) throw error
                // 404 已不在绑定里、400 值不合法：重试也不会成功，丢掉这条修改
                if (error.status == 404 || error.status == 400) {
                    withContext(Dispatchers.IO) { CoupleStore.removePendingProfile(who, pending) }
                }
                SyncLog.log("情侣名字颜色推送失败", "who=$who ${errorDetail(error)}")
            }
        }

        if (known.bound) {
            val target = coupleScheduleTarget()
            val reported = (latest ?: known).myCurrentScheduleId
            if (target.resolved && target.remoteId != reported) {
                try {
                    latest = coupleFrom(
                        request(
                            "PUT",
                            "/api/v1/couple/current-schedule",
                            JSONObject().put("scheduleId", target.remoteId ?: JSONObject.NULL)
                        )
                    )
                    SyncLog.log("已上报当前课表给 TA", "remote=${target.remoteId}")
                } catch (error: ApiException) {
                    if (error.networkFailure) throw error
                    SyncLog.log("上报当前课表失败", errorDetail(error))
                }
            }
        }

        val state = latest ?: coupleFrom(request("GET", "/api/v1/couple"))
        var partner = snapshot.partnerSchedule
        val ref = state.partnerSchedule
        if (!state.bound || ref == null) {
            partner = null
        } else if (partner == null || partner.id != ref.id || partner.revision != ref.revision) {
            partner = try {
                scheduleFrom(request("GET", "/api/v1/couple/partner-schedule"))
            } catch (error: ApiException) {
                if (error.networkFailure) throw error
                SyncLog.log("拉取 TA 的课表失败", errorDetail(error))
                if (error.status == 404) null else partner
            }
        }
        withContext(Dispatchers.IO) { CoupleStore.saveSynced(state, partner, System.currentTimeMillis()) }
    }

    private data class CoupleScheduleTarget(val resolved: Boolean, val remoteId: String?)

    /**
     * TA 应该看到的课表 = 我的当前课表（自己发布的或加入的）在服务端的 id。
     * 只在本机的课表先自动上传；上传失败时 resolved = false，这次先不上报，下次同步再试。
     */
    private suspend fun coupleScheduleTarget(): CoupleScheduleTarget {
        val activeId = Prefs.activeScheduleId
        val local = withContext(Dispatchers.IO) {
            activeId.takeIf { it.isNotBlank() }?.let(LocalScheduleStore::getScheduleOrNull)
        } ?: return CoupleScheduleTarget(true, null)
        val record = withContext(Dispatchers.IO) { syncRecordFor(local) }
        if (record != null) {
            if (record.pendingAction != null || record.remoteGone != null) return CoupleScheduleTarget(true, null)
            return CoupleScheduleTarget(true, record.remoteId)
        }
        if (!local.isOwner) return CoupleScheduleTarget(false, null)
        return try {
            publishLocked(local.id)
            val linked = withContext(Dispatchers.IO) { ScheduleSyncStore.get(local.id) }
            SyncLog.log("当前课表只在本机，已自动上传给 TA 看", "local=${local.id} remote=${linked?.remoteId}")
            CoupleScheduleTarget(linked != null, linked?.remoteId)
        } catch (error: ApiException) {
            if (error.networkFailure) throw error
            SyncLog.log("自动上传当前课表失败", errorDetail(error))
            CoupleScheduleTarget(false, null)
        }
    }

    private fun coupleFrom(response: JSONObject): CoupleState =
        CoupleState.fromJson(response.optJSONObject("couple") ?: JSONObject())

    // ===== 网络与鉴权 =====

    private fun requireOnlineSharing() {
        if (isLocalMode) throw ApiException("分享与加入课表需要先配置数据服务")
    }

    suspend fun saveAdjustment(
        scheduleId: String,
        draft: CourseAdjustmentDraft,
        adjustmentId: String? = null,
        expectedRevision: Int
    ): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = LocalScheduleStore.getSchedule(scheduleId)
            val saved = LocalScheduleStore.saveAdjustment(scheduleId, draft, adjustmentId, expectedRevision)
            markDirtyIfShared(before)
            saved
        }
    }

    suspend fun deleteAdjustment(scheduleId: String, adjustmentId: String, expectedRevision: Int): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = LocalScheduleStore.getSchedule(scheduleId)
            val saved = LocalScheduleStore.deleteAdjustment(scheduleId, adjustmentId, expectedRevision)
            markDirtyIfShared(before)
            saved
        }
    }

    suspend fun saveHoliday(scheduleId: String, draft: DayHolidayDraft, expectedRevision: Int): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = LocalScheduleStore.getSchedule(scheduleId)
            val saved = LocalScheduleStore.saveHoliday(scheduleId, draft, expectedRevision)
            markDirtyIfShared(before)
            saved
        }
    }

    suspend fun editCalendar(scheduleId: String, edit: com.zhusijiao.app.domain.CalendarEdit, expectedRevision: Int): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = LocalScheduleStore.getSchedule(scheduleId)
            val saved = LocalScheduleStore.editCalendar(scheduleId, edit, expectedRevision)
            markDirtyIfShared(before)
            saved
        }
    }

    suspend fun deleteHoliday(scheduleId: String, holidayId: String, expectedRevision: Int): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = LocalScheduleStore.getSchedule(scheduleId)
            val saved = LocalScheduleStore.deleteHoliday(scheduleId, holidayId, expectedRevision)
            markDirtyIfShared(before)
            saved
        }
    }

    suspend fun saveHolidays(scheduleId: String, drafts: List<DayHolidayDraft>, expectedRevision: Int): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = LocalScheduleStore.getSchedule(scheduleId)
            val saved = LocalScheduleStore.saveHolidays(scheduleId, drafts, expectedRevision)
            markDirtyIfShared(before)
            saved
        }
    }

    suspend fun saveMakeup(scheduleId: String, draft: DayMakeupDraft, expectedRevision: Int): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = LocalScheduleStore.getSchedule(scheduleId)
            val saved = LocalScheduleStore.saveMakeup(scheduleId, draft, expectedRevision)
            markDirtyIfShared(before)
            saved
        }
    }

    suspend fun setCourseColors(
        scheduleId: String,
        colors: Map<String, String>,
        expectedRevision: Int
    ): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = LocalScheduleStore.getSchedule(scheduleId)
            val saved = LocalScheduleStore.setCourseColors(scheduleId, colors, expectedRevision)
            markDirtyIfShared(before)
            saved
        }
    }

    suspend fun deleteMakeup(scheduleId: String, makeupId: String, expectedRevision: Int): Schedule {
        migrateReadOnlyCache()
        return withContext(Dispatchers.IO) {
            val before = LocalScheduleStore.getSchedule(scheduleId)
            val saved = LocalScheduleStore.deleteMakeup(scheduleId, makeupId, expectedRevision)
            markDirtyIfShared(before)
            saved
        }
    }

    /**
     * 逐条推送本机待同步写入。每条记录互不影响：某一条失败（如发布者的课表版本冲突）
     * 不能卡住其余记录，否则「退出课表」会永远发不出去、订阅的课表也再也刷新不了。
     * 返回第一条失败的异常，由调用方在拉取完远端数据后再上报。
     */
    private suspend fun processPendingWrites(): Exception? {
        var firstError: Exception? = null
        for (record in withContext(Dispatchers.IO) { ScheduleSyncStore.all() }) {
            try {
                when (record.pendingAction) {
                    ScheduleSyncStore.PendingAction.DELETE -> {
                        requestIgnoringNotFound("DELETE", "/api/v1/schedules/${enc(record.remoteId)}")
                        withContext(Dispatchers.IO) { ScheduleSyncStore.remove(record.localId) }
                        SyncLog.log("已推送删除", "remote=${record.remoteId}")
                    }
                    ScheduleSyncStore.PendingAction.LEAVE -> {
                        requestIgnoringNotFound("DELETE", "/api/v1/schedules/${enc(record.remoteId)}/membership")
                        withContext(Dispatchers.IO) { ScheduleSyncStore.remove(record.localId) }
                        SyncLog.log("已推送退出", "remote=${record.remoteId}")
                    }
                    null -> if (record.dirty) syncOwner(record.localId, record)
                }
            } catch (error: Exception) {
                if (error is ApiException && error.networkFailure) throw error
                val reason = describePushError(error, record)
                withContext(Dispatchers.IO) { ScheduleSyncStore.setError(record.localId, reason) }
                SyncLog.log(
                    "推送失败",
                    "local=${record.localId} remote=${record.remoteId} action=${record.pendingAction ?: "修改"} " +
                        "rev=${record.remoteRevision} reason=$reason | ${errorDetail(error)}"
                )
                if (firstError == null) {
                    val name = withContext(Dispatchers.IO) { LocalScheduleStore.getScheduleOrNull(record.localId)?.name }
                    firstError = SyncPushException(if (name != null) "「$name」同步失败：$reason" else "同步失败：$reason")
                }
            }
        }
        return firstError
    }

    /** 把推送失败翻译成用户能看懂的原因。服务端文案是面向手动操作写的，自动同步场景需要换个说法。 */
    private fun describePushError(error: Exception, record: ScheduleSyncStore.Record): String {
        val status = (error as? ApiException)?.status ?: 0
        return when {
            record.pendingAction == null && status == 404 -> "云端已找不到这份课表，本机修改无法上传"
            record.pendingAction == null && status == 409 -> "云端版本和本机不一致，本机修改暂未上传"
            status == 401 || status == 403 -> "登录状态失效，请稍后重试"
            status >= 500 -> "服务器暂时出错，稍后会自动重试"
            else -> error.message?.takeIf { it.isNotBlank() } ?: "未知错误"
        }
    }

    /**
     * 找出服务端列表里已经没有的订阅课表，并**只做标记**，由用户决定是否移除。
     *
     * 防误判：
     * - 只看拉列表前的快照，拉取期间新加入的课表不会被当成「消失」；
     * - 列表缺项不直接下结论，逐个调用状态接口确认：课表不存在才算「发布者已删除」，
     *   课表还在但不是成员算「已不在同步名单」；接口出错、旧服务端没有该接口、
     *   或状态显示仍是成员（与列表矛盾）时一律不标记，下次同步再看；
     * - 发布者自己的本机课表是权威数据，从不标记；有待推送写入的也跳过。
     * 课表重新出现在列表里时 link() 会生成新记录，标记自然清除。
     */
    private suspend fun detectRemovedSubscriptions(knownBefore: List<ScheduleSyncStore.Record>, remoteIds: Set<String>) {
        for (record in knownBefore) {
            if (record.remoteId in remoteIds || record.dirty || record.pendingAction != null) continue
            if (record.remoteGone != null) continue
            val local = withContext(Dispatchers.IO) { LocalScheduleStore.getScheduleOrNull(record.localId) }
            if (local == null) {
                // 本机副本已不在、也没有待推送动作：只剩一条无用映射，清掉即可
                withContext(Dispatchers.IO) { ScheduleSyncStore.remove(record.localId) }
                SyncLog.log("清理无副本的同步映射", "local=${record.localId} remote=${record.remoteId}")
                continue
            }
            if (local.isOwner) continue
            val status = try {
                request("GET", "/api/v1/schedules/${enc(record.remoteId)}/status").optJSONObject("status")
            } catch (error: Exception) {
                if (error is ApiException && error.networkFailure) throw error
                SyncLog.log("订阅课表不在列表中，状态未能确认，暂不标记", "remote=${record.remoteId} | ${errorDetail(error)}")
                continue
            }
            if (status == null || !status.has("exists")) {
                SyncLog.log("状态接口返回异常，暂不标记", "remote=${record.remoteId}")
                continue
            }
            val gone = when {
                !status.optBoolean("exists") -> ScheduleSyncStore.RemoteGone.DELETED
                !status.optBoolean("member") -> ScheduleSyncStore.RemoteGone.NOT_MEMBER
                else -> null
            }
            if (gone == null) {
                SyncLog.log("订阅课表不在列表中但状态显示仍是成员，暂不标记", "remote=${record.remoteId} status=$status")
                continue
            }
            withContext(Dispatchers.IO) { ScheduleSyncStore.markGone(record.localId, gone) }
            SyncLog.log("标记订阅课表失效", "local=${record.localId} remote=${record.remoteId} name=${local.name} gone=$gone")
        }
    }

    /** 删除/退出类请求：服务端已经不存在（404）说明目标状态已达成，按成功处理。 */
    private suspend fun requestIgnoringNotFound(method: String, path: String) {
        try {
            request(method, path)
        } catch (error: ApiException) {
            if (error.status != 404) throw error
            SyncLog.log("目标已不存在，按成功处理", error.detail.orEmpty())
        }
    }

    /** 诊断日志里的原始错误：接口错误给请求与响应，其他异常给类型和前几帧调用栈。 */
    private fun errorDetail(error: Throwable): String =
        (error as? ApiException)?.detail ?: buildString {
            append(error.javaClass.name).append(": ").append(error.message)
            error.stackTrace.take(4).forEach { append(" @ ").append(it.toString()) }
        }

    private suspend fun syncOwner(localId: String, record: ScheduleSyncStore.Record): Schedule {
        val local = withContext(Dispatchers.IO) { LocalScheduleStore.getSchedule(localId) }
        var remote = scheduleFrom(
            request(
                "PUT",
                "/api/v1/schedules/${enc(record.remoteId)}",
                local.toParsedSchedule().toJson().put("_expectedRevision", record.remoteRevision)
            )
        )
        withContext(Dispatchers.IO) {
            ScheduleSyncStore.updateRemoteRevision(localId, remote.revision, dirty = true)
        }
        for (adjustment in local.adjustments) {
            remote = scheduleFrom(
                request(
                    "POST",
                    "/api/v1/schedules/${enc(record.remoteId)}/adjustments",
                    CourseAdjustmentDraft.from(adjustment).toJson().put("_expectedRevision", remote.revision)
                )
            )
            withContext(Dispatchers.IO) {
                ScheduleSyncStore.updateRemoteRevision(localId, remote.revision, dirty = true)
            }
        }
        for (holiday in local.holidays) {
            remote = scheduleFrom(
                request(
                    "POST",
                    "/api/v1/schedules/${enc(record.remoteId)}/holidays",
                    DayHolidayDraft(holiday.week, holiday.day).toJson()
                        .put("_expectedRevision", remote.revision)
                )
            )
            withContext(Dispatchers.IO) {
                ScheduleSyncStore.updateRemoteRevision(localId, remote.revision, dirty = true)
            }
        }
        for (makeup in local.makeups) {
            remote = scheduleFrom(
                request(
                    "POST",
                    "/api/v1/schedules/${enc(record.remoteId)}/makeups",
                    DayMakeupDraft(
                        makeup.sourceWeek, makeup.sourceDay, makeup.targetWeek, makeup.targetDay
                    ).toJson().put("_expectedRevision", remote.revision)
                )
            )
            withContext(Dispatchers.IO) {
                ScheduleSyncStore.updateRemoteRevision(localId, remote.revision, dirty = true)
            }
        }
        remote = scheduleFrom(
            request(
                "PUT",
                "/api/v1/schedules/${enc(record.remoteId)}/course-colors",
                JSONObject().put("colors", JSONObject(local.courseColors))
                    .put("_expectedRevision", remote.revision)
            )
        )
        withContext(Dispatchers.IO) {
            ScheduleSyncStore.updateRemoteRevision(localId, remote.revision, dirty = true)
        }
        return storeRemote(
            remote,
            localId,
            expectedLocal = local,
            completesDirtySync = true
        )
    }

    private suspend fun storeRemote(
        remote: Schedule,
        localId: String,
        expectedLocal: Schedule? = null,
        completesDirtySync: Boolean = false
    ): Schedule {
        val localized = remote.copy(id = localId)
        return withContext(Dispatchers.IO) {
            val current = LocalScheduleStore.getScheduleOrNull(localId)
            val record = ScheduleSyncStore.get(localId)
            val changedDuringSync = expectedLocal != null && current != null &&
                (current.revision != expectedLocal.revision || current.updatedAt != expectedLocal.updatedAt)
            val preserveLocal = record?.pendingAction != null || changedDuringSync ||
                (!completesDirtySync && record?.dirty == true)
            ScheduleCache.putDetail(remote)
            if (preserveLocal) {
                if (current == null) {
                    // 本地副本缺失时直接落地远端数据，避免留下幽灵同步记录导致课表看似消失。
                    LocalScheduleStore.putSchedule(localized)
                    ScheduleSyncStore.link(localId, remote.id, remote.revision)
                    return@withContext localized
                }
                if (record?.pendingAction == null) {
                    ScheduleSyncStore.link(localId, remote.id, remote.revision, dirty = true)
                }
                current
            } else {
                LocalScheduleStore.putSchedule(localized)
                ScheduleSyncStore.link(localId, remote.id, remote.revision)
                localized
            }
        }
    }

    private fun markDirtyIfShared(schedule: Schedule) {
        val record = syncRecordFor(schedule) ?: return
        ScheduleSyncStore.markDirty(schedule.id, record.remoteId, record.remoteRevision)
    }

    private fun syncRecordFor(schedule: Schedule?): ScheduleSyncStore.Record? {
        schedule ?: return null
        return ScheduleSyncStore.get(schedule.id)
            ?: schedule.id.takeUnless { it.startsWith("local-") }?.let {
                ScheduleSyncStore.Record(schedule.id, schedule.id, schedule.revision, dirty = false)
            }
    }

    private suspend fun migrateReadOnlyCache() {
        if (cacheMigrated) return
        migrationMutex.withLock {
            if (cacheMigrated) return@withLock
            withContext(Dispatchers.IO) {
                for (summary in ScheduleCache.list().orEmpty()) {
                    val detail = ScheduleCache.detail(summary.id) ?: continue
                    // 同一份远端课表可能已有本地副本（本地 id 与远端 id 不同）：
                    // 必须先查同步映射，否则冷启动会凭远端 id 重复落地一份，
                    // 导致课表库出现两张相同的课表。
                    val linked = ScheduleSyncStore.findByRemoteId(detail.id)
                    // 本机已删除/退出、等待同步到服务端的课表不能从旧缓存复活，
                    // 否则 link() 会抹掉待同步的删除/退出动作。
                    if (linked?.pendingAction != null) continue
                    val localId = linked?.localId ?: detail.id
                    if (LocalScheduleStore.getScheduleOrNull(localId) == null) {
                        LocalScheduleStore.putRemoteSchedule(detail, localId)
                        ScheduleSyncStore.link(localId, detail.id, detail.revision)
                    }
                }
                dedupeLinkedCopies()
            }
            cacheMigrated = true
        }
    }

    /**
     * 清理历史版本产生的重复课表：当多个本地副本指向同一个远端 id 时只保留一份
     * （优先保留当前课表），并同步修正当前课表指针。
     * 背景：旧版迁移逻辑会在冷启动后凭远端 id 重复落地副本，造成课表库出现两张
     * 相同的课表、当前标记来回跳，且删除任意一张都会误删云端共享课表。
     */
    private fun dedupeLinkedCopies() {
        val activeId = Prefs.activeScheduleId
        for (group in ScheduleSyncStore.all().groupBy { it.remoteId }.values) {
            if (group.size <= 1) continue
            val keep = group.firstOrNull { it.localId == activeId && LocalScheduleStore.getScheduleOrNull(it.localId) != null }
                ?: group.firstOrNull { LocalScheduleStore.getScheduleOrNull(it.localId) != null }
                ?: continue
            for (record in group) {
                if (record.localId == keep.localId) continue
                LocalScheduleStore.deleteSchedule(record.localId)
                ScheduleSyncStore.remove(record.localId)
                if (Prefs.activeScheduleId == record.localId) Prefs.activeScheduleId = keep.localId
            }
        }
    }

    private fun Schedule.toParsedSchedule() = ParsedSchedule(
        name = name,
        semesterStart = semesterStart,
        totalWeeks = totalWeeks,
        timeSlots = timeSlots,
        courses = courses,
        school = school
    )

    private fun scheduleFrom(response: JSONObject): Schedule =
        Schedule.fromJson(response.optJSONObject("schedule") ?: JSONObject())

    private fun enc(s: String) = Uri.encode(s)

    private suspend fun request(method: String, path: String, body: JSONObject? = null, retried: Boolean = false): JSONObject {
        val token = ensureToken()
        val (code, text) = call(method, path, body, token)
        if (code == 401 && !retried) {
            Prefs.removeToken()
            ensureToken(force = true)
            return request(method, path, body, true)
        }
        val json = parseOrEmpty(text)
        if (code !in 200..299) {
            throw ApiException(errorMessage(json, code), status = code, detail = "$method $path -> HTTP $code ${SyncLog.clip(text)}")
        }
        return json
    }

    private suspend fun ensureToken(force: Boolean = false): String {
        if (!force) Prefs.token?.let { return it }
        return login()
    }

    private suspend fun login(): String = loginMutex.withLock {
        Prefs.token?.let { return@withLock it }
        val path: String
        val body: JSONObject
        if (AppConfig.DEV_AUTH_OPENID.isNotBlank()) {
            path = "/api/v1/auth/dev"
            body = JSONObject().put("openid", AppConfig.DEV_AUTH_OPENID)
        } else {
            path = "/api/v1/auth/device"
            body = JSONObject().put("deviceId", Prefs.deviceId)
        }
        val (code, text) = call("POST", path, body, null)
        val json = parseOrEmpty(text)
        if (code !in 200..299) {
            throw ApiException(errorMessage(json, code, "登录失败"), status = code, detail = "POST $path -> HTTP $code ${SyncLog.clip(text)}")
        }
        val token = json.optString("token")
        if (token.isEmpty()) throw ApiException("登录失败")
        Prefs.token = token
        token
    }

    private suspend fun call(method: String, path: String, body: JSONObject?, token: String?): Pair<Int, String> =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(buildRequest(method, path, body, token))
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(
                        ApiException(
                            "网络连接失败，请检查网络或稍后重试",
                            networkFailure = true,
                            detail = "$method $path -> ${e.javaClass.simpleName}: ${e.message}"
                        )
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (continuation.isActive) continuation.resume(it.code to (it.body?.string() ?: ""))
                    }
                }
            })
        }

    private fun buildRequest(method: String, path: String, body: JSONObject?, token: String?): Request {
        val jsonStr = body?.toString()
        val builder = Request.Builder().url(AppConfig.apiBase + path)
        if (token != null) builder.header("Authorization", "Bearer $token")
        when (method.uppercase()) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "POST" -> builder.post((jsonStr ?: "{}").toRequestBody(JSON_MEDIA))
            "PUT" -> builder.put((jsonStr ?: "{}").toRequestBody(JSON_MEDIA))
            else -> builder.method(method.uppercase(), jsonStr?.toRequestBody(JSON_MEDIA))
        }
        return builder.build()
    }

    private fun parseOrEmpty(text: String): JSONObject =
        if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }.getOrDefault(JSONObject())

    private fun errorMessage(json: JSONObject, code: Int, fallback: String = "请求失败（$code）"): String {
        val msg = json.optJSONObject("error")?.optString("message")
        return if (!msg.isNullOrEmpty()) msg else fallback
    }
}
