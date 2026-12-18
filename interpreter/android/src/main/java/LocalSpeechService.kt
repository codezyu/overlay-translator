package app.interpreter.bili

import android.app.Service
import android.content.*
import android.os.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Playback synthesis only. The app and :speech share a private cache directory.
// Send text and a scratch filename over Binder, never the waveform.
private const val LOAD = IBinder.FIRST_CALL_TRANSACTION
private const val RENDER = LOAD + 1
private const val RELEASE = LOAD + 2

class LocalSpeechService : Service() {
    private val models = mutableMapOf<String,SherpaTts>()
    private val endpoint = object : Binder() {
        @Synchronized
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code !in LOAD..RELEASE || reply == null) return super.onTransact(code,data,reply,flags)
            val result = runCatching {
                val id = requireNotNull(data.readString())
                if (code == RELEASE) {
                    models.remove(id)?.close()
                    return@runCatching 0
                }
                val pack = requireNotNull(VoicePackCatalog.byId(id))
                val engine = models.getOrPut(id) {
                    val dir = requireNotNull(VoicePackStore(applicationContext).installedDir(pack))
                    SherpaTts(pack,dir)
                }
                if (code == LOAD) return@runCatching maxOf(1,engine.speakers)
                val sid = data.readInt()
                val text = requireNotNull(data.readString())
                val name = requireNotNull(data.readString())
                require(name.startsWith("voice-") && name.endsWith(".wav") && '/' !in name)
                require(sid in 0 until maxOf(1,engine.speakers))
                if (engine.synthesize(text,sid,File(cacheDir,name))) 1 else 0
            }.getOrDefault(-1)
            reply.writeInt(result)
            return true
        }
    }
    override fun onBind(intent: Intent): IBinder = endpoint
    override fun onDestroy() {
        // Do not block the service main thread behind an in-flight native call.
        Thread {
            synchronized(endpoint) {
                models.values.forEach { it.close() }
                models.clear()
            }
        }.start()
        super.onDestroy()
    }
}

// Owned exclusively by Narrator's serial synthesis executor. Connection callbacks
// run on the main thread and only complete the corresponding binding attempt.
class SpeechProcess(private val app: Context) {
    private class Link : ServiceConnection {
        val ready = CountDownLatch(1)
        @Volatile var remote: IBinder? = null
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            remote = service
            ready.countDown()
        }
        override fun onServiceDisconnected(name: ComponentName) { remote = null }
        override fun onBindingDied(name: ComponentName) { remote = null; ready.countDown() }
        override fun onNullBinding(name: ComponentName) { ready.countDown() }
    }
    private var link: Link? = null

    fun close() {
        link?.let { runCatching { app.unbindService(it) } }
        link = null
    }

    private fun connect(): IBinder {
        link?.remote?.takeIf { it.isBinderAlive }?.let { return it }
        close()
        val next = Link()
        check(app.bindService(Intent(app,LocalSpeechService::class.java),next,Context.BIND_AUTO_CREATE))
        link = next
        check(next.ready.await(12,TimeUnit.SECONDS))
        return requireNotNull(next.remote)
    }

    private fun call(code: Int, id: String, write: (Parcel) -> Unit = {}): Int {
        check(Looper.myLooper() != Looper.getMainLooper())
        val binder = if (code == RELEASE) link?.remote ?: return 0 else connect()
        val request = Parcel.obtain()
        val response = Parcel.obtain()
        try {
            request.writeString(id)
            write(request)
            check(binder.transact(code,request,response,0))
            return response.readInt()
        } catch (e: RemoteException) {
            close()
            throw e
        } finally {
            request.recycle()
            response.recycle()
        }
    }

    inner class Model(private val id: String) {
        val speakers = call(LOAD,id).also { check(it >= 0) }
        fun synthesize(text: String, sid: Int, out: File) = call(RENDER,id) {
            it.writeInt(sid)
            it.writeString(text)
            it.writeString(out.name)
        } == 1
        fun close() { runCatching { call(RELEASE,id) } }
    }
}
