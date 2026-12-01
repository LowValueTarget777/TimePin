package org.timepin.app

import android.app.Activity
import android.content.*
import android.database.MatrixCursor
import android.graphics.*
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

object CalendarMedia {
    internal val filename = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(jpg|png)")
    private fun directory(c: Context) = File(c.cacheDir, "calendar-media")
    internal fun resolve(c: Context, name: String): File {
        if (!filename.matches(name)) throw FileNotFoundException()
        return File(directory(c), name)
    }
    private fun reserve(c: Context, name: String): Uri {
        val file = resolve(c, name)
        file.parentFile?.mkdirs()
        val cutoff = System.currentTimeMillis() - 24 * 3600000L
        directory(c).listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        check(file.createNewFile()) { "无法创建临时图片" }
        return Uri.Builder().scheme("content").authority(c.packageName + ".calendar-media")
            .appendPath(name).build()
    }
    fun cameraUri(c: Context, id: String): Uri = reserve(c, "$id.jpg")
    fun clearCamera(c: Context, id: String) { resolve(c, "$id.jpg").delete() }
    fun readImage(c: Context, uri: Uri): Bitmap {
        require(uri.scheme == "content") { "请选择设备中的图片" }
        return if (android.os.Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, uri)) { decoder, info, _ ->
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > 2048) decoder.setTargetSize(
                    (info.size.width * (2048.0 / longest)).toInt().coerceAtLeast(1),
                    (info.size.height * (2048.0 / longest)).toInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else AccountProfiles.sampledImage(c, uri)
    }
    fun scan(c: Context, image: Bitmap, calendarId: String, date: LocalDate, account: Account?, personal: Boolean): JSONArray {
        val bytes = ByteArrayOutputStream().use {
            check(image.compress(Bitmap.CompressFormat.JPEG, 86, it))
            it.toByteArray()
        }
        require(bytes.size <= 3 * 1024 * 1024) { "请选择较小的图片（最大 3 MiB）" }
        val data = "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        val zone = ZoneId.systemDefault().id
        val result = if (!personal) {
            requireNotNull(account) { "请登录服务器或选择个人视觉模型" }
            account.api("ai/scan", obj("calendarId" to calendarId, "image" to data, "date" to date.toString(), "timeZone" to zone))
        } else {
            val model = Vault(c).get("model") ?: error("请先配置支持图片输入的个人模型")
            val instructions = "从图片识别明确的事件，最多100项。只返回 JSON 对象 {\"events\":[{\"title\":\"标题\",\"span\":{\"kind\":\"date\",\"start\":\"YYYY-MM-DD\",\"end\":\"YYYY-MM-DD\"}}]}。全天 end 为次日。具体时间使用 kind=timed、带秒与UTC偏移的RFC3339起止时间和 zone。无法确认的省略，无结果用空数组。参考日期 $date，时区 $zone。"
            val parts = JSONArray().put(obj("type" to "text", "text" to instructions))
                .put(obj("type" to "image_url", "image_url" to obj("url" to data)))
            val response = request(model.getString("url"), "/chat/completions",
                obj("model" to model.getString("name"), "messages" to JSONArray().put(obj("role" to "user", "content" to parts))),
                bearer = model.optString("key")).body
            val choice = response.getJSONArray("choices").getJSONObject(0)
            require(choice.optString("finish_reason", "stop") == "stop") { "识别结果不完整" }
            val raw = choice.getJSONObject("message").getString("content").trim()
            JSONObject(raw.removePrefix("```json").removeSuffix("```").trim())
        }
        val events = result.getJSONArray("events")
        require(events.length() <= 100)
        return JSONArray(events.objects().map { normalize(obj("title" to it.getString("title"), "span" to it.getJSONObject("span"))) })
    }

    // This export includes selected dates only. It never reads events or member names.
    internal fun availabilityImage(days: Set<LocalDate>): Bitmap {
        require(days.size in 1..366) { "请选择 1 到 366 天" }
        val months = days.sorted().groupBy { YearMonth.from(it) }
        val rows = months.values.sumOf { (it.size + 6) / 7 }
        val height = 126 + months.size * 52 + rows * 48
        val scale = minOf(1f, kotlin.math.sqrt(4_000_000f / (760 * height)))
        val bitmap = Bitmap.createBitmap((760 * scale).toInt(), kotlin.math.ceil(height * scale).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        canvas.drawColor(Color.rgb(247, 249, 246))
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun label(value: String, x: Int, y: Int, size: Int, color: Int) {
            p.color = color; p.textSize = size.toFloat()
            canvas.drawText(value, x.toFloat(), y.toFloat(), p)
        }
        val ink = Color.rgb(24, 63, 56)
        label("我的空闲日期", 36, 57, 37, ink)
        label("TimePin", 611, 55, 22, ink)
        var y = 96
        for ((month, dates) in months) {
            label("${month.year} 年 ${month.monthValue} 月", 36, y + 26, 24, ink)
            y += 43
            for ((i, day) in dates.withIndex()) {
                val x = 36 + i % 7 * 99
                p.color = Color.rgb(222, 238, 231)
                canvas.drawRoundRect(x.toFloat(), y.toFloat(), x + 90f, y + 38f, 12f, 12f, p)
                label("${day.dayOfMonth} 周${"一二三四五六日"[day.dayOfWeek.value - 1]}", x + 9, y + 26, 20, ink)
                if (i % 7 == 6 || i == dates.lastIndex) y += 48
            }
            y += 9
        }
        return bitmap
    }
    fun shareDates(activity: Activity, days: Set<LocalDate>) {
        val snapshot = days.toSet()
        Store.io.execute {
            val result = runCatching {
                val image = availabilityImage(snapshot)
                try {
                    val uri = reserve(activity, uid() + ".png")
                    resolve(activity, requireNotNull(uri.lastPathSegment)).outputStream().use {
                        check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    uri
                } finally { image.recycle() }
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                result.onSuccess { uri ->
                    val send = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    send.clipData = ClipData.newUri(activity.contentResolver, "空闲日期", uri)
                    activity.startActivity(Intent.createChooser(send, "分享空闲日期"))
                }.onFailure { android.widget.Toast.makeText(activity, it.message, android.widget.Toast.LENGTH_SHORT).show() }
            }
        }
    }
}

class CalendarMediaProvider : ContentProvider() {
    override fun onCreate() = true
    private fun file(uri: Uri): File {
        val name = uri.pathSegments.singleOrNull() ?: throw FileNotFoundException()
        return CalendarMedia.resolve(requireNotNull(context), name).also { if (!it.isFile) throw FileNotFoundException() }
    }
    override fun getType(uri: Uri) = if (file(uri).extension == "jpg") "image/jpeg" else "image/png"
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = file(uri)
        val flags = when {
            mode == "r" -> ParcelFileDescriptor.MODE_READ_ONLY
            file.extension == "jpg" && mode in setOf("w","wt","rw","rwt") -> ParcelFileDescriptor.parseMode(mode)
            else -> throw FileNotFoundException()
        }
        return ParcelFileDescriptor.open(file, flags)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): MatrixCursor {
        val file = file(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply { addRow(columns.map { when(it) {
            OpenableColumns.DISPLAY_NAME -> if (file.extension == "png") "TimePin-空闲日期.png" else "TimePin.jpg"
            OpenableColumns.SIZE -> file.length()
            else -> null
        } }.toTypedArray()) }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
}
