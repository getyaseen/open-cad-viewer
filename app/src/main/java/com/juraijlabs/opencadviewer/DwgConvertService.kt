package com.juraijlabs.opencadviewer

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import java.io.File

object DwgNative {
    init { System.loadLibrary("opencad") }
    /** [binary]: binary DXF (fast); else text DXF. */
    @JvmStatic external fun convert(input: String, output: String, binary: Boolean): Int
}

/**
 * Runs LibreDWG in its own ":dwg" process. If a damaged DWG crashes the native reader,
 * only this process dies and the app shows a message instead of closing.
 */
class DwgConvertService : Service() {
    companion object {
        const val MSG_CONVERT = 1
        const val MSG_DONE = 2
    }

    private val messenger by lazy {
        Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (msg.what == MSG_CONVERT) {
                val input = msg.data.getString("in") ?: ""
                val output = msg.data.getString("out") ?: ""
                val binary = msg.data.getBoolean("bin", false)
                val reply = msg.replyTo
                Thread(null, {
                    val code = try { DwgNative.convert(input, output, binary) } catch (t: Throwable) { -3 }
                    try { reply?.send(Message.obtain(null, MSG_DONE, code, 0)) } catch (ignored: Exception) { }
                }, "dwg-reader", 64L * 1024 * 1024).start()
            }
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder
}

class DwgConverter(private val ctx: Context) {
    fun convert(input: File, output: File, binary: Boolean, done: (Int, String?) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        var finished = false
        var conn: ServiceConnection? = null
        lateinit var timeout: Runnable
        val crashMsg = "The DWG reader stopped on this file. It may be damaged or use features that aren't supported yet. Try saving it as DXF in AutoCAD."

        fun finish(code: Int, err: String?) {
            if (finished) return
            finished = true
            main.removeCallbacks(timeout)
            conn?.let { try { ctx.unbindService(it) } catch (ignored: Exception) { } }
            done(code, err)
        }

        timeout = Runnable { finish(-1, "Reading this DWG took too long.") }
        val reply = Messenger(Handler(Looper.getMainLooper()) { m -> finish(m.arg1, null); true })
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null) { finish(-1, "The DWG reader is unavailable."); return }
                try {
                    binder.linkToDeath(IBinder.DeathRecipient { main.post { finish(-1, crashMsg) } }, 0)
                    val msg = Message.obtain(null, DwgConvertService.MSG_CONVERT)
                    msg.data = Bundle().apply {
                        putString("in", input.absolutePath)
                        putString("out", output.absolutePath)
                        putBoolean("bin", binary)
                    }
                    msg.replyTo = reply
                    Messenger(binder).send(msg)
                } catch (e: Exception) {
                    finish(-1, "DWG reader error: ${e.message}")
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) { finish(-1, crashMsg) }
        }
        conn = c
        main.postDelayed(timeout, 180_000)
        val ok = ctx.bindService(Intent(ctx, DwgConvertService::class.java), c, Context.BIND_AUTO_CREATE)
        if (!ok) finish(-1, "Could not start the DWG reader.")
    }
}
