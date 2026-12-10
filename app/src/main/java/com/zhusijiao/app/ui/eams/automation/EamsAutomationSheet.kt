package com.zhusijiao.app.ui.eams.automation

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.zhusijiao.app.R
import com.zhusijiao.app.databinding.DialogEamsAutomationBinding
import com.zhusijiao.app.databinding.DialogEamsPasswordBinding
import com.zhusijiao.app.ui.common.SheetDialog
import com.zhusijiao.app.ui.common.ToggleView
import com.zhusijiao.app.util.Ui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class EamsAutomationSheet(private val activity: Activity, private val scope: CoroutineScope) : SheetDialog(activity) {
    private val binding = DialogEamsAutomationBinding.inflate(layoutInflater)
    private var editing: SheetDialog? = null

    init {
        setContentView(binding.root)
        binding.refreshToggle.onCheckedChange = {
            if (EamsAutomation.refreshAvailable && EamsAutomation.autoRefresh != it) EamsAutomation.autoRefresh = it
        }
        binding.loginToggle.onCheckedChange = {
            if (EamsAutomation.loginAvailable && EamsAutomation.autoLogin != it) EamsAutomation.autoLogin = it
        }
        binding.refreshRow.setOnClickListener { binding.refreshToggle.toggle() }
        binding.loginRow.setOnClickListener { binding.loginToggle.toggle() }
        binding.passwordRow.setOnClickListener { editPassword() }
        showStatus()
        scope.launch {
            EamsAutomation.reloadPolicy()
            if (isShowing) showStatus()
        }
    }

    private fun showStatus() {
        showToggle(binding.refreshRow, binding.refreshToggle, binding.refreshStatus,
            EamsAutomation.refreshAvailable, EamsAutomation.autoRefresh)
        showToggle(binding.loginRow, binding.loginToggle, binding.loginStatus,
            EamsAutomation.loginAvailable, EamsAutomation.autoLogin)
        binding.passwordState.setText(
            if (EamsCredentials.exists()) R.string.eams_password_saved else R.string.eams_password_missing
        )
    }

    private fun showToggle(row: View, toggle: ToggleView, status: TextView, available: Boolean, checked: Boolean) {
        row.isEnabled = available
        toggle.isEnabled = available
        toggle.setChecked(available && checked, animate = false)
        status.setText(R.string.eams_auto_not_available)
        status.visibility = if (available) View.INVISIBLE else View.VISIBLE
    }

    private fun editPassword() {
        val dialog = SheetDialog(context)
        val form = DialogEamsPasswordBinding.inflate(dialog.layoutInflater)
        dialog.setContentView(form.root)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        editing = dialog
        var testJob: Job? = null
        dialog.setOnDismissListener {
            testJob?.cancel()
            form.accountInput.text?.clear()
            form.passwordInput.text?.clear()
            editing = null
        }
        val saved = EamsCredentials.exists()
        form.deletePassword.isVisible = saved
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
        fun changePassword(error: Int, operation: () -> Unit) {
            busy = true
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            updateButton()
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { operation() }
                    if (isShowing) showStatus()
                    dialog.dismiss()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (dialog.isShowing) Ui.toastError(context, context.getString(error))
                } finally {
                    busy = false
                    dialog.setCancelable(true)
                    dialog.setCanceledOnTouchOutside(true)
                    updateButton()
                }
            }
        }
        fun clearResult() {
            form.testState.isVisible = false
            form.studentProfile.text = ""
            form.studentProfile.isVisible = false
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
            form.testState.setText(R.string.eams_test_running)
            form.testState.isVisible = true
            updateButton()
            testJob = scope.launch {
                try {
                    val input = account ?: withContext(Dispatchers.IO) { EamsCredentials.load() }
                    if (input == null) {
                        form.testState.setText(R.string.eams_password_missing)
                        return@launch
                    }
                    val host = activity.findViewById<ViewGroup>(android.R.id.content)
                    val result = EamsLoginTest(host).check(input)
                    if (!dialog.isShowing) return@launch
                    form.testState.setText(when (result) {
                        is EamsLoginTest.Result.Profile -> if (result.submitted) R.string.eams_test_success else R.string.eams_test_reused
                        EamsLoginTest.Result.Disabled -> R.string.eams_auto_not_available
                        EamsLoginTest.Result.DifferentAccount -> R.string.eams_test_wrong_account
                        EamsLoginTest.Result.ProfileUnavailable -> R.string.eams_test_no_profile
                        EamsLoginTest.Result.Failed -> R.string.eams_test_failed
                    })
                    if (result is EamsLoginTest.Result.Profile) {
                        form.studentProfile.text = context.getString(R.string.eams_test_profile, result.name, result.number)
                        form.studentProfile.isVisible = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (dialog.isShowing) form.testState.setText(R.string.eams_test_failed)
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
            Ui.confirm(context, context.getString(R.string.eams_password_delete_title),
                context.getString(R.string.eams_password_delete_message),
                confirmText = context.getString(R.string.holiday_delete)) {
                changePassword(R.string.eams_password_delete_failed, EamsCredentials::delete)
            }
        }
        updateButton()
        dialog.show()
    }

    override fun dismiss() {
        editing?.dismiss()
        super.dismiss()
    }
}
