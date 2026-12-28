package com.haecksenwerk.nico

import android.graphics.*
import android.graphics.drawable.Drawable

/** Monitor controls use the same 24 unit stroke grid, including the offline viewfinder. */
internal class ScopeMark(private val kind: String, tintColor: Int) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        strokeWidth = 1.65f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        style = Paint.Style.STROKE
    }
    override fun draw(c: Canvas) {
        c.save()
        c.translate(bounds.left.toFloat(),bounds.top.toFloat())
        c.scale(bounds.width()/24f,bounds.height()/24f)
        fun line(a:Int,b:Int,x:Int,y:Int) = c.drawLine(a.toFloat(),b.toFloat(),x.toFloat(),y.toFloat(),p)
        fun frame() = c.drawRoundRect(2f,4f,22f,20f,2f,2f,p)
        when (kind) {
            "峰值" -> {
                line(2,9,2,4); line(2,4,7,4); line(17,4,22,4); line(22,4,22,9)
                line(2,15,2,20); line(2,20,7,20); line(17,20,22,20); line(22,20,22,15)
                line(5,13,8,13); line(8,13,11,8); line(11,8,14,16); line(14,16,16,12); line(16,12,19,12)
            }
            "斑马" -> {
                frame(); c.clipRect(2f,4f,22f,20f)
                for (i in -6..22 step 5) line(i,20,i+11,4)
            }
            "直方图" -> {
                line(2,20,22,20)
                for ((i,h) in listOf(5,10,14,8,5,10,3).withIndex()) line(3+3*i,18,3+3*i,18-h)
            }
            "网格" -> { frame(); line(9,4,9,20); line(15,4,15,20); line(2,9,22,9); line(2,15,22,15) }
            "回看" -> {
                frame(); c.drawCircle(8f,9f,1.6f,p)
                line(3,18,9,13); line(9,13,12,16); line(12,16,17,10); line(17,10,22,15)
            }
            "保存" -> {
                line(12,2,12,15); line(7,10,12,15); line(12,15,17,10)
                line(3,15,3,21); line(3,21,21,21); line(21,21,21,15)
            }
            "更多" -> for (x in 5..19 step 7) c.drawCircle(x.toFloat(),12f,1f,p)
            else -> {
                frame(); c.drawCircle(12f,12f,4.8f,p)
                line(2,12,5,12); line(19,12,22,12); line(12,4,12,6); line(12,18,12,20)
            }
        }
        c.restore()
    }
    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { p.colorFilter = filter }
    @Deprecated("Drawable API")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
