package com.yintop.oooplay.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import kotlin.concurrent.thread
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * 专辑封面加载器：后台线程按目标尺寸采样解码，两级缓存——
 * 内存 LruCache 优先，其次应用磁盘缓存目录（cacheDir/covers），最后回源 MediaStore 封面文件。
 * 路径为空 / 解码失败时回调 null，由调用方回退到色相渐变占位。
 */
class CoverLoader(
    context: Context,
    private val targetPx: Int = 256,
) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val diskDir = File(appContext.cacheDir, DISK_DIR).apply { mkdirs() }

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    fun load(path: String?, callback: (Bitmap?) -> Unit) {
        if (path.isNullOrEmpty()) {
            callback(null)
            return
        }
        cache.get(path)?.let { callback(it); return }
        thread {
            val bmp = loadFromDisk(path) ?: decodeSampled(path)?.also { writeToDisk(path, it) }
            if (bmp != null) cache.put(path, bmp)
            main.post { callback(bmp) }
        }
    }

    private fun loadFromDisk(path: String): Bitmap? {
        val file = diskFile(path) ?: return null
        if (!file.exists()) return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (e: Exception) {
            null
        }
    }

    private fun writeToDisk(path: String, bmp: Bitmap) {
        val file = diskFile(path) ?: return
        try {
            FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            trimDiskCache()
        } catch (e: Exception) {
            // 磁盘写入失败不影响内存缓存
        }
    }

    /** 磁盘封面超上限时按最后修改时间清理最旧的一批。 */
    private fun trimDiskCache() {
        val files = diskDir.listFiles() ?: return
        if (files.size <= MAX_DISK_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_DISK_FILES)
            .forEach { it.delete() }
    }

    private fun diskFile(path: String): File? {
        val hash = md5(path) ?: return null
        return File(diskDir, "$hash.jpg")
    }

    private fun md5(input: String): String? = try {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        digest.joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        null
    }

    private fun decodeSampled(path: String): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calcSample(bounds.outWidth, bounds.outHeight, targetPx)
                inJustDecodeBounds = false
            }
            BitmapFactory.decodeFile(path, opts)
        } catch (e: Exception) {
            null
        }
    }

    private fun calcSample(rawW: Int, rawH: Int, target: Int): Int {
        if (rawW <= 0 || rawH <= 0) return 1
        var sample = 1
        while (rawW / sample >= target * 2 && rawH / sample >= target * 2) sample *= 2
        return sample
    }

    companion object {
        private const val DISK_DIR = "covers"
        private const val MAX_DISK_FILES = 128
        private val MAX_CACHE_KB = (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt()
    }
}
