package com.barkfluff.client.security

import android.os.Bundle
import android.widget.Button
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.R
import com.barkfluff.client.security.AppLockGate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class AppLockProbeActivity : AppCompatActivity() {
    companion object {
        @Volatile var buttonId: Int = 0
        val clickCount = AtomicInteger()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_BarkfluffClientAndroid)
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        val button = Button(this).apply {
            id = ViewId.next()
            text = "Protected content"
            setOnClickListener { clickCount.incrementAndGet() }
        }
        buttonId = button.id
        setContentView(FrameLayout(this).apply { addView(button) })
    }
}

class AppLockProbeDialogFragment : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?) = AlertDialog.Builder(requireContext())
        .setTitle("Protected dialog")
        .setPositiveButton("Continue") { _, _ -> clickCount.incrementAndGet() }
        .create()

    companion object {
        const val TAG = "app-lock-probe-dialog"
        val clickCount = AtomicInteger()
    }
}

class AppLockResultCallerActivity : AppCompatActivity() {
    var resultCount = 0
    var receivedResult: String? = null
    private val editorLauncher = AppLockGate.registerActivityResult(
        this,
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            resultCount++
            receivedResult = result.data?.getStringExtra(AppLockResultChildActivity.EXTRA_RESULT)
            AppLockResultProbe.resultDelivered.countDown()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_BarkfluffClientAndroid)
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        setContentView(FrameLayout(this))
    }

    fun launchEditor() {
        editorLauncher.launch(AppLockResultChildActivity.createIntent(this))
    }
}

class AppLockResultChildActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_BarkfluffClientAndroid)
        AppLockResultProbe.latest = this
        if (AppLockResultProbe.deferCreate) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            (application as BarkFluffApplication).appLockController.retainDeferredCreateActivity(this)
            AppLockResultProbe.deferredCreateCount.incrementAndGet()
            AppLockResultProbe.deferredCreated.countDown()
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        AppLockResultProbe.creationCount.incrementAndGet()
        AppLockResultProbe.nextCreated.countDown()
        editorContent = FrameLayout(this)
        setContentView(editorContent)
    }

    private lateinit var editorContent: FrameLayout

    override fun onStart() {
        super.onStart()
        if (AppLockGate.isDeferredCreate(this)) return
        editorContent.tag = "started"
    }

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        editorContent.tag = "resumed"
    }

    override fun onPause() {
        super.onPause()
        if (AppLockGate.isDeferredCreate(this)) return
        editorContent.tag = "paused"
    }

    override fun onStop() {
        super.onStop()
        if (AppLockGate.isDeferredCreate(this)) return
        editorContent.tag = "stopped"
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onSaveInstanceState(Bundle())
            return
        }
        outState.putString("editor-state", "initialized")
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        editorContent.tag = "destroyed"
        super.onDestroy()
    }

    fun finishWithResult() {
        setResult(RESULT_OK, android.content.Intent()
            .setData(android.net.Uri.parse("content://example.test/editor-returned"))
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(EXTRA_RESULT, "editor-returned")
            .putExtra("caption", "caption survives restore"))
        finish()
    }

    companion object {
        const val EXTRA_RESULT = "app_lock_result_probe"
        fun createIntent(context: android.content.Context) = android.content.Intent(context, AppLockResultChildActivity::class.java)
            .setData(android.net.Uri.parse("content://example.test/picked-video"))
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra("caption", "keep this editor caption")
    }
}

object AppLockResultProbe {
    @Volatile var latest: AppLockResultChildActivity? = null
    @Volatile var deferCreate = false
    val creationCount = AtomicInteger()
    val deferredCreateCount = AtomicInteger()
    @Volatile var nextCreated = CountDownLatch(1)
    @Volatile var deferredCreated = CountDownLatch(1)
    @Volatile var resultDelivered = CountDownLatch(1)
}

class AppLockFragmentResultProbeActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_BarkfluffClientAndroid)
        if (deferNextCreate) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            (application as BarkFluffApplication).appLockController.retainDeferredCreateActivity(this)
            deferredCreateCount.incrementAndGet()
            deferredCreated.countDown()
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        setContentView(FrameLayout(this))
        fullCreateCount.incrementAndGet()
        fullCreated.countDown()
    }

    fun openPickerResultTarget() {
        if (supportFragmentManager.findFragmentByTag(AppLockFragmentResultProbe.TAG) == null) {
            supportFragmentManager.beginTransaction()
                .add(AppLockFragmentResultProbe(), AppLockFragmentResultProbe.TAG)
                .commitNow()
        }
    }

    fun launchEditor() {
        (supportFragmentManager.findFragmentByTag(AppLockFragmentResultProbe.TAG) as AppLockFragmentResultProbe)
            .launchEditor()
    }

    companion object {
        @Volatile var deferNextCreate = false
        val deferredCreateCount = AtomicInteger()
        val fullCreateCount = AtomicInteger()
        @Volatile var deferredCreated = CountDownLatch(1)
        @Volatile var fullCreated = CountDownLatch(1)
    }
}

class AppLockFragmentResultProbe : Fragment() {
    private lateinit var editorLauncher: androidx.activity.result.ActivityResultLauncher<android.content.Intent>

    override fun onAttach(context: android.content.Context) {
        super.onAttach(context)
        editorLauncher = AppLockGate.registerActivityResult(
            requireActivity() as ComponentActivity,
            this,
            RESULT_KEY,
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            if (result.resultCode == android.app.Activity.RESULT_OK) {
                receivedUri = result.data?.data?.toString()
                receivedCaption = result.data?.getStringExtra("caption")
                receivedFlags = result.data?.flags ?: 0
                resultDelivered.countDown()
            }
        }
    }

    fun launchEditor() {
        editorLauncher.launch(AppLockResultChildActivity.createIntent(requireContext()))
    }

    companion object {
        const val TAG = "app-lock-fragment-result-probe"
        private const val RESULT_KEY = "barkfluff:instrumented:fragment-editor"
        @Volatile var receivedUri: String? = null
        @Volatile var receivedCaption: String? = null
        @Volatile var receivedFlags: Int = 0
        @Volatile var resultDelivered = CountDownLatch(1)
    }
}

private object ViewId {
    private val next = AtomicInteger(0x00BF0000)
    fun next(): Int = next.incrementAndGet()
}

class AppLockDeferredProbeActivity : AppCompatActivity() {
    private lateinit var protectedContent: FrameLayout

    fun hasInitializedContent(): Boolean = ::protectedContent.isInitialized

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_BarkfluffClientAndroid)
        super.onCreate(savedInstanceState)
        if (deferCreate) {
            (application as BarkFluffApplication).appLockController.retainDeferredCreateActivity(this)
            deferredCreateCount.incrementAndGet()
            deferredCreated.countDown()
            return
        }
        protectedContent = FrameLayout(this)
        setContentView(protectedContent)
        fullCreateCount.incrementAndGet()
        fullCreated.countDown()
    }

    override fun onStop() {
        super.onStop()
        if (AppLockGate.isDeferredCreate(this)) return
        protectedContent.tag = "stopped"
    }

    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        protectedContent.tag = "destroyed"
        super.onDestroy()
    }

    companion object {
        @Volatile var deferCreate = true
        val deferredCreateCount = AtomicInteger()
        val fullCreateCount = AtomicInteger()
        @Volatile var deferredCreated = CountDownLatch(1)
        @Volatile var fullCreated = CountDownLatch(1)
    }
}
