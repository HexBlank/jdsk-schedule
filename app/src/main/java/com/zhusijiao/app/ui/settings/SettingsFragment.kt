package com.zhusijiao.app.ui.settings

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.zhusijiao.app.AppConfig
import com.zhusijiao.app.BuildConfig
import com.zhusijiao.app.MainActivity
import com.zhusijiao.app.R
import com.zhusijiao.app.data.ApiClient
import com.zhusijiao.app.data.AppUpdater
import com.zhusijiao.app.data.LeaveStore
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.data.UpdateCheck
import com.zhusijiao.app.databinding.FragmentSettingsBinding
import com.zhusijiao.app.domain.ServerAddress
import com.zhusijiao.app.domain.UpdateChannelOptions
import com.zhusijiao.app.reminder.ClassReminders
import com.zhusijiao.app.reminder.ReminderPermissions
import com.zhusijiao.app.ui.common.ActionSheet
import com.zhusijiao.app.ui.common.BottomNavView
import com.zhusijiao.app.ui.common.ChannelSheet
import com.zhusijiao.app.ui.common.ExportFlow
import com.zhusijiao.app.ui.common.LeaveFlow
import com.zhusijiao.app.ui.common.Refreshable
import com.zhusijiao.app.ui.common.ServerSheet
import com.zhusijiao.app.ui.common.SupportSheet
import com.zhusijiao.app.ui.couple.CoupleBindActivity
import com.zhusijiao.app.ui.eams.automation.EamsAutomation
import com.zhusijiao.app.ui.eams.automation.EamsAutomationSheet
import com.zhusijiao.app.ui.eams.automation.EamsCredentials
import com.zhusijiao.app.ui.eams.rooms.FreeRoomsActivity
import com.zhusijiao.app.ui.reminder.ClassReminderActivity
import com.zhusijiao.app.util.SyncLogClipboard
import com.zhusijiao.app.util.Ui
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebViewDatabase

/** 设置页。 */
class SettingsFragment : Fragment(), Refreshable {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private var eamsSheet: EamsAutomationSheet? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.header.setTitle(getString(R.string.settings_title))
        BottomNavView.padScrollContent(binding.scroll)
        bindStatus()
        bindAppearanceRow()
        bindReminderRow()
        bindLeaveRow()
        bindExportRow()
        bindUpdateSection()
        bindAdvancedRow()
        bindAvailability()
        binding.menuEamsAutomation.setOnClickListener {
            eamsSheet = EamsAutomationSheet(requireActivity(), viewLifecycleOwner.lifecycleScope).also { it.show() }
        }
        binding.menuFreeRooms.setOnClickListener { startActivity(Intent(requireContext(), FreeRoomsActivity::class.java)) }
        refreshFreeRoomsEntry()
        binding.settingsFooter.text = getString(R.string.settings_footer, BuildConfig.VERSION_NAME)
        binding.menuPrivacy.setOnClickListener {
            Ui.alert(requireContext(), getString(R.string.settings_privacy_title), getString(R.string.settings_privacy_content), getString(R.string.common_i_see))
        }
        binding.menuAbout.setOnClickListener {
            Ui.alert(requireContext(), getString(R.string.settings_about_title), getString(R.string.settings_about_content))
        }
        binding.menuQqGroup.setOnClickListener { copyQqGroupNumber() }
        binding.menuOpenSource.setOnClickListener { openProjectRepo() }
        binding.menuSupport.setOnClickListener { SupportSheet(requireContext()).show() }
        binding.menuDelete.setOnClickListener {
            val danger = ContextCompat.getColor(requireContext(), R.color.danger_confirm_alt)
            Ui.confirm(
                requireContext(),
                getString(R.string.settings_delete_title),
                getString(
                    if (ApiClient.isLocalMode) R.string.settings_delete_content_local
                    else R.string.settings_delete_content
                ),
                confirmText = getString(R.string.settings_delete_confirm),
                confirmColor = danger
            ) {
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        EamsAutomation.clearLocalSettings()
                        withContext(Dispatchers.IO) { EamsCredentials.delete() }
                        ApiClient.deleteAccount()
                        CookieManager.getInstance().removeAllCookies(null)
                        CookieManager.getInstance().flush()
                        WebStorage.getInstance().deleteAllData()
                        WebViewDatabase.getInstance(requireContext()).apply {
                            clearFormData()
                            clearHttpAuthUsernamePassword()
                        }
                        Ui.toastSuccess(requireContext(), getString(R.string.settings_delete_done))
                        (activity as? MainActivity)?.openLibraryTab()
                    } catch (e: Exception) {
                        Ui.toastError(requireContext(), e.message ?: getString(R.string.common_load_failed))
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        eamsSheet?.dismiss()
        eamsSheet = null
        leaveFlow.dismiss()
        exportFlow.dismiss()
        _binding = null
    }

    override fun refresh() {
        if (_binding != null) {
            bindStatus()
            bindReminderRow()
            bindLeaveRow()
            bindCoupleRow()
            bindAdvancedRow()
            bindAvailability()
            refreshFreeRoomsEntry()
        }
    }

    internal fun refreshFreeRoomsEntry() {
        val available = EamsAutomation.freeRoomsAvailable
        _binding?.menuFreeRooms?.isVisible = available
        _binding?.freeRoomsDivider?.isVisible = available
    }

    /**
     * 用不了的行直接置灰不可点，而不是点了再弹「为什么不行」：
     * 没有课表时的请假、导出；本机模式（没有数据服务）下的情侣课表、检查更新。
     */
    private fun bindAvailability() {
        val online = !ApiClient.isLocalMode
        setRowEnabled(binding.menuCouple, online)
        setRowEnabled(binding.updateCheckRow, online)
        viewLifecycleOwner.lifecycleScope.launch {
            val hasSchedule = withContext(Dispatchers.IO) { ClassReminders.currentSchedule() != null }
            if (_binding == null) return@launch
            setRowEnabled(binding.menuAppearance, hasSchedule)
            setRowEnabled(binding.menuLeave, hasSchedule)
            setRowEnabled(binding.menuExport, hasSchedule)
        }
    }

    /** 「课表外观」行：切到课表页并打开外观面板，边调边看真实课表。 */
    private fun bindAppearanceRow() {
        binding.menuAppearance.setOnClickListener {
            (activity as? MainActivity)?.openScheduleAppearance()
        }
    }

    private fun setRowEnabled(row: View, enabled: Boolean) {
        row.isEnabled = enabled
        row.alpha = if (enabled) 1f else 0.4f
    }

    /** 「上课提醒」行：值是提前量，关着就是「已关闭」，开着却没有通知权限时直接点明；点击进入提醒设置页。 */
    private fun bindReminderRow() {
        val settings = Prefs.classReminderSettings
        binding.reminderSub.text = when {
            !settings.enabled -> getString(R.string.reminder_settings_sub_off)
            !ReminderPermissions.notificationsAllowed(requireContext()) ->
                getString(R.string.reminder_settings_sub_no_notification)
            else -> getString(R.string.reminder_settings_sub_on, settings.leadMinutes)
        }
        binding.menuReminder.setOnClickListener {
            startActivity(Intent(requireContext(), ClassReminderActivity::class.java))
        }
    }

    private val leaveFlow = LeaveFlow(this) { bindLeaveRow() }

    /**
     * 「请假」行：有没结束的请假时值是条数，没有就空着；点击打开请假记录（按当前课表算涉及哪些课）。
     * 请假不是常用功能，所以记录放在设置里；给单节课请假在课程详情里更顺手。
     */
    private fun bindLeaveRow() {
        viewLifecycleOwner.lifecycleScope.launch {
            val leaves = withContext(Dispatchers.IO) { LeaveStore.list() }
            if (_binding == null) return@launch
            val now = System.currentTimeMillis()
            val active = leaves.count { (it.endAtMillis ?: 0L) > now }
            binding.leaveSub.text = if (active > 0) getString(R.string.settings_leave_sub_active, active) else ""
        }
        binding.menuLeave.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val (schedule, leaves) = withContext(Dispatchers.IO) {
                    ClassReminders.currentSchedule() to LeaveStore.list()
                }
                if (_binding == null || schedule == null) return@launch
                leaveFlow.showList(schedule, leaves)
            }
        }
    }

    /** 「情侣课表」行：已绑定时显示和谁绑定、点击切到「我们」页；未绑定时进入绑定页。 */
    private fun bindCoupleRow() {
        val state = ApiClient.coupleState()
        binding.coupleSub.text = if (state.bound) getString(R.string.settings_couple_sub_bound, state.partnerName) else ""
        binding.menuCouple.setOnClickListener {
            when {
                ApiClient.coupleState().bound -> (activity as? MainActivity)?.openCoupleTab()
                else -> startActivity(Intent(requireContext(), CoupleBindActivity::class.java))
            }
        }
    }

    private val exportFlow = ExportFlow(this)

    /** 「导出课表」行：导出当前课表（与课表页同一口径）；别的课表在课表库卡片上导出。 */
    private fun bindExportRow() {
        binding.menuExport.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val scheduleId = withContext(Dispatchers.IO) { ClassReminders.currentSchedule()?.id }
                if (_binding == null || scheduleId == null) return@launch
                exportFlow.show(scheduleId)
            }
        }
    }

    /** 「高级与诊断」行：收纳更新通道、服务器地址、复制同步日志三项技术排查项，主屏保持清爽。 */
    private fun bindAdvancedRow() {
        val override = Prefs.serverBaseUrlOverride
        binding.serverSub.text = if (override.isBlank()) {
            ServerAddress.labelOf(AppConfig.API_BASE_URL).ifBlank { getString(R.string.settings_status_local_mode) }
        } else {
            ServerAddress.labelOf(override.trimEnd('/'))
        }
        binding.menuAdvanced.setOnClickListener {
            val channelLabel = UpdateChannelOptions.builtIns(AppConfig.apiBase)
                .plus(Prefs.customUpdateChannels)
                .firstOrNull { it.id == Prefs.updateChannelId }?.label
                ?: getString(R.string.channel_stable)
            val actions = listOf(
                ActionSheet.Item("${getString(R.string.settings_channel_row)} · $channelLabel", R.drawable.ic_menu_channel) {
                    ChannelSheet(requireContext()) { bindAdvancedRow() }.show()
                },
                ActionSheet.Item("${getString(R.string.settings_server_row)} · ${binding.serverSub.text}", R.drawable.ic_tune) {
                    ServerSheet(requireContext()) {
                        bindStatus()
                        bindAdvancedRow()
                    }.show()
                },
                ActionSheet.Item(getString(R.string.settings_sync_log), R.drawable.ic_code, group = 1) {
                    SyncLogClipboard.copy(requireContext())
                }
            )
            ActionSheet(requireContext(), getString(R.string.settings_advanced_title), actions).show()
        }
    }

    private fun bindUpdateSection() {
        binding.updateCurrentVersion.text = getString(R.string.settings_update_current, BuildConfig.VERSION_NAME)
        binding.updateAutoToggle.setChecked(Prefs.autoUpdateCheck, animate = false)
        binding.updateAutoToggle.onCheckedChange = { checked -> Prefs.autoUpdateCheck = checked }
        binding.updateAutoRow.setOnClickListener { binding.updateAutoToggle.toggle() }
        binding.updateCheckRow.setOnClickListener { checkUpdateManually() }
    }

    /** 手动检查更新：有更新弹更新框，否则轻提示。 */
    private fun checkUpdateManually() {
        Ui.toastLoading(requireContext(), getString(R.string.update_checking))
        viewLifecycleOwner.lifecycleScope.launch {
            when (val result = AppUpdater.fetch()) {
                is UpdateCheck.Found ->
                    if (AppUpdater.isNewer(result.release)) {
                        (activity as? MainActivity)?.showUpdateDialog(result.release, recordDismiss = false)
                    } else {
                        Ui.toastSuccess(requireContext(), getString(R.string.update_latest_already))
                    }
                UpdateCheck.NoRelease -> Ui.toastSuccess(requireContext(), getString(R.string.update_latest_already))
                UpdateCheck.Failed -> Ui.toastError(requireContext(), getString(R.string.update_check_failed))
            }
        }
    }

    /** 复制 QQ 交流群号到剪贴板并轻提示。 */
    private fun copyQqGroupNumber() {
        val groupNumber = getString(R.string.settings_qq_group_number)
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("QQ群号", groupNumber))
        Ui.toastSuccess(requireContext(), getString(R.string.settings_qq_group_copied, groupNumber))
    }

    /** 用系统浏览器打开开源项目仓库主页。 */
    private fun openProjectRepo() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.settings_open_source_url)))
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Ui.toastError(requireContext(), getString(R.string.settings_open_source_failed))
        }
    }

    /** 服务器连接状态只用「服务器」行前的圆点表达：绿 = 已连接，灰 = 检测中 / 本机模式，红 = 连不上。 */
    private fun bindStatus() {
        val dot = binding.serverStatusDot
        dot.setBackgroundResource(R.drawable.sync_dot_gray)
        dot.contentDescription = getString(
            if (ApiClient.isLocalMode) R.string.settings_status_local_mode else R.string.settings_status_checking
        )
        if (ApiClient.isLocalMode) return
        viewLifecycleOwner.lifecycleScope.launch {
            val online = ApiClient.healthCheck()
            if (_binding == null) return@launch
            dot.setBackgroundResource(if (online) R.drawable.sync_dot_green else R.drawable.sync_dot_error)
            dot.contentDescription = getString(
                if (online) R.string.settings_status_online else R.string.settings_status_unavailable
            )
        }
    }
}
