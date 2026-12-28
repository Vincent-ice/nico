package com.haecksenwerk.nico

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.*
import kotlin.math.*

internal object PhotoExport {
    fun dimensions(w: Int, h: Int, ratio: Float, scale: Int = 1): Pair<Int,Int> {
        require(w > 0 && h > 0 && ratio in 1f..2f && scale > 0)
        return max(1,(w * ratio / scale).roundToInt()) to max(1,(h.toFloat()/scale).roundToInt())
    }

    // Find the largest decodable JPEG header in a NEF, never treat the RAW sensor data as RGB.
    internal fun candidates(input: InputStream): List<Long> {
        val offsets = mutableListOf<Long>()
        val bytes = ByteArray(65536)
        var seq = 0
        var offset = 0L
        while (offsets.size < 64) {
            val n = input.read(bytes)
            if (n <= 0) break
            for (i in 0 until n) {
                seq = ((seq shl 8) or (bytes[i].toInt() and 255)) and 0xffffff
                if (seq == 0xffd8ff) {
                    offsets.add(offset + i - 2)
                    if (offsets.size == 64) break
                }
            }
            offset += n
        }
        return offsets
    }

    private fun previewOffset(file: File): Long {
        var pixels = 0L
        var best = -1L
        for (offset in file.inputStream().use { candidates(it) }) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            file.inputStream().use {
                it.channel.position(offset)
                BitmapFactory.decodeStream(it, null, o)
            }
            val area = o.outWidth.toLong() * o.outHeight
            if (o.outWidth > 0 && o.outHeight > 0 && area > pixels && o.outMimeType == "image/jpeg") {
                pixels = area
                best = offset
            }
        }
        check(best >= 0) { "NEF 中未找到可用的 JPEG 预览" }
        return best
    }

    @Suppress("DEPRECATION")
    private fun expand(source: File, offset: Long, dest: File, ratio: Float): Pair<Int,Int> {
        source.inputStream().use { stream ->
            stream.channel.position(offset)
            // Use a buffered stream so the decoder starts at the embedded JPEG rather than file byte zero.
            val decoder = BitmapRegionDecoder.newInstance(stream.buffered(), false)
                ?: error("无法读取 JPEG")
            try {
                val w = decoder.width
                val h = decoder.height
                var sample = 1
                while (sample <= 4) {
                    val (ow,oh) = dimensions(w,h,ratio,sample)
                    if (ow.toLong()*oh > 46000000 || (Build.VERSION.SDK_INT <= 25 &&
                            ow.toLong()*oh*4 > Runtime.getRuntime().maxMemory()*0.65)) {
                        sample *= 2
                        continue
                    }
                    try {
                        val result = Bitmap.createBitmap(ow,oh,Bitmap.Config.ARGB_8888)
                        try {
                            val canvas = Canvas(result)
                            val pen = Paint(Paint.FILTER_BITMAP_FLAG)
                            val opt = BitmapFactory.Options().apply { inSampleSize = sample }
                            var y = 0
                            while (y < h) {
                                val end = min(y + 256*sample,h)
                                val strip = decoder.decodeRegion(Rect(0,y,w,end),opt)
                                    ?: error("JPEG 解码失败")
                                try {
                                    canvas.drawBitmap(strip,null,Rect(0,y/sample,ow,if (end==h) oh else end/sample),pen)
                                } finally { strip.recycle() }
                                y = end
                            }
                            dest.outputStream().buffered().use {
                                check(result.compress(Bitmap.CompressFormat.JPEG,96,it)) { "JPEG 编码失败" }
                            }
                            return ow to oh
                        } finally { result.recycle() }
                    } catch (_: OutOfMemoryError) {
                        sample *= 2
                    }
                }
                error("可用内存不足")
            } finally { decoder.recycle() }
        }
    }

    @Suppress("DEPRECATION")
    private fun publish(context: Context, jpeg: File, name: String) {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME,name)
                put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/NICO Studio")
                put(MediaStore.Images.Media.IS_PENDING,1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values)
                ?: error("无法创建相册文件")
            try {
                val out = resolver.openOutputStream(uri) ?: error("无法写入相册")
                out.use { dest -> jpeg.inputStream().use { it.copyTo(dest) } }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING,0)
                check(resolver.update(uri,values,null,null) > 0) { "保存失败" }
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri,null,null) }
                throw t
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),"NICO Studio")
            check(dir.isDirectory || dir.mkdirs()) { "无法创建相册" }
            val file = File(dir,name)
            check(file.createNewFile()) { "文件名重复，请重试" }
            try { jpeg.copyTo(file,overwrite=true) } catch (t: Throwable) { file.delete(); throw t }
            MediaScannerConnection.scanFile(context,arrayOf(file.absolutePath),arrayOf("image/jpeg"),null)
        }
    }

    fun save(context: Context, file: File, filename: String, ratio: Float): String {
        val nef = filename.endsWith(".nef",true)
        val offset = if (nef) previewOffset(file) else 0L
        val output = File.createTempFile("studio-", ".jpg", context.cacheDir)
        try {
            val (w,h) = expand(file,offset,output,ratio)
            val orientation = try {
                ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION,1)
            } catch (_: IOException) { 1 }
            if (orientation in 2..8) {
                ExifInterface(output.absolutePath).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION,orientation.toString())
                    saveAttributes()
                }
            }
            val base = filename.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"),"_").take(55)
            val factor = ratio.toString().removeSuffix(".0")
            publish(context,output,"${base}_${factor}x_${System.currentTimeMillis()}.jpg")
            return (if (nef) "NEF 内嵌预览" else "JPEG") + "  $w × $h"
        } finally { output.delete() }
    }
}
