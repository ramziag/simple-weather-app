package io.github.ramziag.weather

import android.app.job.JobScheduler
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetTest {

    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val shots = System.getProperty("screenshots.dir")?.let(::File)?.apply { mkdirs() }

    /**
     * A widget size (dp) for each step, on GrapheneOS's launcher with its default 4x6 grid: the classic steps on a
     * Pixel 9, the roomy ones on an XL Pixel (WIDE_PLUS: with the search bar shown, which takes some height).
     */
    private val cells = mapOf(
        Widgets.Size.COMPACT to (179 to 105), // 2x1
        Widgets.Size.STRIP to (373 to 105), // 4x1
        Widgets.Size.SQUARE to (179 to 222), // 2x2
        Widgets.Size.WIDE to (373 to 222), // 4x2
        Widgets.Size.TALL to (179 to 457), // 2x4
        Widgets.Size.LARGE to (373 to 457), // 4x4
        Widgets.Size.STRIP_PLUS to (406 to 116), // 4x1
        Widgets.Size.WIDE_PLUS to (406 to 222), // 4x2
        Widgets.Size.WIDE_PLUS_DAYS to (406 to 245), // 4x2
        Widgets.Size.LARGE_PLUS to (406 to 374), // 4x3
        Widgets.Size.LARGE_PLUS_MORE to (406 to 503), // 4x4
    )

    /**
     * Every widget size (dp) a Pixel 9 can have on GrapheneOS's launcher, worked out from its source: widths by
     * columns, heights by rows, for each grid it offers (and the default grid with the search bar shown).
     */
    private val pixel9 = mapOf(
        "4x6" to (listOf(179.4, 276.6, 373.7) to listOf(105.5, 222.9, 340.2, 457.5, 574.9, 692.3)),
        "4x6 with search bar" to (listOf(179.4, 276.6, 373.7) to listOf(94.9, 200.4, 305.9, 411.4, 516.9, 622.4)),
        "5x6" to (listOf(140.6, 218.3, 296.0, 373.7) to listOf(106.7, 225.5, 344.4, 463.2, 582.0, 700.9)),
        "3x3" to (listOf(240.0, 368.0) to listOf(183.2, 382.5, 581.8)),
        "2x2" to (listOf(367.2) to listOf(254.9, 525.7)),
    )

    @Before
    fun resetSingletons() = TestData.resetSingletons()

    @Test
    fun sizeSteps() {
        for ((size, cell) in cells) assertEquals(size, Widgets.sizeFor(cell.first, cell.second))
        assertEquals(Widgets.Size.WIDE, Widgets.sizeFor(276, 222)) // 3x2
        assertEquals(Widgets.Size.SQUARE, Widgets.sizeFor(218, 225)) // 3x2 on the 5x6 grid: too narrow for the hours
        assertEquals(Widgets.Size.STRIP, Widgets.sizeFor(300, 116)) // 3x1 on an XL
        assertEquals(Widgets.Size.WIDE, Widgets.sizeFor(373, 340)) // 4x3: too short for the days
        assertEquals(Widgets.Size.COMPACT, Widgets.sizeFor(140, 106)) // 2x1 on the 5x6 grid
        assertEquals(Widgets.Size.COMPACT, Widgets.sizeFor(0, 0)) // size not reported yet
        // The XL's other grid (5x6) and a tablet get the roomy steps too.
        assertEquals(Widgets.Size.WIDE_PLUS_DAYS, Widgets.sizeFor(407, 247)) // 5x2
        assertEquals(Widgets.Size.LARGE_PLUS, Widgets.sizeFor(407, 377)) // 5x3
        assertEquals(Widgets.Size.WIDE_PLUS_DAYS, Widgets.sizeFor(600, 292))
        // Android 11 keeps the classic steps.
        assertEquals(Widgets.Size.WIDE, Widgets.sizeFor(406, 374, sdk = 30))
    }

    /**
     * The roomy steps are for bigger screens only: on a Pixel 9 every widget size, on every grid, must pick the step
     * it picked before they existed, so the widget looks exactly as it did. The launcher counts a step as fitting
     * if it is under the widget's size rounded up plus 1dp, so round up generously here.
     */
    @Test
    fun aPixel9NeverGetsARoomyStep() {
        for ((grid, sizes) in pixel9) for (w in sizes.first) for (h in sizes.second) {
            val wDp = kotlin.math.ceil(w).toInt() + 1
            val hDp = kotlin.math.ceil(h).toInt() + 1
            val size = Widgets.sizeFor(wDp, hDp)
            assertTrue("$grid ${w}x$h got $size", !size.roomy)
            assertEquals("$grid ${w}x$h", Widgets.sizeFor(wDp, hDp, sdk = 30), size)
        }
    }

    /** A full-width widget on an XL Pixel, at each height, on both grids and with the search bar shown. */
    @Test
    fun anXlGetsTheRoomyStepsAtFullWidth() {
        val xl = mapOf(
            "4x6" to (406.3 to listOf(116.0, 245.0, 374.0, 503.0)),
            "4x6 with search bar" to (406.3 to listOf(105.0, 222.0, 339.0, 456.0)),
            "5x6" to (407.0 to listOf(117.0, 247.3, 377.7, 508.0)),
        )
        val want = mapOf(
            "4x6" to listOf(Widgets.Size.STRIP_PLUS, Widgets.Size.WIDE_PLUS_DAYS, Widgets.Size.LARGE_PLUS, Widgets.Size.LARGE_PLUS_MORE),
            "4x6 with search bar" to listOf(Widgets.Size.STRIP_PLUS, Widgets.Size.WIDE_PLUS, Widgets.Size.WIDE_PLUS_DAYS, Widgets.Size.LARGE_PLUS),
            "5x6" to listOf(Widgets.Size.STRIP_PLUS, Widgets.Size.WIDE_PLUS_DAYS, Widgets.Size.LARGE_PLUS, Widgets.Size.LARGE_PLUS_MORE),
        )
        for ((grid, sizes) in xl) {
            // Rounded down: the widget is at least this big.
            val picked = sizes.second.map { Widgets.sizeFor(sizes.first.toInt(), it.toInt()) }
            assertEquals(grid, want.getValue(grid), picked)
        }
    }

    /**
     * Launchers inflate widgets with their own theme, so any app theme attribute in a widget layout breaks it
     * ("Can't load widget"). Inflate every layout step the way a launcher would, in every kind of theme.
     */
    @Test
    fun everyLayoutInflatesWithoutTheAppTheme() {
        for ((theme, label) in listOf(0 to "auto", 3 to "peach", 7 to "dusk")) {
            TestData.resetSingletons()
            TestData.seed(app, theme)
            val forecast = ForecastFiles.read(ForecastFiles.file(app, TestData.home))!!
            for (size in Widgets.Size.entries) {
                val view = inflateLikeALauncher(Widgets.preview(app, size, TestData.home, forecast), size)
                assertEquals("67°", view.findViewById<TextView>(R.id.temp).text.toString())
                assertEquals("Springfield", view.findViewById<TextView>(R.id.name).text.toString())
                val hours = view.findViewById<View>(R.id.hours)
                val days = view.findViewById<View>(R.id.days)
                val wantHours = size.hours > 0
                val wantDays = size.days > 0
                assertEquals("$size hours", wantHours, hours?.visibility == View.VISIBLE)
                assertEquals("$size days", wantDays, days?.visibility == View.VISIBLE)
                // The strips show the current temperature big already, so their hours start at the next one.
                val strip = size == Widgets.Size.STRIP || size == Widgets.Size.STRIP_PLUS
                if (size.roomy) {
                    assertEquals("$size hours", size.hours, (hours as ViewGroup).childCount)
                    assertEquals("$size first hour", !strip, hours.findViewById<TextView>(R.id.hour_time).text.toString() == "Now")
                    val shown = if (wantDays) (days as ViewGroup).childCount else 0
                    assertEquals("$size days", minOf(size.days, forecast.upcomingDays().size - 1), shown)
                } else if (wantHours) {
                    assertEquals(!strip, view.findViewById<TextView>(R.id.h0_time).text.toString() == "Now")
                }
                val themed = size == Widgets.Size.WIDE || size == Widgets.Size.LARGE || size == Widgets.Size.LARGE_PLUS
                if (theme == 0 || themed) shot(view, "w-$label-${size.name.lowercase().replace('_', '-')}")
            }
        }
    }

    /** Nothing may be cut off at the smallest size each step is picked for (at a phone's 2 or 4 columns). */
    @Test
    fun everyStepFitsAtItsSmallestSize() {
        TestData.seed(app, theme = 1)
        val forecast = ForecastFiles.read(ForecastFiles.file(app, TestData.home))!!
        for (size in Widgets.Size.entries - Widgets.Size.COMPACT) {
            val width = maxOf(size.width, 158)
            // The one-row strips go down to any height: a home-screen row is at least about 95dp.
            val height = if (size.height < Widgets.Size.SQUARE.height) 95 else size.height
            val view = inflateLikeALauncher(Widgets.preview(app, size, TestData.home, forecast), width, height)
            assertFits(view, "$size at ${width}x$height")
        }
    }

    @Test
    fun placedWidgetIsDrawnFromCacheWithoutFetching() {
        TestData.seed(app, theme = 1)
        val id = shadowOf(AppWidgetManager.getInstance(app)).createWidget(WeatherWidget::class.java, R.layout.widget_message)
        idle()
        val view = shadowOf(AppWidgetManager.getInstance(app)).getViewFor(id)
        assertEquals("67°", view.findViewById<TextView>(R.id.temp).text.toString())
        assertNull("fresh data must not start a fetch", jobs().allPendingJobs.firstOrNull())
    }

    @Test
    fun staleDataSchedulesOneRefreshJob() {
        TestData.seed(app, theme = 1, ageMs = 2 * 60 * 60 * 1000L)
        val mgr = shadowOf(AppWidgetManager.getInstance(app))
        mgr.createWidgets(WeatherWidget::class.java, R.layout.widget_message, 2)
        Widgets.refreshIfStale(app, Widgets.ids(app))
        val job = jobs().allPendingJobs.single()
        assertEquals(WidgetRefreshJob::class.java.name, job.service.className)
        // Calling again while one is pending must not replace (and so cancel) it.
        Widgets.refreshIfStale(app, Widgets.ids(app))
        assertSame(job, jobs().allPendingJobs.single())
    }

    /** Launchers re-apply new RemoteViews over the old views when the layout is the same. */
    @Test
    fun shrinkingAWidgetHidesRowsThatNoLongerFit() {
        TestData.seed(app, theme = 1)
        val forecast = ForecastFiles.read(ForecastFiles.file(app, TestData.home))!!
        val host = app.createPackageContext(app.packageName, 0)
        for ((big, small) in listOf(Widgets.Size.LARGE to Widgets.Size.WIDE, Widgets.Size.TALL to Widgets.Size.SQUARE, Widgets.Size.STRIP to Widgets.Size.COMPACT)) {
            val view = inflateLikeALauncher(Widgets.preview(app, big, TestData.home, forecast), big)
            Widgets.preview(app, small, TestData.home, forecast).reapply(host, view)
            val visible = { id: Int -> view.findViewById<View>(id)?.visibility == View.VISIBLE }
            assertEquals("$big → $small hours", small == Widgets.Size.WIDE, visible(R.id.hours))
            assertEquals("$big → $small days", false, visible(R.id.days))
        }
    }

    /**
     * All the steps go to the launcher in one message, which Android caps (about 1MB, shared): the rows and bars of
     * the roomy steps must keep it small.
     */
    @Test
    fun theWholeWidgetStaysSmall() {
        TestData.seed(app, theme = 0)
        val mgr = AppWidgetManager.getInstance(app)
        val id = shadowOf(mgr).createWidget(WeatherWidget::class.java, R.layout.widget_message)
        val parcel = android.os.Parcel.obtain()
        try {
            Widgets.build(app, mgr, id).writeToParcel(parcel, 0)
            assertTrue("${parcel.dataSize()} bytes", parcel.dataSize() < 150_000)
        } finally {
            parcel.recycle()
        }
    }

    /** The roomy steps add their rows on every update: re-applying (as launchers do) must not add them twice. */
    @Test
    fun roomyRowsAreReplacedNotAddedOnEachUpdate() {
        TestData.seed(app, theme = 1)
        val forecast = ForecastFiles.read(ForecastFiles.file(app, TestData.home))!!
        val host = app.createPackageContext(app.packageName, 0)
        val view = inflateLikeALauncher(Widgets.preview(app, Widgets.Size.LARGE_PLUS_MORE, TestData.home, forecast), Widgets.Size.LARGE_PLUS_MORE)
        val hours = view.findViewById<ViewGroup>(R.id.hours)
        val days = view.findViewById<ViewGroup>(R.id.days)
        Widgets.preview(app, Widgets.Size.LARGE_PLUS_MORE, TestData.home, forecast).reapply(host, view)
        assertEquals(7, hours.childCount)
        assertEquals(9, days.childCount)
        // Shrunk to two rows: the same layout with fewer days, then none.
        Widgets.preview(app, Widgets.Size.WIDE_PLUS_DAYS, TestData.home, forecast).reapply(host, view)
        assertEquals(7, hours.childCount)
        assertEquals(2, days.childCount)
        Widgets.preview(app, Widgets.Size.WIDE_PLUS, TestData.home, forecast).reapply(host, view)
        assertEquals(View.GONE, days.visibility)
    }

    /** Each day's bar spans its low to its high on one scale for all the days shown, like the 10-Day page. */
    @Test
    fun barsShowEachDaysRangeOnOneScale() {
        TestData.seed(app, theme = 1)
        val forecast = ForecastFiles.read(ForecastFiles.file(app, TestData.home))!!
        val size = Widgets.Size.LARGE_PLUS_MORE
        val view = inflateLikeALauncher(Widgets.preview(app, size, TestData.home, forecast), size)
        val shown = forecast.upcomingDays().drop(1).take(size.days)
        val lo = shown.minOf { it.min }
        val hi = shown.maxOf { it.max }
        val rows = view.findViewById<ViewGroup>(R.id.days)
        assertEquals(shown.size, rows.childCount)
        for ((i, d) in shown.withIndex()) {
            val row = rows.getChildAt(i)
            val track = row.findViewById<View>(R.id.day_track)
            val fill = row.findViewById<View>(R.id.day_fill)
            val (trackLeft, fillLeft) = xOf(track) to xOf(fill)
            val w = track.width.toDouble()
            assertTrue("track must have room", w > px(100))
            assertEquals("${d.date} low", (d.min - lo) / (hi - lo) * w, (fillLeft - trackLeft).toDouble(), 2.0)
            assertEquals("${d.date} high", (d.max - lo) / (hi - lo) * w, (fillLeft + fill.width - trackLeft).toDouble(), 2.0)
            assertEquals(Fmt(Store.get(app).imperial, false).temp(d.min), row.findViewById<TextView>(R.id.day_min).text.toString())
        }
    }

    /** A day without temperatures gets no bar, and doesn't throw the other days' scale off. */
    @Test
    fun aDayWithoutTemperaturesHasNoBar() {
        TestData.seed(app, theme = 1)
        val now = System.currentTimeMillis()
        val json = org.json.JSONObject(TestData.forecastJson(now))
        val daily = json.getJSONObject("daily")
        daily.getJSONArray("temperature_2m_min").put(1, org.json.JSONObject.NULL) // tomorrow, the first day shown
        daily.getJSONArray("temperature_2m_max").put(1, org.json.JSONObject.NULL)
        val forecast = OpenMeteo.parseForecast(json.toString(), now)
        val size = Widgets.Size.LARGE_PLUS
        val view = inflateLikeALauncher(Widgets.preview(app, size, TestData.home, forecast), size)
        val rows = view.findViewById<ViewGroup>(R.id.days)
        assertEquals(View.INVISIBLE, rows.getChildAt(0).findViewById<View>(R.id.day_fill).visibility)
        val shown = forecast.upcomingDays().drop(1).take(size.days).drop(1)
        val lo = shown.minOf { it.min }
        val hi = shown.maxOf { it.max }
        for ((i, d) in shown.withIndex()) {
            val row = rows.getChildAt(i + 1)
            val track = row.findViewById<View>(R.id.day_track)
            val fill = row.findViewById<View>(R.id.day_fill)
            val w = track.width.toDouble()
            assertEquals("${d.date} low", (d.min - lo) / (hi - lo) * w, (xOf(fill) - xOf(track)).toDouble(), 2.0)
            assertEquals("${d.date} high", (d.max - lo) / (hi - lo) * w, (xOf(fill) + fill.width - xOf(track)).toDouble(), 2.0)
        }
    }

    @Test
    fun coloursFollowTheThemeAndAutoFollowsNightMode() {
        TestData.seed(app, theme = 3) // Peach
        val forecast = ForecastFiles.read(ForecastFiles.file(app, TestData.home))!!
        val host = app.createPackageContext(app.packageName, 0)
        val view = inflateLikeALauncher(Widgets.preview(app, Widgets.Size.WIDE, TestData.home, forecast), Widgets.Size.WIDE)
        val temp = view.findViewById<TextView>(R.id.temp)
        assertEquals(0xFF36261E.toInt(), temp.currentTextColor)

        // Back to Auto: the Peach colours must not stay behind on the re-applied views.
        Store.get(app).theme = 0
        Widgets.preview(app, Widgets.Size.WIDE, TestData.home, forecast).reapply(host, view)
        assertEquals(0xFF1F2D3A.toInt(), temp.currentTextColor) // Sky

        // A launcher in dark mode picks the night colours from the same RemoteViews.
        val dark = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        val night = inflateLikeALauncher(
            Widgets.preview(app, Widgets.Size.WIDE, TestData.home, forecast),
            Widgets.Size.WIDE,
            host.createConfigurationContext(dark),
        )
        assertEquals(0xFFECEEF7.toInt(), night.findViewById<TextView>(R.id.temp).currentTextColor) // Dusk
    }

    @Test
    fun noHometownShowsAHint() {
        TestData.seed(app, theme = 0, withPlaces = false)
        val id = shadowOf(AppWidgetManager.getInstance(app)).createWidget(WeatherWidget::class.java, R.layout.widget_message)
        val view = shadowOf(AppWidgetManager.getInstance(app)).getViewFor(id)
        assertEquals(app.getString(R.string.widget_no_home), view.findViewById<TextView>(R.id.message).text.toString())
    }

    @Test
    @Config(sdk = [30])
    fun android11PicksTheLayoutFromTheReportedSize() {
        TestData.seed(app, theme = 1)
        val mgr = AppWidgetManager.getInstance(app)
        val id = shadowOf(mgr).createWidget(WeatherWidget::class.java, R.layout.widget_message)
        for ((size, cell) in cells) {
            mgr.updateAppWidgetOptions(
                id,
                Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, cell.first)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, cell.second)
                },
            )
            val view = shadowOf(mgr).getViewFor(id)
            assertEquals("67°", view.findViewById<TextView>(R.id.temp).text.toString())
            // Android 11 has the classic steps only: the roomy sizes get the nearest of those.
            val classic = Widgets.sizeFor(cell.first, cell.second)
            assertTrue("$size", !classic.roomy)
            assertEquals("$size", classic == Widgets.Size.LARGE || classic == Widgets.Size.TALL, view.findViewById<View>(R.id.days)?.visibility == View.VISIBLE)
        }
        // And the layouts inflate on Android 11 without the app theme too.
        val forecast = ForecastFiles.read(ForecastFiles.file(app, TestData.home))!!
        for (size in Widgets.Size.entries.filter { !it.roomy }) inflateLikeALauncher(Widgets.preview(app, size, TestData.home, forecast), size)
    }

    @Test
    fun configurationPicksACityAndTheWidgetOpensIt() {
        TestData.seed(app, theme = 1)
        val mgr = AppWidgetManager.getInstance(app)
        val info = AppWidgetProviderInfo().apply { provider = ComponentName(app, WeatherWidget::class.java) }
        shadowOf(mgr).addBoundWidget(41, info)

        val intent = Intent(app, WidgetConfigActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 41)
        val activity = Robolectric.buildActivity(WidgetConfigActivity::class.java, intent).setup().get()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(3, dialog.listView.adapter.count) // hometown, Paris, Tokyo
        shadowOf(dialog.listView).performItemClick(1) // Paris
        idle()
        assertEquals(TestData.paris, Widgets.chosenPlace(app, 41))
        assertEquals(android.app.Activity.RESULT_OK, shadowOf(activity).resultCode)
        assertTrue(activity.isFinishing)

        // Tapping the widget opens the app on Paris.
        val open = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(app, MainActivity::class.java).putExtra(Widgets.EXTRA_PLACE, TestData.paris.toJson().toString()),
        ).setup().get()
        idle()
        assertEquals("Paris", open.findViewById<TextView>(R.id.title).text.toString())
    }

    @Test
    fun configurationRejectsWidgetsThatAreNotOurs() {
        val intent = Intent(app, WidgetConfigActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 99)
        val activity = Robolectric.buildActivity(WidgetConfigActivity::class.java, intent).setup().get()
        assertTrue(activity.isFinishing)
        assertEquals(android.app.Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
        assertNotNull(shadowOf(activity).resultIntent)
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private fun jobs() = app.getSystemService(JobScheduler::class.java)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** A package context has the platform default theme, not ours: like the launcher's view of our layouts. */
    private fun inflateLikeALauncher(
        views: android.widget.RemoteViews,
        size: Widgets.Size,
        host: Context = app.createPackageContext(app.packageName, 0),
    ): View = cells.getValue(size).let { (w, h) -> inflateLikeALauncher(views, w, h, host) }

    private fun inflateLikeALauncher(
        views: android.widget.RemoteViews,
        widthDp: Int,
        heightDp: Int,
        host: Context = app.createPackageContext(app.packageName, 0),
    ): View {
        val view = views.apply(host, FrameLayout(host))
        val (w, h) = px(widthDp) to px(heightDp)
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        return view
    }

    private fun px(dp: Int) = (dp * app.resources.displayMetrics.density).toInt()

    private fun xOf(v: View): Int {
        var x = 0
        var p: View? = v
        while (p != null) {
            x += p.left
            p = p.parent as? View
        }
        return x
    }

    /** Fails if a visible view sticks out of the padded area of any view around it (the launcher would cut it off). */
    private fun assertFits(root: View, label: String) {
        fun check(v: View, x: Int, y: Int, clip: Rect) {
            if (v.visibility != View.VISIBLE || v.width == 0 || v.height == 0) return
            val bounds = Rect(x, y, x + v.width, y + v.height)
            if (v !is ViewGroup) {
                val name = runCatching { v.resources.getResourceEntryName(v.id) }.getOrDefault(v.javaClass.simpleName)
                assertTrue("$label: $name $bounds is cut off by $clip", clip.contains(bounds))
                return
            }
            val inner = Rect(x + v.paddingLeft, y + v.paddingTop, bounds.right - v.paddingRight, bounds.bottom - v.paddingBottom)
            if (!inner.intersect(clip)) inner.setEmpty()
            for (i in 0 until v.childCount) v.getChildAt(i).let { check(it, x + it.left, y + it.top, inner) }
        }
        check(root, 0, 0, Rect(0, 0, root.width, root.height))
    }

    /** Draws the widget on a wallpaper-ish backdrop with launcher-like margins. */
    private fun shot(view: View, name: String) {
        val dir = shots ?: return
        // Single-line text that isn't left-aligned is scrolled into place just before drawing, which a real window
        // does and a bare view doesn't: do it here, or right-aligned text (such as the chance of rain) is missing.
        fun preDraw(v: View) {
            if (v is TextView) v.onPreDraw()
            if (v is ViewGroup) for (i in 0 until v.childCount) preDraw(v.getChildAt(i))
        }
        preDraw(view)
        val margin = px(12)
        val bitmap = Bitmap.createBitmap(view.width + 2 * margin, view.height + 2 * margin, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF7D8AA6.toInt())
        canvas.translate(margin.toFloat(), margin.toFloat())
        view.draw(canvas)
        FileOutputStream(File(dir, "$name.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
