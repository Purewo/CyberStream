package com.purewo.cyberstream.player

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import com.purewo.cyberstream.R
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

/** 防误触锁定：锁定后只剩画面，触摸、返回和旋转都不生效，异常状态下自动解锁。 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w640dp-h360dp-land-xhdpi")
class PlayerScreenLockTest {
    @get:Rule val folder = TemporaryFolder()
    private var controller: ActivityController<PlayerActivity>? = null
    private lateinit var activity: PlayerActivity

    @After
    fun close() {
        controller?.pause()?.stop()?.destroy()
    }

    private fun resource(id: String, local: File?) = JSONObject()
        .put("id", id).put("title", id)
        .put("direct", JSONObject().put("url", "http://127.0.0.1:1/$id"))
        .put("technical", JSONObject().put("filename", "$id.mkv").put("storageSource", "存储-$id").put("sizeBytes", 5_000_000_000))
        .apply {
            local?.let {
                val path = it.path.replace('\\', '/').let { p -> if (p.startsWith("/")) p else "/$p" }
                put("local", JSONObject().put("url", "file://$path").put("sizeBytes", 4_000_000_000))
            }
        }

    /** 2 分钟静音 WAV，能正常播放，不会出现错误遮罩。 */
    private fun wav(): ByteArray {
        val size = 8000 * 120
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt(36 + size)
            .put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(8000).putInt(8000).putShort(1).putShort(8)
            .put("data".toByteArray()).putInt(size).array()
    }

    /** 默认播放已下载的文件，不会出现流量提示。 */
    private fun launch(): PlayerActivity {
        val file = folder.newFile("video.wav").apply { writeBytes(wav()) }
        val id = "session-${System.nanoTime()}"
        val json = JSONObject().put("version", 2).put("sessionId", id).put("initialResourceId", "b").put("startTimeMs", 42_000)
            .put("contentKind", "movie").put("movie", JSONObject().put("title", "夜航星"))
            .put("resources", JSONArray(listOf(resource("a", null), resource("b", file))))
        PlayerActivity.storeSession(id, json.toString())
        val intent = Intent(ApplicationProvider.getApplicationContext(), PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_SESSION_ID, id).putExtra(PlayerActivity.EXTRA_CELLULAR_NETWORK_FOR_TESTING, true)
        controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        idle()
        activity = controller!!.get()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.player_error_overlay).visibility)
        return activity
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private val playerView get() = activity.findViewById<PlayerView>(R.id.media_player_view)
    private val lockButton get() = activity.findViewById<View>(R.id.player_lock_button)
    private val shield get() = activity.findViewById<View>(R.id.player_lock_shield)
    private val gestureSurface get() = activity.findViewById<View>(R.id.player_gesture_surface)
    private val controlsShown get() = playerView.isControllerFullyVisible
    private val lockShown get() = lockButton.visibility == View.VISIBLE

    private fun showControls() {
        playerView.showController()
        idle()
    }

    private fun lock() {
        showControls()
        assertTrue("锁定按钮随控制栏出现", lockShown)
        lockButton.performClick()
        idle()
        assertTrue(activity.screenLockedForTesting())
    }

    /** 从按下到抬起的完整触摸，[dx] 不为 0 时是横向滑动。 */
    private fun touch(view: View, x: Float, y: Float, dx: Float = 0f) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, at: Float, time: Long) {
            val event = MotionEvent.obtain(down, time, action, at, y, 0)
            view.dispatchTouchEvent(event)
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN, x, down)
        if (dx != 0f) (1..10).forEach { send(MotionEvent.ACTION_MOVE, x + dx * it / 10, down + it * 16L) }
        send(MotionEvent.ACTION_UP, x + dx, down + 200)
        idle()
    }

    private fun screenshot(name: String) {
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/reports/ui/$name.png").apply { parentFile?.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun lockButtonSitsAtTheRightCenterAndFollowsTheControls() {
        launch()
        showControls()
        assertTrue(lockShown)
        screenshot("20-player-lock-button")
        val location = IntArray(2).also(lockButton::getLocationInWindow)
        val root = activity.window.decorView
        val density = activity.resources.displayMetrics.density
        assertEquals(48 * density, lockButton.width.toFloat(), 1f)
        // 垂直居中，在顶部栏和底部控制栏之间；右侧留出边距。
        assertEquals(root.height / 2f, location[1] + lockButton.height / 2f, 2f)
        val end = root.width - location[0] - lockButton.width
        assertTrue("右边距 $end", end >= 20 * density - 1)
        assertEquals("锁定屏幕", lockButton.contentDescription)

        playerView.hideController()
        idle()
        pass(400)
        assertFalse("控制栏隐藏时一起隐藏", lockShown)
        showControls()
        activity.findViewById<View>(R.id.settings_button).performClick()
        idle()
        pass(400)
        assertFalse("打开右侧面板时隐藏", lockShown)
    }

    @Test
    fun lockedScreenIgnoresTapsGesturesAndBackUntilUnlocked() {
        launch()
        val orientation = activity.requestedOrientation
        lock()
        assertFalse("锁定后隐藏全部控制栏", controlsShown)
        // 暂停时 Media3 默认会弹出控制栏，锁定时不应出现。
        activity.playerForTesting().pause()
        idle()
        val position = activity.playerForTesting().currentPosition
        assertFalse(controlsShown)
        assertFalse(playerView.useController)
        assertEquals(View.VISIBLE, shield.visibility)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, activity.requestedOrientation)
        assertTrue("锁定后短暂显示已锁定按钮", lockShown)
        assertEquals("屏幕已锁定，点按解锁", lockButton.contentDescription)
        screenshot("21-player-locked")
        pass(PlayerActivity.LOCK_HINT_MS + 500)
        assertFalse("约 3 秒后自动隐藏", lockShown)

        // 单击只唤出锁定按钮。
        touch(shield, 200f, 300f)
        pass(500)
        assertTrue(lockShown)
        assertFalse(controlsShown)
        pass(PlayerActivity.LOCK_HINT_MS)
        assertFalse(lockShown)

        // 双击不切换画面比例，左右滑动不调整进度。
        touch(shield, 300f, 300f)
        touch(shield, 302f, 301f)
        pass(500)
        assertEquals(AspectRatioFrameLayout.RESIZE_MODE_FIT, playerView.resizeMode)
        touch(shield, 200f, 300f, dx = 600f)
        pass(1_000)
        assertEquals(position, activity.playerForTesting().currentPosition)
        assertFalse(controlsShown)
        // 顶部和底部原本由控制栏响应的区域同样被拦截。
        touch(shield, 600f, 20f)
        touch(shield, 600f, 700f)
        pass(500)
        assertFalse(controlsShown)

        pass(PlayerActivity.LOCK_HINT_MS)
        activity.onBackPressedDispatcher.onBackPressed()
        idle()
        assertFalse("返回键不退出", activity.isFinishing)
        assertTrue("返回键提示先解锁", lockShown)

        lockButton.performClick()
        idle()
        assertFalse(activity.screenLockedForTesting())
        assertTrue("解锁后展示控制栏", controlsShown)
        assertTrue(playerView.useController)
        assertEquals(View.GONE, shield.visibility)
        assertEquals(orientation, activity.requestedOrientation)
        assertEquals("锁定屏幕", lockButton.contentDescription)

        // 手势恢复：双击切换画面比例。
        touch(gestureSurface, 300f, 200f)
        touch(gestureSurface, 302f, 201f)
        pass(500)
        assertEquals(AspectRatioFrameLayout.RESIZE_MODE_ZOOM, playerView.resizeMode)
        activity.onBackPressedDispatcher.onBackPressed()
        idle()
        assertTrue("解锁后返回键恢复退出", activity.isFinishing)
    }

    @Test
    fun playbackErrorUnlocksSoTheOverlayCanBeUsed() {
        launch()
        lock()
        activity.showPlayerErrorForTesting(PlaybackException("x", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        idle()
        assertFalse(activity.screenLockedForTesting())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.player_error_overlay).visibility)
        assertEquals(View.GONE, shield.visibility)
        // 遮罩显示期间不能再锁定。
        showControls()
        pass(400)
        assertFalse(lockShown)
        lockButton.performClick()
        idle()
        assertFalse(activity.screenLockedForTesting())
        activity.findViewById<View>(R.id.player_error_exit).performClick()
        idle()
        assertTrue(activity.isFinishing)
    }

    @Test
    fun cellularWarningUnlocksSoItCanBeAnswered() {
        launch()
        lock()
        // 从本地切到在线会再次询问流量。
        activity.switchResourceForTesting("a", true)
        idle()
        assertTrue(activity.cellularWarningVisibleForTesting())
        assertFalse(activity.screenLockedForTesting())
        activity.findViewById<View>(R.id.cellular_warning_allow_once).performClick()
        idle()
        assertFalse(activity.cellularWarningVisibleForTesting())
    }

    @Test
    fun pictureInPictureUnlocksAndBackgroundClearsTheHint() {
        launch()
        lock()
        activity.enterPictureInPictureForTesting()
        idle()
        assertFalse(activity.screenLockedForTesting())
        assertFalse(lockShown)
        assertEquals(View.GONE, shield.visibility)

        // 切到后台时隐藏提示，回来后锁定仍有效。
        activity.onPictureInPictureModeChanged(false)
        idle()
        lock()
        controller!!.pause().stop()
        idle()
        pass(400)
        assertFalse(lockShown)
        assertTrue(activity.screenLockedForTesting())
        controller!!.start().resume()
        idle()
        touch(shield, 200f, 300f)
        pass(400)
        assertTrue(lockShown)
    }

    /** 竖屏时放在视频区域右侧的垂直中间，锁定后整屏都不响应。 */
    @Test
    @Config(qualifiers = "w360dp-h640dp-port-xhdpi")
    fun portraitButtonSitsBesideTheVideo() {
        launch()
        showControls()
        assertTrue(lockShown)
        val video = activity.findViewById<View>(R.id.portrait_video_container)
        val button = IntArray(2).also(lockButton::getLocationInWindow)
        val area = IntArray(2).also(video::getLocationInWindow)
        assertEquals(area[1] + video.height / 2f, button[1] + lockButton.height / 2f, 2f)
        screenshot("22-player-lock-portrait")
        lockButton.performClick()
        idle()
        assertEquals(activity.window.decorView.height, shield.height)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, activity.requestedOrientation)
        lockButton.performClick()
        idle()
        assertFalse(activity.screenLockedForTesting())
    }
}
