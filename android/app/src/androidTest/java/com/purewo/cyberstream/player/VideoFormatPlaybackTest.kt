package com.purewo.cyberstream.player

import android.content.Intent
import android.util.Log
import android.view.View
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.purewo.cyberstream.R
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 播放本地样片。每一种规格要么显示画面，要么明确提示，不能只有声音。 */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class VideoFormatPlaybackTest {
    @Test
    fun everyFormatShowsAPictureOrExplainsWhyNot() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val baseUrl = arguments.getString("fixtureBaseUrl")?.trimEnd('/')
        val files = arguments.getString("videoFixtures")?.split(',')
        assumeTrue("Pass -e fixtureBaseUrl and -e videoFixtures", !baseUrl.isNullOrBlank() && !files.isNullOrEmpty())
        val silent = mutableListOf<String>()
        files!!.forEach { file ->
            val resource = JSONObject().put("id", file).put("title", file).put("subtitles", JSONArray())
                .put("direct", JSONObject().put("id", "direct").put("label", "Original").put("url", "$baseUrl/$file"))
            val session = JSONObject().put("sessionId", "video-${System.nanoTime()}").put("initialResourceId", file)
                .put("startTimeMs", 0L).put("movie", JSONObject().put("id", "video-test").put("title", file))
                .put("resources", JSONArray().put(resource))
            val activity = instrumentation.startActivitySync(
                Intent(instrumentation.targetContext, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_SESSION_JSON, session.toString())
                    .putExtra(PlayerActivity.EXTRA_CELLULAR_NETWORK_FOR_TESTING, false)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as PlayerActivity
            var picture = ""
            fun settle() {
                for (attempt in 0 until 60) {
                    Thread.sleep(250L)
                    instrumentation.runOnMainSync {
                        picture = activity.pictureForTesting() + " error=" + activity.lastPlaybackErrorForTesting()
                    }
                    if ("shown=true" in picture || "overlay=true" in picture) break
                }
                Log.i("VideoFormat", "$file $picture")
            }
            settle()
            if ("software=true" in picture) {
                instrumentation.runOnMainSync { activity.findViewById<View>(R.id.player_error_software).performClick() }
                settle()
                assertTrue("软件解码后仍没有画面：$file $picture", "shown=true" in picture)
            }
            if ("shown=true" !in picture && "overlay=true" !in picture) silent += "$file $picture"
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
        assertTrue("没有画面也没有提示：$silent", silent.isEmpty())
    }

    /** VC-1 能连续播放和跳转，并且与系统解码的视频来回切换后都有画面。 */
    @Test
    fun vc1PlaysSmoothlyAndHandsTheSurfaceOver() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val baseUrl = arguments.getString("fixtureBaseUrl")?.trimEnd('/')
        val vc1 = arguments.getString("vc1Fixture")
        val other = arguments.getString("otherFixture")
        assumeTrue("Pass -e fixtureBaseUrl, -e vc1Fixture and -e otherFixture", baseUrl != null && vc1 != null && other != null)
        val resources = JSONArray()
        listOf(vc1!!, other!!, vc1).forEachIndexed { index, file ->
            resources.put(
                JSONObject().put("id", "e$index").put("title", file).put("season", 1).put("episode", index + 1).put("subtitles", JSONArray())
                    .put("direct", JSONObject().put("id", "direct").put("label", "Original").put("url", "$baseUrl/$file")),
            )
        }
        val session = JSONObject().put("sessionId", "vc1-${System.nanoTime()}").put("initialResourceId", "e0").put("contentKind", "series")
            .put("startTimeMs", 0L).put("movie", JSONObject().put("id", "video-test").put("title", "VC-1")).put("resources", resources)
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_SESSION_JSON, session.toString())
                .putExtra(PlayerActivity.EXTRA_CELLULAR_NETWORK_FOR_TESTING, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PlayerActivity
        fun <T> onMain(block: () -> T): T {
            var value: T? = null
            instrumentation.runOnMainSync { value = block() }
            @Suppress("UNCHECKED_CAST")
            return value as T
        }
        fun waitForPicture(step: String) {
            val shown = (0 until 80).any {
                Thread.sleep(250L)
                onMain { "shown=true" in activity.pictureForTesting() }
            }
            Log.i("VideoFormat", "$step ${onMain { activity.pictureForTesting() + " error=" + activity.lastPlaybackErrorForTesting() }}")
            assertTrue("$step 没有画面", shown)
        }
        fun play(step: String, seconds: Int): Int {
            fun sample() = onMain {
                val player = activity.playerForTesting()
                player.videoDecoderCounters!!.apply { ensureUpdated() }.let { listOf(it.renderedOutputBufferCount, it.droppedBufferCount, player.currentPosition.toInt()) }
            }
            val before = sample()
            Thread.sleep(seconds * 1000L)
            val after = sample()
            val change = after.zip(before) { a, b -> a - b }
            Log.i("VideoFormat", "$step rendered=${change[0]} dropped=${change[1]} advancedMs=${change[2]} in ${seconds}s")
            return change[0]
        }
        waitForPicture("vc1")
        assertTrue(play("vc1", 8) > 100)
        onMain { activity.playerForTesting().seekTo(30_000L) }
        Thread.sleep(3_000L)
        assertTrue(play("vc1 after seek", 5) > 60)
        repeat(2) {
            onMain { activity.findViewById<View>(R.id.orientation_button).performClick() }
            Thread.sleep(3_000L)
            assertTrue(play("vc1 after turning ${it + 1}", 3) > 40)
        }
        // 留出时间从外部截图。
        Thread.sleep(arguments.getString("holdMs")?.toLong() ?: 0L)
        onMain { activity.findViewById<View>(R.id.next_episode_button).performClick() }
        waitForPicture("other")
        assertTrue(play("other", 2) > 20)
        onMain { activity.findViewById<View>(R.id.next_episode_button).performClick() }
        waitForPicture("vc1 again")
        assertTrue(play("vc1 again", 3) > 40)
        onMain { activity.finish() }
        instrumentation.waitForIdleSync()
    }
}
