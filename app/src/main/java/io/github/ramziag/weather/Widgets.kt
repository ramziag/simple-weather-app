package io.github.ramziag.weather

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.text.format.DateFormat
import android.util.SizeF
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.RemoteViews
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Home-screen widget: drawing, which city each widget shows, and background refresh.
 *
 * Widgets are drawn by the launcher from RemoteViews, so the layouts use only RemoteViews-safe views and no
 * app theme attributes. Colours are pushed from here for every theme (the @color defaults only show in the
 * widget picker), because a launcher re-applies new RemoteViews over the old views and so keeps whatever
 * colours an earlier theme set.
 */
object Widgets {
    const val EXTRA_PLACE = "io.github.ramziag.weather.extra.PLACE"

    /** Refresh when cached data is older than this; the system's widget update tick comes every 30 min. */
    const val MAX_AGE_MS = 25 * 60 * 1000L

    /**
     * Where the roomy steps start: wider than any widget on a Pixel 9 (a full-width one is 374dp on GrapheneOS's
     * launcher, whatever the grid) and no wider than a full-width one on an XL Pixel (406dp). Their heights follow
     * the XL's two, three and four home-screen rows (245, 374 and 503dp on its default grid).
     */
    private const val ROOMY_WIDTH = 390

    private const val PREFS = "widgets"
    private const val JOB_REFRESH = 7301

    /**
     * Layout steps: the smallest size in dp each one is picked for, and how many hours and days it shows. SQUARE
     * starts at one home-screen row, so a 2x1 widget has room for the city name; STRIP needs more width than the
     * other wide steps to fit its hours next to the city name. COMPACT is for anything smaller.
     *
     * The [roomy] steps (Android 12+) are for widgets wider than a Pixel 9's screen allows, such as full-width ones
     * on the XL Pixels (and tablets): more hours, and days with temperature bars when there are rows to spare. A
     * Pixel 9 never gets one, so the widget looks the same there as before.
     */
    enum class Size(val width: Int, val height: Int, val hours: Int = 0, val days: Int = 0, val roomy: Boolean = false) {
        COMPACT(110, 50),
        STRIP(300, 50, hours = 3),
        SQUARE(110, 130),
        WIDE(250, 200, hours = 6),
        TALL(110, 380, days = 3),
        LARGE(250, 380, hours = 6, days = 4),

        STRIP_PLUS(ROOMY_WIDTH, 50, hours = 4, roomy = true),
        WIDE_PLUS(ROOMY_WIDTH, 200, hours = 7, roomy = true),
        WIDE_PLUS_DAYS(ROOMY_WIDTH, 240, hours = 7, days = 2, roomy = true),
        LARGE_PLUS(ROOMY_WIDTH, 360, hours = 7, days = 6, roomy = true),
        LARGE_PLUS_MORE(ROOMY_WIDTH, 490, hours = 7, days = 9, roomy = true),
    }

    /**
     * The step for a widget size, chosen the way Android 12+ launchers choose among sized RemoteViews: the
     * closest step that fits, else the smallest. Android 11 uses this directly, with the classic steps only.
     */
    fun sizeFor(widthDp: Int, heightDp: Int, sdk: Int = Build.VERSION.SDK_INT): Size {
        fun distance(s: Size): Int = (widthDp - s.width).let { it * it } + (heightDp - s.height).let { it * it }
        return steps(sdk).filter { it.width <= widthDp && it.height <= heightDp }.minByOrNull(::distance) ?: Size.COMPACT
    }

    private fun steps(sdk: Int) = Size.entries.filter { sdk >= 31 || !it.roomy }

    private val io = Executors.newSingleThreadExecutor()

    fun ids(context: Context): IntArray =
        AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, WeatherWidget::class.java))

    /** Called by the app whenever forecasts or settings change: redraws every widget off the main thread. */
    fun update(context: Context) {
        val app = context.applicationContext
        io.execute {
            val ids = runCatching { ids(app) }.getOrDefault(IntArray(0))
            if (ids.isNotEmpty()) {
                unpinRemoved(app, ids)
                render(app, ids)
                refreshIfStale(app, ids)
            }
        }
    }

    /** Draws [ids] from the forecast cache. Blocking but quick (no network); safe on any thread. */
    fun render(context: Context, ids: IntArray) {
        val mgr = AppWidgetManager.getInstance(context)
        val cache = HashMap<String, Forecast?>()
        for (id in ids) runCatching { mgr.updateAppWidget(id, build(context, mgr, id, cache)) }
    }

    fun build(context: Context, mgr: AppWidgetManager, id: Int, cache: MutableMap<String, Forecast?> = HashMap()): RemoteViews {
        val store = Store.get(context)
        val place = placeFor(context, id)
        val here = Here.ENABLED && chosenRef(context, id) == HERE_MARKER
        val open = openApp(context, id, if (here) HERE_MARKER else chosenPlace(context, id)?.toJson()?.toString() ?: "")
        val palette = Palette.of(context, store.theme)
        if (place == null) return message(context, R.string.widget_no_home, palette, open)
        val forecast = cache.getOrPut(place.key) { ForecastFiles.read(ForecastFiles.file(context, place)) }
            ?: return message(context, R.string.widget_loading, palette, open)
        val fmt = Fmt(store.imperial, DateFormat.is24HourFormat(context))
        if (Build.VERSION.SDK_INT >= 31) {
            // One RemoteViews per step (each must be its own instance); the launcher picks as it resizes.
            return RemoteViews(
                steps(31).associate { SizeF(it.width.toFloat(), it.height.toFloat()) to views(context, it, place, forecast, fmt, palette, open) },
            )
        }
        val options = mgr.getAppWidgetOptions(id)
        val size = sizeFor(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH), options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT))
        return views(context, size, place, forecast, fmt, palette, open)
    }

    /** One layout step, for tests and screenshots. */
    internal fun preview(context: Context, size: Size, place: Place, forecast: Forecast): RemoteViews {
        val store = Store.get(context)
        val fmt = Fmt(store.imperial, DateFormat.is24HourFormat(context))
        return views(context, size, place, forecast, fmt, Palette.of(context, store.theme), openApp(context, 0, ""))
    }

    private fun views(
        context: Context,
        size: Size,
        place: Place,
        f: Forecast,
        fmt: Fmt,
        palette: Palette,
        open: PendingIntent,
    ): RemoteViews {
        if (size.roomy) return roomy(context, size, place, f, fmt, palette, open)
        val layout = when (size) {
            Size.COMPACT, Size.STRIP -> R.layout.widget_compact
            Size.SQUARE, Size.TALL -> R.layout.widget_narrow
            Size.WIDE, Size.LARGE -> R.layout.widget_full
            else -> error("$size")
        }
        val v = RemoteViews(context.packageName, layout)
        val primary = mutableListOf(R.id.name, R.id.temp)
        val secondary = mutableListOf(R.id.hilo)
        val icons = mutableListOf(R.id.icon)

        val c = f.current
        val today = f.today()
        v.setTextViewText(R.id.name, place.name)
        v.setTextViewText(R.id.temp, fmt.temp(c.temp))
        v.setImageViewResource(R.id.icon, Wmo.widgetIcon(c.code, c.isDay))
        v.setContentDescription(R.id.icon, Wmo.label(c.code))
        v.setTextViewText(R.id.hilo, "H ${fmt.temp(today?.max)}  L ${fmt.temp(today?.min)}")
        if (layout != R.layout.widget_compact) {
            v.setTextViewText(R.id.desc, Wmo.label(c.code))
            primary += R.id.desc
        }
        if (layout == R.layout.widget_full) {
            v.setTextViewText(R.id.updated, fmt.clock(f.fetchedAt))
            secondary += R.id.updated
        }

        // Set visibility both ways: a launcher re-applies a smaller step over a bigger one's views.
        val hourCount = size.hours
        if (layout != R.layout.widget_narrow) v.setViewVisibility(R.id.hours, if (hourCount > 0) View.VISIBLE else View.GONE)
        if (hourCount > 0) {
            // The strip already shows the current temperature big, so its hours start at the next one.
            val showNow = size != Size.STRIP
            val hours = f.upcomingHours(hourCount + 1).drop(if (showNow) 0 else 1)
            for (i in 0 until hourCount) {
                val h = hours.getOrNull(i)
                val now = showNow && i == 0
                v.setTextViewText(HOUR_TIME[i], if (now) "Now" else h?.let { fmt.hour(it.time) } ?: "")
                v.setTextViewText(HOUR_TEMP[i], if (now) fmt.temp(c.temp) else h?.let { fmt.temp(it.temp) } ?: "")
                val icon = when {
                    now -> Wmo.widgetIcon(c.code, c.isDay)
                    h != null -> Wmo.widgetIcon(h.code, h.isDay)
                    else -> 0
                }
                v.setImageViewResource(HOUR_ICON[i], icon)
                secondary += HOUR_TIME[i]
                primary += HOUR_TEMP[i]
                icons += HOUR_ICON[i]
            }
        }

        val dayCount = size.days
        if (layout != R.layout.widget_compact) v.setViewVisibility(R.id.days, if (dayCount > 0) View.VISIBLE else View.GONE)
        if (dayCount > 0) {
            val days = f.upcomingDays().drop(1).take(dayCount) // today is already on top
            val dayName = DateTimeFormatter.ofPattern("EEE", Locale.getDefault())
            for (i in 0 until dayCount) {
                val d = days.getOrNull(i)
                v.setTextViewText(DAY_NAME[i], d?.let { dayName.format(it.date) } ?: "")
                v.setImageViewResource(DAY_ICON[i], d?.let { Wmo.widgetIcon(it.code, true) } ?: 0)
                d?.let { v.setContentDescription(DAY_ICON[i], Wmo.label(it.code)) }
                v.setTextViewText(DAY_POP[i], if (d != null && d.pop >= 20) fmt.percent(d.pop) else "")
                v.setTextViewText(DAY_TEMPS[i], d?.let { "${fmt.temp(it.min)} / ${fmt.temp(it.max)}" } ?: "")
                primary += DAY_NAME[i]
                primary += DAY_TEMPS[i]
                secondary += DAY_POP[i]
                icons += DAY_ICON[i]
            }
        }

        palette.apply(v, primary, secondary, icons)
        v.setOnClickPendingIntent(android.R.id.background, open)
        return v
    }

    /**
     * A [Size.roomy] step: like the classic layouts, but its hours and days are added as rows (so any number fits)
     * and the days get temperature bars like the 10-Day page's. Separate layouts from the classic steps, so a
     * launcher never re-applies one kind over the other's views.
     */
    private fun roomy(
        context: Context,
        size: Size,
        place: Place,
        f: Forecast,
        fmt: Fmt,
        palette: Palette,
        open: PendingIntent,
    ): RemoteViews {
        val strip = size == Size.STRIP_PLUS
        val pkg = context.packageName
        val v = RemoteViews(pkg, if (strip) R.layout.widget_strip else R.layout.widget_more)
        val c = f.current
        val today = f.today()
        v.setTextViewText(R.id.name, place.name)
        v.setTextViewText(R.id.temp, fmt.temp(c.temp))
        v.setImageViewResource(R.id.icon, Wmo.widgetIcon(c.code, c.isDay))
        v.setContentDescription(R.id.icon, Wmo.label(c.code))
        v.setTextViewText(R.id.hilo, "H ${fmt.temp(today?.max)}  L ${fmt.temp(today?.min)}")
        val primary = mutableListOf(R.id.name, R.id.temp)
        val secondary = mutableListOf(R.id.hilo)
        if (!strip) {
            v.setTextViewText(R.id.desc, Wmo.label(c.code))
            v.setTextViewText(R.id.updated, fmt.clock(f.fetchedAt))
            primary += R.id.desc
            secondary += R.id.updated
        }
        palette.apply(v, primary, secondary, listOf(R.id.icon))

        // Rows are re-added on every update: a launcher re-applies the whole list of actions to the same views.
        // The strip already shows the current temperature big, so its hours start at the next one.
        v.removeAllViews(R.id.hours)
        val hours = f.upcomingHours(size.hours + 1).drop(if (strip) 1 else 0)
        for (i in 0 until size.hours) {
            val h = hours.getOrNull(i)
            val now = !strip && i == 0
            val row = RemoteViews(pkg, if (strip) R.layout.widget_hour_small else R.layout.widget_hour)
            row.setTextViewText(R.id.hour_time, if (now) "Now" else h?.let { fmt.hour(it.time) } ?: "")
            row.setTextViewText(R.id.hour_temp, if (now) fmt.temp(c.temp) else h?.let { fmt.temp(it.temp) } ?: "")
            val icon = when {
                now -> Wmo.widgetIcon(c.code, c.isDay)
                h != null -> Wmo.widgetIcon(h.code, h.isDay)
                else -> 0
            }
            row.setImageViewResource(R.id.hour_icon, icon)
            palette.paint(row, listOf(R.id.hour_temp), listOf(R.id.hour_time), listOf(R.id.hour_icon))
            v.addView(R.id.hours, row)
        }

        if (!strip) {
            v.removeAllViews(R.id.days)
            v.setViewVisibility(R.id.days, if (size.days > 0) View.VISIBLE else View.GONE)
            val days = f.upcomingDays().drop(1).take(size.days) // today is already on top
            // One scale for all the bars, so the days can be compared at a glance (a missing value has no bar).
            val lo = days.map { it.min }.filter { !it.isNaN() }.minOrNull() ?: 0.0
            val hi = days.map { it.max }.filter { !it.isNaN() }.maxOrNull() ?: 1.0
            val dayName = DateTimeFormatter.ofPattern("EEE", Locale.getDefault())
            for (d in days) v.addView(R.id.days, dayRow(context, d, lo, hi, dayName, fmt, palette))
        }

        v.setOnClickPendingIntent(android.R.id.background, open)
        return v
    }

    private fun dayRow(context: Context, d: Day, lo: Double, hi: Double, dayName: DateTimeFormatter, fmt: Fmt, palette: Palette): RemoteViews {
        val row = RemoteViews(context.packageName, R.layout.widget_day)
        row.setTextViewText(R.id.day_name, dayName.format(d.date))
        row.setImageViewResource(R.id.day_icon, Wmo.widgetIcon(d.code, true))
        row.setContentDescription(R.id.day_icon, Wmo.label(d.code))
        row.setTextViewText(R.id.day_pop, if (d.pop >= 20) fmt.percent(d.pop) else "")
        row.setTextViewText(R.id.day_min, fmt.temp(d.min))
        row.setTextViewText(R.id.day_max, fmt.temp(d.max))
        palette.paint(row, listOf(R.id.day_name, R.id.day_max), listOf(R.id.day_pop, R.id.day_min), listOf(R.id.day_icon))
        palette.line(row, R.id.day_track)
        if (d.min.isNaN() || d.max.isNaN()) {
            row.setViewVisibility(R.id.day_fill, View.INVISIBLE)
        } else {
            // As fractions of the scale, the fill runs from a to b: at least a dot when min = max.
            val span = (hi - lo).takeIf { it > 0 } ?: 1.0
            val dot = 0.04
            val b = ((d.max - lo) / span).coerceIn(dot, 1.0)
            val a = ((d.min - lo) / span).coerceIn(0.0, b - dot)
            row.setFloat(R.id.day_reach, "setWeightSum", (1 / b).toFloat())
            row.setFloat(R.id.day_span, "setWeightSum", (b / (b - a)).toFloat())
            row.setImageViewBitmap(R.id.day_fill, gradient(d.min, d.max))
        }
        return row
    }

    /** The bar's fill: cold-to-warm like the 10-Day page, as a strip the ImageView stretches (a few hundred bytes). */
    private fun gradient(min: Double, max: Double): Bitmap {
        val n = 24
        val colors = IntArray(n) { RangeBar.colorFor(min + (max - min) * it / (n - 1)) }
        return Bitmap.createBitmap(colors, n, 1, Bitmap.Config.ARGB_8888)
    }

    private fun message(context: Context, text: Int, palette: Palette, open: PendingIntent): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_message)
        v.setTextViewText(R.id.message, context.getString(text))
        palette.apply(v, listOf(R.id.message), emptyList(), emptyList())
        v.setOnClickPendingIntent(android.R.id.background, open)
        return v
    }

    /**
     * Opens the app on the widget's city: [ref] is its JSON, empty for the hometown or [HERE_MARKER] for My location.
     * One PendingIntent per widget.
     */
    private fun openApp(context: Context, id: Int, ref: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_PLACE, ref)
        return PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    // ---- Which city each widget shows --------------------------------------------------------------------

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** What a widget was set to as stored: a city's JSON, [HERE_MARKER] (Weather+), or null to follow the hometown. */
    fun chosenRef(context: Context, id: Int): String? = prefs(context).getString("place_$id", null)

    /** The city a widget was set to, or null if it follows the hometown or is set to My location. */
    fun chosenPlace(context: Context, id: Int): Place? = chosenRef(context, id)?.takeIf { it != HERE_MARKER }?.let(Place::parse)

    fun choose(context: Context, id: Int, place: Place?) {
        val e = prefs(context).edit()
        if (place == null) e.remove("place_$id") else e.putString("place_$id", place.toJson().toString())
        e.apply()
    }

    /** Sets a widget to Weather+'s My location, wherever that is at the time. */
    fun chooseHere(context: Context, id: Int) {
        prefs(context).edit().putString("place_$id", HERE_MARKER).apply()
    }

    /**
     * What widget [id] shows: its city, else the hometown. In Weather+ also My location, when chosen or when there is
     * no hometown; null when there is nothing to show.
     */
    private fun placeFor(context: Context, id: Int): Place? {
        if (!Here.ENABLED) return chosenPlace(context, id) ?: Store.get(context).home
        if (chosenRef(context, id) == HERE_MARKER) return Here.place(context)
        return chosenPlace(context, id) ?: Store.get(context).home ?: Here.place(context)
    }

    fun forget(context: Context, ids: IntArray) {
        val e = prefs(context).edit()
        ids.forEach { e.remove("place_$it") }
        e.apply()
    }

    /** After a backup is restored the launcher hands out new widget ids; carry the city choices over. */
    fun restore(context: Context, oldIds: IntArray, newIds: IntArray) {
        val p = prefs(context)
        val moved = oldIds.zip(newIds).mapNotNull { (old, new) -> p.getString("place_$old", null)?.let { new to it } }
        val e = p.edit()
        oldIds.forEach { e.remove("place_$it") }
        moved.forEach { (new, json) -> e.putString("place_$new", json) }
        e.apply()
    }

    fun places(context: Context, ids: IntArray): List<Place> = ids.asList().mapNotNull { placeFor(context, it) }.distinct()

    /**
     * Widgets set to a city that has since been removed from the app go back to the hometown, and so do widgets set
     * to My location once it is gone ("Stop using location").
     */
    private fun unpinRemoved(context: Context, ids: IntArray) {
        val kept = Store.get(context).allPlaces.toSet()
        for (id in ids) {
            val gone = if (Here.ENABLED && chosenRef(context, id) == HERE_MARKER) {
                Here.place(context) == null
            } else {
                chosenPlace(context, id)?.let { it !in kept } == true
            }
            if (gone) choose(context, id, null)
        }
    }

    // ---- Background refresh ------------------------------------------------------------------------------

    /** Whether [place]'s cached forecast is missing or older than [MAX_AGE_MS]. */
    fun isStale(context: Context, place: Place): Boolean {
        val fetchedAt = ForecastFiles.fetchedAt(ForecastFiles.file(context, place))
        return fetchedAt == null || System.currentTimeMillis() - fetchedAt > MAX_AGE_MS
    }

    /** Starts [WidgetRefreshJob] if any widget's forecast is stale. */
    fun refreshIfStale(context: Context, ids: IntArray) {
        if (places(context, ids).none { isStale(context, it) }) return
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return
        // Re-scheduling an existing id would cancel a fetch that is already running; that job looks for newly
        // stale places before it finishes instead.
        if (jobs.getPendingJob(JOB_REFRESH) != null) return
        // No network constraint: that would need an extra permission (ACCESS_NETWORK_STATE). The job simply
        // fails quietly when offline and the next 30-minute tick tries again.
        runCatching { jobs.schedule(JobInfo.Builder(JOB_REFRESH, ComponentName(context, WidgetRefreshJob::class.java)).build()) }
    }

    fun cancelRefresh(context: Context) {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_REFRESH)
    }

    // ---- Colours ----------------------------------------------------------------------------------------

    /**
     * A theme's widget colours, as (background, text, secondary text). Auto has separate day and night
     * colours, which Android 12+ launchers switch between themselves; Android 11 gets the current ones.
     */
    private class Palette(private val day: IntArray, private val night: IntArray) {
        fun apply(v: RemoteViews, primary: List<Int>, secondary: List<Int>, icons: List<Int>) {
            set(v, R.id.widget_bg, "setColorFilter", BG)
            paint(v, primary, secondary, icons)
        }

        /** Colours the given views only (for rows, which have no background of their own). */
        fun paint(v: RemoteViews, primary: List<Int>, secondary: List<Int>, icons: List<Int>) {
            primary.forEach { set(v, it, "setTextColor", TEXT) }
            secondary.forEach { set(v, it, "setTextColor", SUB) }
            icons.forEach { set(v, it, "setColorFilter", TEXT) }
        }

        /** The track behind a temperature bar. */
        fun line(v: RemoteViews, id: Int) = set(v, id, "setColorFilter", LINE)

        private fun set(v: RemoteViews, id: Int, method: String, i: Int) {
            if (Build.VERSION.SDK_INT >= 31) v.setColorInt(id, method, day[i], night[i]) else v.setInt(id, method, day[i])
        }

        companion object {
            private const val BG = 0
            private const val TEXT = 1
            private const val SUB = 2
            private const val LINE = 3

            fun of(context: Context, theme: Int): Palette {
                fun colors(style: Int): IntArray {
                    val t = ContextThemeWrapper(context, style).theme
                    fun color(attr: Int) = TypedValue().also { t.resolveAttribute(attr, it, true) }.data
                    return intArrayOf(color(R.attr.wBg), color(R.attr.wText), color(R.attr.wSub), color(R.attr.wLine))
                }
                if (theme == 0 && Build.VERSION.SDK_INT >= 31) {
                    return Palette(colors(R.style.Theme_Weather_Sky), colors(R.style.Theme_Weather_Dusk))
                }
                val c = colors(Themes.style(theme, context.resources.configuration))
                return Palette(c, c)
            }
        }
    }

    private val HOUR_TIME = intArrayOf(R.id.h0_time, R.id.h1_time, R.id.h2_time, R.id.h3_time, R.id.h4_time, R.id.h5_time)
    private val HOUR_ICON = intArrayOf(R.id.h0_icon, R.id.h1_icon, R.id.h2_icon, R.id.h3_icon, R.id.h4_icon, R.id.h5_icon)
    private val HOUR_TEMP = intArrayOf(R.id.h0_temp, R.id.h1_temp, R.id.h2_temp, R.id.h3_temp, R.id.h4_temp, R.id.h5_temp)
    private val DAY_NAME = intArrayOf(R.id.d0_day, R.id.d1_day, R.id.d2_day, R.id.d3_day)
    private val DAY_ICON = intArrayOf(R.id.d0_icon, R.id.d1_icon, R.id.d2_icon, R.id.d3_icon)
    private val DAY_POP = intArrayOf(R.id.d0_pop, R.id.d1_pop, R.id.d2_pop, R.id.d3_pop)
    private val DAY_TEMPS = intArrayOf(R.id.d0_temps, R.id.d1_temps, R.id.d2_temps, R.id.d3_temps)
}
