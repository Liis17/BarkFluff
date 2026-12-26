package com.barkfluff.client

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.shared.Shared
import com.barkfluff.client.cache.ChatCacheDatabase
import com.barkfluff.client.cache.PendingMessageReadEntity
import com.barkfluff.client.notifications.NotificationHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatOpeningViewportTest {
    @Test fun deferredGalleryTargetCanOnlyReuseTheSameChatAndScopeAfterOpening() {
        fun route(scope: String, chat: String) = Intent()
            .putExtra(NotificationHelper.EXTRA_SCOPE_ID, scope)
            .putExtra("chat_id", chat)
        val target = route("account", "chat").putExtra(ChatActivity.EXTRA_TARGET_MESSAGE_ID, 7L)
        val entry = route("account", "chat").putExtra(NotificationHelper.EXTRA_EVENT_ID, "50")
        assertFalse(ChatActivity.canReuseChatEntry(entry, target, "account"))
        entry.putExtra("chat_opening_handled", true)
        assertTrue(ChatActivity.canReuseChatEntry(entry, target, "account"))
        assertFalse(ChatActivity.canReuseChatEntry(entry, target, "other"))
        assertFalse(ChatActivity.canReuseChatEntry(route("other", "chat"), target, "account"))
        assertFalse(ChatActivity.canReuseChatEntry(entry, route("other", "chat"), "account"))
        assertFalse(ChatActivity.canReuseChatEntry(entry, route("account", "other"), "account"))
    }

    @Test fun onlySevenVisibleIncomingIdsReachTheQueueAfterFirstUnreadLayout() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val messages = (1L..50L).associateWith { id ->
            Shared.Message.newBuilder().setId(id).setSenderId(2L).build()
        }
        val database = Room.inMemoryDatabaseBuilder(context, ChatCacheDatabase::class.java).build()
        try {
            val dao = database.pendingReadDao()
            lateinit var recycler: RecyclerView
            instrumentation.runOnMainSync {
                recycler = RecyclerView(context).apply {
                    layoutManager = LinearLayoutManager(context)
                    adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                        override fun getItemCount() = messages.size
                        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                            val row = View(context).apply {
                                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 40)
                            }
                            return object : RecyclerView.ViewHolder(row) {}
                        }
                        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
                    }
                }
            }

            suspend fun show(first: Int, opening: ChatOpening) {
                var ids = emptyList<Long>()
                var viewport = IntRange.EMPTY
                instrumentation.runOnMainSync {
                    val manager = recycler.layoutManager as LinearLayoutManager
                    manager.scrollToPositionWithOffset(first, 0)
                    recycler.measure(
                        View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(7 * 40, View.MeasureSpec.EXACTLY),
                    )
                    recycler.layout(0, 0, 320, 7 * 40)
                    viewport = manager.findFirstVisibleItemPosition()..manager.findLastVisibleItemPosition()
                    val laidOut = opening.afterLayout(
                        targetVisible = 0 in viewport,
                        confirmedEmpty = false,
                        listCommitted = !recycler.hasPendingAdapterUpdates(),
                    )
                    ids = recycler.visibleChatMessageIds(laidOut) { it + 1L }
                }
                assertEquals(first..first + 6, viewport)
                val incoming = visibleConfirmedIncomingReadIds(ids, 1L, emptySet(), messages::get)
                incoming.forEach { dao.insert(PendingMessageReadEntity("test", it, "chat")) }
            }

            val cached = ChatOpening.Loading(fromNotification = true).atTail(serverConfirmed = false)
            show(43, cached)
            show(43, ChatOpening.Position(1L))
            assertTrue(dao.all("test").isEmpty())
            show(0, ChatOpening.Position(1L))
            val queued = dao.ready("test", 0L, 50).map { it.messageId }
            assertEquals((1L..7L).toList(), queued)
            assertEquals(43, (messages.keys - queued.toSet()).size)
        } finally {
            database.close()
        }
    }
}
