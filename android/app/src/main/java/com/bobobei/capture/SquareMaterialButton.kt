package com.bobobei.capture

import android.content.Context
import android.util.AttributeSet
import com.google.android.material.button.MaterialButton

/** 传统模式预设网格用的正方形按钮：宽度由 GridLayout 列权重决定，高度跟随宽度。 */
class SquareMaterialButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.materialButtonStyle,
) : MaterialButton(context, attrs, defStyleAttr) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
        val w = measuredWidth
        setMeasuredDimension(w, w)
    }
}
