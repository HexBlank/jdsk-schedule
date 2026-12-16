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
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebViewDatabase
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
import com.zhusijiao.app.ui.common.Motion
import com.zhusijiao.app.ui.common.Refreshable
import com.zhusijiao.app.ui.common.ServerSheet
import com.zhusijiao.app.ui.common.SupportSheet
import com.zhusijiao.app.ui.common.WidgetStyleSheet
import com.zhusijiao.app.ui.couple.CoupleBindActivity
import com.zhusijiao.app.ui.eams.automation.EamsAutomation
import com.zhusijiao.app.ui.eams.automation.EamsAutomationActivity
import com.zhusijiao.app.ui.eams.automation.EamsCredentials
import com.zhusijiao.app.ui.eams.rooms.FreeRoomsActivity
import com.zhusijiao.app.ui.reminder.ClassReminderActivity
import com.zhusijiao.app.util.SyncLogClipboard
import com.zhusijiao.app.util.Ui
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 设置页：顶部教务身份与同步卡 + FlClash 风格柔和分组列表。 */
class SettingsFragment : Fragment(), Refreshable {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.header.setTitle(getString(R.string.settings_title))
        BottomNavView.padScrollContent(binding.scroll)
        bindEamsProfileCard()
        bindStatus()
        bindAppearanceRow()
        bindWidgetStyleRow()
        bindReminderRow()
        bindLeaveRow()
        bindExportRow()
        bindUpdateSection()
        bindAdvancedRow()
        bindAvailability()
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
                        renderEamsProfileCard()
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
        leaveFlow.dismiss()
        exportFlow.dismiss()
        _binding = null
    }

    override fun refresh() {
        if (_binding != null) {
            renderEamsProfileCard()
            bindStatus()
            bindWidgetStyleRow()
            bindReminderRow()
            bindLeaveRow()
            bindCoupleRow()
            bindAdvancedRow()
            bindAvailability()
            refreshFreeRoomsEntry()
        }
    }

    /** 最顶栏教务账号卡片：像用户信息头卡一样呈现登录状态、姓名、学号与隐私隐藏开关。 */
    private fun bindEamsProfileCard() {
        binding.eamsProfileCard.setOnClickListener {
            startActivity(Intent(requireContext(), EamsAutomationActivity::class.java))
        }
        binding.eamsPrivacyBtn.setOnClickListener {
            EamsAutomation.hideStudentInfo = !EamsAutomation.hideStudentInfo
            animateProfilePrivacy()
        }
        renderEamsProfileCard()
    }

    private fun animateProfilePrivacy() {
        val b = _binding ?: return
        b.eamsPrivacyBtn.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        if (!Motion.enabled()) {
            renderEamsProfileCard()
            return
        }
        val hiding = EamsAutomation.hideStudentInfo
        val shift = (if (hiding) -6f else 6f) * resources.displayMetrics.density
        b.eamsPrivacyBtn.animate().cancel()
        b.eamsPrivacyBtn.scaleX = 0.82f
        b.eamsPrivacyBtn.scaleY = 0.82f
        b.eamsPrivacyBtn.animate().scaleX(1f).scaleY(1f).setDuration(220L).setInterpolator(Motion.EASE_OUT).start()

        b.eamsProfileTitle.animate().cancel()
        b.eamsProfileTitle.animate()
            .alpha(0f)
            .translationY(shift)
            .setDuration(110L)
            .setInterpolator(Motion.EASE_OUT)
            .withEndAction {
                val cur = _binding ?: return@withEndAction
                renderEamsProfileCard()
                cur.eamsProfileTitle.translationY = -shift
                cur.eamsProfileTitle.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(190L)
                    .setInterpolator(Motion.EASE_OUT)
                    .start()
                if (!hiding && cur.eamsProfileNumber.isVisible) {
                    cur.eamsProfileNumber.alpha = 0f
                    cur.eamsProfileNumber.translationX = -8f * resources.displayMetrics.density
                    cur.eamsProfileNumber.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(210L)
                        .setInterpolator(Motion.EASE_OUT)
                        .start()
                }
            }
            .start()
        if (hiding && b.eamsProfileNumber.isVisible) {
            b.eamsProfileNumber.animate().cancel()
            b.eamsProfileNumber.animate()
                .alpha(0f)
                .translationX(-8f * resources.displayMetrics.density)
                .setDuration(110L)
                .setInterpolator(Motion.EASE_OUT)
                .start()
        }
    }

    internal fun renderEamsProfileCard() {
        val b = _binding ?: return
        val ctx = context ?: return
        val hidden = EamsAutomation.hideStudentInfo
        val hasProfile = EamsAutomation.hasStudentProfile
        val loggedIn = EamsAutomation.loginState == EamsAutomation.LoginState.LOGGED_IN
        val needsLogin = EamsAutomation.loginState == EamsAutomation.LoginState.NEEDS_LOGIN
        val hasCreds = EamsCredentials.exists()

        // 开启隐藏时直接不显示姓名与学号（不打 * 码），仅保留干净的账号标题与登录状态胶囊
        b.eamsProfileTitle.text = when {
            hidden -> getString(R.string.eams_card_title_guest)
            hasProfile -> EamsAutomation.studentName.ifBlank { getString(R.string.eams_status_logged_in) }
            loggedIn -> getString(R.string.eams_status_logged_in)
            else -> getString(R.string.eams_card_title_guest)
        }

        val (badgeText, badgeBg, badgeFg) = when {
            needsLogin -> Triple(getString(R.string.eams_login_required), R.drawable.bg_pill_amber, R.color.pill_amber_fg)
            loggedIn && EamsAutomation.canLogIn -> Triple(getString(R.string.eams_status_auto_on), R.drawable.bg_pill_mint, R.color.pill_mint_fg)
            loggedIn -> Triple(getString(R.string.eams_status_logged_in), R.drawable.bg_pill_mint, R.color.pill_mint_fg)
            hasCreds && EamsAutomation.autoLogin -> Triple(getString(R.string.eams_status_auto_on), R.drawable.bg_pill_mint, R.color.pill_mint_fg)
            hasCreds -> Triple(getString(R.string.eams_status_saved_only), R.drawable.bg_icon_blue, R.color.pill_blue_fg)
            else -> Triple(getString(R.string.eams_status_not_logged_in), R.drawable.bg_pill_neutral, R.color.pill_neutral_fg)
        }
        b.eamsProfileBadge.text = badgeText
        b.eamsProfileBadge.setBackgroundResource(badgeBg)
        b.eamsProfileBadge.setTextColor(ContextCompat.getColor(ctx, badgeFg))

        b.eamsStatusDot.setBackgroundResource(
            when {
                needsLogin -> R.drawable.sync_dot_error
                loggedIn -> R.drawable.sync_dot_green
                else -> R.drawable.sync_dot_gray
            }
        )

        val rawNumber = EamsAutomation.studentNumber
        val showNumber = !hidden && rawNumber.isNotBlank()
        b.eamsProfileNumber.isVisible = showNumber
        if (showNumber) {
            b.eamsProfileNumber.text = rawNumber
            b.eamsProfileNumber.alpha = 1f
            b.eamsProfileNumber.translationX = 0f
        }

        b.eamsPrivacyBtn.isVisible = hasProfile
        b.eamsPrivacyBtn.setImageResource(if (hidden) R.drawable.ic_eye_off else R.drawable.ic_eye_open)
        b.eamsPrivacyBtn.contentDescription = getString(
            if (hidden) R.string.eams_show_info_desc else R.string.eams_hide_info_desc
        )
    }

    internal fun refreshFreeRoomsEntry() {
        val available = EamsAutomation.freeRoomsAvailable
        _binding?.menuFreeRooms?.isVisible = available
        _binding?.freeRoomsDivider?.isVisible = available
    }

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

    private fun bindAppearanceRow() {
        binding.menuAppearance.setOnClickListener {
            (activity as? MainActivity)?.openScheduleAppearance()
        }
    }

    private fun bindWidgetStyleRow() {
        binding.widgetStyleSub.text = getString(
            when (Prefs.widgetSurfaceStyle) {
                Prefs.WidgetSurfaceStyle.SOLID -> R.string.widget_style_solid
                Prefs.WidgetSurfaceStyle.FROSTED -> R.string.widget_style_frosted
                Prefs.WidgetSurfaceStyle.TRANSPARENT -> R.string.widget_style_transparent
            }
        )
        binding.menuWidgetStyle.setOnClickListener {
            WidgetStyleSheet(requireContext()) {
                if (_binding != null) bindWidgetStyleRow()
            }.show()
        }
    }

    private fun setRowEnabled(row: View, enabled: Boolean) {
        row.isEnabled = enabled
        row.alpha = if (enabled) 1f else 0.4f
    }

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

    private fun bindExportRow() {
        binding.menuExport.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val scheduleId = withContext(Dispatchers.IO) { ClassReminders.currentSchedule()?.id }
                if (_binding == null || scheduleId == null) return@launch
                exportFlow.show(scheduleId)
            }
        }
    }

    /** 「高级与诊断」行：ActionSheet 右侧独立值列，不使用「·」拼接。 */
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
                ActionSheet.Item(
                    label = getString(R.string.settings_channel_row),
                    icon = R.drawable.ic_menu_channel,
                    value = channelLabel
                ) {
                    ChannelSheet(requireContext()) { bindAdvancedRow() }.show()
                },
                ActionSheet.Item(
                    label = getString(R.string.settings_server_row),
                    icon = R.drawable.ic_tune,
                    value = binding.serverSub.text.toString()
                ) {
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

    private fun copyQqGroupNumber() {
        val groupNumber = getString(R.string.settings_qq_group_number)
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("QQ群号", groupNumber))
        Ui.toastSuccess(requireContext(), getString(R.string.settings_qq_group_copied, groupNumber))
    }

    private fun openProjectRepo() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.settings_open_source_url)))
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Ui.toastError(requireContext(), getString(R.string.settings_open_source_failed))
        }
    }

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
