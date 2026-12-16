package com.zhusijiao.app.ui.common

import android.content.Context
import android.util.AttributeSet

/** 专用于 XML 居中加载态的自动旋转呼吸环，挂上窗口即平稳旋转，无需宿主手动驱动。 */
class LoadingRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SyncStatusIconView(context, attrs, defStyleAttr) {
    init {
        state = State.LOADING
    }
}
