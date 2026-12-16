package com.zhusijiao.app.ui.eams.automation

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.zhusijiao.app.R
import com.zhusijiao.app.databinding.ActivityEamsAutomationBinding
import com.zhusijiao.app.databinding.DialogEamsPasswordBinding
import com.zhusijiao.app.domain.DateUtils
import com.zhusijiao.app.ui.common.BaseActivity
import com.zhusijiao.app.ui.common.Motion
import com.zhusijiao.app.ui.common.SheetDialog
import com.zhusijiao.app.ui.common.SyncStatusIconView
import com.zhusijiao.app.ui.common.ToggleView
import com.zhusijiao.app.ui.eams.EamsWebActivity
import com.zhusijiao.app.ui.importer.ImportActivity
import com.zhusijiao.app.util.Ui
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 教务同步独立二级页面：顶部状态仪表卡 + 同步策略 + 账号密码管理与测试登录。 */
class EamsAutomationActivity : BaseActivity() {

    private lateinit var binding: ActivityEamsAutomationBinding
    private var editing: SheetDialog? = null
    private var syncJob: Job? = null
    private var syncStage: EamsAutoRefresh.Stage? = null
    private var syncResult: EamsAutoRefresh.Result? = null
    private var syncIconSpin: ObjectAnimator? = null

    private val eamsSignIn = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) syncNow()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEamsAutomationBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.header.setTitle(getString(R.string.eams_automation_title))
        binding.header.setBackVisible(true)
        binding.header.onBackClick = { finish() }

        binding.refreshToggle.onCheckedChange = {
            if (EamsAutomation.refreshAvailable && EamsAutomation.autoRefresh != it) {
                EamsAutomation.autoRefresh = it
                renderHero()
            }
        }
        binding.loginToggle.onCheckedChange = {
            if (EamsAutomation.loginAvailable && EamsAutomation.autoLogin != it) {
                EamsAutomation.autoLogin = it
                renderHero()
            }
        }
        binding.refreshRow.setOnClickListener { binding.refreshToggle.toggle() }
        binding.loginRow.setOnClickListener { binding.loginToggle.toggle() }
        binding.passwordRow.setOnClickListener { editPassword() }
        binding.manualLoginRow.setOnClickListener { openManualLogin() }
        binding.togglePrivacyBtn.setOnClickListener {
            EamsAutomation.hideStudentInfo = !EamsAutomation.hideStudentInfo
            animatePrivacyToggle()
        }
        binding.syncNow.setOnClickListener {
            when (syncResult) {
                EamsAutoRefresh.Result.NeedsLogin -> openManualLogin()
                EamsAutoRefresh.Result.ChooseProjects -> ImportActivity.openManualEams(this)
                else -> syncNow()
            }
        }

        renderAll()
        lifecycleScope.launch {
            EamsAutomation.reloadPolicy()
            renderAll()
        }
        if (intent.getBooleanExtra(EXTRA_SYNC_NOW, false)) {
            binding.root.post { syncNow() }
        }
    }

    override fun onResume() {
        super.onResume()
        renderAll()
    }

    override fun onDestroy() {
        syncJob?.cancel()
        syncIconSpin?.cancel()
        editing?.dismiss()
        super.onDestroy()
    }

    private fun openManualLogin() {
        eamsSignIn.launch(
            Intent(this, EamsWebActivity::class.java).putExtra(EamsWebActivity.EXTRA_SESSION_ONLY, true)
        )
    }

    private fun syncNow() {
        if (syncJob?.isActive == true) return
        syncResult = null
        syncStage = EamsAutoRefresh.Stage.CONNECTING
        val host = findViewById<ViewGroup>(android.R.id.content)
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                val checked = EamsAutoRefresh(host).check(manual = true) { stage ->
                    syncStage = stage
                    renderHero()
                }
                lifecycle.withResumed { checked ?: EamsAutoRefresh.Result.Failed }
            } finally {
                syncJob = null
                syncStage = null
            }
            if (result is EamsAutoRefresh.Result.Preview) {
                renderAll()
                ImportActivity.openEamsPreview(this@EamsAutomationActivity, result.schedule, result.target)
                return@launch
            }
            syncResult = result
            renderAll()
        }
        syncJob = job
        renderAll()
        job.start()
    }

    private fun animatePrivacyToggle() {
        binding.togglePrivacyBtn.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        if (!Motion.enabled()) {
            renderHero()
            return
        }
        val hiding = EamsAutomation.hideStudentInfo
        val shift = (if (hiding) -6f else 6f) * resources.displayMetrics.density
        binding.togglePrivacyBtn.animate().cancel()
        binding.togglePrivacyBtn.scaleX = 0.82f
        binding.togglePrivacyBtn.scaleY = 0.82f
        binding.togglePrivacyBtn.animate().scaleX(1f).scaleY(1f).setDuration(220L).setInterpolator(Motion.EASE_OUT).start()

        binding.heroTitle.animate().cancel()
        binding.heroTitle.animate()
            .alpha(0f)
            .translationY(shift)
            .setDuration(110L)
            .setInterpolator(Motion.EASE_OUT)
            .withEndAction {
                renderHero()
                binding.heroTitle.translationY = -shift
                binding.heroTitle.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(190L)
                    .setInterpolator(Motion.EASE_OUT)
                    .start()
                if (!hiding && binding.heroNumber.isVisible) {
                    binding.heroNumber.alpha = 0f
                    binding.heroNumber.translationX = -8f * resources.displayMetrics.density
                    binding.heroNumber.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(210L)
                        .setInterpolator(Motion.EASE_OUT)
                        .start()
                }
            }
            .start()
        if (hiding && binding.heroNumber.isVisible) {
            binding.heroNumber.animate().cancel()
            binding.heroNumber.animate()
                .alpha(0f)
                .translationX(-8f * resources.displayMetrics.density)
                .setDuration(110L)
                .setInterpolator(Motion.EASE_OUT)
                .start()
        }
    }

    private fun renderAll() {
        renderHero()
        renderSwitches()
        renderAccountState()
    }

    private fun renderHero() {
        val busy = syncJob?.isActive == true
        val hidden = EamsAutomation.hideStudentInfo
        val hasProfile = EamsAutomation.hasStudentProfile
        val loggedIn = EamsAutomation.loginState == EamsAutomation.LoginState.LOGGED_IN
        val needsLogin = syncResult == EamsAutoRefresh.Result.NeedsLogin ||
            EamsAutomation.loginState == EamsAutomation.LoginState.NEEDS_LOGIN

        // 顶部状态图标与柔和底托
        val iconState = when {
            busy -> SyncStatusIconView.State.LOADING
            syncResult == EamsAutoRefresh.Result.Unchanged || loggedIn -> SyncStatusIconView.State.SUCCESS
            needsLogin || syncResult == EamsAutoRefresh.Result.ChooseProjects ||
                syncResult == EamsAutoRefresh.Result.Unavailable -> SyncStatusIconView.State.WARN
            syncResult == EamsAutoRefresh.Result.Failed -> SyncStatusIconView.State.ERROR
            else -> SyncStatusIconView.State.IDLE
        }
        binding.statusIcon.state = iconState
        binding.statusIconWrap.setBackgroundResource(
            when (iconState) {
                SyncStatusIconView.State.LOADING -> R.drawable.bg_icon_cyan
                SyncStatusIconView.State.SUCCESS -> R.drawable.bg_icon_mint
                SyncStatusIconView.State.WARN -> R.drawable.bg_icon_amber
                SyncStatusIconView.State.ERROR -> R.drawable.bg_pill_danger
                SyncStatusIconView.State.IDLE -> R.drawable.bg_icon_neutral
            }
        )

        // 主标题：同步中优先展示实时阶段；开启隐藏时直接显示「教务账号」不打码
        binding.heroTitle.text = when {
            busy -> stageLabel(syncStage)
            hidden -> getString(R.string.eams_card_title_guest)
            hasProfile -> EamsAutomation.studentName.ifBlank { getString(R.string.eams_status_logged_in) }
            loggedIn -> getString(R.string.eams_status_logged_in)
            else -> getString(R.string.eams_card_title_guest)
        }

        // 状态胶囊（不用点号）
        val (badgeText, badgeBg, badgeFg) = when {
            busy -> Triple(getString(R.string.eams_sync_running), R.drawable.bg_icon_cyan, R.color.pill_cyan_fg)
            needsLogin -> Triple(getString(R.string.eams_login_required), R.drawable.bg_pill_amber, R.color.pill_amber_fg)
            loggedIn && EamsAutomation.canLogIn -> Triple(getString(R.string.eams_status_auto_on), R.drawable.bg_pill_mint, R.color.pill_mint_fg)
            loggedIn -> Triple(getString(R.string.eams_status_logged_in), R.drawable.bg_pill_mint, R.color.pill_mint_fg)
            EamsCredentials.exists() -> Triple(getString(R.string.eams_status_saved_only), R.drawable.bg_icon_blue, R.color.pill_blue_fg)
            else -> Triple(getString(R.string.eams_status_not_logged_in), R.drawable.bg_pill_neutral, R.color.pill_neutral_fg)
        }
        binding.heroBadge.text = badgeText
        binding.heroBadge.setBackgroundResource(badgeBg)
        binding.heroBadge.setTextColor(ContextCompat.getColor(this, badgeFg))

        // 学号：隐藏时直接收起不显示
        val rawNumber = EamsAutomation.studentNumber
        val showNumber = !hidden && rawNumber.isNotBlank()
        binding.heroNumber.isVisible = showNumber
        if (showNumber) {
            binding.heroNumber.text = rawNumber
            binding.heroNumber.alpha = 1f
            binding.heroNumber.translationX = 0f
        }

        // 隐私眼睛按钮：有姓名或学号时显示
        binding.togglePrivacyBtn.isVisible = hasProfile
        binding.togglePrivacyBtn.setImageResource(if (hidden) R.drawable.ic_eye_off else R.drawable.ic_eye_open)
        binding.togglePrivacyBtn.contentDescription = getString(
            if (hidden) R.string.eams_show_info_desc else R.string.eams_hide_info_desc
        )

        // 上次同步时间与本次结果胶囊
        val lastAt = EamsAutomation.lastSyncAt
        binding.lastSyncValue.text = if (lastAt > 0L) formatSyncTime(lastAt) else getString(R.string.eams_sync_never)

        val resultMeta = when (syncResult) {
            EamsAutoRefresh.Result.Unchanged -> Triple(R.string.eams_sync_unchanged, R.drawable.bg_pill_mint, R.color.pill_mint_fg)
            EamsAutoRefresh.Result.NeedsLogin -> Triple(R.string.eams_login_required, R.drawable.bg_pill_amber, R.color.pill_amber_fg)
            EamsAutoRefresh.Result.ChooseProjects -> Triple(R.string.eams_sync_choose_projects, R.drawable.bg_pill_amber, R.color.pill_amber_fg)
            EamsAutoRefresh.Result.Unavailable -> Triple(R.string.eams_auto_not_available, R.drawable.bg_pill_neutral, R.color.pill_neutral_fg)
            EamsAutoRefresh.Result.Failed -> Triple(R.string.eams_sync_failed, R.drawable.bg_pill_danger, R.color.danger)
            else -> null
        }
        binding.syncResultPill.isVisible = !busy && resultMeta != null
        if (resultMeta != null) {
            binding.syncResultPill.setText(resultMeta.first)
            binding.syncResultPill.setBackgroundResource(resultMeta.second)
            binding.syncResultPill.setTextColor(ContextCompat.getColor(this, resultMeta.third))
        }

        // 主按钮状态与图标旋转动效
        binding.passwordRow.isEnabled = !busy
        binding.passwordRow.alpha = if (busy) 0.55f else 1f
        binding.syncNow.isEnabled = !busy
        binding.syncNow.alpha = if (busy) 0.72f else 1f
        binding.syncNowText.setText(
            when {
                busy -> R.string.eams_sync_running
                syncResult == EamsAutoRefresh.Result.NeedsLogin -> R.string.eams_login_action
                syncResult == EamsAutoRefresh.Result.ChooseProjects -> R.string.eams_inject
                else -> R.string.eams_sync_now
            }
        )
        setButtonSpinning(busy)
    }

    private fun setButtonSpinning(spinning: Boolean) {
        if (spinning && Motion.enabled()) {
            if (syncIconSpin?.isRunning != true) {
                syncIconSpin = ObjectAnimator.ofFloat(binding.syncNowIcon, View.ROTATION, 0f, 360f).apply {
                    duration = 1000L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    start()
                }
            }
        } else {
            syncIconSpin?.cancel()
            syncIconSpin = null
            binding.syncNowIcon.rotation = 0f
        }
    }

    private fun renderSwitches() {
        showToggle(
            binding.refreshRow,
            binding.refreshToggle,
            binding.refreshStatus,
            EamsAutomation.refreshAvailable,
            EamsAutomation.autoRefresh
        )
        showToggle(
            binding.loginRow,
            binding.loginToggle,
            binding.loginStatus,
            EamsAutomation.loginAvailable,
            EamsAutomation.autoLogin
        )
    }

    private fun renderAccountState() {
        val saved = EamsCredentials.exists()
        binding.passwordState.setText(if (saved) R.string.eams_password_saved else R.string.eams_password_missing)
        binding.passwordState.setBackgroundResource(if (saved) R.drawable.bg_pill_mint else R.drawable.bg_pill_neutral)
        binding.passwordState.setTextColor(
            ContextCompat.getColor(this, if (saved) R.color.pill_mint_fg else R.color.pill_neutral_fg)
        )
    }

    private fun showToggle(row: View, toggle: ToggleView, status: TextView, available: Boolean, checked: Boolean) {
        row.isEnabled = available
        row.alpha = if (available) 1f else 0.52f
        toggle.isEnabled = available
        toggle.setChecked(available && checked, animate = false)
        status.setText(R.string.eams_auto_not_available)
        status.isVisible = !available
    }

    private fun stageLabel(stage: EamsAutoRefresh.Stage?): String = getString(
        when (stage) {
            EamsAutoRefresh.Stage.CONNECTING, null -> R.string.eams_stage_connecting
            EamsAutoRefresh.Stage.LOGGING_IN -> R.string.eams_stage_logging_in
            EamsAutoRefresh.Stage.READING -> R.string.eams_stage_reading
            EamsAutoRefresh.Stage.COMPARING -> R.string.eams_stage_comparing
        }
    )

    private fun formatSyncTime(millis: Long): String {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(Date(millis))
        return DateUtils.relativeTime(iso)
    }

    private fun editPassword() {
        val dialog = SheetDialog(this)
        val form = DialogEamsPasswordBinding.inflate(dialog.layoutInflater)
        dialog.setContentView(form.root)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        editing = dialog
        var testJob: Job? = null
        var passwordVisible = false
        dialog.setOnDismissListener {
            testJob?.cancel()
            form.accountInput.text?.clear()
            form.passwordInput.text?.clear()
            editing = null
        }

        val saved = EamsCredentials.exists()
        form.deletePassword.isVisible = saved
        form.togglePasswordEye.setOnClickListener {
            passwordVisible = !passwordVisible
            val cursor = form.passwordInput.selectionEnd.coerceAtLeast(0)
            form.passwordInput.inputType = if (passwordVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            form.passwordInput.setSelection(cursor.coerceAtMost(form.passwordInput.text?.length ?: 0))
            form.togglePasswordEye.setImageResource(if (passwordVisible) R.drawable.ic_eye_open else R.drawable.ic_eye_off)
        }

        var busy = false
        fun updateButton() {
            val bothEntered = form.accountInput.text.isNotBlank() && form.passwordInput.text.isNotBlank()
            val useSaved = saved && form.accountInput.text.isEmpty() && form.passwordInput.text.isEmpty()
            form.savePassword.isEnabled = !busy && bothEntered
            form.savePassword.alpha = if (form.savePassword.isEnabled) 1f else 0.45f
            form.testLogin.isEnabled = !busy && (bothEntered || useSaved)
            form.testLogin.alpha = if (form.testLogin.isEnabled) 1f else 0.45f
            form.deletePassword.isEnabled = !busy
            form.accountInput.isEnabled = !busy
            form.passwordInput.isEnabled = !busy
        }

        fun changePassword(error: Int, deleted: Boolean = false, operation: () -> Unit) {
            busy = true
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            updateButton()
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { operation() }
                    if (deleted) EamsAutomation.clearStudentProfile()
                    renderAll()
                    dialog.dismiss()
                    Ui.toastSuccess(
                        this@EamsAutomationActivity,
                        getString(if (deleted) R.string.holiday_deleted else R.string.eams_password_saved)
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (dialog.isShowing) Ui.toastError(this@EamsAutomationActivity, getString(error))
                } finally {
                    busy = false
                    dialog.setCancelable(true)
                    dialog.setCanceledOnTouchOutside(true)
                    updateButton()
                }
            }
        }

        fun clearResult() {
            form.testCard.isVisible = false
            form.studentProfileRow.isVisible = false
            updateButton()
        }

        form.accountInput.doAfterTextChanged { clearResult() }
        form.passwordInput.doAfterTextChanged { clearResult() }

        form.testLogin.setOnClickListener {
            val account = form.accountInput.text.toString().trim().takeIf(String::isNotBlank)?.let {
                EamsCredentials.Account(it, form.passwordInput.text.toString())
            }
            Ui.hideKeyboard(form.root)
            clearResult()
            busy = true
            form.testCard.setBackgroundResource(R.drawable.bg_sheet_group)
            form.testCard.isVisible = true
            form.testStatusIcon.state = SyncStatusIconView.State.LOADING
            form.testState.setText(R.string.eams_test_running)
            updateButton()
            testJob = lifecycleScope.launch {
                try {
                    val input = account ?: withContext(Dispatchers.IO) { EamsCredentials.load() }
                    if (input == null) {
                        form.testStatusIcon.state = SyncStatusIconView.State.WARN
                        form.testState.setText(R.string.eams_password_missing)
                        return@launch
                    }
                    val host = findViewById<ViewGroup>(android.R.id.content)
                    val result = EamsLoginTest(host).check(input) { stage ->
                        if (!dialog.isShowing) return@check
                        form.testState.setText(
                            when (stage) {
                                EamsLoginTest.Stage.CONNECTING -> R.string.eams_stage_connecting
                                EamsLoginTest.Stage.LOGGING_IN -> R.string.eams_stage_logging_in
                                EamsLoginTest.Stage.READING_PROFILE -> R.string.eams_stage_reading_profile
                            }
                        )
                    }
                    if (!dialog.isShowing) return@launch
                    when (result) {
                        is EamsLoginTest.Result.Profile -> {
                            form.testCard.setBackgroundResource(R.drawable.bg_icon_mint)
                            form.testStatusIcon.state = SyncStatusIconView.State.SUCCESS
                            form.testState.setText(
                                if (result.submitted) R.string.eams_test_success else R.string.eams_test_reused
                            )
                            form.studentNameChip.text = result.name.ifBlank { getString(R.string.eams_status_logged_in) }
                            form.studentNumberValue.text = result.number
                            form.studentProfileRow.isVisible = true
                            renderAll()
                        }
                        EamsLoginTest.Result.Disabled -> {
                            form.testStatusIcon.state = SyncStatusIconView.State.WARN
                            form.testState.setText(R.string.eams_auto_not_available)
                        }
                        EamsLoginTest.Result.DifferentAccount -> {
                            form.testStatusIcon.state = SyncStatusIconView.State.WARN
                            form.testState.setText(R.string.eams_test_wrong_account)
                        }
                        EamsLoginTest.Result.ProfileUnavailable -> {
                            form.testStatusIcon.state = SyncStatusIconView.State.WARN
                            form.testState.setText(R.string.eams_test_no_profile)
                        }
                        EamsLoginTest.Result.Failed -> {
                            form.testStatusIcon.state = SyncStatusIconView.State.ERROR
                            form.testState.setText(R.string.eams_test_failed)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (dialog.isShowing) {
                        form.testStatusIcon.state = SyncStatusIconView.State.ERROR
                        form.testState.setText(R.string.eams_test_failed)
                    }
                } finally {
                    busy = false
                    if (dialog.isShowing) updateButton()
                }
            }
        }

        form.savePassword.setOnClickListener {
            val account = form.accountInput.text.toString().trim()
            val password = form.passwordInput.text.toString()
            changePassword(R.string.eams_password_save_failed) { EamsCredentials.save(account, password) }
        }
        form.deletePassword.setOnClickListener {
            Ui.confirm(
                this,
                getString(R.string.eams_password_delete_title),
                getString(R.string.eams_password_delete_message),
                confirmText = getString(R.string.holiday_delete)
            ) {
                changePassword(R.string.eams_password_delete_failed, deleted = true, EamsCredentials::delete)
            }
        }
        updateButton()
        dialog.show()
    }

    companion object {
        const val EXTRA_SYNC_NOW = "sync_now"
    }
}
