package com.supernova.launcher.features.media

import org.json.JSONArray
import org.json.JSONObject

// The one structured thing the chat's media system passes around: a card's
// whole payload, from the fetcher that resolved it to the view that renders
// it. It rides in an assistant message as a MEDIA_CARD_JSON line (the same
// way a chart rides as CHART_JSON), so a card survives the chat being
// reopened — the message store keeps the text, the card is re-parsed from it.
//
// One "type": "media_card" envelope for every kind, with mediaType picking
// the card's shape (the chat renders each mode from the same fields):
// audio, video, apk, ebook, wallpaper, system_control, local_finder,
// utility. Everything a mode needs beyond the shared fields goes in
// payloadJson (a recipe's ingredients, a weather reading, a contact's
// number, the text a QR encodes), so no mode needs a new column here.
data class MediaCard(
    val mediaType: String,
    val title: String,
    val subtitle: String = "",
    val artworkUrl: String = "",
    val streamOrDownloadUrl: String = "",
    val fileExtension: String = "",
    val versionName: String = "",
    val packageName: String = "",
    val isLiveStream: Boolean = false,
    val payloadJson: JSONObject = JSONObject()
) {
    val types: Set<String>
        get() = setOf(
            TYPE_AUDIO, TYPE_VIDEO, TYPE_APK, TYPE_EBOOK,
            TYPE_WALLPAPER, TYPE_SYSTEM_CONTROL, TYPE_LOCAL_FINDER, TYPE_UTILITY,
            TYPE_CONVERTER, TYPE_IMAGE
        )

    fun toJson(): JSONObject {
        val json = JSONObject()
        json.put("type", "media_card")
        json.put("mediaType", mediaType)
        json.put("title", title)
        json.put("subtitle", subtitle)
        json.put("artworkUrl", artworkUrl)
        json.put("streamOrDownloadUrl", streamOrDownloadUrl)
        json.put("fileExtension", fileExtension)
        if (versionName.isNotBlank()) json.put("versionName", versionName)
        if (packageName.isNotBlank()) json.put("packageName", packageName)
        if (isLiveStream) json.put("isLiveStream", true)
        if (payloadJson.length() > 0) json.put("payloadJson", payloadJson)
        return json
    }

    companion object {
        const val TYPE_AUDIO = "audio"
        const val TYPE_VIDEO = "video"
        const val TYPE_APK = "apk"
        const val TYPE_EBOOK = "ebook"
        const val TYPE_WALLPAPER = "wallpaper"
        const val TYPE_SYSTEM_CONTROL = "system_control"
        const val TYPE_LOCAL_FINDER = "local_finder"
        const val TYPE_UTILITY = "utility"
        // An on-device conversion of a file the user attached in chat:
        // running (progress), done (result file to open/share) or error.
        const val TYPE_CONVERTER = "converter_card"
        // A fetched photo (UnifiedImages): full-width image with a
        // source/credit caption; payloadJson carries source, license,
        // pageUrl and the pixel size for the caption.
        const val TYPE_IMAGE = "image"

        // The utility card's sub-kinds, in payloadJson's "utility" field.
        const val UTIL_WEATHER = "weather"
        const val UTIL_RECIPE = "recipe"
        const val UTIL_CURRENCY_MATH = "currency_math"
        const val UTIL_QR = "qr_code"

        // The local-finder card's sub-kinds, in payloadJson's "finder" field.
        const val FINDER_FILES = "files"
        const val FINDER_CONTACTS = "contacts"

        // The system-control card's shapes, in payloadJson's "control" field.
        const val CONTROL_TOGGLES = "toggles"
        const val CONTROL_LINKS = "links"

        private const val MAX_CARDS_PER_MESSAGE = 6

        @Suppress("ReturnCount")
        fun fromJson(json: JSONObject): MediaCard? {
            val rawType = json.optString("mediaType").trim().lowercase()
            if (rawType.isBlank()) return null
            // A card written by hand (or by the model before it was told not
            // to) sometimes names a kind this app does not have a column
            // for — "music", "radio", "song". They are audio all the same,
            // so they land on the audio card instead of showing as raw text;
            // a radio station is a live stream (no scrubber).
            val live = rawType in setOf("radio", "station", "live", "livestream", "stream")
            val mediaType = when (rawType) {
                "music", "song", "songs", "track", "tracks",
                "radio", "station", "live", "livestream", "stream" -> TYPE_AUDIO
                "converter", "conversion", "convert" -> TYPE_CONVERTER
                "image", "images", "photo", "photos", "picture", "pictures" -> TYPE_IMAGE
                else -> rawType
            }
            val title = json.optString("title")
            if (title.isBlank()) return null
            return MediaCard(
                mediaType = mediaType,
                title = title,
                subtitle = json.optString("subtitle"),
                artworkUrl = json.optString("artworkUrl"),
                streamOrDownloadUrl = rewriteArchiveUrl(json.optString("streamOrDownloadUrl")),
                fileExtension = json.optString("fileExtension"),
                versionName = json.optString("versionName"),
                packageName = json.optString("packageName"),
                isLiveStream = json.optBoolean("isLiveStream") || live,
                payloadJson = json.optJSONObject("payloadJson") ?: JSONObject()
            )
        }

        // A string array field of payloadJson (a recipe's ingredient rows).
        fun jsonArray(json: JSONObject, field: String): List<JSONObject> {
            val arr: JSONArray = json.optJSONArray(field) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i) }
        }

        fun maxCards(): Int = MAX_CARDS_PER_MESSAGE

        // An archive.org file served from the item server that happened
        // to hold it when the link was written (ia904706.us.archive.org,
        // dn721601.ca.archive.org, ...) is a link with an expiry built
        // in: those hosts retire, and the card then cannot play. The
        // download redirector (archive.org/download/<item>/<file>) picks
        // a live server every time, so any <host>/items/<item>/<file>
        // link is rewritten to it as the card is read.
        @Suppress("ReturnCount")
        fun rewriteArchiveUrl(url: String): String {
            if (!url.contains(".archive.org/")) return url
            val path = url.substringAfter(".archive.org/")
            val itemsAt = path.indexOf("items/")
            if (itemsAt < 0) return url
            val rest = path.substring(itemsAt + "items/".length)
            val identifier = rest.substringBefore('/')
            val file = rest.substringAfter('/', "")
            if (identifier.isBlank() || file.isBlank()) return url
            return "https://archive.org/download/$identifier/$file"
        }
    }
}
