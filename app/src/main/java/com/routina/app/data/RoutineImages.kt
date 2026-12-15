package com.routina.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.mutableStateMapOf
import java.io.File

/** 例行程序自己的小圖，取代色塊。存在 App 的資料夾裡，檔名就是程序的 id */
object RoutineImages {

    private val images = mutableStateMapOf<String, Bitmap>()

    fun load(context: Context) {
        dir(context).listFiles()?.forEach { file ->
            BitmapFactory.decodeFile(file.path)?.let { images[file.nameWithoutExtension] = it }
        }
    }

    fun get(routineId: String): Bitmap? = images[routineId]

    /** 從 [source] 裁出正方形存起來；存不了回 false */
    fun set(context: Context, routineId: String, source: Bitmap, left: Int, top: Int, side: Int): Boolean {
        val image = AppSettings.cropSquare(source, left, top, side)
        val saved = runCatching {
            dir(context).mkdirs()
            file(context, routineId).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.getOrDefault(false)
        if (saved) images[routineId] = image
        return saved
    }

    fun remove(context: Context, routineId: String) {
        images.remove(routineId)
        file(context, routineId).delete()
    }

    private fun dir(context: Context) = File(context.applicationContext.filesDir, "routine_images")
    private fun file(context: Context, routineId: String) = File(dir(context), "$routineId.png")
}
