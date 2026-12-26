package dev.stefan.heckler.engine.modules

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger

/**
 * Bound helper service running in the separate :memhelp process. It only holds dirty direct
 * buffers on request of the memory stress module, giving heckler a second per-process heap
 * budget (Android counts direct buffers against the process heap limit). No other work happens
 * here and the process dies as soon as heckler unbinds it.
 */
class MemoryHelperService : Service() {
    companion object {
        const val MSG_SET_TARGET = 1
        const val MSG_STOP = 2
        const val MSG_STATUS = 3
        const val MSG_HELLO = 4
    }

    private var allocator: MemAllocator? = null
    private var statusReply: Messenger? = null

    private val handler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            MSG_SET_TARGET -> {
                allocator?.setTarget(msg.arg1)
                msg.replyTo?.let { statusReply = it }
                replyStatus(MSG_STATUS)
            }
            MSG_STOP -> {
                allocator?.stop()
                replyStatus(MSG_STOP)
            }
            MSG_HELLO -> {
                msg.replyTo?.let { statusReply = it }
                replyStatus(MSG_HELLO)
            }
        }
        true
    }
    private val messenger = Messenger(handler)

    private fun replyStatus(what: Int) {
        val a = allocator ?: return
        val reply = statusReply ?: return
        try {
            val m = Message.obtain(null, what)
            m.arg1 = a.held
            m.arg2 = a.cap
            reply.send(m)
        } catch (_: Exception) {
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            replyStatus(MSG_STATUS)
            handler.postDelayed(this, 300L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val a = MemAllocator("heckler-memhelp-alloc")
        a.start()
        allocator = a
        handler.postDelayed(ticker, 300L)
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        allocator?.stop()
        allocator = null
        super.onDestroy()
    }
}
