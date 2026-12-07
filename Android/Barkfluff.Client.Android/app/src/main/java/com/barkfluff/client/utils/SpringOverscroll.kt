package com.barkfluff.client.utils

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.view.View
import android.widget.EdgeEffect
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.RecyclerView

/** Ограниченное оттягивание списка у края с пружинным возвратом после отпускания. */
internal fun RecyclerView.applySpringOverscroll() {
    overScrollMode = View.OVER_SCROLL_ALWAYS
    val limit = 64f * resources.displayMetrics.density
    val settle = SpringAnimation(this, SpringAnimation.TRANSLATION_Y, 0f).apply {
        spring.stiffness = SpringForce.STIFFNESS_LOW
        spring.dampingRatio = 0.85f
        setMinValue(-limit)
        setMaxValue(limit)
    }
    edgeEffectFactory = object : RecyclerView.EdgeEffectFactory() {
        override fun createEdgeEffect(view: RecyclerView, direction: Int): EdgeEffect {
            val sign = if (direction == DIRECTION_TOP) 1f else -1f
            return object : EdgeEffect(view.context) {
                override fun onPull(deltaDistance: Float) = onPull(deltaDistance, 0.5f)

                override fun onPull(deltaDistance: Float, displacement: Float) {
                    settle.cancel()
                    if (!ValueAnimator.areAnimatorsEnabled()) {
                        view.translationY = 0f
                        return
                    }
                    view.translationY = (view.translationY + sign * deltaDistance * view.height * 0.3f)
                        .coerceIn(-limit, limit)
                }

                override fun onPullDistance(deltaDistance: Float, displacement: Float): Float {
                    onPull(deltaDistance, displacement)
                    return deltaDistance
                }

                override fun onRelease() {
                    if (ValueAnimator.areAnimatorsEnabled()) settle.animateToFinalPosition(0f)
                    else finish()
                }

                override fun onAbsorb(velocity: Int) {
                    if (!ValueAnimator.areAnimatorsEnabled()) return
                    settle.cancel()
                    val maxVelocity = 600f * view.resources.displayMetrics.density
                    settle.setStartVelocity(sign * (velocity * 0.15f).coerceAtMost(maxVelocity))
                    settle.animateToFinalPosition(0f)
                }

                override fun isFinished(): Boolean = view.translationY == 0f && !settle.isRunning
                override fun getDistance(): Float = 0f
                override fun draw(canvas: Canvas): Boolean = false
                override fun finish() {
                    settle.cancel()
                    view.translationY = 0f
                }
            }
        }
    }
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            settle.cancel()
            view.translationY = 0f
        }
    })
}
