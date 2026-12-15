package com.zhusijiao.app.ui.eams

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.zhusijiao.app.R
import com.zhusijiao.app.data.ApiClient
import com.zhusijiao.app.data.EamsImportLog
import com.zhusijiao.app.ui.common.ActionSheet
import com.zhusijiao.app.util.Rpx
import com.zhusijiao.app.util.Ui
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 教务导入诊断日志的统一交互：上报后端（返回唯一编号、支持随时删除）与本地导出分享。
 * 供 [EamsWebActivity]（教务登录/抓取页）与 [com.zhusijiao.app.ui.importer.ImportActivity]（解析预览页）共用。
 */
class EamsDiagnosticFlow(
    private val activity: AppCompatActivity,
    private val collectPayload: (onReady: (JSONObject) -> Unit) -> Unit
) {

    fun showSheet() {
        val uploaded = EamsImportLog.listUploaded()
        val items = mutableListOf(
            ActionSheet.Item(activity.getString(R.string.eams_log_upload), R.drawable.ic_menu_share, group = 0) {
                confirmAndUpload()
            },
            ActionSheet.Item(activity.getString(R.string.eams_log_export), R.drawable.ic_menu_export, group = 0) {
                exportFile()
            }
        )
        if (uploaded.isNotEmpty()) {
            items += ActionSheet.Item(
                activity.getString(R.string.eams_log_delete_remote),
                R.drawable.ic_menu_delete,
                danger = true
            ) {
                chooseRemoteToDelete(uploaded)
            }
        }
        ActionSheet(activity, activity.getString(R.string.eams_log_sheet_title), items).show()
    }

    fun showFailureDialog(title: String, message: String) {
        Ui.confirm(
            activity,
            title = title,
            message = message,
            confirmText = activity.getString(R.string.eams_log_sheet_title),
            cancelText = activity.getString(R.string.common_known)
        ) {
            showSheet()
        }
    }

    private fun confirmAndUpload() {
        Ui.confirm(
            activity,
            title = activity.getString(R.string.eams_log_upload_confirm_title),
            message = activity.getString(R.string.eams_log_upload_confirm_message),
            confirmText = activity.getString(R.string.eams_log_upload)
        ) {
            collectPayload { payload ->
                Ui.toastLoading(activity, activity.getString(R.string.eams_log_uploading))
                activity.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { EamsImportLog.saveLastLocally(payload) }
                        val record = ApiClient.uploadImportDiagnostic(payload)
                        if (activity.isFinishing || activity.isDestroyed) return@launch
                        showUploadSuccessDialog(record.id)
                    } catch (e: Exception) {
                        if (activity.isFinishing || activity.isDestroyed) return@launch
                        Ui.confirm(
                            activity,
                            title = activity.getString(R.string.eams_log_upload_failed_title),
                            message = activity.getString(
                                R.string.eams_log_upload_failed_message,
                                e.message ?: activity.getString(R.string.eams_error_unknown)
                            ),
                            confirmText = activity.getString(R.string.eams_log_export),
                            cancelText = activity.getString(R.string.common_known)
                        ) {
                            sharePayload(payload)
                        }
                    }
                }
            }
        }
    }

    private fun showUploadSuccessDialog(id: String) {
        Ui.confirm(
            activity,
            title = activity.getString(R.string.eams_log_upload_ok_title),
            message = activity.getString(R.string.eams_log_upload_ok_message, id),
            confirmText = activity.getString(R.string.eams_log_copy_id),
            cancelText = activity.getString(R.string.eams_log_delete_remote),
            onCancel = { confirmDeleteRemote(id) }
        ) {
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("diagnostic_id", id))
            Ui.toastSuccess(activity, activity.getString(R.string.eams_log_id_copied, id))
        }
    }

    private fun exportFile() {
        collectPayload { payload -> sharePayload(payload) }
    }

    private fun sharePayload(payload: JSONObject) {
        activity.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { EamsImportLog.saveLastLocally(payload) }
                EamsImportLog.shareAsFile(activity, payload)
            } catch (e: Exception) {
                Ui.toastError(
                    activity,
                    activity.getString(R.string.eams_log_export_failed, e.message ?: activity.getString(R.string.eams_error_unknown))
                )
            }
        }
    }

    private fun chooseRemoteToDelete(records: List<EamsImportLog.UploadedRecord>) {
        if (records.size == 1) {
            confirmDeleteRemote(records.first().id)
            return
        }
        ActionSheet(
            activity,
            activity.getString(R.string.eams_log_delete_remote),
            records.map { rec ->
                ActionSheet.Item(rec.id, R.drawable.ic_menu_delete, danger = true) {
                    confirmDeleteRemote(rec.id)
                }
            }
        ).show()
    }

    private fun confirmDeleteRemote(id: String) {
        Ui.confirm(
            activity,
            title = activity.getString(R.string.eams_log_delete_confirm_title),
            message = activity.getString(R.string.eams_log_delete_confirm_message, id),
            confirmText = activity.getString(R.string.eams_log_delete_confirm_btn),
            confirmColor = ContextCompat.getColor(activity, R.color.danger)
        ) {
            Ui.toastLoading(activity, activity.getString(R.string.eams_log_deleting))
            activity.lifecycleScope.launch {
                try {
                    ApiClient.deleteImportDiagnostic(id)
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        Ui.toastSuccess(activity, activity.getString(R.string.eams_log_deleted, id))
                    }
                } catch (e: Exception) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        Ui.toastError(
                            activity,
                            activity.getString(R.string.eams_log_delete_failed, e.message ?: activity.getString(R.string.eams_error_unknown))
                        )
                    }
                }
            }
        }
    }

    companion object {
        /** 顶栏右侧统一风格的「日志」文字按钮。 */
        fun headerAction(activity: AppCompatActivity, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = activity.getString(R.string.eams_log_action)
            setTextColor(Color.parseColor("#287760"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(Rpx.dp(10f), Rpx.dp(6f), Rpx.dp(10f), Rpx.dp(6f))
            setBackgroundResource(R.drawable.bg_menu_row)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }
}
