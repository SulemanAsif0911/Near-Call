package com.nearcall.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

private data class Peer(val id: String, var num: String, var name: String, var hp: Int, var last: Long)
private data class Route(val ep: String, val hp: Int)

/**
 * The mesh node. Every phone running this is a user AND a relay.
 *
 *  - Nearby Connections (P2P_CLUSTER) links phones over Bluetooth / Wi-Fi Direct, no internet needed.
 *  - Packets are flooded with a hop limit; learned reverse routes make replies and voice unicast.
 *  - Text messages are kept in a store-and-forward queue and re-sent when new neighbours appear.
 *  - Voice is 8 kHz mu-law, sent in 60 ms frames along the learned route.
 */
class MeshService : Service() {

    companion object {
        const val SERVICE_ID = "com.nearcall.mesh"
        const val MAX_NEIGHBORS = 6
        const val MAX_TTL = 8
        const val HELLO_TTL = 4
        const val HDR = 13          // voice packet header bytes
        const val FR = 480          // samples per voice frame (60 ms @ 8 kHz)
        const val NOTIF_ID = 1
        const val CH_MESH = "mesh"
        const val CH_MSG = "msg"
        const val CH_CALL = "call"

        @Volatile var instance: MeshService? = null
        @Volatile var sink: ((String) -> Unit)? = null
        private val inboxLock = Any()

        fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("nc", Context.MODE_PRIVATE)

        fun start(c: Context) {
            ContextCompat.startForegroundService(c, Intent(c, MeshService::class.java))
        }

        fun stop(c: Context) {
            c.stopService(Intent(c, MeshService::class.java))
        }

        /** Events that arrived while the UI was closed; the UI drains them when it opens. */
        fun drain(c: Context): String = synchronized(inboxLock) {
            val p = prefs(c)
            val s = p.getString("inbox", "[]") ?: "[]"
            p.edit().putString("inbox", "[]").apply()
            s
        }

        fun persist(c: Context, o: JSONObject) = synchronized(inboxLock) {
            val p = prefs(c)
            val old = JSONArray(p.getString("inbox", "[]") ?: "[]")
            val out = JSONArray()
            for (i in maxOf(0, old.length() - 499) until old.length()) out.put(old.get(i))
            out.put(o)
            p.edit().putString("inbox", out.toString()).apply()
        }
    }

    private lateinit var p: SharedPreferences
    private val h = Handler(Looper.getMainLooper())
    private val client by lazy { Nearby.getConnectionsClient(this) }

    // identity
    lateinit var nodeId: String
    private var num = ""
    private var nm = ""
    @Volatile private var relay = true

    // mesh state
    private val neighbors = ConcurrentHashMap<String, String>()   // endpointId -> remote nodeId
    private val pending = ConcurrentHashMap<String, String>()     // endpointId -> remote advertised name
    private val directory = ConcurrentHashMap<String, Peer>()     // nodeId -> peer info
    private val routes = ConcurrentHashMap<String, Route>()       // nodeId -> next hop
    private val seen = object : LinkedHashMap<String, Long>(512, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 3000
    }
    private val vseen = object : LinkedHashMap<String, Long>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 600
    }
    private val store = ArrayList<JSONObject>()
    private var peersPending = false
    private var tick = 0

    // call state (touched on the main thread only)
    private var callState = "idle"
    private var callPeerId = ""
    private var callNum = ""
    private var callName = ""
    private var ringStart = 0L
    private var callStartedAt = 0L
    @Volatile private var lastVoice = 0L
    @Volatile private var muted = false
    @Volatile private var speakerOn = false
    private var ringtone: Ringtone? = null

    // audio
    @Volatile private var audioOn = false
    private val rxQueue = LinkedBlockingQueue<ByteArray>(40)
    private var seq = 0

    // ---------------------------------------------------------------- lifecycle

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        p = prefs(this)
        nodeId = p.getString("id", null) ?: randomHex(4).also { p.edit().putString("id", it).apply() }
        loadStore()
        createChannels()
        fgs(false)
        loadIdentity()
        startNearby()
        h.postDelayed(maintenance, 8000)
        emitPeers()
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        if (callState != "idle") {
            signal("end", if (callPeerId.isNotEmpty()) callPeerId else "#$callNum")
            finishCall("ended")
        }
        try {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        } catch (_: Exception) {}
        instance = null
        emit(JSONObject().put("k", "status").put("running", false))
        super.onDestroy()
    }

    private fun loadIdentity() {
        num = p.getString("num", "") ?: ""
        nm = (p.getString("name", "") ?: "").replace("|", " ").take(24)
        relay = p.getBoolean("relay", true)
    }

    /** Called when the user changes number/name or relay setting. */
    fun reload() {
        loadIdentity()
        try { client.stopAdvertising(); client.stopDiscovery() } catch (_: Exception) {}
        startNearby()
        sendHelloAll()
    }

    // ---------------------------------------------------------------- nearby

    private fun advName() = "$nodeId|$num|$nm"

    private fun startNearby() {
        if (num.isEmpty() || !Perms.hasNearby(this)) return
        val ao = AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        client.startAdvertising(advName(), SERVICE_ID, connCb, ao).addOnFailureListener { }
        startDiscovery()
    }

    private fun startDiscovery() {
        val d = DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        client.startDiscovery(SERVICE_ID, discCb, d).addOnFailureListener { }
    }

    private val discCb = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(ep: String, info: DiscoveredEndpointInfo) {
            val parts = info.endpointName.split("|")
            val rid = parts.getOrNull(0) ?: return
            if (rid == nodeId) return
            upsertPeer(rid, parts.getOrNull(1) ?: "", parts.getOrNull(2) ?: "", 1)
            if (neighbors.containsValue(rid) || neighbors.size + pending.size >= MAX_NEIGHBORS) return
            // only the higher id initiates, so two phones never request each other at once
            if (nodeId > rid) {
                client.requestConnection(advName(), ep, connCb).addOnFailureListener { }
            }
        }

        override fun onEndpointLost(ep: String) {}
    }

    private val connCb = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(ep: String, info: ConnectionInfo) {
            val rid = info.endpointName.substringBefore('|')
            if (neighbors.size + pending.size >= MAX_NEIGHBORS || neighbors.containsValue(rid)) {
                client.rejectConnection(ep)
                return
            }
            pending[ep] = info.endpointName
            client.acceptConnection(ep, payloadCb)
        }

        override fun onConnectionResult(ep: String, result: ConnectionResolution) {
            val name = pending.remove(ep)
            if (result.status.isSuccess && name != null) {
                val parts = name.split("|")
                neighbors[ep] = parts[0]
                upsertPeer(parts[0], parts.getOrNull(1) ?: "", parts.getOrNull(2) ?: "", 1)
                routes[parts[0]] = Route(ep, 1)
                send(ep, encodeJson(helloPacket()))
                flushStore(ep)
                updateNotif()
                schedulePeers()
            }
        }

        override fun onDisconnected(ep: String) {
            neighbors.remove(ep)
            pending.remove(ep)
            routes.entries.removeAll { it.value.ep == ep }
            updateNotif()
            schedulePeers()
        }
    }

    private val payloadCb = object : PayloadCallback() {
        override fun onPayloadReceived(ep: String, payload: Payload) {
            val b = payload.asBytes() ?: return
            if (b.isEmpty()) return
            try {
                when (b[0].toInt()) {
                    1 -> onJson(ep, JSONObject(String(b, 1, b.size - 1, Charsets.UTF_8)))
                    2 -> onVoice(ep, b)
                }
            } catch (_: Exception) {}
        }

        override fun onPayloadTransferUpdate(ep: String, update: PayloadTransferUpdate) {}
    }

    private fun send(ep: String, bytes: ByteArray) {
        client.sendPayload(ep, Payload.fromBytes(bytes)).addOnFailureListener { }
    }

    // ---------------------------------------------------------------- packets

    private fun encodeJson(o: JSONObject): ByteArray = byteArrayOf(1) + o.toString().toByteArray(Charsets.UTF_8)

    private fun forMe(dst: String) = dst == nodeId || (num.isNotEmpty() && dst == "#$num")

    private fun markSeen(id: String): Boolean = synchronized(seen) {
        if (seen.containsKey(id)) false else { seen[id] = System.currentTimeMillis(); true }
    }

    private fun resolve(dst: String): String {
        if (dst.isEmpty()) return ""
        if (!dst.startsWith("#")) return dst
        val n = dst.substring(1)
        return directory.values.filter { it.num == n }.minByOrNull { it.hp }?.id ?: ""
    }

    private fun learnRoute(src: String, ep: String, hp: Int) {
        val r = routes[src]
        if (r == null || hp <= r.hp || !neighbors.containsKey(r.ep)) routes[src] = Route(ep, hp)
    }

    /** Send via the learned route if we have one, otherwise flood to every neighbour except `except`. */
    private fun forwardBytes(dst: String, bytes: ByteArray, except: String?): Boolean {
        val target = resolve(dst)
        val r = if (target.isNotEmpty()) routes[target] else null
        if (r != null && neighbors.containsKey(r.ep) && r.ep != except) {
            send(r.ep, bytes)
            return true
        }
        var sent = false
        for (ep in neighbors.keys) {
            if (ep != except) { send(ep, bytes); sent = true }
        }
        return sent
    }

    private fun forward(o: JSONObject, except: String?): Boolean =
        forwardBytes(o.optString("d"), encodeJson(o), except)

    private fun base(t: String, dst: String, ttl: Int): JSONObject =
        JSONObject().put("t", t).put("i", randomHex(8)).put("s", nodeId).put("d", dst)
            .put("ttl", ttl).put("hp", 0).put("n", num).put("nm", nm)

    private fun helloPacket(): JSONObject = base("hello", "", HELLO_TTL)

    private fun sendHelloAll() {
        val o = helloPacket()
        markSeen(o.getString("i"))
        for (ep in neighbors.keys) send(ep, encodeJson(o))
    }

    private fun onJson(ep: String, o: JSONObject) {
        val id = o.optString("i")
        val src = o.optString("s")
        val t = o.optString("t")
        if (id.isEmpty() || src.isEmpty() || src == nodeId) return
        val dst = o.optString("d")
        val hp = o.optInt("hp") + 1
        o.put("hp", hp)

        if (!markSeen(id)) {
            // a retransmitted message we already have: our ack may have been lost, so ack again
            if (t == "msg" && forMe(dst)) sendAck(src, id)
            return
        }
        learnRoute(src, ep, hp)
        if (o.has("n")) upsertPeer(src, o.optString("n"), o.optString("nm"), hp)

        if (t == "hello") { relayOn(o, ep); return }
        if (t == "ack") removeStored(o.optString("m"))
        if (forMe(dst)) deliver(o, src) else relayOn(o, ep)
    }

    private fun relayOn(o: JSONObject, from: String) {
        if (!relay) return
        val ttl = o.optInt("ttl") - 1
        if (ttl <= 0) return
        o.put("ttl", ttl)
        if (o.optString("t") == "msg") addStore(o)
        forward(o, from)
    }

    private fun deliver(o: JSONObject, src: String) {
        when (o.optString("t")) {
            "msg" -> {
                val from = o.optString("n")
                val name = o.optString("nm")
                val text = o.optString("x")
                val ev = JSONObject().put("k", "msg").put("from", from).put("name", name)
                    .put("mid", o.optString("i")).put("text", text).put("ts", o.optLong("ts", System.currentTimeMillis()))
                if (sink == null) notifyMessage(from, name, text)
                emit(ev)
                sendAck(src, o.optString("i"))
            }
            "ack" -> {
                removeStored(o.optString("m"))
                emit(JSONObject().put("k", "ack").put("mid", o.optString("m")))
            }
            "call" -> h.post { onCallSignal(o, src) }
        }
    }

    private fun sendAck(dstId: String, mid: String) {
        val o = base("ack", dstId, MAX_TTL).put("m", mid)
        markSeen(o.getString("i"))
        forward(o, null)
    }

    /** Public: the UI sends a text to a phone number. */
    fun sendText(toNum: String, mid: String, text: String) {
        if (toNum.isEmpty() || toNum == num) return
        val o = base("msg", "#$toNum", MAX_TTL).put("i", mid).put("x", text.take(2000)).put("ts", System.currentTimeMillis())
        markSeen(mid)
        addStore(o)
        if (forward(o, null)) emit(JSONObject().put("k", "relayed").put("mid", mid))
    }

    // ---------------------------------------------------------------- store and forward

    private fun loadStore() {
        try {
            val a = JSONArray(p.getString("store", "[]") ?: "[]")
            synchronized(store) { for (i in 0 until a.length()) store.add(a.getJSONObject(i)) }
        } catch (_: Exception) {}
    }

    private fun saveStore() {
        p.edit().putString("store", JSONArray(store).toString()).apply()
    }

    private fun addStore(o: JSONObject) {
        synchronized(store) {
            val id = o.optString("i")
            if (store.none { it.optString("i") == id }) {
                store.add(JSONObject(o.toString()).put("sa", System.currentTimeMillis()))
                while (store.size > 200) store.removeAt(0)
                saveStore()
            }
        }
    }

    private fun removeStored(mid: String) {
        if (mid.isEmpty()) return
        synchronized(store) {
            if (store.removeAll { it.optString("i") == mid }) saveStore()
        }
    }

    private fun flushStore(ep: String) {
        val now = System.currentTimeMillis()
        val copy = synchronized(store) {
            store.removeAll { now - it.optLong("sa") > 24 * 3600 * 1000L }
            ArrayList(store)
        }
        for (o in copy) {
            send(ep, encodeJson(o))
            if (o.optString("s") == nodeId) emit(JSONObject().put("k", "relayed").put("mid", o.optString("i")))
        }
    }

    // ---------------------------------------------------------------- directory

    private fun upsertPeer(id: String, n: String, name: String, hp: Int) {
        if (id == nodeId || id.isEmpty()) return
        val now = System.currentTimeMillis()
        val pr = directory.getOrPut(id) { Peer(id, n, name, hp, now) }
        pr.num = n
        pr.name = name
        if (hp <= pr.hp || now - pr.last > 60000) pr.hp = hp
        pr.last = now
        if (n.isNotEmpty() && n == num) emit(JSONObject().put("k", "dup").put("num", n))
        schedulePeers()
    }

    private fun schedulePeers() {
        if (peersPending) return
        peersPending = true
        h.postDelayed({ peersPending = false; emitPeers() }, 700)
    }

    fun emitPeers() {
        val now = System.currentTimeMillis()
        val arr = JSONArray()
        directory.values.filter { now - it.last < 15 * 60 * 1000L }.sortedBy { it.hp }.forEach { pr ->
            arr.put(
                JSONObject().put("id", pr.id).put("num", pr.num).put("name", pr.name).put("hp", pr.hp)
                    .put("near", neighbors.containsValue(pr.id))
            )
        }
        emit(JSONObject().put("k", "peers").put("list", arr).put("n", neighbors.size).put("running", true))
    }

    private val maintenance = object : Runnable {
        override fun run() {
            tick++
            sendHelloAll()
            if (tick % 3 == 0) {
                try { client.stopDiscovery() } catch (_: Exception) {}
                startDiscovery()
            }
            emitPeers()
            h.postDelayed(this, 30000)
        }
    }

    // ---------------------------------------------------------------- calls

    private fun signal(op: String, dst: String) {
        val o = base("call", dst, MAX_TTL).put("o", op)
        markSeen(o.getString("i"))
        forward(o, null)
    }

    fun callJson(): String = JSONObject().put("k", "call").put("state", callState)
        .put("num", callNum).put("name", callName).toString()

    private fun emitCall(state: String = callState, reason: String = "", dur: Long = 0) {
        val o = JSONObject().put("k", "call").put("state", state).put("num", callNum).put("name", callName)
        if (reason.isNotEmpty()) o.put("reason", reason)
        if (dur > 0) o.put("dur", dur)
        emit(o)
    }

    fun startCall(toNum: String) = h.post {
        if (callState != "idle" || toNum.isEmpty() || toNum == num) return@post
        callState = "out"; callNum = toNum; callPeerId = ""; callName = ""
        ringStart = System.currentTimeMillis()
        fgs(true)
        emitCall()
        ringTick.run()
    }

    private val ringTick = object : Runnable {
        override fun run() {
            if (callState != "out") return
            if (System.currentTimeMillis() - ringStart > 45000) {
                signal("end", "#$callNum")
                finishCall("noanswer")
                return
            }
            signal("ring", "#$callNum")
            h.postDelayed(this, 2500)
        }
    }

    private val liveTick = object : Runnable {
        override fun run() {
            if (callState != "active") return
            if (System.currentTimeMillis() - lastVoice > 10000) {
                signal("end", callPeerId)
                finishCall("lost")
                return
            }
            h.postDelayed(this, 2000)
        }
    }

    private fun onCallSignal(o: JSONObject, src: String) {
        val n = o.optString("n")
        val name = o.optString("nm")
        when (o.optString("o")) {
            "ring" -> when {
                callState == "idle" -> {
                    callState = "in"; callPeerId = src; callNum = n; callName = name
                    startRing()
                    notifyIncoming(n, name)
                    emitCall()
                }
                callPeerId == src -> {}   // duplicate ring from the same caller
                else -> signal("busy", src)
            }
            "accept" -> if (callState == "out") {
                callPeerId = src; callName = name
                h.removeCallbacks(ringTick)
                beginActive()
            }
            "reject" -> if (callState == "out") finishCall("rejected")
            "busy" -> if (callState == "out") finishCall("busy")
            "end" -> if (callState != "idle" && callPeerId == src) {
                finishCall(if (callState == "in") "missed" else "ended")
            }
        }
    }

    fun acceptCall() = h.post {
        if (callState != "in") return@post
        stopRing()
        cancelNotif(3)
        fgs(true)
        signal("accept", callPeerId)
        beginActive()
    }

    fun rejectCall() = h.post {
        if (callState != "in") return@post
        signal("reject", callPeerId)
        finishCall("rejected")
    }

    fun endCall() = h.post {
        if (callState == "idle") return@post
        signal("end", if (callPeerId.isNotEmpty()) callPeerId else "#$callNum")
        finishCall("ended")
    }

    fun setMute(m: Boolean) { muted = m }

    fun setSpeaker(on: Boolean) {
        speakerOn = on
        applySpeaker()
    }

    fun setRelay(on: Boolean) {
        relay = on
        p.edit().putBoolean("relay", on).apply()
    }

    private fun beginActive() {
        callState = "active"
        callStartedAt = System.currentTimeMillis()
        lastVoice = callStartedAt
        emitCall()
        startAudio()
        h.postDelayed(liveTick, 2000)
    }

    private fun finishCall(reason: String) {
        val dur = if (callStartedAt > 0) (System.currentTimeMillis() - callStartedAt) / 1000 else 0
        h.removeCallbacks(ringTick)
        h.removeCallbacks(liveTick)
        stopAudio()
        stopRing()
        cancelNotif(3)
        val wasState = callState
        callState = "idle"
        emitCall("idle", if (reason == "missed" && wasState != "in") "ended" else reason, dur)
        callPeerId = ""; callStartedAt = 0
        fgs(false)
    }

    private fun startRing() {
        try {
            val r = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
            if (Build.VERSION.SDK_INT >= 28) r.isLooping = true
            r.play()
            ringtone = r
        } catch (_: Exception) {}
    }

    private fun stopRing() {
        try { ringtone?.stop() } catch (_: Exception) {}
        ringtone = null
    }

    // ---------------------------------------------------------------- voice

    private fun applySpeaker() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        @Suppress("DEPRECATION")
        am.isSpeakerphoneOn = speakerOn
    }

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        if (audioOn) return
        if (!Perms.hasMic(this)) {
            signal("end", callPeerId)
            finishCall("nomic")
            return
        }
        val rate = 8000
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        applySpeaker()

        val minIn = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minIn, 4096)
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            signal("end", callPeerId)
            finishCall("nomic")
            return
        }
        val minOut = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(maxOf(minOut, 4096))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId) else null
        val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId) else null
        aec?.setEnabled(true)
        ns?.setEnabled(true)

        rxQueue.clear()
        audioOn = true
        val peer = callPeerId
        val srcBytes = hexToBytes(nodeId)
        val dstBytes = hexToBytes(peer)

        Thread {
            val frame = ShortArray(FR)
            try {
                rec.startRecording()
                while (audioOn) {
                    var n = 0
                    while (audioOn && n < FR) {
                        val k = rec.read(frame, n, FR - n)
                        if (k <= 0) break
                        n += k
                    }
                    if (n < FR) { Thread.sleep(10); continue }
                    val out = ByteArray(HDR + FR)
                    out[0] = 2
                    out[1] = MAX_TTL.toByte()
                    out[2] = 0
                    System.arraycopy(srcBytes, 0, out, 3, 4)
                    System.arraycopy(dstBytes, 0, out, 7, 4)
                    seq = (seq + 1) and 0xFFFF
                    out[11] = (seq shr 8).toByte()
                    out[12] = seq.toByte()
                    val silent = muted
                    for (i in 0 until FR) out[HDR + i] = if (silent) 0xFF.toByte() else Mulaw.enc(frame[i])
                    forwardBytes(peer, out, null)
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                aec?.release()
                ns?.release()
            }
        }.start()

        Thread {
            val pcm = ShortArray(FR)
            try {
                track.play()
                var primed = false
                while (audioOn) {
                    val pkt = rxQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    if (!primed) {
                        // small jitter buffer: wait briefly for a second frame before starting
                        val t0 = System.currentTimeMillis()
                        while (audioOn && rxQueue.size < 2 && System.currentTimeMillis() - t0 < 400) Thread.sleep(20)
                        primed = true
                    }
                    val n = minOf(FR, pkt.size)
                    for (i in 0 until n) pcm[i] = Mulaw.dec(pkt[i])
                    track.write(pcm, 0, n)
                }
            } catch (_: Exception) {
            } finally {
                try { track.stop() } catch (_: Exception) {}
                track.release()
            }
        }.start()
    }

    private fun stopAudio() {
        audioOn = false
        rxQueue.clear()
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
        } catch (_: Exception) {}
        muted = false
        speakerOn = false
    }

    private fun onVoice(ep: String, b: ByteArray) {
        if (b.size <= HDR) return
        val srcHex = bytesToHex(b, 3, 4)
        val dstHex = bytesToHex(b, 7, 4)
        if (srcHex == nodeId) return
        val sq = ((b[11].toInt() and 255) shl 8) or (b[12].toInt() and 255)
        val key = "$srcHex$sq"
        val fresh = synchronized(vseen) { if (vseen.containsKey(key)) false else { vseen[key] = 1L; true } }
        if (!fresh) return
        val hp = (b[2].toInt() and 255) + 1
        learnRoute(srcHex, ep, hp)
        if (dstHex == nodeId) {
            if (callState == "active" && srcHex == callPeerId) {
                lastVoice = System.currentTimeMillis()
                val frame = b.copyOfRange(HDR, b.size)
                if (!rxQueue.offer(frame)) { rxQueue.poll(); rxQueue.offer(frame) }
            }
        } else if (relay) {
            val ttl = (b[1].toInt() and 255) - 1
            if (ttl > 0) {
                val c = b.clone()
                c[1] = ttl.toByte()
                c[2] = hp.toByte()
                forwardBytes(dstHex, c, ep)
            }
        }
    }

    // ---------------------------------------------------------------- notifications

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_MESH, "Mesh running", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_MSG, "Messages", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_CALL, "Calls", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openIntent(extraNum: String? = null): PendingIntent {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        if (extraNum != null) i.putExtra("num", extraNum)
        return PendingIntent.getActivity(
            this, (extraNum ?: "").hashCode(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotif(): Notification =
        NotificationCompat.Builder(this, CH_MESH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("NearCall is on")
            .setContentText("${neighbors.size} phone(s) connected nearby")
            .setOngoing(true)
            .setContentIntent(openIntent())
            .build()

    private fun updateNotif() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif())
    }

    private fun fgs(mic: Boolean) {
        var type = 0
        if (Build.VERSION.SDK_INT >= 29) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (mic && Build.VERSION.SDK_INT >= 30 && Perms.hasMic(this)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotif(), type)
        } catch (_: Exception) {
        }
    }

    private fun notifyMessage(fromNum: String, name: String, text: String) {
        val title = if (name.isNotEmpty()) name else fromNum
        val n = NotificationCompat.Builder(this, CH_MSG)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent(fromNum))
            .build()
        try { getSystemService(NotificationManager::class.java).notify(100 + (fromNum.hashCode() and 0xFFFF), n) } catch (_: Exception) {}
    }

    private fun notifyIncoming(fromNum: String, name: String) {
        val title = if (name.isNotEmpty()) name else fromNum
        val n = NotificationCompat.Builder(this, CH_CALL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Incoming call")
            .setContentText(title)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setAutoCancel(true)
            .setContentIntent(openIntent())
            .build()
        try { getSystemService(NotificationManager::class.java).notify(3, n) } catch (_: Exception) {}
    }

    private fun cancelNotif(id: Int) {
        try { getSystemService(NotificationManager::class.java).cancel(id) } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- events

    fun emit(o: JSONObject) {
        val k = o.optString("k")
        val s = sink
        if (s != null) {
            try { s(o.toString()) } catch (_: Exception) {}
        } else if (k == "msg" || k == "ack" || k == "relayed" || (k == "call" && o.optString("reason") == "missed")) {
            persist(this, o)
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun randomHex(bytes: Int): String {
        val sb = StringBuilder()
        repeat(bytes) { sb.append("%02x".format(Random.nextInt(256))) }
        return sb.toString()
    }

    private fun hexToBytes(s: String): ByteArray {
        val out = ByteArray(4)
        for (i in 0 until 4) {
            out[i] = if (s.length >= i * 2 + 2) s.substring(i * 2, i * 2 + 2).toInt(16).toByte() else 0
        }
        return out
    }

    private fun bytesToHex(b: ByteArray, off: Int, len: Int): String {
        val sb = StringBuilder()
        for (i in off until off + len) sb.append("%02x".format(b[i].toInt() and 255))
        return sb.toString()
    }
}
