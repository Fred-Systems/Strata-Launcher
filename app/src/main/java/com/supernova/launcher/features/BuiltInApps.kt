package com.supernova.launcher.features

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import java.io.File

// Strata's own built-in "apps" that the user may remove for good: AI,
// Notes, Gallery, Files and Camera. Deleting one disables its activity
// (and its launcher alias) for this user and wipes what it stored —
// for AI that is every chat and every AI setting; for Notes, the notes
// themselves. Strata's Settings and the disguised Phone settings are
// deliberately NOT in this set: the phone must always keep a way home
// through its own settings.
@Suppress("TooManyFunctions")
object BuiltInApps {

    const val AI = "ai"
    const val NOTES = "notes"
    const val GALLERY = "gallery"
    const val FILES = "files"
    const val CAMERA = "camera"

    data class BuiltIn(
        val id: String,
        val label: String,
        val activity: String,
        val alias: String?
    )

    val DELETABLE: List<BuiltIn> = listOf(
        BuiltIn(AI, "Strata AI", AiActivity::class.java.name, ALIAS_PACKAGE + "AiLauncherAlias"),
        BuiltIn(NOTES, "Notes", NotesActivity::class.java.name, ALIAS_PACKAGE + "NotesAlias"),
        BuiltIn(
            GALLERY, "Gallery", SafeGalleryActivity::class.java.name,
            ALIAS_PACKAGE + "SafeGalleryAlias"
        ),
        BuiltIn(
            FILES, "Files", SafeFilesActivity::class.java.name,
            ALIAS_PACKAGE + "SafeFilesAlias"
        ),
        BuiltIn(
            CAMERA, "Camera", SafeCameraActivity::class.java.name,
            ALIAS_PACKAGE + "SafeCameraAlias"
        )
    )

    private const val ALIAS_PACKAGE = "com.supernova.launcher.features."

    // The deletable built-in behind a package/class pair (an item's own
    // or a drawer app's), or null for anything else — third-party apps
    // and the undeletable Settings screens included.
    fun deletableFor(context: Context, packageName: String?, className: String?): BuiltIn? {
        if (packageName != context.packageName || className.isNullOrBlank()) return null
        return DELETABLE.firstOrNull { builtIn ->
            className == builtIn.activity || className == builtIn.alias ||
                className.endsWith("." + builtIn.activity.substringAfterLast('.')) ||
                (builtIn.alias != null &&
                    className.endsWith("." + builtIn.alias.substringAfterLast('.')))
        }
    }

    fun isDeleted(context: Context, id: String): Boolean =
        FeatureStore.prefs(context).getBoolean("builtin_${id}_deleted", false)

    // Permanent removal, as confirmed by the user: components disabled
    // (the app's screens stop existing for every entry point), stored
    // data wiped, and the deletion remembered so gates (the AI corner
    // button) stay closed. The user's own photos and files are never
    // touched — Gallery/Files/Camera hold no data of their own here.
    fun delete(context: Context, builtIn: BuiltIn) {
        val manager = context.packageManager
        listOfNotNull(builtIn.activity, builtIn.alias).forEach { className ->
            runCatching {
                manager.setComponentEnabledSetting(
                    ComponentName(context, className),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
        when (builtIn.id) {
            AI -> wipeAi(context)
            NOTES -> runCatching { File(context.filesDir, "safe_notes").deleteRecursively() }
            else -> Unit
        }
        FeatureStore.prefs(context).edit()
            .putBoolean("builtin_${builtIn.id}_deleted", true)
            .apply()
    }

    // Every chat and every AI setting: the ai_* keys (name, soul-shaped
    // avatar data, provider, keys, models, thinking, flags) plus the
    // chat store, the soul text and the learned memory by their own
    // keys. Launcher settings, widgets and tasks are not the AI's and
    // stay.
    private val AI_WIPE_KEYS = setOf("chats", "soul", "memory")

    private fun wipeAi(context: Context) {
        val prefs = FeatureStore.prefs(context)
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith("ai_") || it in AI_WIPE_KEYS }
            .forEach { editor.remove(it) }
        editor.apply()
    }
}
