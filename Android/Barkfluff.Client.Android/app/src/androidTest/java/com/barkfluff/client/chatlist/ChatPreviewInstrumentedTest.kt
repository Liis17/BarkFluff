package com.barkfluff.client.chatlist

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.shared.Shared
import com.barkfluff.client.ArchiveActivity
import com.barkfluff.client.R
import com.barkfluff.client.adapter.ChatAdapter
import com.barkfluff.client.adapter.SecretChatListRow
import com.barkfluff.client.adapter.SecretChatRowKind
import com.barkfluff.client.chat.MessageScrollHostActivity
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.model.ChatSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatPreviewInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val events = mutableListOf<String>()

    @Test
    fun holdingAvatarOpensPreviewAndDoesNotStartSwipe() = withRows(chat("a")) { list ->
        val swipes = mutableListOf<ChatSwipeAction>()
        onMain {
            ChatRowGestures(list, { chat("a") }, { true }, { _, action -> swipes += action })
        }
        val (x, y) = avatarCenter(list)
        val downAt = press(list, x, y)
        awaitEvent()
        assertEquals(listOf("preview a"), events)
        onMain {
            for (step in 1..10) send(list, MotionEvent.ACTION_MOVE, x + list.width * step / 12f, y, downAt)
            assertEquals(0f, list.getChildAt(0).translationX, 0f)
            send(list, MotionEvent.ACTION_UP, x + list.width * 10 / 12f, y, downAt)
        }
        instrumentation.waitForIdleSync()
        assertEquals(emptyList<ChatSwipeAction>(), swipes)
        assertEquals(listOf("preview a"), events)
    }

    @Test
    fun holdingRestOfRowOpensMenuAndTappingAvatarOpensChat() = withRows(chat("a")) { list ->
        val (x, y) = avatarCenter(list)
        val held = press(list, list.width / 2f, y)
        awaitEvent()
        onMain { send(list, MotionEvent.ACTION_UP, list.width / 2f, y, held) }
        assertEquals(listOf("menu a"), events)
        events.clear()

        val tapped = press(list, x, y)
        onMain { send(list, MotionEvent.ACTION_UP, x, y, tapped) }
        awaitEvent()
        assertEquals(listOf("click a"), events)
    }

    @Test
    fun rowReusedForPrivateOrSecretChatLosesPreview() = withRows(chat("a")) { list ->
        val adapter = list.adapter as ChatAdapter
        onMain {
            val holder = adapter.createViewHolder(list, 0) as ChatAdapter.ChatViewHolder
            val row = holder.itemView
            val preview = row.context.getString(R.string.chat_preview_action)
            fun hasPreview() = AccessibilityNodeInfoCompat.wrap(row.createAccessibilityNodeInfo())
                .actionList.any { it.label == preview }

            holder.bind(item(chat("a")))
            assertTrue(hasPreview())
            holder.bind(item(chat("p", Shared.ChatType.CHAT_TYPE_PRIVATE)))
            assertFalse(hasPreview())
            holder.bind(item(chat("a")))
            assertTrue(hasPreview())
            holder.bind(item(chat("s", Shared.ChatType.CHAT_TYPE_SECRET)).copy(
                secret = SecretChatListRow("s", 2, SecretChatRowKind.ACCEPTED, "", ""),
            ))
            assertFalse(hasPreview())
        }
    }

    @Test
    fun previewListScrollsButDoesNotGiveTouchesOrActionsToRows() {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
            lateinit var list: ChatPreviewRecyclerView
            var taps = 0
            scenario.onActivity { activity ->
                list = ChatPreviewRecyclerView(activity).apply {
                    layoutManager = LinearLayoutManager(activity)
                    adapter = ButtonRows { events += "row" }
                    onTap = { taps++ }
                    rowDescription = { "строка $it" }
                }
                activity.hostContent.addView(list, ViewGroup.LayoutParams(600, 800))
            }
            instrumentation.waitForIdleSync()

            val tapped = press(list, 300f, 100f)
            onMain { send(list, MotionEvent.ACTION_UP, 300f, 100f, tapped) }
            instrumentation.waitForIdleSync()
            assertEquals(1, taps)

            val dragged = press(list, 300f, 700f)
            onMain {
                for (step in 1..10) send(list, MotionEvent.ACTION_MOVE, 300f, 700f - step * 50, dragged)
                assertTrue(list.computeVerticalScrollOffset() > 0)
                send(list, MotionEvent.ACTION_CANCEL, 300f, 200f, dragged)
                list.stopScroll()

                val row = list.getChildAt(0) as ViewGroup
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, row.getChildAt(0).importantForAccessibility)
                val position = list.getChildAdapterPosition(row)
                assertEquals("строка $position", row.createAccessibilityNodeInfo().contentDescription.toString())
                assertTrue(row.performAccessibilityAction(AccessibilityNodeInfoCompat.ACTION_CLICK, null))
            }
            assertEquals(2, taps)
            assertEquals(emptyList<String>(), events)
        }
    }

    @Test
    fun previewIsClosedWhenItsScreenStops() {
        val global = GlobalParam(instrumentation.targetContext)
        val beacon = global.socketBeacon
        val userId = global.userId
        global.socketBeacon = "chat-preview-test.invalid:1"
        global.userId = Long.MAX_VALUE - 21
        try {
            ActivityScenario.launch(ArchiveActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    ChatPreviewDialogFragment.newInstance("a", SingleChatTarget(chat("a")))
                        .showNow(activity.supportFragmentManager, ChatPreviewDialogFragment.TAG)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { assertNotNull(preview(it)) }
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                scenario.onActivity { assertNull(preview(it)) }
            }
        } finally {
            global.socketBeacon = beacon
            global.userId = userId
        }
    }

    private fun preview(activity: ArchiveActivity) =
        activity.supportFragmentManager.findFragmentByTag(ChatPreviewDialogFragment.TAG)

    private fun withRows(vararg chats: ChatSummary, block: (RecyclerView) -> Unit) {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
            lateinit var list: RecyclerView
            scenario.onActivity { activity ->
                val adapter = ChatAdapter(
                    onChatClick = { events += "click ${it.id}" },
                    getFileUrl = { null },
                    onChatLongClick = { events += "menu ${it.id}" },
                    onChatPreview = { events += "preview ${it.id}" },
                )
                list = RecyclerView(activity).apply {
                    layoutManager = LinearLayoutManager(activity)
                    this.adapter = adapter
                }
                activity.hostContent.addView(list)
                adapter.submitList(chats.map(::item))
            }
            instrumentation.waitForIdleSync()
            block(list)
        }
    }

    private fun avatarCenter(list: RecyclerView): Pair<Float, Float> {
        var center = 0f to 0f
        onMain {
            val avatar = list.getChildAt(0).findViewById<View>(R.id.avatarContainer)
            val bounds = android.graphics.Rect(0, 0, avatar.width, avatar.height)
            list.offsetDescendantRectToMyCoords(avatar, bounds)
            center = bounds.exactCenterX() to bounds.exactCenterY()
        }
        return center
    }

    private fun press(list: View, x: Float, y: Float): Long {
        val downAt = SystemClock.uptimeMillis()
        onMain { send(list, MotionEvent.ACTION_DOWN, x, y, downAt) }
        return downAt
    }

    private fun send(view: View, action: Int, x: Float, y: Float, downAt: Long) {
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, y, 0)
        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun awaitEvent() {
        val deadline = SystemClock.uptimeMillis() + ViewConfiguration.getLongPressTimeout() + 5_000
        while (events.isEmpty() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(20)
            instrumentation.waitForIdleSync()
        }
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun item(chat: ChatSummary) =
        ChatAdapter.ChatDisplayItem(chatData = chat, displayTitle = chat.title, displayAvatarFileId = null)

    private fun chat(id: String, type: Shared.ChatType = Shared.ChatType.CHAT_TYPE_REGULAR) = ChatSummary(
        id = id, title = "Чат $id", picture = "", isGroupChat = false, lastMessage = null,
        memberIds = emptyList(), countUnread = 0, firstUnreadMessageId = 0, chatType = type,
    )

    /** Высокие строки с кнопкой: так же, как строки аудио, они сами обрабатывают касания. */
    private class ButtonRows(private val onRowTouched: () -> Unit) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = 20
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val row = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300)
                addView(Button(context).apply { setOnClickListener { onRowTouched() } })
                setOnClickListener { onRowTouched() }
            }
            return object : RecyclerView.ViewHolder(row) {}
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
    }

    private class SingleChatTarget(private val chat: ChatSummary) : ChatListActionTarget {
        override val chatListStateSupported = false
        override fun chatById(chatId: String) = chat.takeIf { it.id == chatId }
        override fun displayTitle(chatId: String) = chat.title
        override fun setArchived(chatId: String, archived: Boolean) = Unit
        override fun setPinned(chatId: String, pinned: Boolean) = Unit
        override fun setMarkedUnread(chatId: String, markedUnread: Boolean) = Unit
        override fun markChatRead(chatId: String) = Unit
        override fun setMuted(chatId: String, muted: Boolean) = Unit
        override fun deleteChat(chatId: String, deleteForEveryone: Boolean) = Unit
        override fun leaveChat(chatId: String) = Unit
    }
}
