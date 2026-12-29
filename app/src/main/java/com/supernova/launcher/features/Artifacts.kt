package com.supernova.launcher.features

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Icon
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

// Web pages the AI wrote and the user kept ("artifacts"): saved from a
// code block's full-screen preview, listed in the AI area's Artifacts,
// reopenable there, and pinnable to the home screen as a shortcut that
// opens the same full-screen preview. Files live in
// filesDir/artifacts; the index is JSON in the features prefs, newest
// first.
object Artifacts {

    data class Artifact(val id: String, val title: String, val ts: Long, val file: String)

    private const val MAX_ARTIFACTS = 50
    private const val TITLE_MAX = 60
    private const val ID_CHARS = 8
    private const val ICON_SIZE_PX = 192
    private const val ICON_CORNER_RADIUS = 36f
    private const val GLYPH_TEXT_SIZE = 64f
    private const val GLYPH_BASELINE_FRACTION = 0.38f

    private fun dir(context: Context): File =
        File(context.filesDir, "artifacts").apply { mkdirs() }

    fun list(context: Context): List<Artifact> {
        val raw = FeatureStore.prefs(context).getString("artifacts", null) ?: return emptyList()
        return runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Artifact(
                    o.optString("id"), o.optString("title"),
                    o.optLong("ts"), o.optString("file")
                )
            }.filter { it.id.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, html: String): Artifact {
        val id = UUID.randomUUID().toString().take(ID_CHARS)
        val file = File(dir(context), "$id.html")
        file.writeText(html)
        val artifact = Artifact(
            id,
            titleOf(html).ifBlank { "Web page" },
            System.currentTimeMillis(),
            file.absolutePath
        )
        writeIndex(context, (listOf(artifact) + list(context)).take(MAX_ARTIFACTS))
        return artifact
    }

    fun html(context: Context, id: String): String? =
        list(context).firstOrNull { it.id == id }
            ?.let { runCatching { File(it.file).readText() }.getOrNull() }

    fun delete(context: Context, id: String) {
        list(context).firstOrNull { it.id == id }
            ?.let { runCatching { File(it.file).delete() } }
        writeIndex(context, list(context).filter { it.id != id })
    }

    fun titleOf(html: String): String {
        val match = Regex(
            "<title>(.*?)</title>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(html)
        val raw = match?.groupValues?.getOrNull(1).orEmpty()
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return raw.take(TITLE_MAX)
    }

    // Asks the launcher to pin this artifact to the home screen as a
    // shortcut opening its full-screen preview. False when pinning is not
    // supported here, so the caller can explain.
    @Suppress("ReturnCount")
    fun pinToHome(context: Context, artifact: Artifact): Boolean {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        if (!manager.isRequestPinShortcutSupported) return false
        val intent = Intent(context, HtmlPreviewActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(HtmlPreviewActivity.EXTRA_ARTIFACT_ID, artifact.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val info = ShortcutInfo.Builder(context, "artifact_${artifact.id}")
            .setShortLabel(artifact.title)
            .setLongLabel(artifact.title)
            .setIcon(Icon.createWithBitmap(iconBitmap(artifact.title)))
            .setIntent(intent)
            .build()
        return runCatching { manager.requestPinShortcut(info, null) }.getOrDefault(false)
    }

    // A simple tile for the pinned shortcut: the page's first letter on a
    // dark rounded square.
    @Suppress("MagicNumber")
    private fun iconBitmap(title: String): Bitmap {
        val bitmap = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = 0xFF1A1C22.toInt()
        canvas.drawRoundRect(
            0f, 0f, ICON_SIZE_PX.toFloat(), ICON_SIZE_PX.toFloat(),
            ICON_CORNER_RADIUS, ICON_CORNER_RADIUS, paint
        )
        paint.color = android.graphics.Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = GLYPH_TEXT_SIZE
        paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
        val letter = title.trim().firstOrNull()?.uppercase() ?: "?"
        canvas.drawText(
            letter,
            ICON_SIZE_PX / 2f,
            ICON_SIZE_PX / 2f + GLYPH_TEXT_SIZE * GLYPH_BASELINE_FRACTION,
            paint
        )
        return bitmap
    }

    private fun writeIndex(context: Context, all: List<Artifact>) {
        val arr = JSONArray()
        all.forEach { a ->
            arr.put(
                JSONObject().put("id", a.id).put("title", a.title)
                    .put("ts", a.ts).put("file", a.file)
            )
        }
        FeatureStore.prefs(context).edit().putString("artifacts", arr.toString()).apply()
    }
}
