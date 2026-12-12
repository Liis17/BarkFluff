package com.barkfluff.client.security

import android.app.Activity
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.barkfluff.client.R
import java.util.IdentityHashMap

internal class AppLockWindowCover(private val activity: Activity) {
    private val decor = activity.window.decorView as? ViewGroup
    private val content = activity.findViewById<View>(android.R.id.content)
    private var previousAccessibilityImportance: Int? = null
    private val dialogCovers = IdentityHashMap<ViewGroup, DialogCoverState>()
    private val fragmentManager = (activity as? FragmentActivity)?.supportFragmentManager
    private var fragmentLifecycleCallbacks: FragmentManager.FragmentLifecycleCallbacks? = null
    private var cover: View? = null
    private var dialogCover: View? = null
    private var addedNotTouchableFlag = false
    private var hiddenContentVisibility: Int? = null

    private data class DialogCoverState(
        val previousRootImportance: Int,
        val previousChildrenImportance: List<Pair<View, Int>>,
        val cover: View,
    )

    fun show() {
        if (cover?.parent != null) {
            cover?.bringToFront()
            installDialogCover()
            installDialogFragmentCovers()
            return
        }
        previousAccessibilityImportance = content?.importantForAccessibility
        content?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val windowCover = FrameLayout(activity).apply {
            setBackgroundResource(R.color.profile_settings_background)
            contentDescription = activity.getString(R.string.app_lock_screen_title)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            isSaveEnabled = false
            filterTouchesWhenObscured = true
            setOnTouchListener { _, _ -> true }
            setOnKeyListener { _, _, _ -> true }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.isScreenReaderFocusable = true
                }
            }
        }
        cover = windowCover
        try {
            decor?.addView(windowCover, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            windowCover.bringToFront()
            windowCover.requestFocus()
            decor?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = installDialogCover()
                override fun onViewDetachedFromWindow(view: View) = Unit
            })
            installDialogCover()
            installDialogFragmentCovers()
        } catch (_: RuntimeException) {
            content?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (content?.visibility == View.VISIBLE) {
                hiddenContentVisibility = content.visibility
                content.visibility = View.INVISIBLE
            }
            installDialogCover()
            installDialogFragmentCovers()
            if (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                addedNotTouchableFlag = true
            }
        }
    }

    fun hide() {
        removeDialogCover()
        dialogCovers.forEach { (dialogDecor, state) ->
            (state.cover.parent as? ViewGroup)?.removeView(state.cover)
            state.previousChildrenImportance.forEach { (child, importance) ->
                child.importantForAccessibility = importance
            }
            dialogDecor.importantForAccessibility = state.previousRootImportance
        }
        dialogCovers.clear()
        fragmentLifecycleCallbacks?.let { callback ->
            fragmentManager?.unregisterFragmentLifecycleCallbacks(callback)
        }
        fragmentLifecycleCallbacks = null
        cover?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
        }
        cover = null
        previousAccessibilityImportance?.let { content?.importantForAccessibility = it }
        previousAccessibilityImportance = null
        hiddenContentVisibility?.let { content?.visibility = it }
        hiddenContentVisibility = null
        if (addedNotTouchableFlag) {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            addedNotTouchableFlag = false
        }
    }

    private fun installDialogCover() {
        if (dialogCover?.parent != null) return
        val windowManager = activity.getSystemService(WindowManager::class.java) ?: return
        val token = decor?.windowToken ?: return
        val panel = FrameLayout(activity).apply {
            setBackgroundResource(R.color.profile_settings_background)
            contentDescription = activity.getString(R.string.app_lock_screen_title)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            isSaveEnabled = false
            setOnTouchListener { _, _ -> true }
            setOnKeyListener { _, _, _ -> true }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG,
            0,
            PixelFormat.OPAQUE,
        ).apply {
            this.token = token
            gravity = Gravity.TOP or Gravity.START
            title = "BarkFluff app lock cover"
        }
        try {
            windowManager.addView(panel, params)
            dialogCover = panel
            panel.requestFocus()
        } catch (_: RuntimeException) {
            // The in-window cover still blocks content if the attached layer is unavailable.
        }
    }

    private fun installDialogFragmentCovers() {
        val manager = fragmentManager ?: return
        fun coverFragments(fragmentManager: FragmentManager) {
            fragmentManager.fragments.toList().forEach { fragment ->
                if (fragment is DialogFragment) coverDialogFragment(fragment)
                if (fragment.isAdded) coverFragments(fragment.childFragmentManager)
            }
        }
        coverFragments(manager)
        if (fragmentLifecycleCallbacks == null) {
            fragmentLifecycleCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentStarted(fm: FragmentManager, fragment: Fragment) {
                    if (fragment is DialogFragment) coverDialogFragment(fragment)
                }
            }.also { manager.registerFragmentLifecycleCallbacks(it, true) }
        }
    }

    private fun coverDialogFragment(fragment: DialogFragment) {
        val dialogDecor = fragment.dialog?.window?.decorView as? ViewGroup ?: return
        if (dialogDecor in dialogCovers) return
        val previousChildrenImportance = (0 until dialogDecor.childCount).map { index ->
            dialogDecor.getChildAt(index).let { child ->
                child to child.importantForAccessibility
            }
        }
        val previousRootImportance = dialogDecor.importantForAccessibility
        previousChildrenImportance.forEach { (child, _) ->
            child.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        dialogDecor.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        val dialogCover = newCoverView().apply {
            contentDescription = activity.getString(R.string.app_lock_screen_title)
        }
        try {
            dialogDecor.addView(dialogCover, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            dialogCover.bringToFront()
            dialogCover.requestFocus()
            dialogCovers[dialogDecor] = DialogCoverState(
                previousRootImportance,
                previousChildrenImportance,
                dialogCover,
            )
        } catch (_: RuntimeException) {
            previousChildrenImportance.forEach { (child, importance) ->
                child.importantForAccessibility = importance
            }
            dialogDecor.importantForAccessibility = previousRootImportance
        }
    }

    private fun newCoverView() = FrameLayout(activity).apply {
        setBackgroundResource(R.color.profile_settings_background)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isSaveEnabled = false
        filterTouchesWhenObscured = true
        setOnTouchListener { _, _ -> true }
        setOnKeyListener { _, _, _ -> true }
    }

    private fun removeDialogCover() {
        val panel = dialogCover ?: return
        runCatching { activity.getSystemService(WindowManager::class.java)?.removeViewImmediate(panel) }
        dialogCover = null
    }
}
