package com.supernova.launcher.features

import android.content.Intent
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import com.supernova.launcher.R

// The hourly forecast strip: an AdapterViewFlipper fed by this service
// (RemoteViews supports no scroll containers). Each page shows four hours
// the user can swipe through sideways. The data comes from the same Open-Meteo
// fetch the widget already does on update; the service just re-pages it.
class WeatherHoursService : RemoteViewsService() {

    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        Factory(applicationContext)

    class Factory(private val context: android.content.Context) : RemoteViewsFactory {
        private var pages: List<List<WeatherHoursCache.Entry>> = emptyList()

        override fun onCreate() {
            loadPages()
        }

        override fun onDataSetChanged() {
            loadPages()
        }

        private fun loadPages() {
            pages = WeatherHoursCache.pages(PAGE_SIZE)
        }

        override fun onDestroy() = Unit

        override fun getCount(): Int = pages.size

        override fun getViewAt(position: Int): RemoteViews {
            val page = RemoteViews(context.packageName, R.layout.widget_weather_hours_page)
            val entries = pages.getOrElse(position) { emptyList() }
            for (entry in entries) {
                val cell = RemoteViews(context.packageName, R.layout.widget_weather_hour)
                cell.setTextViewText(R.id.widget_hour_time, entry.time)
                cell.setImageViewResource(R.id.widget_hour_icon, entry.iconRes)
                cell.setTextViewText(R.id.widget_hour_temp, entry.temp)
                page.addView(R.id.widget_weather_hours_page_root, cell)
            }
            return page
        }

        override fun getLoadingView(): RemoteViews? = null
        override fun getViewTypeCount(): Int = 1
        override fun getItemId(position: Int): Long = position.toLong()
        override fun hasStableIds(): Boolean = true
    }

    private companion object {
        const val PAGE_SIZE = 4
    }
}

// The last fetched hours, shared between the provider (which fetches and
// publishes) and the factory (which pages through them). Process-local on
// purpose: the widget re-fetches on update, and a flip between pages never
// needs the network.
object WeatherHoursCache {
    data class Entry(val time: String, val iconRes: Int, val temp: String)

    @Volatile
    private var entries: List<Entry> = emptyList()

    fun set(hours: List<Entry>) {
        entries = hours
    }

    fun pages(pageSize: Int): List<List<Entry>> = entries.chunked(pageSize)
}
