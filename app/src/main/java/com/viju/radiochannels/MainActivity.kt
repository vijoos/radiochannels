package com.viju.radiochannels

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RadialGradient
import android.graphics.Shader
import android.net.ConnectivityManager
import android.net.Uri
import android.animation.ValueAnimator
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.Switch
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.Calendar
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executor

/** The build workflow replaces REPO_PLACEHOLDER with owner/repo/branch. Works only if the repo is public. */
const val CATALOG_URL = "https://raw.githubusercontent.com/REPO_PLACEHOLDER/catalog.json"

data class Ep(val series: String, val title: String, val url: String, val dur: Long, val date: String?, val no: Int)

class Ch(val key: String, val name: String, val color: Int, val icon: String)

const val EPOCH = 1_700_000_000L

/** A channel's fixed, seeded playlist. The "on air" episode is derived from the clock. */
class Schedule(val eps: List<Ep>) {
    private val total: Long = eps.fold(0L) { a, e -> a + e.dur }

    fun locate(nowSec: Long): Pair<Int, Long> {
        if (total <= 0) return Pair(0, 0L)
        var t = Math.floorMod(nowSec - EPOCH, total)
        for ((i, e) in eps.withIndex()) {
            if (t < e.dur) return Pair(i, t)
            t -= e.dur
        }
        return Pair(0, 0L)
    }

    companion object {
        fun build(name: String, raw: List<Ep>): Schedule {
            val rnd = Random(name.hashCode().toLong())
            val bySeries = raw.groupBy { it.series }.toSortedMap()
                .mapValues { en -> en.value.sortedBy { it.title }.shuffled(rnd).toMutableList() }
            val keys = bySeries.keys.toList()
            val out = ArrayList<Ep>()
            var last: String? = null
            while (true) {
                val avail = keys.filter { bySeries[it]!!.isNotEmpty() }
                if (avail.isEmpty()) break
                val pool = avail.filter { it != last }.ifEmpty { avail }
                val s = pool[rnd.nextInt(pool.size)]
                out.add(bySeries[s]!!.removeAt(0))
                last = s
            }
            return Schedule(out)
        }
    }
}

/** Thin progress line. */
class Bar(ctx: Context) : View(ctx) {
    var frac = 0f
    var color = 0
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        val r = h / 2
        p.color = 0xFF2A2C31.toInt()
        c.drawRoundRect(0f, 0f, width.toFloat(), h, r, r, p)
        p.color = color
        c.drawRoundRect(0f, 0f, width * frac, h, r, r, p)
    }
}

/** Play / pause glyph drawn on top of a round coloured background. */
class PlayIcon(ctx: Context) : View(ctx) {
    var playing = false
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A0A09.toInt() }
    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val s = w * 0.17f
        if (playing) {
            c.drawRoundRect(w * 0.32f, h * 0.28f, w * 0.32f + s, h * 0.72f, 4f, 4f, p)
            c.drawRoundRect(w * 0.68f - s, h * 0.28f, w * 0.68f, h * 0.72f, 4f, 4f, p)
        } else {
            val path = Path()
            path.moveTo(w * 0.38f, h * 0.27f)
            path.lineTo(w * 0.74f, h * 0.5f)
            path.lineTo(w * 0.38f, h * 0.73f)
            path.close()
            c.drawPath(path, p)
        }
    }
}

class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executor { main.post(it) }
    private val prefs by lazy { getSharedPreferences("rc", MODE_PRIVATE) }
    private var ctl: MediaController? = null
    private val sched = HashMap<String, Schedule>()
    private val favs = ArrayList<Ep>()
    private var cur: Schedule? = null
    private var next = 0
    private var curDurMs = 0L
    private var loadError: String? = null
    private val sleepOpts = intArrayOf(0, 15, 30, 60, -1)
    private var sleepI = 0
    private var sleepEnd = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pending: Ch? = null
    private val announceFallback = Runnable { startPending() }
    private val allEps = ArrayList<Ep>()
    private val breaks = ArrayList<Ep>()
    private var decadeList: List<Int> = emptyList()
    private var catalogBuilt = "unknown"
    private val artCache = HashMap<String, ByteArray>()
    private var shownAccent = 0
    private var accentAnim: ValueAnimator? = null
    private var syncing = false
    private val cum = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)
    private val moreCh = Ch("more", "More stations", 0xFFB0B3BA.toInt(), "more")

    private val BG = 0xFF0E0F11.toInt()
    private val SURF = 0xFF17181B.toInt()
    private val TEXT = 0xFFF5F5F7.toInt()
    private val MUTED = 0xFF9A9CA3.toInt()
    private val DARK = 0xFF1A0A09.toInt()

    private var chans: List<Ch> = listOf(
        Ch("mystery", "Mystery", 0xFF8B7CF6.toInt(), "mystery"),
        Ch("horror", "Horror", 0xFFFF5A4F.toInt(), "horror"),
        Ch("comedy", "Comedy", 0xFFF5B83D.toInt(), "comedy"),
        Ch("drama", "Drama", 0xFF3FB984.toInt(), "drama"),
        Ch("scifi", "Sci-Fi", 0xFF38BDF8.toInt(), "scifi"),
        Ch("police", "Police", 0xFF7C9CC4.toInt(), "police"),
        Ch("detective", "Detective", 0xFFC08A5A.toInt(), "detective")
    )
    private val favCh = Ch("fav", "Saved", 0xFFF472B6.toInt(), "heart")
    private lateinit var sel: Ch
    private lateinit var disp: Typeface
    private val tiles = HashMap<String, ImageView>()
    private lateinit var frame: FrameLayout
    private lateinit var root: ScrollView
    private lateinit var guide: ScrollView
    private lateinit var card: LinearLayout
    private lateinit var live: TextView
    private lateinit var labelTv: TextView
    private lateinit var titleTv: TextView
    private lateinit var epTv: TextView
    private lateinit var metaTv: TextView
    private lateinit var tLeft: TextView
    private lateinit var tRight: TextView
    private lateinit var sleepChip: TextView
    private lateinit var favChip: TextView
    private lateinit var nextSeries: TextView
    private lateinit var nextWhen: TextView
    private lateinit var bar: Bar
    private lateinit var play: PlayIcon
    private val playBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }

    private var fadeStep = 0
    private val fadeRun = object : Runnable {
        override fun run() {
            val c = ctl ?: return
            if (fadeStep >= 15) {
                c.pause()
                c.volume = 1f
                fadeStep = 0
                epTv.text = "Sleep timer ended"
                return
            }
            c.volume = 1f - fadeStep / 15f
            fadeStep++
            main.postDelayed(this, 1000)
        }
    }
    private val sleepRun = Runnable { fadeStep = 0; fadeRun.run() }
    private val tick = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 1000) }
    }

    private val listener = object : Player.Listener {
        override fun onMediaMetadataChanged(m: MediaMetadata) {
            val x = m.extras
            if (x?.getBoolean("brk") == true) {
                labelTv.text = "STATION BREAK"
                titleTv.text = "Station break"
                epTv.text = m.title ?: ""
                metaTv.visibility = View.GONE
                updateFav()
                refresh()
                return
            }
            titleTv.text = m.artist ?: ""
            epTv.text = m.title ?: ""
            labelTv.text = "NOW PLAYING · " + sel.name.uppercase()
            curDurMs = (x?.getLong("d", 0L) ?: 0L) * 1000
            val parts = ArrayList<String>()
            val a = x?.getString("a")
            if (a != null && a.isNotEmpty()) parts.add("Aired " + fmtDate(a))
            val n = x?.getInt("n", -1) ?: -1
            if (n >= 0) parts.add("Episode $n")
            metaTv.text = parts.joinToString("  ·  ")
            metaTv.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
            updateFav()
            refresh()
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) { refresh() }
        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            if (sleepEnd && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                ctl?.pause()
                sleepEnd = false
                sleepI = 0
                sleepChip.text = ""
            }
            topUp()
        }
        override fun onPlayerError(error: PlaybackException) {
            epTv.text = "Episode failed to load, skipping"
            ctl?.let { it.seekToNextMediaItem(); it.prepare(); it.play() }
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        disp = try { Typeface.createFromAsset(assets, "fonts/Limelight-Regular.ttf") } catch (e: Exception) { Typeface.SERIF }
        loadCatalog()
        loadFavs()
        refreshCatalog()
        initTts()
        syncOffline()
        val last = prefs.getString("last", null)
        sel = findCh(last) ?: chans.firstOrNull { sched.containsKey(it.key) } ?: chans[0]
        buildUi()
        applyTheme(sel)
        val token = SessionToken(this, ComponentName(this, PlayerService::class.java))
        val f = MediaController.Builder(this, token).buildAsync()
        f.addListener({
            val c = f.get()
            ctl = c
            c.addListener(listener)
            val lab = c.currentMediaItem?.mediaMetadata?.albumTitle?.toString()
            (chans + favCh + virtualChans()).firstOrNull { it.name == lab }?.let { applyTheme(it); if (c.isPlaying) tune(it, false) }
            refresh()
        }, exec)
    }

    override fun onStart() { super.onStart(); main.post(tick) }
    override fun onStop() { main.removeCallbacks(tick); super.onStop() }
    override fun onDestroy() {
        main.removeCallbacks(sleepRun)
        main.removeCallbacks(fadeRun)
        main.removeCallbacks(announceFallback)
        tts?.stop()
        tts?.shutdown()
        ctl?.release()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (guide.visibility == View.VISIBLE) guide.visibility = View.GONE else super.onBackPressed()
    }

    // ---------- catalog and favourites ----------

    private fun allChans(): List<Ch> = chans + favCh + moreCh

    private fun builtOf(t: String): String = try { JSONObject(t).optString("built", "") } catch (e: Exception) { "" }

    private fun readCatalogText(): String {
        val bundled = assets.open("catalog.json").bufferedReader().use { it.readText() }
        val f = File(filesDir, "catalog.json")
        if (f.exists()) {
            try {
                val t = f.readText()
                if (builtOf(t) > builtOf(bundled)) return t
            } catch (e: Exception) { }
        }
        return bundled
    }

    private fun epFrom(o: JSONObject): Ep {
        val d = o.optString("a", "")
        return Ep(o.getString("s"), o.getString("t"), o.getString("u"), o.getLong("d"),
            if (d.isEmpty()) null else d, o.optInt("n", -1))
    }

    private fun loadCatalog() {
        try {
            val js = JSONObject(readCatalogText())
            val meta = js.optJSONArray("meta")
            if (meta != null && meta.length() > 0) {
                chans = (0 until meta.length()).map { i ->
                    val o = meta.getJSONObject(i)
                    Ch(o.getString("key"), o.getString("name"), Color.parseColor(o.getString("color")), o.optString("icon", "radio"))
                }
            }
            val channels = js.getJSONObject("channels")
            for (c in chans) {
                val a = channels.optJSONArray(c.key) ?: continue
                val l = ArrayList<Ep>()
                for (i in 0 until a.length()) l.add(epFrom(a.getJSONObject(i)))
                if (l.isNotEmpty()) { sched[c.key] = Schedule.build(c.key, l); allEps.addAll(l) }
            }
            catalogBuilt = js.optString("built", "unknown")
            val b = js.optJSONArray("breaks")
            if (b != null) for (i in 0 until b.length()) breaks.add(epFrom(b.getJSONObject(i)))
            val counts = HashMap<Int, Int>()
            for (e in allEps) {
                val y = e.date?.take(4)?.toIntOrNull() ?: continue
                val dec = y / 10 * 10
                counts[dec] = (counts[dec] ?: 0) + 1
            }
            decadeList = counts.filter { it.value >= 40 }.keys.sorted()
        } catch (e: Exception) {
            loadError = e.message
        }
    }

    /** Downloads the newest catalog in the background; it is used from the next launch. */
    private fun refreshCatalog() {
        if (CATALOG_URL.contains("REPO_" + "PLACEHOLDER")) return
        Thread {
            try {
                val c = URL(CATALOG_URL).openConnection() as HttpURLConnection
                c.connectTimeout = 10000
                c.readTimeout = 30000
                if (c.responseCode == 200) {
                    val t = c.inputStream.bufferedReader().use { it.readText() }
                    JSONObject(t).getJSONObject("channels")
                    File(filesDir, "catalog.json").writeText(t)
                }
            } catch (e: Exception) { }
        }.start()
    }

    private fun loadFavs() {
        try {
            val a = JSONArray(prefs.getString("favs", "[]"))
            for (i in 0 until a.length()) favs.add(epFrom(a.getJSONObject(i)))
        } catch (e: Exception) { }
    }

    private fun saveFavs() {
        val a = JSONArray()
        for (e in favs) {
            a.put(JSONObject().put("s", e.series).put("t", e.title).put("u", e.url)
                .put("d", e.dur).put("a", e.date ?: "").put("n", e.no))
        }
        prefs.edit().putString("favs", a.toString()).apply()
    }

    private fun currentEp(): Ep? {
        val c = ctl ?: return null
        val mi = c.currentMediaItem ?: return null
        val m = mi.mediaMetadata
        val x = m.extras
        if (x?.getBoolean("brk") == true) return null
        val u = x?.getString("u") ?: mi.localConfiguration?.uri?.toString() ?: return null
        val d = x?.getString("a")
        return Ep(m.artist?.toString() ?: "", m.title?.toString() ?: "", u, x?.getLong("d", 0L) ?: 0L,
            if (d.isNullOrEmpty()) null else d, x?.getInt("n", -1) ?: -1)
    }

    private fun toggleFav() {
        val e = currentEp() ?: return
        val i = favs.indexOfFirst { it.url == e.url }
        if (i >= 0) { favs.removeAt(i); offlineFile(e.url).delete() } else { favs.add(e); syncOffline() }
        saveFavs()
        updateFav()
    }

    private fun updateFav() {
        val u = currentEp()?.url
        val saved = u != null && favs.any { it.url == u }
        favChip.setCompoundDrawablesWithIntrinsicBounds(if (saved) R.drawable.ic_heart else R.drawable.ic_heart_o, 0, 0, 0)
        favChip.compoundDrawableTintList = ColorStateList.valueOf(if (saved) sel.color else TEXT)
    }

    // ---------- playback ----------

    private fun breaksOn() = prefs.getBoolean("breaks", false) && breaks.isNotEmpty()

    private fun mediaFor(s: Schedule, from: Int, count: Int, ch: Ch): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        for (k in 0 until count) {
            out.add(item(s.eps[(from + k) % s.eps.size], ch))
            if (breaksOn()) out.add(breakItem(breaks[Math.floorMod(from + k + ch.key.hashCode(), breaks.size)], ch))
        }
        return out
    }

    private fun offlineFile(url: String) = File(File(filesDir, "offline"), Integer.toHexString(url.hashCode()) + ".mp3")

    private fun item(e: Ep, ch: Ch): MediaItem {
        val extras = Bundle()
        extras.putLong("d", e.dur)
        extras.putString("a", e.date)
        extras.putInt("n", e.no)
        extras.putString("u", e.url)
        val f = offlineFile(e.url)
        val uri = if (f.exists() && f.length() > 0) Uri.fromFile(f).toString() else e.url
        return MediaItem.Builder()
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(e.title).setArtist(e.series).setAlbumTitle(ch.name)
                    .setArtworkData(artwork(ch, e.series), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setExtras(extras).build()
            ).build()
    }

    private fun breakItem(e: Ep, ch: Ch): MediaItem {
        val extras = Bundle()
        extras.putBoolean("brk", true)
        extras.putLong("d", e.dur)
        return MediaItem.Builder()
            .setUri(e.url)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(e.title).setArtist("Station break").setAlbumTitle(ch.name)
                    .setArtworkData(artwork(ch, ch.name), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setExtras(extras).build()
            ).build()
    }

    /** Lock-screen artwork drawn on the fly: channel colour, icon and series name. */
    private fun artwork(ch: Ch, series: String): ByteArray = artCache.getOrPut(ch.key + "|" + series) {
        val sz = 256
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        cv.drawColor(BG)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = RadialGradient(sz / 2f, sz * 0.38f, sz * 0.7f, (ch.color and 0x00FFFFFF) or 0x66000000, BG, Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, sz.toFloat(), sz.toFloat(), p)
        val d = resources.getDrawable(ico(ch.icon), null)
        d.setTint(ch.color)
        d.setBounds(sz / 2 - 44, 36, sz / 2 + 44, 124)
        d.draw(cv)
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
        tp.color = TEXT
        tp.textSize = 24f
        tp.typeface = disp
        val lay = StaticLayout.Builder.obtain(series, 0, series.length, tp, sz - 40)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(3).build()
        cv.save()
        cv.translate(20f, 140f)
        lay.draw(cv)
        cv.restore()
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        out.toByteArray()
    }

    private fun topUp() {
        val c = ctl ?: return
        val s = cur ?: return
        if (c.mediaItemCount - c.currentMediaItemIndex < 8) {
            val from = next
            c.addMediaItems(mediaFor(s, from, 8, sel))
            next = (from + 8) % s.eps.size
        }
    }

    private fun nextEpisodeIndex(c: MediaController): Int {
        var i = c.currentMediaItemIndex + 1
        while (i < c.mediaItemCount) {
            if (c.getMediaItemAt(i).mediaMetadata.extras?.getBoolean("brk") != true) return i
            i++
        }
        return -1
    }

    private fun nextEpisodeMeta(c: MediaController): MediaMetadata? {
        val i = nextEpisodeIndex(c)
        return if (i < 0) null else c.getMediaItemAt(i).mediaMetadata
    }

    private fun nextEpisode() {
        val c = ctl ?: return
        val i = nextEpisodeIndex(c)
        if (i >= 0) c.seekToDefaultPosition(i) else c.seekToNextMediaItem()
    }

    private fun initTts() {
        tts = TextToSpeech(this) { st ->
            val t = tts
            if (st == TextToSpeech.SUCCESS && t != null) {
                t.setLanguage(Locale.US)
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { }
                    override fun onDone(id: String?) { main.post { startPending() } }
                    @Suppress("OVERRIDE_DEPRECATION")
                    override fun onError(id: String?) { main.post { startPending() } }
                })
                ttsReady = true
            }
        }
    }

    private fun findCh(key: String?): Ch? =
        chans.firstOrNull { it.key == key } ?: (if (key == "fav") favCh else null) ?: virtualChans().firstOrNull { it.key == key }

    private fun isVirtual(c: Ch) = c.key != "fav" && chans.none { it.key == c.key }

    private fun seasonal(): Ch? = when (Calendar.getInstance().get(Calendar.MONTH)) {
        Calendar.OCTOBER -> Ch("season", "Halloween", 0xFFFB923C.toInt(), "horror")
        Calendar.DECEMBER -> Ch("season", "Christmas", 0xFFF87171.toInt(), "tree")
        else -> null
    }

    private fun virtualChans(): List<Ch> {
        val l = ArrayList<Ch>()
        l.add(Ch("mix", "Surprise me", 0xFFE879F9.toInt(), "shuffle"))
        l.add(Ch("today", "On this day", 0xFF2DD4BF.toInt(), "calendar"))
        for (d in decadeList) l.add(Ch("d$d", "${d}s", 0xFF94A3B8.toInt(), "clock"))
        seasonal()?.let { l.add(it) }
        return l
    }

    private fun doy(m: Int, d: Int) = cum[m - 1] + d

    private fun todayEps(): List<Ep> {
        val cal = Calendar.getInstance()
        val t = doy(cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
        for (w in intArrayOf(0, 3, 10)) {
            val l = allEps.filter { e ->
                val d = e.date
                val m = if (d != null && d.length == 10) d.substring(5, 7).toIntOrNull() else null
                val dd = if (d != null && d.length == 10) d.substring(8, 10).toIntOrNull() else null
                if (m == null || dd == null || m < 1 || m > 12) false else {
                    val x = Math.abs(doy(m, dd) - t)
                    minOf(x, 365 - x) <= w
                }
            }
            if (l.size >= 8) return l
        }
        return emptyList()
    }

    private fun seasonEps(c: Ch): List<Ep> {
        val k = if (c.name == "Halloween")
            listOf("ghost", "haunt", "witch", "vampire", "skeleton", "skull", "devil", "grave", "coffin", "corpse", "zombie", "monster", "werewolf", "nightmare", "demon", "curse", "halloween", "cemetery", "terror", "horror")
        else
            listOf("christmas", "xmas", "santa", "noel", "reindeer", "carol", "yule", "new year", "nativity", "scrooge", "snow", "holiday")
        return allEps.filter { e -> val t = e.title.lowercase(); k.any { t.contains(it) } }
    }

    private fun scheduleFor(c: Ch): Schedule? {
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        return when {
            c.key == "fav" -> if (favs.isEmpty()) null else Schedule.build("fav", favs)
            c.key == "mix" -> if (allEps.isEmpty()) null else Schedule.build("mix", allEps)
            c.key == "today" -> todayEps().let { if (it.isEmpty()) null else Schedule.build("today$day", it) }
            c.key == "season" -> seasonEps(c).let { if (it.size < 8) null else Schedule.build("season$day", it) }
            c.key.length == 5 && c.key.startsWith("d") && c.key.drop(1).toIntOrNull() != null -> {
                val dec = c.key.drop(1).toInt()
                allEps.filter { (it.date?.take(4)?.toIntOrNull() ?: -1) / 10 * 10 == dec }
                    .let { if (it.size < 8) null else Schedule.build(c.key, it) }
            }
            else -> sched[c.key]
        }
    }

    private fun announceLine(c: Ch): String = when {
        c.key == "fav" -> "You are listening to your saved episodes."
        c.key == "mix" -> "Surprise me. Here is something from the archives."
        c.key == "today" -> "On this day. Shows first aired around today's date."
        c.key == "season" -> "You are listening to the ${c.name} station."
        isVirtual(c) -> "You are listening to the ${c.name}."
        else -> "You are listening to the ${c.name} channel."
    }

    private fun startPending() {
        main.removeCallbacks(announceFallback)
        val c = pending ?: return
        pending = null
        begin(c)
    }

    private fun begin(c: Ch) {
        val s = scheduleFor(c) ?: return
        val ct = ctl ?: return
        val (i, off) = s.locate(System.currentTimeMillis() / 1000)
        cur = s
        val n = minOf(10, s.eps.size)
        ct.setMediaItems(mediaFor(s, i, n, c), 0, off * 1000)
        next = (i + n) % s.eps.size
        ct.prepare()
        ct.play()
    }

    /** Tunes to a channel. With announce on, a voice says which channel it is before the episode starts. */
    private fun tune(c: Ch, announce: Boolean = true) {
        val s = scheduleFor(c)
        val ct = ctl
        applyTheme(c)
        if (announce) root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (s == null) {
            epTv.text = if (c.key == "fav") "Nothing saved yet. Tap the heart while an episode plays." else if (isVirtual(c)) "Not enough dated episodes for ${c.name} yet." else "No episodes for ${c.name}. Check catalog_report.md."
            return
        }
        if (ct == null) { epTv.text = "Player is starting, try again in a moment."; return }
        prefs.edit().putString("last", c.key).apply()
        main.removeCallbacks(announceFallback)
        pending = null
        val t = tts
        if (announce && ttsReady && t != null) {
            pending = c
            ct.pause()
            labelTv.text = "TUNING IN"
            titleTv.text = c.name
            epTv.text = ""
            metaTv.visibility = View.GONE
            t.speak(announceLine(c), TextToSpeech.QUEUE_FLUSH, null, "announce")
            main.postDelayed(announceFallback, 6000)
        } else {
            begin(c)
        }
    }

    private fun onPlay() {
        val c = ctl ?: return
        if (pending != null) return
        main.removeCallbacks(fadeRun)
        c.volume = 1f
        fadeStep = 0
        if (c.mediaItemCount == 0) tune(sel) else if (c.isPlaying) c.pause() else c.play()
    }

    private fun skip(ms: Long) {
        val c = ctl ?: return
        val d = c.duration
        var t = c.currentPosition + ms
        if (t < 0) t = 0
        if (d > 0 && t > d) t = d
        c.seekTo(t)
    }

    private fun cycleSleep() {
        sleepI = (sleepI + 1) % sleepOpts.size
        main.removeCallbacks(sleepRun)
        main.removeCallbacks(fadeRun)
        ctl?.volume = 1f
        fadeStep = 0
        val m = sleepOpts[sleepI]
        sleepEnd = m == -1
        sleepChip.text = when {
            m == 0 -> ""
            m == -1 -> "end"
            else -> "${m}m"
        }
        if (m > 0) main.postDelayed(sleepRun, m * 60_000L)
    }

    private fun refresh() {
        val c = ctl ?: return
        if (c.mediaItemCount == 0) return
        val pos = c.currentPosition
        val d = if (c.duration > 0) c.duration else curDurMs
        bar.frac = if (d > 0) (pos.toFloat() / d).coerceIn(0f, 1f) else 0f
        bar.invalidate()
        tLeft.text = fmt(pos)
        tRight.text = if (d > 0) fmt(d) else ""
        play.playing = c.isPlaying
        play.invalidate()
        live.text = if (c.isPlaying) "● LIVE" else "● PAUSED"
        val nm = nextEpisodeMeta(c)
        if (nm != null) {
            val mins = ((d - pos) / 60000).coerceAtLeast(0)
            nextSeries.text = nm.artist ?: ""
            nextWhen.text = " · in " + (if (mins >= 60) "${mins / 60} h ${mins % 60} min" else "$mins min")
        } else {
            nextSeries.text = ""
            nextWhen.text = ""
        }
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun fmtDate(iso: String): String = try {
        when (iso.length) {
            4 -> iso
            7 -> SimpleDateFormat("MMM yyyy", Locale.ENGLISH).format(SimpleDateFormat("yyyy-MM", Locale.US).parse(iso)!!)
            else -> SimpleDateFormat("d MMM yyyy", Locale.ENGLISH).format(SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(iso)!!)
        }
    } catch (e: Exception) { iso }

    // ---------- offline, backup, panels ----------

    private fun unmetered(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return !cm.isActiveNetworkMetered
    }

    /** Downloads saved episodes for offline play, on Wi-Fi only. */
    private fun syncOffline() {
        if (syncing || !prefs.getBoolean("wifi", true)) return
        val todo = favs.filter { !offlineFile(it.url).exists() }
        if (todo.isEmpty()) return
        syncing = true
        Thread {
            try {
                File(filesDir, "offline").mkdirs()
                for (e in todo) {
                    if (!unmetered()) break
                    val f = offlineFile(e.url)
                    val tmp = File(f.path + ".part")
                    try {
                        val c = URL(e.url).openConnection() as HttpURLConnection
                        c.connectTimeout = 15000
                        c.readTimeout = 30000
                        if (c.responseCode == 200) {
                            c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                            tmp.renameTo(f)
                        }
                    } catch (x: Exception) {
                        tmp.delete()
                    }
                }
            } finally {
                syncing = false
            }
        }.start()
    }

    private fun exportFavs() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "application/json"
        i.putExtra(Intent.EXTRA_TITLE, "radio-channels-favourites.json")
        startActivityForResult(i, 11)
    }

    private fun importFavs() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        startActivityForResult(i, 12)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val uri = data?.data
        if (res != RESULT_OK || uri == null) return
        try {
            if (req == 11) {
                contentResolver.openOutputStream(uri)?.use { it.write((prefs.getString("favs", "[]") ?: "[]").toByteArray()) }
                Toast.makeText(this, "Favourites saved to file", Toast.LENGTH_SHORT).show()
            } else if (req == 12) {
                val a = JSONArray(contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: "[]")
                var added = 0
                for (k in 0 until a.length()) {
                    val e = epFrom(a.getJSONObject(k))
                    if (favs.none { it.url == e.url }) { favs.add(e); added++ }
                }
                saveFavs()
                updateFav()
                syncOffline()
                Toast.makeText(this, "Imported $added favourites", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "That did not work: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun cycleChannel(dir: Int) {
        val i = chans.indexOfFirst { it.key == sel.key }
        val n = chans.size
        tune(chans[if (i < 0) 0 else (i + dir + n) % n])
    }

    private fun setBg(color: Int) {
        shownAccent = color
        root.background = GradientDrawable().apply {
            setGradientType(GradientDrawable.RADIAL_GRADIENT)
            setGradientCenter(0.5f, 0.12f)
            setGradientRadius(dp(440).toFloat())
            setColors(intArrayOf((color and 0x00FFFFFF) or 0x4D000000, BG))
        }
    }

    private fun fadeBackground(to: Int) {
        accentAnim?.cancel()
        if (shownAccent == 0) { setBg(to); return }
        val a = ValueAnimator.ofArgb(shownAccent, to)
        a.duration = 350
        a.addUpdateListener { setBg(it.animatedValue as Int) }
        a.start()
        accentAnim = a
    }

    private fun panel(title: String, sub: String): LinearLayout {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(30), dp(24), dp(28))
        }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(tv(title, 18f, TEXT).apply { typeface = Typeface.DEFAULT_BOLD }, lp(0, -2, 0, 1f))
        top.addView(tv("Close", 12f, TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = rr(0xFF1D1E22.toInt(), 20)
            setOnClickListener { guide.visibility = View.GONE }
        })
        g.addView(top, lp(-1, -2))
        if (sub.isNotEmpty()) g.addView(tv(sub, 12f, MUTED), lp(-1, -2, 6))
        return g
    }

    private fun present(g: LinearLayout) {
        guide.removeAllViews()
        guide.addView(g, ViewGroup.LayoutParams(-1, -2))
        guide.scrollTo(0, 0)
        guide.visibility = View.VISIBLE
    }

    private fun showStations() {
        val g = panel("More stations", "Built from the dates and titles in the catalog.")
        val desc = mapOf("mix" to "Everything, shuffled", "today" to "Shows first aired around today's date, any year", "season" to "Seasonal picks by title")
        for (c in virtualChans()) {
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(14), dp(14), dp(14))
                background = rr(SURF, 18, 0xFF2A2C31.toInt())
                setOnClickListener { guide.visibility = View.GONE; tune(c) }
            }
            row.addView(ImageView(this).apply { setImageResource(ico(c.icon)); setColorFilter(c.color) }, lp(dp(28), dp(28)))
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(tv(c.name, 15f, TEXT).apply { typeface = disp })
            info.addView(tv(desc[c.key] ?: "Shows first aired in the ${c.name}", 12f, MUTED))
            row.addView(info, lp(0, -2, 0, 1f).apply { leftMargin = dp(14) })
            g.addView(row, lp(-1, -2, 10))
        }
        present(g)
    }

    private fun toggleRow(g: LinearLayout, label: String, key: String, def: Boolean) {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(tv(label, 14f, TEXT), lp(0, -2, 0, 1f))
        row.addView(Switch(this).apply {
            isChecked = prefs.getBoolean(key, def)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(key, on).apply()
                if (key == "wifi" && on) syncOffline()
            }
        })
        g.addView(row, lp(-1, -2, 14))
    }

    private fun showAbout() {
        val g = panel("About and settings", "")
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        val offBytes = File(filesDir, "offline").listFiles()?.fold(0L) { a, f -> a + f.length() } ?: 0L
        g.addView(tv("Version $ver · catalog built $catalogBuilt", 12f, MUTED), lp(-1, -2, 8))
        g.addView(tv("Saved offline: ${offBytes / 1048576} MB · station breaks in catalog: ${breaks.size}", 12f, MUTED), lp(-1, -2, 4))
        toggleRow(g, "Old commercials between episodes", "breaks", false)
        toggleRow(g, "Download saved episodes on Wi-Fi", "wifi", true)
        toggleRow(g, "Volume boost for quiet recordings", "boost", false)
        g.addView(tv("EPISODES PER CHANNEL", 12f, MUTED).apply { typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.1f }, lp(-1, -2, 22))
        for (c in chans) g.addView(tv("${c.name}: ${sched[c.key]?.eps?.size ?: 0}", 14f, c.color), lp(-1, -2, 6))
        val actions = listOf<Pair<String, () -> Unit>>(
            "Export favourites to a file" to { exportFavs() },
            "Import favourites from a file" to { importFavs() }
        )
        for ((label, act) in actions) {
            g.addView(tv(label, 14f, TEXT).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(14), 0, dp(14))
                background = rr(0xFF212328.toInt(), 16)
                setOnClickListener { act() }
            }, lp(-1, -2, 12))
        }
        present(g)
    }

    // ---------- look ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rr(fill: Int, r: Int, stroke: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(r).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun glow(v: View, color: Int, elev: Int) {
        v.elevation = dp(elev).toFloat()
        if (Build.VERSION.SDK_INT >= 28) {
            v.outlineAmbientShadowColor = color
            v.outlineSpotShadowColor = color
        }
    }

    private fun tv(txt: String, sp: Float, color: Int) = TextView(this).apply {
        text = txt
        textSize = sp
        setTextColor(color)
    }

    private fun lp(w: Int, h: Int, top: Int = 0, weight: Float = 0f) =
        LinearLayout.LayoutParams(w, h, weight).apply { topMargin = dp(top) }

    private fun circle(txt: String, onClick: () -> Unit) = TextView(this).apply {
        text = txt
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(TEXT)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0)
            setStroke(dp(1), 0xFF2C2E33.toInt())
        }
        setOnClickListener { onClick() }
    }

    private fun ico(name: String): Int {
        val id = resources.getIdentifier("ic_$name", "drawable", packageName)
        return if (id != 0) id else R.drawable.ic_radio
    }

    private fun chip(icon: Int, desc: String, onClick: () -> Unit) = TextView(this).apply {
        textSize = 12f
        maxLines = 1
        gravity = Gravity.CENTER
        setTextColor(TEXT)
        setCompoundDrawablesWithIntrinsicBounds(icon, 0, 0, 0)
        compoundDrawablePadding = dp(4)
        compoundDrawableTintList = ColorStateList.valueOf(TEXT)
        contentDescription = desc
        setPadding(dp(2), dp(14), dp(2), dp(14))
        background = rr(0xFF212328.toInt(), 16)
        setOnClickListener { onClick() }
    }

    private fun styleTile(t: ImageView, c: Ch, on: Boolean) {
        t.setColorFilter(if (on) DARK else c.color)
        t.background = if (on) rr(c.color, 16) else rr(SURF, 16, 0xFF2A2C31.toInt())
        glow(t, c.color, if (on) 10 else 0)
    }

    private fun applyTheme(c: Ch) {
        sel = c
        val glowCol = (c.color and 0x00FFFFFF) or 0x99000000.toInt()
        fadeBackground(c.color)
        val virt = isVirtual(c)
        for (ch in allChans()) {
            if (ch.key == "more") {
                tiles["more"]!!.setImageResource(ico(if (virt) c.icon else "more"))
                styleTile(tiles["more"]!!, if (virt) c else ch, virt)
            } else {
                styleTile(tiles[ch.key]!!, ch, ch.key == c.key)
            }
        }
        live.setTextColor(c.color)
        live.setShadowLayer(dp(8).toFloat(), 0f, 0f, glowCol)
        labelTv.setTextColor(c.color)
        titleTv.setShadowLayer(dp(14).toFloat(), 0f, 0f, glowCol)
        bar.color = c.color
        bar.invalidate()
        playBg.setColor(c.color)
        glow(play, c.color, 14)
        glow(card, c.color, 14)
        updateFav()
        if ((ctl?.mediaItemCount ?: 0) == 0) {
            labelTv.text = "TAP PLAY TO TUNE IN"
            titleTv.text = c.name
            epTv.text = if (loadError != null && sched.isEmpty()) "No catalog found. Re-run the build." else ""
            metaTv.visibility = View.GONE
        }
    }

    private fun showGuide() {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(30), dp(24), dp(28))
        }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(tv("Programme guide", 18f, TEXT).apply { typeface = Typeface.DEFAULT_BOLD }, lp(0, -2, 0, 1f))
        top.addView(tv("Close", 12f, TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = rr(0xFF1D1E22.toInt(), 20)
            setOnClickListener { guide.visibility = View.GONE }
        })
        g.addView(top, lp(-1, -2))
        g.addView(tv("Tap a channel name to tune in. Times follow each channel's schedule.", 12f, MUTED), lp(-1, -2, 6))
        val tf = SimpleDateFormat("h:mm a", Locale.getDefault())
        val now = System.currentTimeMillis() / 1000
        for (c in chans) {
            val s = sched[c.key] ?: continue
            val (i, off) = s.locate(now)
            g.addView(tv(c.name.uppercase(), 13f, c.color).apply {
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.1f
                setPadding(0, dp(10), 0, dp(6))
                setOnClickListener { guide.visibility = View.GONE; tune(c) }
            }, lp(-1, -2, 16))
            var t = (now - off) * 1000
            for (k in 0 until minOf(4, s.eps.size)) {
                val e = s.eps[(i + k) % s.eps.size]
                val row = LinearLayout(this)
                row.addView(tv(if (k == 0) "NOW" else tf.format(Date(t)), 12f, if (k == 0) c.color else MUTED)
                    .apply { typeface = Typeface.DEFAULT_BOLD }, lp(dp(72), -2))
                val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                info.addView(tv(e.series, 15f, TEXT).apply { typeface = disp })
                info.addView(tv(e.title, 13f, MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                row.addView(info, lp(0, -2, 0, 1f))
                g.addView(row, lp(-1, -2, 8))
                t += e.dur * 1000
            }
        }
        guide.removeAllViews()
        guide.addView(g, ViewGroup.LayoutParams(-1, -2))
        guide.scrollTo(0, 0)
        guide.visibility = View.VISIBLE
    }

    private fun buildUi() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(30), dp(24), dp(24))
            clipChildren = false
            clipToPadding = false
        }
        root = ScrollView(this).apply {
            isFillViewport = true
            clipChildren = false
            clipToPadding = false
            fitsSystemWindows = true
            addView(col, ViewGroup.LayoutParams(-1, -1))
        }
        guide = ScrollView(this).apply {
            setBackgroundColor(BG)
            fitsSystemWindows = true
            visibility = View.GONE
            isClickable = true
        }

        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(tv("Radio Channels", 18f, TEXT).apply { typeface = Typeface.DEFAULT_BOLD }, lp(0, -2, 0, 1f))
        head.addView(tv("", 12f, TEXT).apply {
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_list, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(TEXT)
            contentDescription = "Programme guide"
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rr(0xFF1D1E22.toInt(), 20)
            setOnClickListener { showGuide() }
        }, lp(-2, -2).apply { rightMargin = dp(8) })
        head.addView(tv("", 12f, TEXT).apply {
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_info, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(TEXT)
            contentDescription = "About and settings"
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rr(0xFF1D1E22.toInt(), 20)
            setOnClickListener { showAbout() }
        }, lp(-2, -2).apply { rightMargin = dp(8) })
        live = tv("● LIVE", 12f, TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rr(0xFF1D1E22.toInt(), 20)
        }
        head.addView(live)
        col.addView(head, lp(-1, -2))

        fun row(items: List<Ch>, top: Int) {
            val r = LinearLayout(this).apply { clipChildren = false }
            items.forEachIndexed { i, c ->
                val t = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(12), dp(11), dp(12), dp(11))
                    setImageResource(ico(c.icon))
                    contentDescription = c.name
                    setOnClickListener { if (c.key == "more") showStations() else tune(c) }
                }
                tiles[c.key] = t
                r.addView(t, lp(0, dp(50), 0, 1f).apply { if (i > 0) leftMargin = dp(8) })
            }
            col.addView(r, lp(-1, -2, top))
        }
        val all = allChans()
        val cols = if (all.size <= 4) all.size else (all.size + 1) / 2
        all.chunked(cols).forEachIndexed { ri, group -> row(group, if (ri == 0) 18 else 8) }

        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(26), dp(22), dp(24))
            background = rr(SURF, 28, 0xFF3A2321.toInt())
            minimumHeight = dp(540)
            clipChildren = false
        }
        labelTv = tv("", 12f, TEXT).apply { typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.1f }
        titleTv = tv("", 40f, TEXT).apply { typeface = disp; setLineSpacing(0f, 1.05f) }
        epTv = tv("", 20f, 0xFFE4E4E8.toInt())
        metaTv = tv("", 13f, MUTED)
        card.addView(labelTv, lp(-1, -2))
        card.addView(titleTv, lp(-1, -2, 12))
        card.addView(epTv, lp(-1, -2, 12))
        card.addView(metaTv, lp(-1, -2, 8))
        card.addView(View(this), lp(-1, 0, 0, 1f))

        bar = Bar(this)
        card.addView(bar, lp(-1, dp(6), 20))
        val times = LinearLayout(this)
        tLeft = tv("0:00", 12f, MUTED)
        tRight = tv("", 12f, MUTED).apply { gravity = Gravity.END }
        times.addView(tLeft, lp(0, -2, 0, 1f))
        times.addView(tRight, lp(0, -2, 0, 1f))
        card.addView(times, lp(-1, -2, 8))

        play = PlayIcon(this).apply {
            background = playBg
            contentDescription = "Play or pause"
            setOnClickListener { onPlay() }
        }
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
        controls.addView(circle("−15") { skip(-15000) }.apply { contentDescription = "Back 15 seconds" }, lp(dp(60), dp(60)))
        controls.addView(play, lp(dp(84), dp(84)).apply { leftMargin = dp(26); rightMargin = dp(26) })
        controls.addView(circle("+15") { skip(15000) }.apply { contentDescription = "Forward 15 seconds" }, lp(dp(60), dp(60)))
        card.addView(controls, lp(-1, -2, 22))

        favChip = chip(R.drawable.ic_heart_o, "Save episode") { toggleFav() }
        sleepChip = chip(R.drawable.ic_moon, "Sleep timer") { cycleSleep() }
        val chips = LinearLayout(this)
        listOf(favChip, chip(R.drawable.ic_restart, "Restart episode") { ctl?.seekTo(0) }, chip(R.drawable.ic_next, "Next episode") { nextEpisode() }, sleepChip)
            .forEachIndexed { i, v -> chips.addView(v, lp(0, -2, 0, 1f).apply { if (i > 0) leftMargin = dp(8) }) }
        card.addView(chips, lp(-1, -2, 22))
        col.addView(card, lp(-1, 0, 18, 1f))
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (Math.abs(vx) > 900 && Math.abs(vx) > Math.abs(vy)) {
                    cycleChannel(if (vx < 0) 1 else -1)
                    return true
                }
                return false
            }
        })
        card.setOnTouchListener { _, ev -> gd.onTouchEvent(ev) }

        val up = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, dp(4), 0) }
        up.addView(tv("UP NEXT", 12f, MUTED).apply { typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.1f })
        up.addView(View(this), lp(0, 1, 0, 1f))
        nextSeries = tv("", 15f, TEXT).apply { typeface = disp }
        nextWhen = tv("", 13f, MUTED)
        up.addView(nextSeries)
        up.addView(nextWhen)
        col.addView(up, lp(-1, -2, 16))

        frame = FrameLayout(this)
        frame.addView(root, FrameLayout.LayoutParams(-1, -1))
        frame.addView(guide, FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)
    }
}
