package com.supernova.launcher.features.media

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject

// The media system's on-device half: things no network can do — QR codes
// drawn locally (ZXing), the phone's own controls (torch, do-not-disturb,
// brightness, settings deep links, the clock's timer and alarm, launching
// apps, navigating), and the searches into the phone itself (MediaStore
// files, contacts). Permission-gated pieces degrade gracefully: the card
// says what is missing and offers the grant, nothing crashes.
@Suppress("TooManyFunctions", "MagicNumber", "ReturnCount")
object MediaLocal {

    data class LocalEntry(
        val name: String,
        val detail: String,
        val uri: String,
        val phone: String,
        val kind: String
    )

    // -- QR codes (ZXing, on-device) ----------------------------------------------

    fun qrBitmap(text: String, sizePx: Int): Bitmap? {
        if (text.isBlank()) return null
        return runCatching {
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            for (x in 0 until sizePx) {
                for (y in 0 until sizePx) {
                    bitmap.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bitmap
        }.getOrNull()
    }

    // A Wi-Fi string ("WIFI:T:WPA;S:<ssid>;P:<pass>;;") encodes like any text.
    fun wifiQrText(ssid: String, password: String, encryption: String): String =
        "WIFI:T:$encryption;S:$ssid;P:$password;;"

    // -- Flashlight ------------------------------------------------------------------

    private const val TORCH_STATE_KEY = "media_torch_on"

    fun cameraWithFlash(context: Context): String? = runCatching {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return@runCatching null
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    }.getOrNull()

    fun torchAvailable(context: Context): Boolean = cameraWithFlash(context) != null

    fun isTorchOn(context: Context): Boolean =
        FeatureStoreBool(context).get(TORCH_STATE_KEY)

    // True when the torch state actually changed (the camera may refuse while
    // another app holds it).
    fun setTorch(context: Context, on: Boolean): Boolean {
        val cameraId = cameraWithFlash(context) ?: return false
        return runCatching {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            manager.setTorchMode(cameraId, on)
            FeatureStoreBool(context).put(TORCH_STATE_KEY, on)
            true
        }.getOrDefault(false)
    }

    // -- Do not disturb ----------------------------------------------------------------

    fun dndAvailable(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

    fun isDndOn(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return@runCatching false
        manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
    }.getOrDefault(false)

    fun canChangeDnd(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return@runCatching false
        manager.isNotificationPolicyAccessGranted
    }.getOrDefault(false)

    // True when the policy actually changed (policy access may be missing —
    // the card then offers the grant screen instead).
    fun setDnd(context: Context, on: Boolean): Boolean {
        if (!canChangeDnd(context)) return false
        return runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.setInterruptionFilter(
                if (on) NotificationManager.INTERRUPTION_FILTER_ALARMS
                else NotificationManager.INTERRUPTION_FILTER_ALL
            )
            true
        }.getOrDefault(false)
    }

    // -- Volume (AudioManager, no permission needed) -----------------------------------

    private fun audioManager(context: Context): android.media.AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager

    fun volumeStream(context: Context): Int =
        audioManager(context)?.let { it.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) } ?: 0

    fun volumeMax(context: Context): Int =
        audioManager(context)?.let { it.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) }
            ?: 0

    // The current media volume as a percentage, for sliders and answers.
    fun volumePercent(context: Context): Int {
        val max = volumeMax(context)
        if (max <= 0) return 0
        return (volumeStream(context) * 100 / max).coerceIn(0, 100)
    }

    fun setVolumePercent(context: Context, percent: Int): Boolean = runCatching {
        val manager = audioManager(context) ?: return@runCatching false
        val max = manager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        if (max <= 0) return@runCatching false
        val target = (percent.coerceIn(0, 100) * max + 50) / 100
        manager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0)
        true
    }.getOrDefault(false)

    // One step up or down through the system's own volume UI (the panel the
    // hardware keys show), so the change is visible as it happens. Returns
    // the new percentage, or -1 when the phone refused.
    fun adjustVolume(context: Context, up: Boolean): Int = runCatching {
        val manager = audioManager(context) ?: return@runCatching -1
        manager.adjustStreamVolume(
            android.media.AudioManager.STREAM_MUSIC,
            if (up) android.media.AudioManager.ADJUST_RAISE
            else android.media.AudioManager.ADJUST_LOWER,
            android.media.AudioManager.FLAG_SHOW_UI
        )
        volumePercent(context)
    }.getOrDefault(-1)

    fun setMuted(context: Context, muted: Boolean): Boolean = runCatching {
        val manager = audioManager(context) ?: return@runCatching false
        manager.setStreamVolume(
            android.media.AudioManager.STREAM_MUSIC,
            if (muted) 0 else volumeMax(context).coerceAtLeast(1),
            android.media.AudioManager.FLAG_SHOW_UI
        )
        true
    }.getOrDefault(false)

    // -- Brightness ---------------------------------------------------------------------

    fun canWriteSettings(context: Context): Boolean =
        runCatching { Settings.System.canWrite(context) }.getOrDefault(false)

    fun currentBrightness(context: Context): Int = runCatching {
        Settings.System.getInt(
            context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1
        )
    }.getOrDefault(-1)

    fun setBrightness(context: Context, value: Int): Boolean {
        if (!canWriteSettings(context)) return false
        return runCatching {
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                value.coerceIn(0, 255)
            )
            true
        }.getOrDefault(false)
    }

    // -- The card payloads: toggles and deep links ---------------------------------------

    // The quick-toggle card: flashlight, DND and brightness when the phone
    // has them, each with its current state and what granting would unlock.
    fun togglesCard(context: Context): MediaCard {
        val toggles = JSONArray()
        if (torchAvailable(context)) {
            toggles.put(
                JSONObject()
                    .put("kind", "flashlight")
                    .put("label", "Flashlight")
                    .put("on", isTorchOn(context))
            )
        }
        if (dndAvailable()) {
            toggles.put(
                JSONObject()
                    .put("kind", "dnd")
                    .put("label", "Do not disturb")
                    .put("on", isDndOn(context))
                    .put("needsGrant", !canChangeDnd(context))
            )
        }
        toggles.put(
            JSONObject()
                .put("kind", "volume")
                .put("label", "Volume")
                .put("value", volumePercent(context))
                .put("max", 100)
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            toggles.put(
                JSONObject()
                    .put("kind", "brightness")
                    .put("label", "Brightness")
                    .put("value", currentBrightness(context))
                    .put("needsGrant", !canWriteSettings(context))
            )
        }
        return MediaCard(
            mediaType = MediaCard.TYPE_SYSTEM_CONTROL,
            title = "Phone controls",
            subtitle = "Toggles for this phone",
            payloadJson = JSONObject().put("control", MediaCard.CONTROL_TOGGLES).put("toggles", toggles)
        )
    }

    // The deep-link card: one-tap buttons into the system's own screens and
    // the clock's timer/alarm confirmations.
    fun linksCard(vararg entries: Pair<String, JSONObject>): MediaCard {
        val links = JSONArray()
        entries.forEach { (_, json) -> links.put(json) }
        return MediaCard(
            mediaType = MediaCard.TYPE_SYSTEM_CONTROL,
            title = "Phone controls",
            subtitle = "One-tap shortcuts",
            payloadJson = JSONObject().put("control", MediaCard.CONTROL_LINKS).put("links", links)
        )
    }

    fun settingsLink(label: String, action: String): JSONObject =
        JSONObject().put("kind", "settings").put("label", label).put("action", action)

    fun timerLink(seconds: Long, label: String): JSONObject =
        JSONObject().put("kind", "timer").put("label", label).put("seconds", seconds)

    fun alarmLink(hour: Int, minute: Int, label: String): JSONObject =
        JSONObject().put("kind", "alarm").put("label", label)
            .put("hour", hour).put("minute", minute)

    fun appLink(label: String, packageName: String): JSONObject =
        JSONObject().put("kind", "open_app").put("label", label).put("package", packageName)

    fun navigateLink(place: String): JSONObject =
        JSONObject().put("kind", "navigate").put("label", "Navigate to $place").put("place", place)

    // -- Direct actions (run now, no card needed) ------------------------------------------

    // The system screens, by the card's "settings" action name.
    fun settingsIntent(action: String): Intent? = runCatching {
        Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }.getOrNull()

    // The clock app's own timer and alarm screens (with their confirmations).
    fun openTimer(context: Context, seconds: Long): Boolean = runCatching {
        context.startActivity(
            Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, "Strata timer")
        )
        true
    }.getOrDefault(false)

    fun openAlarm(context: Context, hour: Int, minute: Int): Boolean = runCatching {
        context.startActivity(
            Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
                .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
        )
        true
    }.getOrDefault(false)

    fun openApp(context: Context, packageName: String): Boolean = runCatching {
        val launch = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: return@runCatching false
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    // An installed app whose name contains the ask (the card's open_app).
    fun findApp(context: Context, query: String): String? = runCatching {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val packages = context.packageManager.queryIntentActivities(launcher, 0)
        val lower = query.lowercase()
        packages.firstOrNull { info ->
            info.loadLabel(context.packageManager).toString().lowercase().contains(lower)
        }?.activityInfo?.packageName
    }.getOrNull()

    fun navigate(context: Context, place: String): Boolean = runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)

    // -- Local files (MediaStore) -----------------------------------------------------------

    // What the phone's own storage gives for the ask: documents, PDFs and
    // downloads whose name matches. On Android 10+ the system only shows
    // what the granted permissions allow — an empty list with the grant
    // hint is the honest answer, not an error.
    fun searchFiles(context: Context, query: String, limit: Int = 12): List<LocalEntry> {
        val collection = android.provider.MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            android.provider.MediaStore.Files.FileColumns._ID,
            android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME,
            android.provider.MediaStore.Files.FileColumns.DATE_MODIFIED,
            android.provider.MediaStore.Files.FileColumns.MIME_TYPE,
            android.provider.MediaStore.Files.FileColumns.SIZE
        )
        val selection = "${android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%$query%")
        val sort = "${android.provider.MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
        return runCatching {
            val entries = mutableListOf<LocalEntry>()
            context.contentResolver.query(collection, projection, selection, args, sort)?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(projection[0])
                val nameIndex = cursor.getColumnIndexOrThrow(projection[1])
                val dateIndex = cursor.getColumnIndexOrThrow(projection[2])
                val mimeIndex = cursor.getColumnIndexOrThrow(projection[3])
                while (cursor.moveToNext() && entries.size < limit) {
                    val id = cursor.getLong(idIndex)
                    val name = cursor.getString(nameIndex) ?: continue
                    val date = cursor.getLong(dateIndex)
                    val mime = cursor.getString(mimeIndex).orEmpty()
                    entries += LocalEntry(
                        name = name,
                        detail = "${dateLabel(date)} · ${mime.ifBlank { "file" }}",
                        uri = "$collection/$id",
                        phone = "",
                        kind = MediaCard.FINDER_FILES
                    )
                }
            }
            entries
        }.getOrNull().orEmpty()
    }

    private fun dateLabel(epochSeconds: Long): String =
        java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.getDefault())
            .format(java.util.Date(epochSeconds * 1000))

    // -- Local contacts ----------------------------------------------------------------------

    fun hasContactsPermission(context: Context): Boolean = runCatching {
        context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun searchContacts(context: Context, query: String, limit: Int = 8): List<LocalEntry> {
        if (!hasContactsPermission(context)) return emptyList()
        return runCatching {
            val entries = mutableListOf<LocalEntry>()
            context.contentResolver.query(
                android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                "${android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$query%"),
                null
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndexOrThrow(
                    android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                )
                val numberIndex = cursor.getColumnIndexOrThrow(
                    android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
                )
                while (cursor.moveToNext() && entries.size < limit) {
                    val name = cursor.getString(nameIndex) ?: continue
                    val number = cursor.getString(numberIndex).orEmpty()
                    entries += LocalEntry(
                        name = name,
                        detail = number,
                        uri = "",
                        phone = number,
                        kind = MediaCard.FINDER_CONTACTS
                    )
                }
            }
            entries
        }.getOrNull().orEmpty()
    }

    // The simplest possible boolean store: the torch has no readable state,
    // so its last known state rides in the app's own preferences.
    private class FeatureStoreBool(context: Context) {
        private val prefs = context.getSharedPreferences("media_system", Context.MODE_PRIVATE)
        fun get(key: String): Boolean = prefs.getBoolean(key, false)
        fun put(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()
    }
}
