package com.viju.radiochannels

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import org.json.JSONObject
import java.util.Random
import java.util.concurrent.Executor

data class Ep(val series: String, val title: String, val url: String, val dur: Long)

const val EPOCH = 1_700_000_000L

/** A channel's fixed, seeded playlist. The "on air" episode is derived from the clock. */
class Schedule(val eps: List<Ep>) {
    private val total: Long = eps.fold(0L) { a, e -> a + e.dur }

    fun locate(nowSec: Long): Pair<Int, Long> {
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

class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executor { main.post(it) }
    private var ctl: MediaController? = null
    private val sched = HashMap<String, Schedule>()
    private var cur: Schedule? = null
    private var next = 0
    private var label = ""
    private var loadError: String? = null
    private lateinit var now: TextView
    private lateinit var status: TextView
    private lateinit var sleepBtn: Button
    private val sleepOpts = intArrayOf(0, 15, 30, 60)
    private var sleepI = 0
    private val sleepRun = Runnable { ctl?.pause(); status.text = "Sleep timer ended" }

    private val channels = listOf(
        Triple("mystery", "Mystery", "#6A5ACD"),
        Triple("horror", "Horror", "#B22222"),
        Triple("comedy", "Comedy", "#B8860B"),
        Triple("drama", "Drama", "#2E8B57"),
        Triple("scifi", "Sci-Fi", "#1E78C8"),
        Triple("police", "Police", "#4A6A8A"),
        Triple("detective", "Detective", "#8B5A2B")
    )

    private val listener = object : Player.Listener {
        override fun onMediaMetadataChanged(m: MediaMetadata) {
            now.text = "${m.title ?: ""}\n${m.artist ?: ""} | $label"
        }
        override fun onMediaItemTransition(item: MediaItem?, reason: Int) { topUp() }
        override fun onPlayerError(error: PlaybackException) {
            status.text = "Episode failed to load, skipping"
            ctl?.let { it.seekToNextMediaItem(); it.prepare(); it.play() }
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        loadCatalog()
        buildUi()
        val token = SessionToken(this, ComponentName(this, PlayerService::class.java))
        val f = MediaController.Builder(this, token).buildAsync()
        f.addListener({ ctl = f.get().also { it.addListener(listener) } }, exec)
    }

    override fun onDestroy() {
        main.removeCallbacks(sleepRun)
        ctl?.release()
        super.onDestroy()
    }

    private fun loadCatalog() {
        try {
            val txt = assets.open("catalog.json").bufferedReader().use { it.readText() }
            val root = JSONObject(txt).getJSONObject("channels")
            for ((k, _, _) in channels) {
                val a = root.optJSONArray(k) ?: continue
                val l = ArrayList<Ep>()
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    l.add(Ep(o.getString("s"), o.getString("t"), o.getString("u"), o.getLong("d")))
                }
                if (l.isNotEmpty()) sched[k] = Schedule.build(k, l)
            }
        } catch (e: Exception) {
            loadError = e.message
        }
    }

    private fun item(e: Ep): MediaItem = MediaItem.Builder()
        .setUri(e.url)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(e.title).setArtist(e.series).setAlbumTitle(label).build()
        ).build()

    private fun topUp() {
        val c = ctl ?: return
        val s = cur ?: return
        if (c.mediaItemCount - c.currentMediaItemIndex < 6) {
            val from = next
            c.addMediaItems(List(15) { item(s.eps[(from + it) % s.eps.size]) })
            next = (from + 15) % s.eps.size
        }
    }

    private fun tune(key: String, name: String) {
        val s = sched[key]
        val c = ctl
        if (s == null) { status.text = "No episodes for $name. Check catalog_report.md."; return }
        if (c == null) { status.text = "Player is starting, try again in a moment."; return }
        val (i, off) = s.locate(System.currentTimeMillis() / 1000)
        cur = s
        label = name
        status.text = "Tuned to $name"
        val n = minOf(20, s.eps.size)
        c.setMediaItems(List(n) { item(s.eps[(i + it) % s.eps.size]) }, 0, off * 1000)
        next = (i + n) % s.eps.size
        c.prepare()
        c.play()
    }

    private fun cycleSleep() {
        sleepI = (sleepI + 1) % sleepOpts.size
        main.removeCallbacks(sleepRun)
        val m = sleepOpts[sleepI]
        sleepBtn.text = if (m == 0) "Sleep timer: off" else "Sleep timer: $m min"
        if (m > 0) main.postDelayed(sleepRun, m * 60_000L)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(20))
        }
        fun tv(size: Float, color: String) = TextView(this).apply {
            textSize = size
            setTextColor(Color.parseColor(color))
        }
        col.addView(tv(26f, "#FFFFFF").apply { text = "Radio Channels" })
        now = tv(16f, "#DDDDDD").apply {
            text = "Pick a channel to start listening"
            setPadding(0, dp(12), 0, dp(12))
        }
        status = tv(13f, "#999999")
        if (sched.isEmpty()) {
            status.text = "No catalog found (${loadError ?: "empty"}). Re-run the build and check catalog_report.md."
        }
        col.addView(now)
        col.addView(status)
        for ((k, n, c) in channels) {
            val btn = Button(this).apply {
                text = n
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor(c))
                setOnClickListener { tune(k, n) }
            }
            col.addView(btn, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(8) })
        }
        val restart = Button(this).apply {
            text = "Restart episode"
            setOnClickListener { ctl?.seekTo(0) }
        }
        sleepBtn = Button(this).apply {
            text = "Sleep timer: off"
            setOnClickListener { cycleSleep() }
        }
        col.addView(restart, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) })
        col.addView(sleepBtn, LinearLayout.LayoutParams(-1, -2))
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(col)
        })
    }
}
