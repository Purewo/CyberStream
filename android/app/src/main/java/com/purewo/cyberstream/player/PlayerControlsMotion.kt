package com.purewo.cyberstream.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import androidx.media3.ui.PlayerView
import androidx.media3.ui.R as MediaR
import com.purewo.cyberstream.R
import kotlin.math.abs

/** One progress value for both edges, the center button and the full-screen scrim. */
internal class PlayerControlsMotion(playerView: PlayerView) {
    private val controller = playerView.findViewById<View>(MediaR.id.exo_controller)
    private val top = controller.findViewById<View>(R.id.top_actions)
    private val topGradient = controller.findViewById<View>(R.id.controls_gradient_top)
    private val bottom = controller.findViewById<View>(MediaR.id.exo_bottom_bar)
    private val bottomGradient = controller.findViewById<View>(R.id.controls_gradient_bottom)
    private var animator: ValueAnimator? = null
    private var progress = 0f

    fun cancel() {
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
    }

    fun transition(show: Boolean, immediate: Boolean) {
        cancel()
        val target = if (show) 1f else 0f
        if (immediate || target == progress) {
            render(target)
            controller.visibility = if (show) View.VISIBLE else View.GONE
            return
        }

        // With animation_enabled=false Media3 sets GONE before notifying us.
        // Keep drawing only for the exit, leaving its timer and logical state intact.
        render(progress)
        controller.visibility = View.VISIBLE
        val motion = ValueAnimator.ofFloat(progress, target)
        animator = motion
        motion.duration = (220 * abs(target - progress)).toLong()
        motion.addUpdateListener { render(it.animatedValue as Float) }
        motion.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                animator = null
                if (!show) controller.visibility = View.GONE
            }
        })
        motion.start()
    }

    private fun render(value: Float) {
        progress = value
        controller.alpha = value
        val hidden = 1f - value
        top.translationY = -maxOf(top.height, topGradient.height) * hidden
        topGradient.translationY = top.translationY
        // Move the whole parent. Never animate the time bar independently.
        bottom.translationY = maxOf(bottom.height, bottomGradient.height) * hidden
        bottomGradient.translationY = bottom.translationY
    }
}
