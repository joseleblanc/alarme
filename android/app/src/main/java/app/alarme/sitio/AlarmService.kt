package app.alarme.sitio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import com.hivemq.client.mqtt.mqtt3.message.publish.Mqtt3Publish
import java.util.UUID

class AlarmService : Service() {
    companion object {
        const val HOST = "c2021173.ala.us-east-1.emqxsl.com"
        const val T_STATE = "alarme/casa01/estado"
        const val T_EVENT = "alarme/casa01/evento"
        const val T_CONN = "alarme/casa01/conexao"
        const val T_CMD = "alarme/casa01/comando"
        const val CH_FG = "monitoramento"
        const val CH_EVENTS = "eventos"
        const val CH_ALARM = "alarme_disparado_v2"
        const val FG_ID = 1
        fun start(c: Context) = ContextCompat.startForegroundService(c, Intent(c, AlarmService::class.java))
    }

    private var client: Mqtt3AsyncClient? = null
    private var user: String? = null
    private var pass: String? = null
    private var estado = "aguardando"
    private var central = "desconhecida"
    private var link = "conectando"
    private var nid = 1000
    private var dead = false
    private val h = Handler(Looper.getMainLooper())

    @Volatile private var connecting = false
    @Volatile private var retryPending = false
    @Volatile private var downArmed = false
    private var retryDelay = 3000L
    private var lastFg = ""
    private var lastEvt = ""
    private var lastEvtT = 0L
    private var wake: PowerManager.WakeLock? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null

    private val retryR = Runnable { retryPending = false; ensureConnected() }
    // so mostra "sem conexao" na notificacao se ficar caido por mais de 45s (evita piscar/loop)
    private val downR = Runnable { link = "sem conexão"; refreshFg() }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        try {
            val pm = getSystemService(PowerManager::class.java)
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "alarme:mqtt").apply {
                setReferenceCounted(false); acquire()
            }
        } catch (e: Exception) {}
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    h.post { retryDelay = 3000L; ensureConnected() }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (e: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg()
        val act = intent?.action
        if (act != null && act.startsWith("CMD_")) {
            sendCmd(act.removePrefix("CMD_"))
            return START_STICKY
        }
        val sp = Prefs.get(this)
        val u = sp.getString("u", null)
        val p = sp.getString("p", null)
        if (u == null || p == null) { stopSelf(); return START_NOT_STICKY }
        if (client != null && (u != user || p != pass)) {
            client?.disconnect(); client = null; connecting = false
        }
        user = u; pass = p
        // so reconecta se estiver caido (ex.: ao abrir o app). Se ja esta conectado, nao faz nada.
        ensureConnected()
        return START_STICKY
    }

    override fun onDestroy() {
        dead = true
        h.removeCallbacksAndMessages(null)
        try { netCb?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } } catch (e: Exception) {}
        try { wake?.let { if (it.isHeld) it.release() } } catch (e: Exception) {}
        client?.disconnect()
        super.onDestroy()
    }

    private fun buildClient(): Mqtt3AsyncClient {
        val sp = Prefs.get(this)
        // ID fixo: o broker derruba conexoes antigas "fantasmas" em vez de acumular sessoes
        val cid = sp.getString("cid", null)
            ?: ("app_" + UUID.randomUUID().toString().take(12)).also { sp.edit().putString("cid", it).apply() }
        return MqttClient.builder().useMqttVersion3()
            .identifier(cid)
            .serverHost(HOST).serverPort(8883).sslWithDefaultConfig()
            .addConnectedListener { onUp() }
            .addDisconnectedListener { onDown() }
            .buildAsync()
    }

    // Unico ponto de conexao: nunca cria cliente novo nem abre conexoes em paralelo.
    private fun ensureConnected() {
        if (dead || connecting) return
        val u = user ?: return
        val p = pass ?: return
        val c = client ?: buildClient().also { client = it }
        if (c.state.isConnected) return
        connecting = true
        c.connectWith().simpleAuth().username(u).password(p.toByteArray())
            .applySimpleAuth().keepAlive(30).send()
            .whenComplete { _, t ->
                connecting = false
                if (t != null) scheduleRetry()
            }
    }

    private fun scheduleRetry() {
        if (dead || retryPending) return
        retryPending = true
        h.postDelayed(retryR, retryDelay)
        retryDelay = minOf(retryDelay * 2, 30000L)
    }

    private fun onUp() {
        connecting = false
        retryDelay = 3000L
        retryPending = false
        downArmed = false
        h.removeCallbacks(retryR)
        h.removeCallbacks(downR)
        link = "conectado"
        refreshFg()
        subscribeAll()
    }

    private fun onDown() {
        if (dead) return
        connecting = false
        if (!downArmed) { downArmed = true; h.postDelayed(downR, 45000L) }
        scheduleRetry()
    }

    private fun subscribeAll() {
        val c = client ?: return
        for (t in listOf(T_STATE, T_EVENT, T_CONN)) {
            c.subscribeWith().topicFilter(t).qos(MqttQos.AT_LEAST_ONCE)
                .callback { m -> onMsg(m) }.send()
        }
    }

    private fun onMsg(m: Mqtt3Publish) {
        val msg = String(m.payloadAsBytes)
        if (m.topic.toString() == T_EVENT) {
            val now = System.currentTimeMillis()
            // ignora evento retido (reenviado a cada reconexao) e repeticao em curto intervalo
            if (m.isRetain || (msg == lastEvt && now - lastEvtT < 5000)) return
            lastEvt = msg; lastEvtT = now
        }
        when (m.topic.toString()) {
            T_STATE -> {
                val s = Regex("\"s\"\\s*:\\s*(\\d)").find(msg)?.groupValues?.get(1)
                estado = when (s) { "0" -> "desarmado"; "1" -> "armado"; "2" -> "DISPARADO"; else -> estado }
                refreshFg()
            }
            T_CONN -> {
                central = if (msg == "online") "online" else "offline"
                refreshFg()
            }
            T_EVENT -> {
                val (title, alarm) = when (msg) {
                    "ALARME_DISPARADO" -> "ALARME DISPARADO!" to true
                    "ALARME_ARMADO" -> "Alarme armado" to false
                    "ALARME_DESARMADO" -> "Alarme desarmado" to false
                    "ALARME_SILENCIADO" -> "Sirene silenciada" to false
                    "COMANDO_RECUSADO" -> "Comando recusado (PIN incorreto)" to false
                    "DISPOSITIVO_CONECTADO" -> "Central conectada" to false
                    else -> msg to false
                }
                post(title, "Sítio São José", alarm)
            }
        }
    }

    private fun sirenUri(): Uri = Uri.parse("android.resource://" + packageName + "/" + R.raw.sirene)

    private fun openIntent() = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun post(title: String, text: String, alarm: Boolean) {
        val n = NotificationCompat.Builder(this, if (alarm) CH_ALARM else CH_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setContentTitle(title).setContentText(text)
            .setContentIntent(openIntent()).setAutoCancel(true)
            .setPriority(if (alarm) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(if (alarm) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_STATUS)
            .apply { if (alarm && Build.VERSION.SDK_INT < 26) setSound(sirenUri()) }
            .build()
        getSystemService(NotificationManager::class.java).notify(nid++, n)
    }

    private fun action(label: String, cmd: String, code: Int) = NotificationCompat.Action.Builder(
        0, label, PendingIntent.getService(this, code,
            Intent(this, AlarmService::class.java).setAction("CMD_" + cmd),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()

    private fun sendCmd(cmd: String) {
        val pin = Prefs.get(this).getString("n", null) ?: return
        if (client?.state?.isConnected != true) { ensureConnected(); return }
        client?.publishWith()?.topic(T_CMD)?.qos(MqttQos.AT_LEAST_ONCE)
            ?.payload((pin + ":" + cmd).toByteArray())?.send()
    }

    private fun fgNotif(): Notification {
        val b = NotificationCompat.Builder(this, CH_FG)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(when (estado) { "armado" -> 0xFF34D3A0.toInt(); "DISPARADO" -> 0xFFFF5A4E.toInt(); else -> 0xFF8AA0C8.toInt() })
            .setContentTitle("Alarme " + estado)
            .setContentText("Central $central. Servidor $link.")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(openIntent())
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        if (central == "online") when (estado) {
            "desarmado" -> b.addAction(action("Armar", "ARMAR", 1))
            "armado" -> b.addAction(action("Desarmar", "DESARMAR", 2))
            "DISPARADO" -> { b.addAction(action("Silenciar", "SILENCIAR", 3)); b.addAction(action("Desarmar", "DESARMAR", 2)) }
        }
        return b.build()
    }

    private fun startFg() {
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(FG_ID, fgNotif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(FG_ID, fgNotif())
    }

    private fun refreshFg() {
        val key = "$estado|$central|$link"
        if (key == lastFg) return
        lastFg = key
        getSystemService(NotificationManager::class.java).notify(FG_ID, fgNotif())
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_FG, "Monitoramento", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_EVENTS, "Eventos do alarme", NotificationManager.IMPORTANCE_DEFAULT))
        nm.deleteNotificationChannel("alarme_disparado")
        val a = NotificationChannel(CH_ALARM, "Alarme disparado", NotificationManager.IMPORTANCE_HIGH)
        a.enableVibration(true)
        a.vibrationPattern = longArrayOf(0, 500, 200, 500, 200, 500)
        a.setSound(sirenUri(),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        nm.createNotificationChannel(a)
    }
}
