package com.lantransfer

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView

/**
 * 自定义扫码界面：隐藏 zxing 自带的 ViewFinderView（它会画一条竖线/扫描线），
 * 叠加纯方框覆盖层；不锁定屏幕方向，兼容竖屏手机、折叠屏与分屏。
 */
class QrScanActivity : CaptureActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val decor = findDecorated(findViewById(android.R.id.content)) ?: return

        // 隐藏库自带取景视图（竖线/激光线来源），保留其内部扫码区域逻辑
        decor.viewFinder?.visibility = View.INVISIBLE
        decor.statusView?.visibility = View.GONE

        // 叠一层只用方框的取景层
        decor.addView(
            BoxScanOverlay(this),
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
    }

    /** 递归查找 zxing 的取景控件，避免依赖库内部资源 id（兼容不同版本布局） */
    private fun findDecorated(root: View?): DecoratedBarcodeView? {
        val group = root as? ViewGroup ?: return null
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is DecoratedBarcodeView) return child
            if (child is ViewGroup) findDecorated(child)?.let { return it }
        }
        return null
    }
}
