package com.pyassist.api.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.benjaminwan.ocrlibrary.OcrEngine
import com.pyassist.api.accessibility.PyAccessibilityService
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Python→Kotlin：本地视觉能力——OcrLite（RapidOCR 系 dbNet+CRNN，模型自带全离线）中文 OCR
 * + TemplateMatcher 模板匹配，经 PyAssistBridge.vision 暴露给 pyext.vision；
 * 云端 G2 Phone Use 的本地补充，全程不联网、不依赖 GMS。
 * 运行在 :py 进程，截图依赖同进程 PyAccessibilityService；OCR 为 JNI 同步调用，调用方是
 * Python 执行线程（非主线程），阻塞可接受。
 */
class VisionApi(private val context: android.content.Context) {

    private val engine by lazy { OcrEngine(context.applicationContext) }

    /** Python→Kotlin：当前屏幕截图离线 OCR → JSON {"text":..,"blocks":[{text,left,top,right,bottom}]}；未授权/识别失败返回 null（Python 侧 None）。 */
    fun ocrScreen(): String? {
        val bmp = PyAccessibilityService.instance?.screenshotBitmap() ?: return null
        try {
            return recognizeToJson(bmp)
        } finally {
            bmp.recycle()
        }
    }

    /** Python→Kotlin：图片文件离线 OCR → JSON（结构同 ocrScreen）；文件不可解码/识别失败返回 null。 */
    fun ocrImage(path: String): String? {
        val bmp = BitmapFactory.decodeFile(path)
        if (bmp == null) {
            android.util.Log.w("VisionApi", "ocrImage 解码失败: $path")
            return null
        }
        try {
            return recognizeToJson(bmp)
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Python→Kotlin：截屏 + NCC 模板匹配 → JSON {"found","x","y","score"}
     * （x/y = 匹配框中心的屏幕真实像素坐标，score 为 NCC 得分，found = score≥threshold）；
     * [left,top,right,bottom] 限定搜索矩形，右<=左或下<=上（如全 0）视为整屏；截屏失败/模板不可解码返回 null。
     */
    fun findTemplate(
        templatePath: String, threshold: Double,
        left: Int, top: Int, right: Int, bottom: Int
    ): String? {
        val tplBmp = BitmapFactory.decodeFile(templatePath) ?: return null
        val screenBmp = PyAccessibilityService.instance?.screenshotBitmap()
        if (screenBmp == null) {
            tplBmp.recycle()
            return null
        }
        try {
            val screen = grayOf(screenBmp)
            val template = grayOf(tplBmp)
            val region = if (right > left && bottom > top) intArrayOf(left, top, right, bottom) else null
            val m = TemplateMatcher.find(screen, template, region)
            val found = m != null && m.score >= threshold
            return buildJsonObject {
                put("found", found)
                put("x", if (found) m!!.x + template.width / 2 else 0)
                put("y", if (found) m!!.y + template.height / 2 else 0)
                put("score", m?.score ?: 0.0)
            }.toString()
        } finally {
            screenBmp.recycle()
            tplBmp.recycle()
        }
    }

    /** Kotlin 内部：Bitmap → 灰度图（ARGB_8888 取像素数组）。 */
    private fun grayOf(bmp: Bitmap): TemplateMatcher.GrayImage {
        val pixels = IntArray(bmp.width * bmp.height)
        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return TemplateMatcher.grayFromArgb(pixels, bmp.width, bmp.height)
    }

    /** Kotlin 内部：OcrLite 识别（JNI 同步）→ 契约 JSON；失败返回 null。 */
    private fun recognizeToJson(bmp: Bitmap): String? {
        val boxImg = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
        val result = try {
            engine.detect(bmp, boxImg, OCR_MAX_SIDE_LEN)
        } catch (t: Throwable) {
            android.util.Log.e("VisionApi", "OcrLite 识别失败", t)
            return null
        } finally {
            boxImg.recycle()
        }
        return buildJsonObject {
            put("text", result.strRes)
            putJsonArray("blocks") {
                for (block in result.textBlocks) {
                    val pts = block.boxPoint
                    if (pts.isNullOrEmpty()) continue
                    addJsonObject {
                        put("text", block.text)
                        put("left", pts.minOf { it.x })
                        put("top", pts.minOf { it.y })
                        put("right", pts.maxOf { it.x })
                        put("bottom", pts.maxOf { it.y })
                    }
                }
            }
        }.toString()
    }

    private companion object {
        /** 识别前按长边缩放的像素上限，兼顾速度与精度 */
        const val OCR_MAX_SIDE_LEN = 1280
    }
}
