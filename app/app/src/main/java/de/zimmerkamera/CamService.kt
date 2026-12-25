package de.zimmerkamera

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.Calendar
import kotlin.math.abs

class CamService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var egl: EglBase
    private lateinit var camera: Camera
    private lateinit var recorder: Recorder
    private lateinit var adm: JavaAudioDeviceModule
    private lateinit var factory: PeerConnectionFactory
    private lateinit var videoSource: VideoSource
    private lateinit var videoTrack: VideoTrack
    private lateinit var audioSource: AudioSource
    private lateinit var audioTrack: AudioTrack
    private lateinit var wake: PowerManager.WakeLock
    private var signal: Signal? = null
    private var ready = false
    private var gone = false
    private val peers = LinkedHashMap<String, Peer>()
    private val log = ArrayList<Long>()
    private var error = ""
    private var torch = false
    private var motionOn = true
    private var retryAt = 0L
    private var lastLaunch = 0L
    @Volatile private var lastMotion = 0L
    private var lastNote = ""
    private var launches = 0
    private var askSince = 0L
    private var asked = false
    private var lastProblem = ""
    @Volatile private var micError = ""
    @Volatile private var lastSound = 0L         // zuletzt etwas anderes als völlige Stille vom Mikrofon

    private class Peer(val pc: PeerConnection, val s: String) {
        var listen = false
        var hasAudio = false
        lateinit var video: RtpSender
        lateinit var audio: RtpSender
        lateinit var dc: DataChannel
        val waiting = ArrayList<IceCandidate>()
        var remote = false
        var deadline = System.currentTimeMillis() + 30000
        var connected = false
    }

    override fun onBind(i: Intent?): IBinder? = null

    private fun allowed(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == "stop" || !allowed(Manifest.permission.CAMERA)) {
            Prefs(this).running = false
            // Android verlangt nach startForegroundService immer erst die Benachrichtigung
            if (!ready && allowed(Manifest.permission.CAMERA)) foreground("Wird beendet")
            stopSelf(); return START_NOT_STICKY
        }
        foreground("Startet")
        if (!ready) setup()
        return START_STICKY
    }

    private fun foreground(text: String) {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("kamera", "Kamera läuft", NotificationManager.IMPORTANCE_LOW))
        val n = note(text)
        if (Build.VERSION.SDK_INT >= 30) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (allowed(Manifest.permission.RECORD_AUDIO)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(1, n, type)
        } else startForeground(1, n)
    }

    private fun note(text: String): Notification = Notification.Builder(this, "kamera")
        .setSmallIcon(R.drawable.ic_note).setContentTitle("Zimmerkamera ist an").setContentText(text).setOngoing(true)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .addAction(Notification.Action.Builder(null, "Beenden",
            PendingIntent.getService(this, 1, Intent(this, CamService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)).build())
        .build()

    private fun setup() {
        ready = true
        instance = this
        prefs = Prefs(this)
        prefs.running = true
        Recorder.dir(this).listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }   // Reste nach Absturz
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zimmerkamera:laeuft")
        wake.acquire()
        egl = EglBase.create()
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions())
        adm = JavaAudioDeviceModule.builder(applicationContext).setAudioSource(MediaRecorder.AudioSource.MIC)
            .setUseHardwareAcousticEchoCanceler(false).setUseHardwareNoiseSuppressor(false)
            .setSamplesReadyCallback { a -> if (a.data.any { it.toInt() != 0 }) lastSound = System.currentTimeMillis() }
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(e: String?) { micError = e ?: "Start" }
                override fun onWebRtcAudioRecordStartError(c: JavaAudioDeviceModule.AudioRecordStartErrorCode?, e: String?) { micError = e ?: "Start" }
                override fun onWebRtcAudioRecordError(e: String?) { micError = e ?: "Aufnahme" }
            }).createAudioDeviceModule()
        adm.setMicrophoneMute(true)
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(adm)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
        videoSource = factory.createVideoSource(false)
        videoTrack = factory.createVideoTrack("bild", videoSource)
        audioSource = factory.createAudioSource(MediaConstraints().apply {
            listOf("googEchoCancellation", "googNoiseSuppression").forEach { mandatory.add(MediaConstraints.KeyValuePair(it, "false")) }
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        })
        audioTrack = factory.createAudioTrack("ton", audioSource).apply { setEnabled(false) }
        recorder = Recorder(applicationContext, egl.eglBaseContext) { micWanted && HintActivity.micHint }
        camera = Camera(applicationContext, egl.eglBaseContext, ::onFrame) { t -> main.post { error = t; retryAt = System.currentTimeMillis() + 5000; tellState() } }
        connect()
        main.post(tick)
    }

    private val tick = object : Runnable {
        override fun run() { control(); main.postDelayed(this, 1000) }
    }

    fun connect() {
        signal?.close(); signal = null
        peers.keys.toList().forEach(::drop)
        val code = prefs.code
        Thread {
            val c = Crypto(code)
            main.post { if (!gone && prefs.code == code && signal == null) signal = Signal(c, ::message) { status() } }
        }.start()
    }

    // ---------- Steuerung, jede Sekunde ----------
    private fun currentCam() = camera.list.firstOrNull { it.id == prefs.camera } ?: camera.list.firstOrNull { !it.front } ?: camera.list.first()

    private fun control() {
        if (gone) return
        val now = System.currentTimeMillis()
        peers.filterValues { !it.connected && now > it.deadline }.keys.toList().forEach(::drop)
        val active = Calendar.getInstance().let { c -> prefs.plans.filter { it.active(c) } }
        val sound = active.any { it.sound }
        val need = peers.isNotEmpty() || active.isNotEmpty()

        if (need && camera.isOpen && now - camera.lastFrame > 10000) { camera.close(); error = "Kamera liefert kein Bild, neuer Versuch" }
        if (need && !camera.isOpen && now > retryAt && camera.list.isNotEmpty()) openCamera()
        if (!need && camera.isOpen) { camera.close(); torch = false; previous = null }
        if (camera.isOpen && now - camera.lastFrame < 2000 && error.startsWith("Kamera")) { error = ""; tellState() }

        val want = allowed(Manifest.permission.RECORD_AUDIO) && (sound || peers.values.any { it.listen })
        if (want != micWanted) { micWanted = want; lastLaunch = 0; launches = 0; askSince = now; HintActivity.refresh() }
        if ((want && !HintActivity.micHint) || (prefs.idle > 0 && !HintActivity.shown)) showHint(now)
        gate()
        askByNotification(want && !HintActivity.micHint && now - askSince > 3000)
        val problem = soundProblem(now)
        if (problem != lastProblem) { lastProblem = problem; tellState() }

        val on = active.isNotEmpty() && camera.isOpen && (active.any { it.always } || now - lastMotion < 20000)
        recorder.update(on, sound && micWanted && HintActivity.micHint, QUALITY.getValue(prefs.quality).rate, prefs.clipSec * 1000L)
        status()
    }

    /** Hinweis nur öffnen, wenn das Handy gerade nicht benutzt wird. Bis er sichtbar ist, bleibt das Mikrofon aus. */
    private fun showHint(now: Long) {
        if (now - lastLaunch < 20000 || !Settings.canDrawOverlays(this)) return
        val unused = !getSystemService(PowerManager::class.java).isInteractive || getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!unused && !MainActivity.visible) return
        if (!micWanted && !unused) return
        lastLaunch = now; launches++
        try { openHint() } catch (e: Exception) { Log.w("ZK", "Hinweis öffnen", e) }
    }

    private fun hintIntent() = Intent(this, HintActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    private fun openHint() = startActivity(hintIntent())

    /** Zweiter Weg zum Hinweis: Benachrichtigung, die ihn im Sperrzustand selbst öffnet oder die man antippt. */
    private fun askByNotification(show: Boolean) {
        if (show == asked) return
        asked = show
        val nm = getSystemService(NotificationManager::class.java)
        if (!show) { nm.cancel(2); return }
        nm.createNotificationChannel(NotificationChannel("ton", "Ton einschalten", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        val open = PendingIntent.getActivity(this, 2, hintIntent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(2, Notification.Builder(this, "ton").setSmallIcon(R.drawable.ic_note).setContentTitle("Ton einschalten")
            .setContentText("Antippen, damit der Ton-Hinweis erscheint und das Mikrofon startet.").setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(open).setFullScreenIntent(open, true).build())
    }

    private fun soundProblem(now: Long): String {
        if (!micWanted) return ""
        if (!HintActivity.micHint) return when {
            now - askSince < 4000 -> "Ton startet gleich …"
            launches == 0 -> "Das Kamera-Handy wird gerade benutzt. Tippe dort auf die Benachrichtigung „Ton einschalten“ oder sperre es."
            else -> "Der Ton-Hinweis öffnet sich nicht. Tippe am Kamera-Handy auf die Benachrichtigung „Ton einschalten“."
        }
        if (peers.values.none { it.listen }) return ""
        if (micError.isNotEmpty()) return "Mikrofon-Fehler: $micError"
        return if (now - maxOf(lastSound, hintSince) > 5000) "Das Mikrofon liefert nur Stille. Benutzt eine andere App das Mikrofon?" else ""
    }


    private var hintSince = 0L
    fun hintChanged() {
        if (gone) return
        if (HintActivity.micHint) { hintSince = System.currentTimeMillis(); micError = "" } else askSince = System.currentTimeMillis()
        gate(); tellState()
    }

    private fun gate() {
        val open = micWanted && HintActivity.micHint
        adm.setMicrophoneMute(!open)
        audioTrack.setEnabled(open)
        for (p in peers.values) {
            val on = open && p.listen
            if (p.hasAudio != on) {
                p.hasAudio = on
                if (!on) sendAudio(p, false)
                p.audio.setTrack(if (on) audioTrack else null, false)
            }
            sendAudio(p, on)          // auch wiederholen, falls die Verbindung eben erst stand
        }
    }

    private fun sendAudio(p: Peer, on: Boolean) {
        val x = p.audio.parameters ?: return
        if (x.encodings.none { it.active != on }) return
        x.encodings.forEach { it.active = on }
        if (!p.audio.setParameters(x)) Log.w("ZK", "Ton ${if (on) "freigeben" else "sperren"} fehlgeschlagen")
    }

    private fun openCamera() {
        torch = false; previous = null; quietUntil = System.currentTimeMillis() + 2500
        camera.open(currentCam(), QUALITY.getValue(prefs.quality), prefs.night)
    }

    /** Nach geänderten Einstellungen aufrufen. */
    fun settingsChanged() { if (!gone) { if (camera.isOpen) openCamera(); peers.values.forEach(::tune); control(); tellState() } }

    fun statusText(): String {
        val n = peers.values.count { it.connected }
        val a = ArrayList<String>()
        a += if (recorder.recording) "Nimmt auf" else if (n > 0) "Kamera an" else "Bereit"
        if (n > 0) a += "$n Zuschauer"
        if (micWanted) a += if (HintActivity.micHint) "🎤 Ton an" else "Ton wartet auf den Hinweis"
        if (lastProblem.isNotEmpty()) a += lastProblem
        if (signal?.online != true) a += "keine Verbindung zum Internet"
        if (error.isNotEmpty()) a += error
        return a.joinToString(", ")
    }

    private fun status() {
        val t = statusText()
        if (t != lastNote) { lastNote = t; getSystemService(NotificationManager::class.java).notify(1, note(t)) }
    }

    // ---------- Bilder und Bewegung (Kamera-Thread) ----------
    private var previous: IntArray? = null
    private var quietUntil = 0L
    private var lastCheck = 0L

    private fun onFrame(f: VideoFrame) {
        recorder.onFrame(f)
        videoSource.capturerObserver.onFrameCaptured(f)
        val now = System.currentTimeMillis()
        if (now - lastCheck < 500) return
        lastCheck = now
        val b = f.buffer
        val small = b.cropAndScale(0, 0, b.width, b.height, 64, 48)
        val y = small.toI420(); small.release()
        if (y == null) return
        val g = IntArray(3072) { y.dataY.get(it / 64 * y.strideY + it % 64).toInt() and 255 }
        y.release()
        val old = previous; previous = g
        if (old == null || now < quietUntil) return
        var mean = 0; for (i in g.indices) mean += g[i] - old[i]
        mean /= g.size
        val hits = g.indices.count { abs(g[it] - old[it] - mean) > 22 }
        if (hits.toFloat() / g.size > floatArrayOf(.07f, .03f, .012f)[prefs.sensitivity.coerceIn(0, 2)]) {
            val fresh = now - lastMotion > 10000
            lastMotion = now
            if (fresh) main.post {
                log.add(0, now); if (log.size > 30) log.removeAt(30)
                if (motionOn) peers.values.forEach { tell(it, JSONObject().put("t", "log").put("log", JSONArray(log)).put("fresh", true)) }
                control()
            }
        }
    }

    // ---------- Verbindung zu den Zuschauern ----------
    private fun message(src: String, m: JSONObject) {
        if (gone) return
        val s = m.getString("s")
        if (m.getString("k") == "hello") { hello(src, s); return }
        val p = peers[src] ?: return
        if (p.s != s) return
        when (m.getString("k")) {
            "answer" -> p.pc.setRemoteDescription(object : Sdp() {
                override fun onSetSuccess() { main.post { p.remote = true; if (peers[src] === p) { p.waiting.forEach { p.pc.addIceCandidate(it) }; p.waiting.clear() } } }
            }, SessionDescription(SessionDescription.Type.ANSWER, m.getJSONObject("sdp").getString("sdp")))
            "ice" -> {
                val c = m.getJSONObject("c")
                val ice = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.getString("candidate"))
                if (p.remote) p.pc.addIceCandidate(ice) else p.waiting.add(ice)
            }
        }
    }

    private fun hello(src: String, s: String) {
        drop(src)
        if (peers.size >= 4) return
        val servers = listOf(PeerConnection.IceServer.builder(listOf("stun:stun.l.google.com:19302", "stun:stun.cloudflare.com:3478")).createIceServer())
        val conf = PeerConnection.RTCConfiguration(servers).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        var peer: Peer? = null
        fun mine(f: (Peer) -> Unit) { main.post { peer?.let { if (peers[src] === it) f(it) } } }
        val pc = factory.createPeerConnection(conf, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) = mine {
                signal?.send(src, JSONObject().put("k", "ice").put("s", s).put("c",
                    JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex)))
            }
            override fun onConnectionChange(st: PeerConnection.PeerConnectionState) = mine {
                it.connected = st == PeerConnection.PeerConnectionState.CONNECTED
                if (it.connected) tune(it) else it.deadline = System.currentTimeMillis() + 15000
                if (st == PeerConnection.PeerConnectionState.FAILED || st == PeerConnection.PeerConnectionState.CLOSED) drop(src)
                status()
            }
            override fun onSignalingChange(x: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(x: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(x: Boolean) {}
            override fun onIceGatheringChange(x: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(x: Array<out IceCandidate>?) {}
            override fun onAddStream(x: MediaStream?) {}
            override fun onRemoveStream(x: MediaStream?) {}
            override fun onDataChannel(x: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return
        val p = Peer(pc, s); peer = p; peers[src] = p
        val send = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
        p.video = pc.addTransceiver(videoTrack, send).sender
        // Ton startet gesperrt, erst gate() gibt ihn frei
        p.audio = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiver.RtpTransceiverInit(
            RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("ton"), listOf(RtpParameters.Encoding(null, false, null)))).sender
        p.dc = pc.createDataChannel("steuerung", DataChannel.Init())
        p.dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(x: Long) {}
            override fun onStateChange() = mine {
                when (it.dc.state()) {
                    DataChannel.State.OPEN -> { tellState(); tell(it, JSONObject().put("t", "log").put("log", JSONArray(log))) }
                    DataChannel.State.CLOSED -> drop(src)
                    else -> {}
                }
            }
            override fun onMessage(b: DataChannel.Buffer) {
                val a = ByteArray(b.data.remaining()); b.data.get(a)
                mine { try { command(it, JSONObject(String(a))) } catch (e: Exception) { Log.w("ZK", "Befehl: $e") } }
            }
        })
        pc.createOffer(object : Sdp() {
            override fun onCreateSuccess(d: SessionDescription) = mine {
                it.pc.setLocalDescription(object : Sdp() {
                    override fun onSetSuccess() = mine {
                        signal?.send(src, JSONObject().put("k", "offer").put("s", s).put("sdp", JSONObject().put("type", "offer").put("sdp", d.description)))
                    }
                }, d)
            }
        }, MediaConstraints())
        control()
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) { Log.w("ZK", "SDP: $e") }
        override fun onSetFailure(e: String?) { Log.w("ZK", "SDP: $e") }
    }

    private fun drop(src: String) {
        val p = peers.remove(src) ?: return
        p.dc.unregisterObserver()
        p.pc.dispose()
        p.dc.dispose()
        main.post { control() }
    }

    private fun tune(p: Peer) {
        val x = p.video.parameters ?: return
        x.encodings.firstOrNull()?.maxBitrateBps = QUALITY.getValue(prefs.quality).rate
        x.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        p.video.parameters = x
    }

    private fun tell(p: Peer, o: JSONObject) {
        if (p.dc.state() == DataChannel.State.OPEN) p.dc.send(DataChannel.Buffer(ByteBuffer.wrap(o.toString().toByteArray()), false))
    }

    private fun tellState() {
        if (gone || camera.list.isEmpty()) return
        val cam = currentCam()
        val cams = JSONArray(camera.list.map { JSONObject().put("id", it.id).put("name", it.name) })
        for (p in peers.values) {
            val hint = if (p.listen) soundProblem(System.currentTimeMillis()) else ""
            tell(p, JSONObject().put("t", "state").put("cams", cams).put("camId", cam.id).put("quality", prefs.quality)
                .put("torch", torch).put("torchOk", camera.hasTorch(cam.id)).put("motion", motionOn)
                .put("micOk", allowed(Manifest.permission.RECORD_AUDIO) && Settings.canDrawOverlays(this)).put("listen", p.listen)
                .put("error", error.ifEmpty { hint }))
        }
        status()
    }

    private fun command(p: Peer, m: JSONObject) {
        when (m.getString("t")) {
            "listen" -> { p.listen = m.getBoolean("on"); control() }
            "motion" -> motionOn = m.getBoolean("on")
            "torch" -> { torch = m.getBoolean("on") && camera.hasTorch(currentCam().id); quietUntil = System.currentTimeMillis() + 2500; camera.setTorch(torch) }
            "camera" -> { val id = m.getString("id"); if (camera.list.any { it.id == id }) { prefs.camera = id; settingsChanged() } }
            "quality" -> { val q = m.getString("q"); if (q in QUALITY) { prefs.quality = q; settingsChanged() } }
        }
        tellState()
    }

    override fun onDestroy() {
        gone = true
        instance = null; micWanted = false
        HintActivity.refresh()
        main.removeCallbacksAndMessages(null)
        if (ready) {
            signal?.close()
            peers.values.forEach { it.dc.unregisterObserver(); it.pc.dispose(); it.dc.dispose() }
            peers.clear()
            camera.dispose()
            recorder.dispose()
            videoTrack.dispose(); videoSource.dispose(); audioTrack.dispose(); audioSource.dispose()
            factory.dispose(); adm.release()
            wake.release()
            getSystemService(NotificationManager::class.java).cancel(2)
        }
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: CamService? = null; private set
        @Volatile var micWanted = false; private set
        fun start(c: Context) { c.startForegroundService(Intent(c, CamService::class.java)) }
    }
}
