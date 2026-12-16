package com.zhusijiao.app

import android.animation.ValueAnimator
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.zhusijiao.app.AppConfig
import com.zhusijiao.app.R
import com.zhusijiao.app.databinding.ActivityMainBinding
import com.zhusijiao.app.data.ApiClient
import com.zhusijiao.app.data.AppRelease
import com.zhusijiao.app.data.AppUpdater
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.data.UpdateCheck
import com.zhusijiao.app.domain.DateUtils
import com.zhusijiao.app.domain.EamsScheduleDiff
import com.zhusijiao.app.domain.ParsedSchedule
import com.zhusijiao.app.domain.Schedule
import com.zhusijiao.app.util.Ui
import kotlinx.coroutines.launch
import com.zhusijiao.app.ui.common.BaseActivity
import com.zhusijiao.app.ui.common.AppToast
import com.zhusijiao.app.ui.common.BottomNavView
import com.zhusijiao.app.ui.common.Refreshable
import com.zhusijiao.app.ui.common.SyncStatusIconView
import com.zhusijiao.app.ui.couple.CoupleFragment
import com.zhusijiao.app.ui.eams.automation.EamsAutomation
import com.zhusijiao.app.ui.eams.automation.EamsAutomationActivity
import com.zhusijiao.app.ui.eams.automation.EamsAutoRefresh
import com.zhusijiao.app.ui.eams.automation.EamsDiffSheet
import com.zhusijiao.app.ui.importer.ImportActivity
import com.zhusijiao.app.ui.library.LibraryFragment
import com.zhusijiao.app.ui.schedule.ScheduleFragment
import com.zhusijiao.app.ui.settings.SettingsFragment
import com.zhusijiao.app.widget.ScheduleWidgets
import kotlinx.coroutines.Job

/**
 * 主界面：承载底部导航的页签（课表 / 我们 / 课表库 / 设置），「我们」只在绑定情侣课表后出现。
 * 页签用 Fragment 显示/隐藏切换而非重建，各自保留滚动位置与已加载数据。
 * 切换时两页像翻页一样横向滑动，方向跟底栏里透镜移动的方向一致。
 */
class MainActivity : BaseActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var scheduleFragment: ScheduleFragment
    private lateinit var coupleFragment: CoupleFragment
    private lateinit var libraryFragment: LibraryFragment
    private lateinit var settingsFragment: SettingsFragment
    private var active: Fragment? = null
    private var eamsCheck: Job? = null
    private var eamsCheckManual = false
    private var eamsCheckGeneration = 0L
    private var lastAutoSyncedEpoch = 0L
    private var activeDiffSheet: EamsDiffSheet? = null

    /** 首次安装时安装时间与最近更新时间相同；不同说明是从旧版本升级上来的。 */
    private fun wasUpdatedFromOlderVersion(): Boolean = try {
        @Suppress("DEPRECATION")
        val info = packageManager.getPackageInfo(packageName, 0)
        info.firstInstallTime != info.lastUpdateTime
    } catch (e: Exception) {
        false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Prefs.initStateStyleTip(upgradedFromOlder = wasUpdatedFromOlderVersion())

        val fm = supportFragmentManager
        scheduleFragment = (fm.findFragmentByTag(TAG_SCHEDULE) as? ScheduleFragment) ?: ScheduleFragment()
        val restoredCouple = fm.findFragmentByTag(TAG_COUPLE) as? CoupleFragment
        coupleFragment = restoredCouple ?: CoupleFragment()
        libraryFragment = (fm.findFragmentByTag(TAG_LIBRARY) as? LibraryFragment) ?: LibraryFragment()
        settingsFragment = (fm.findFragmentByTag(TAG_SETTINGS) as? SettingsFragment) ?: SettingsFragment()

        if (savedInstanceState == null) {
            val initialTab = if (Prefs.activeScheduleId.isBlank()) {
                BottomNavView.Tab.LIBRARY
            } else {
                BottomNavView.Tab.SCHEDULE
            }
            fm.beginTransaction()
                .add(R.id.fragmentContainer, settingsFragment, TAG_SETTINGS)
                .add(R.id.fragmentContainer, libraryFragment, TAG_LIBRARY)
                .add(R.id.fragmentContainer, coupleFragment, TAG_COUPLE)
                .add(R.id.fragmentContainer, scheduleFragment, TAG_SCHEDULE)
                .hide(settingsFragment)
                .hide(coupleFragment)
                .apply {
                    if (initialTab == BottomNavView.Tab.LIBRARY) hide(scheduleFragment)
                    else hide(libraryFragment)
                }
                .commit()
            active = if (initialTab == BottomNavView.Tab.LIBRARY) libraryFragment else scheduleFragment
            binding.bottomNav.setCurrent(initialTab)
        } else {
            // 旧版本恢复的状态里没有「我们」页：补一个隐藏的
            if (restoredCouple == null) {
                fm.beginTransaction().add(R.id.fragmentContainer, coupleFragment, TAG_COUPLE).hide(coupleFragment).commit()
            }
            active = listOf(scheduleFragment, coupleFragment, libraryFragment, settingsFragment)
                .firstOrNull { it.isAdded && !it.isHidden } ?: scheduleFragment
            binding.bottomNav.setCurrent(
                when (active) {
                    coupleFragment -> BottomNavView.Tab.COUPLE
                    libraryFragment -> BottomNavView.Tab.LIBRARY
                    settingsFragment -> BottomNavView.Tab.SETTINGS
                    else -> BottomNavView.Tab.SCHEDULE
                }
            )
        }

        binding.bottomNav.onTabSelected = { showTab(it) }
        binding.bottomNav.onTabReselected = { if (it == BottomNavView.Tab.SCHEDULE) scheduleFragment.onReselected() }
        syncCoupleTab()
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_OPEN_COUPLE, false)) openCoupleTab()
        maybeCheckUpdateOnLaunch()
    }

    override fun onResume() {
        super.onResume()
        syncCoupleTab()
        (active as? Refreshable)?.refresh()
        maybeCheckEams()
        lifecycleScope.launch {
            EamsAutomation.reloadPolicy(ifExpired = true)
            settingsFragment.refreshFreeRoomsEntry()
        }
    }

    override fun onPause() {
        if (eamsCheck?.isActive == true) {
            eamsCheckGeneration++
            eamsCheck?.cancel()
            eamsCheckManual = false
            AppToast.dismissLoading()
            scheduleFragment.hideEamsSyncBanner(immediate = true)
        }
        super.onPause()
    }

    /**
     * 主动同步教务课表：
     * - 首页下拉（[targetScheduleId] 为 null）：展开顶栏状态条展示各阶段；
     * - 课表库指定卡片点「立即同步」（传入 [targetScheduleId]）：在当前页通过轻量加载提示反馈进度并精准比对该课表；
     * 若后台静默同步正在运行，先打断它再接管，绝不重复弹窗。
     */
    fun triggerManualEamsSync(targetScheduleId: String? = null) {
        maybeCheckEams(manual = true, targetScheduleId = targetScheduleId)
    }

    private fun maybeCheckEams(manual: Boolean = false, targetScheduleId: String? = null) {
        if (!manual) {
            val epoch = MainApplication.foregroundEpoch
            if (epoch == 0L || epoch == lastAutoSyncedEpoch ||
                (active !== scheduleFragment && active !== libraryFragment) ||
                eamsCheck?.isActive == true ||
                activeDiffSheet?.isShowing == true ||
                !EamsAutomation.checkDue()
            ) return
            lastAutoSyncedEpoch = epoch
        } else {
            // 已有手动同步在进行时不重复触发；若正在跑后台静默同步则立即打断并等待其释放锁
            if (eamsCheck?.isActive == true && eamsCheckManual) return
        }
        val previousJob = if (manual && eamsCheck?.isActive == true && !eamsCheckManual) {
            eamsCheck?.also { it.cancel() }
        } else null
        val useBanner = manual && active === scheduleFragment && targetScheduleId.isNullOrBlank()
        val gen = ++eamsCheckGeneration
        eamsCheckManual = manual
        eamsCheck = lifecycleScope.launch {
            if (previousJob != null) {
                previousJob.join()
                if (gen != eamsCheckGeneration) return@launch
            }
            if (manual) {
                scheduleFragment.hideAutoSyncPill()
                if (useBanner) {
                    scheduleFragment.showEamsSyncBanner(
                        iconState = SyncStatusIconView.State.LOADING,
                        message = getString(R.string.eams_stage_connecting),
                        bgRes = R.drawable.bg_icon_cyan
                    )
                } else {
                    Ui.toastLoading(this@MainActivity, getString(R.string.eams_stage_connecting))
                }
            }
            val result = EamsAutoRefresh(binding.root).check(
                manual = manual,
                targetScheduleId = targetScheduleId
            ) { stage ->
                if (!manual || gen != eamsCheckGeneration) return@check
                val stageRes = when (stage) {
                    EamsAutoRefresh.Stage.CONNECTING -> R.string.eams_stage_connecting
                    EamsAutoRefresh.Stage.LOGGING_IN -> R.string.eams_stage_logging_in
                    EamsAutoRefresh.Stage.READING -> R.string.eams_stage_reading
                    EamsAutoRefresh.Stage.COMPARING -> R.string.eams_stage_comparing
                }
                if (useBanner) {
                    scheduleFragment.showEamsSyncBanner(
                        iconState = SyncStatusIconView.State.LOADING,
                        message = getString(stageRes),
                        bgRes = R.drawable.bg_icon_cyan
                    )
                } else {
                    Ui.toastLoading(this@MainActivity, getString(stageRes))
                }
            }
            if (gen != eamsCheckGeneration) return@launch
            settingsFragment.renderEamsProfileCard()
            if (!hasWindowFocus() || (!manual && !EamsAutomation.canRefresh) ||
                (active !== scheduleFragment && active !== libraryFragment)
            ) {
                if (useBanner) scheduleFragment.hideEamsSyncBanner() else if (manual) AppToast.dismissLoading()
                return@launch
            }
            // 检测到课表更新：手动与后台静默均直接弹出可视化差异对比抽屉
            if (result is EamsAutoRefresh.Result.Preview) {
                if (useBanner) scheduleFragment.hideEamsSyncBanner() else if (manual) AppToast.dismissLoading()
                scheduleFragment.hideAutoSyncPill()
                presentEamsUpdate(result.schedule, result.target)
                return@launch
            }
            if (!manual) {
                when (result) {
                    EamsAutoRefresh.Result.Unchanged -> {
                        // 融入周次副行轻淡切换为「已同步」后淡回，零浮层、零遮挡、不抢眼
                        scheduleFragment.flashSyncedCaption()
                    }
                    EamsAutoRefresh.Result.NeedsLogin -> {
                        scheduleFragment.showAutoSyncPill(
                            iconState = SyncStatusIconView.State.WARN,
                            message = getString(R.string.eams_login_required),
                            actionLabel = getString(R.string.eams_login_action),
                            autoHideMs = 5_000L
                        ) {
                            startActivity(Intent(this@MainActivity, EamsAutomationActivity::class.java))
                        }
                    }
                    else -> Unit
                }
                return@launch
            }
            // 课表库原地手动同步结果反馈（轻量提示）
            if (!useBanner) {
                AppToast.dismissLoading()
                when (result) {
                    EamsAutoRefresh.Result.Unchanged ->
                        Ui.toastSuccess(this@MainActivity, getString(R.string.eams_sync_unchanged))
                    EamsAutoRefresh.Result.NeedsLogin ->
                        Ui.confirm(
                            this@MainActivity,
                            getString(R.string.eams_login_required),
                            getString(R.string.eams_login_required_desc),
                            confirmText = getString(R.string.eams_login_action)
                        ) {
                            startActivity(Intent(this@MainActivity, EamsAutomationActivity::class.java))
                        }
                    EamsAutoRefresh.Result.ChooseProjects ->
                        ImportActivity.openManualEams(this@MainActivity)
                    EamsAutoRefresh.Result.Unavailable ->
                        Ui.toast(this@MainActivity, getString(R.string.eams_auto_not_available))
                    EamsAutoRefresh.Result.Failed ->
                        Ui.toastError(this@MainActivity, getString(R.string.eams_sync_failed))
                    null, is EamsAutoRefresh.Result.Preview -> Unit
                }
                return@launch
            }
            // 首页下拉主动同步的其他结果：在展开的状态条内呈现
            when (result) {
                EamsAutoRefresh.Result.Unchanged -> {
                    scheduleFragment.showEamsSyncBanner(
                        iconState = SyncStatusIconView.State.SUCCESS,
                        message = getString(R.string.eams_sync_unchanged),
                        bgRes = R.drawable.bg_icon_mint,
                        autoHideMs = 2_200L
                    )
                }
                EamsAutoRefresh.Result.NeedsLogin -> {
                    scheduleFragment.showEamsSyncBanner(
                        iconState = SyncStatusIconView.State.WARN,
                        message = getString(R.string.eams_login_required),
                        bgRes = R.drawable.bg_icon_amber,
                        actionLabel = getString(R.string.eams_login_action),
                        autoHideMs = 6_000L
                    ) {
                        startActivity(Intent(this@MainActivity, EamsAutomationActivity::class.java))
                    }
                }
                EamsAutoRefresh.Result.ChooseProjects -> {
                    scheduleFragment.showEamsSyncBanner(
                        iconState = SyncStatusIconView.State.WARN,
                        message = getString(R.string.eams_sync_choose_projects),
                        bgRes = R.drawable.bg_icon_amber,
                        actionLabel = getString(R.string.eams_inject),
                        autoHideMs = 6_000L
                    ) {
                        ImportActivity.openManualEams(this@MainActivity)
                    }
                }
                EamsAutoRefresh.Result.Unavailable -> {
                    scheduleFragment.showEamsSyncBanner(
                        iconState = SyncStatusIconView.State.WARN,
                        message = getString(R.string.eams_auto_not_available),
                        bgRes = R.drawable.bg_icon_neutral,
                        autoHideMs = 2_200L
                    )
                }
                EamsAutoRefresh.Result.Failed -> {
                    scheduleFragment.showEamsSyncBanner(
                        iconState = SyncStatusIconView.State.ERROR,
                        message = getString(R.string.eams_sync_failed),
                        bgRes = R.drawable.bg_pill_danger,
                        actionLabel = getString(R.string.eams_sync_retry_action),
                        autoHideMs = 4_000L
                    ) {
                        maybeCheckEams(manual = true)
                    }
                }
                null -> scheduleFragment.hideEamsSyncBanner()
                is EamsAutoRefresh.Result.Preview -> Unit
            }
        }
    }

    /** 展示教务课表差异对比抽屉（去重保护，绝不重复弹出）。 */
    private fun presentEamsUpdate(incoming: ParsedSchedule, target: Schedule?) {
        if (activeDiffSheet?.isShowing == true) return
        if (target == null) {
            ImportActivity.openEamsPreview(this, incoming, null)
            return
        }
        val diff = EamsScheduleDiff.compare(target, incoming)
        if (!diff.hasChanges) return
        val sheet = EamsDiffSheet(
            context = this,
            target = target,
            diff = diff,
            onOverwrite = { dialog -> applyEamsOverwrite(dialog, target, incoming) },
            onSaveAsNew = { ImportActivity.openEamsPreview(this, incoming, target) }
        )
        sheet.setOnDismissListener {
            if (activeDiffSheet === sheet) activeDiffSheet = null
        }
        activeDiffSheet = sheet
        sheet.show()
    }

    /** 原地直接覆盖当前课表：保留原名称、开学日、总周数、个人配色与自定义作息。 */
    private fun applyEamsOverwrite(sheet: EamsDiffSheet, target: Schedule, incoming: ParsedSchedule) {
        sheet.setBusy(true)
        lifecycleScope.launch {
            try {
                val start = target.semesterStart.takeIf { DateUtils.hasSemesterStart(it) }
                    ?: incoming.semesterStart.takeIf { DateUtils.hasSemesterStart(it) }
                    ?: target.semesterStart
                val weeks = when {
                    incoming.totalWeeks in 1..30 -> maxOf(incoming.totalWeeks, target.totalWeeks.coerceIn(1, 30))
                    target.totalWeeks in 1..30 -> target.totalWeeks
                    else -> 20
                }
                val slots = incoming.timeSlots.ifEmpty { target.timeSlots }
                val payload = incoming.copy(
                    name = target.name,
                    semesterStart = start,
                    totalWeeks = weeks,
                    timeSlots = slots
                )
                val saved = ApiClient.saveSchedule(payload, target.id, target.revision)
                // 仅当覆盖的本就是当前激活课表（或尚未选定）时才更新激活项，避免同步非当前课表误切情侣课表
                if (Prefs.activeScheduleId.isBlank() || Prefs.activeScheduleId == target.id) {
                    Prefs.activeScheduleId = saved.id
                    ScheduleFragment.requestIntro(saved.id)
                }
                sheet.dismiss()
                scheduleFragment.refresh()
                libraryFragment.refresh()
                ScheduleWidgets.requestUpdate()
                Ui.toastSuccess(this@MainActivity, getString(R.string.eams_diff_overwrite_done))
            } catch (e: Exception) {
                sheet.setBusy(false)
                Ui.toastError(this@MainActivity, e.message ?: getString(R.string.import_save_failed))
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_SCHEDULE, false)) {
            openScheduleTab()
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_COUPLE, false)) {
            syncCoupleTab()
            openCoupleTab()
        }
    }

    /**
     * 「我们」页签跟着绑定状态显示或隐藏；正停在「我们」却已解绑（自己或对方解除）时退回课表页。
     * 回到前台、绑定/解绑完成后都调一次。
     */
    fun syncCoupleTab() {
        val bound = ApiClient.coupleState().bound
        binding.bottomNav.setTabVisible(BottomNavView.Tab.COUPLE, bound)
        if (!bound && active === coupleFragment) openScheduleTab()
    }

    /** 绑定成功、或设置页「情侣课表」进入时切到「我们」。 */
    fun openCoupleTab() {
        if (!ApiClient.coupleState().bound) return
        binding.bottomNav.setCurrent(BottomNavView.Tab.COUPLE)
        showTab(BottomNavView.Tab.COUPLE, force = true)
    }

    /** 供其他页面（如课表库）切到课表页并刷新。 */
    fun openScheduleTab() {
        binding.bottomNav.setCurrent(BottomNavView.Tab.SCHEDULE)
        showTab(BottomNavView.Tab.SCHEDULE, force = true)
    }

    /** 供设置页「课表外观」切到课表页并直接打开外观面板（边调边看真实课表）。 */
    fun openScheduleAppearance() {
        openScheduleTab()
        scheduleFragment.openAppearanceFromSettings()
    }

    /** 供删除全部数据等明确流程回到课表库；空课表页本身不会强制跳转。 */
    fun openLibraryTab() {
        binding.bottomNav.setCurrent(BottomNavView.Tab.LIBRARY)
        showTab(BottomNavView.Tab.LIBRARY, force = true)
    }

    /** 启动时自动检查更新（可在设置中关闭）；被「下次再说」跳过的版本不再重复提醒。 */
    private fun maybeCheckUpdateOnLaunch() {
        if (!Prefs.autoUpdateCheck || AppConfig.isLocalMode) return
        lifecycleScope.launch {
            val result = AppUpdater.fetch()
            if (result is UpdateCheck.Found && AppUpdater.isNewer(result.release) &&
                Prefs.dismissedUpdateCode < result.release.versionCode
            ) {
                showUpdateDialog(result.release, recordDismiss = true)
            }
        }
    }

    /** 更新弹窗：应用统一的 AppDialog 样式；确认后用浏览器下载 APK。 */
    fun showUpdateDialog(release: AppRelease, recordDismiss: Boolean) {
        Ui.confirm(
            this,
            getString(R.string.update_title, release.versionName),
            release.changelog.ifBlank { getString(R.string.update_no_changelog) },
            confirmText = getString(R.string.update_action),
            cancelText = getString(R.string.update_later),
            onCancel = { if (recordDismiss) Prefs.dismissedUpdateCode = release.versionCode }
        ) {
            AppUpdater.openDownload(this, release)
        }
    }

    /**
     * 切到某个页签。[force] 为 true 时即使已经在这一页也重新走一遍显示与刷新
     * （其他页面要求「回到课表页并刷新」时用）。
     *
     * 换页带横向滑动：两页并排平移，像翻页一样，往后面的页签切就向左推、往前切就向右推，
     * 与底栏透镜移动的方向一致（参照 FlClash 的页签切换，300ms 缓出）。
     * 页签顺序取底栏的顺序；隔着页签跳（课表 → 设置）也只滑这两页，中间的页不露面。
     * 系统关闭了动画（开发者选项 / 无障碍「移除动画」）时直接换页。
     */
    private fun showTab(tab: BottomNavView.Tab, force: Boolean = false) {
        // 与 BottomNavView.Tab 的顺序一致，决定滑动方向
        val pages = listOf(scheduleFragment, coupleFragment, libraryFragment, settingsFragment)
        val target: Fragment = pages[tab.ordinal]
        val previous = active
        if (target === previous && !force) return
        val tx = supportFragmentManager.beginTransaction()
        if (previous != null && previous !== target && tabAnimationsEnabled()) {
            val forward = pages.indexOf(target) > pages.indexOf(previous)
            tx.setCustomAnimations(
                if (forward) R.anim.tab_enter_from_end else R.anim.tab_enter_from_start,
                if (forward) R.anim.tab_exit_to_start else R.anim.tab_exit_to_end
            )
        }
        pages.forEach { if (it !== target) tx.hide(it) }
        tx.show(target)
        tx.commit()
        active = target
        (target as? Refreshable)?.refresh()
        if (target !== scheduleFragment && target !== libraryFragment) {
            eamsCheckGeneration++
            eamsCheck?.cancel()
            eamsCheckManual = false
            AppToast.dismissLoading()
            scheduleFragment.hideEamsSyncBanner()
        }
    }

    /** View 动画不受系统「动画时长缩放」影响，所以用户关掉动画时这里自己判断、直接换页。 */
    private fun tabAnimationsEnabled(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled()

    companion object {
        const val EXTRA_OPEN_SCHEDULE = "open_schedule"
        const val EXTRA_OPEN_COUPLE = "open_couple"
        private const val TAG_SCHEDULE = "schedule"
        private const val TAG_COUPLE = "couple"
        private const val TAG_LIBRARY = "library"
        private const val TAG_SETTINGS = "settings"
    }
}
