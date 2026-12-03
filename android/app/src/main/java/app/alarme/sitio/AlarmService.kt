package app.alarme.sitio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg()
        val act = intent?.action
        if (act != null && act.startsWith("CMD_")) { sendCmd(act.removePrefix("CMD_")); return START_STICKY }
        val sp = Prefs.get(this)
        val u = sp.getString("u", null)
        val p = sp.getString("p", null)
        if (u == null || p == null) { stopSelf(); return START_NOT_STICKY }
        if (client == null || u != user || p != pass) { user = u; pass = p; connect() }
        return START_STICKY
    }

    override fun onDestroy() {
        dead = true
        h.removeCallbacksAndMessages(null)
        client?.disconnect()
        super.onDestroy()
    }

    private fun connect() {
        h.removeCallbacksAndMessages(null)
        client?.disconnect()
        link = "conectando"; refreshFg()
        val c = MqttClient.builder().useMqttVersion3()
            .identifier("app_" + UUID.randomUUID().toString().take(8))
            .serverHost(HOST).serverPort(8883).sslWithDefaultConfig()
            .automaticReconnectWithDefaultConfig()
            .addConnectedListener { link = "conectado"; refreshFg(); subscribeAll() }
            .addDisconnectedListener { if (!dead) { link = "reconectando"; refreshFg() } }
            .buildAsync()
        client = c
        c.connectWith().simpleAuth().username(user!!).password(pass!!.toByteArray())
            .applySimpleAuth().keepAlive(60).send()
            .whenComplete { _, t ->
                if (t != null && !dead && client === c) {
                    link = "falha ao conectar"; refreshFg()
                    h.postDelayed({ if (!dead && client === c) connect() }, 15000)
                }
            }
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
