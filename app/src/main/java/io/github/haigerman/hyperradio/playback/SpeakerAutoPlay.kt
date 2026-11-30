package io.github.haigerman.hyperradio.playback

import android.bluetooth.BluetoothDevice
import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import io.github.haigerman.hyperradio.data.RadioRepository
import io.github.haigerman.hyperradio.data.SpeakerStore

/**
 * Startet den zuletzt gehörten Sender, sobald sich ein verknüpfter Bluetooth-Lautsprecher
 * verbindet – nur wenn gerade nichts läuft und der Lautsprecher vorher mindestens 30 s getrennt war.
 */
object SpeakerAutoPlay {

    private val main = Handler(Looper.getMainLooper())

    /**
     * Verknüpfter Lautsprecher verbunden: letzten Sender spielen – immer dann, wenn gerade keine
     * Musik läuft (pausiert, gestoppt, oder nach einem Abbruch hängengeblieben). [done] wird
     * aufgerufen, sobald alles erledigt ist (für den Bluetooth-Empfänger, der so lange wach bleibt).
     */
    fun onSpeakerConnected(context: Context, address: String, done: () -> Unit = {}) {
        val app = context.applicationContext
        SpeakerStore.init(app)
        RadioRepository.init(app)
        if (!SpeakerStore.onConnected(address)) {
            done()
            return
        }
        // Abspieldienst sofort als Vordergrund-Wiedergabe starten – sonst friert Android die frisch
        // geweckte App ein, bevor der Stream läuft (nach längerer Pause blieb es stumm).
        val started = try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, PlaybackService::class.java)
                    .setAction(PlaybackService.ACTION_SPEAKER_START)
                    .putExtra(PlaybackService.EXTRA_SPEAKER_ADDRESS, address),
            )
            true
        } catch (_: Exception) {
            false
        }
        if (started) {
            done()
            return
        }
        // Fallback: über die Mediensitzung (kurz warten, bis die Audioverbindung steht)
        main.postDelayed({
            withController(app, done) { controller ->
                if (!controller.isPlaying) {
                    startLastStation(controller)
                    SpeakerStore.markStarted(address)
                }
            }
        }, AUDIO_ROUTE_DELAY_MS)
    }

    fun onSpeakerDisconnected(context: Context, address: String, done: () -> Unit = {}) {
        val app = context.applicationContext
        SpeakerStore.init(app)
        RadioRepository.init(app)
        if (SpeakerStore.find(address) == null) {
            done()
            return
        }
        val otherConnected = SpeakerStore.onDisconnected(address)
        val sincePlaying = RadioRepository.lastPlayingAt.takeIf { it > 0 }?.let { SystemClock.elapsedRealtime() - it }
        if (!SpeakerStore.shouldResumeOnHandover(otherConnected, sincePlaying)) {
            done()
            return
        }
        // Wechsel auf einen anderen, schon verbundenen Lautsprecher: dort weiterspielen
        main.postDelayed({
            withController(app, done) { controller ->
                if (!controller.isPlaying) startLastStation(controller)
            }
        }, AUDIO_ROUTE_DELAY_MS)
    }

    private fun startLastStation(controller: MediaController) {
        val stationId = RadioRepository.lastStationId ?: RadioRepository.stations.value.firstOrNull()?.id ?: return
        // spielt in 5 s noch nichts, bei schwachem WLAN sofort auf Mobilfunk
        RadioRepository.armStartWatchdog()
        controller.setMediaItems(listOf(MediaItem.Builder().setMediaId(stationId).build()))
        controller.prepare()
        controller.play()
    }

    /**
     * Über die Mediensitzung steuern – genau wie ein Druck auf Play. [done] kommt, sobald der Befehl
     * abgesetzt ist (oder die Verbindung scheitert); die Verbindung wird danach wieder gelöst.
     */
    private fun withController(app: Context, done: () -> Unit, block: (MediaController) -> Unit) {
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            val controller = runCatching { future.get() }.getOrNull()
            if (controller != null) runCatching { block(controller) }
            done()
            main.postDelayed({ MediaController.releaseFuture(future) }, 10_000)
        }, ContextCompat.getMainExecutor(app))
    }

    private const val AUDIO_ROUTE_DELAY_MS = 3_000L
}

/**
 * Ab Android 12: Android meldet über diese Klasse, wenn ein mit HyperRadio verknüpfter
 * Lautsprecher verbunden bzw. getrennt wird – auch wenn die App gerade nicht läuft. Dank der
 * Verknüpfung darf HyperRadio dann auch aus dem Hintergrund die Wiedergabe starten.
 */
@RequiresApi(Build.VERSION_CODES.S)
class SpeakerPresenceService : CompanionDeviceService() {

    @Deprecated("Ab Android 13 ersetzt")
    override fun onDeviceAppeared(address: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) SpeakerAutoPlay.onSpeakerConnected(this, address)
    }

    @Deprecated("Ab Android 13 ersetzt")
    override fun onDeviceDisappeared(address: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) SpeakerAutoPlay.onSpeakerDisconnected(this, address)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        associationInfo.deviceMacAddress?.toString()?.let { SpeakerAutoPlay.onSpeakerConnected(this, it) }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        associationInfo.deviceMacAddress?.toString()?.let { SpeakerAutoPlay.onSpeakerDisconnected(this, it) }
    }
}

/**
 * Bluetooth-Verbindungsmeldung von Android (alle Versionen; ab Android 12 mit der Berechtigung
 * „Geräte in der Nähe“). Doppelte Meldungen zusammen mit [SpeakerPresenceService] fängt die
 * 30-Sekunden-Regel ab.
 */
class SpeakerConnectionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED && intent.action != BluetoothDevice.ACTION_ACL_DISCONNECTED) return
        // Wach bleiben, bis der Start abgesetzt ist – sonst friert Android die App nach onReceive ein
        // und der um 3 s verzögerte Start fände nie statt.
        val pending = goAsync()
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val finish = { if (finished.compareAndSet(false, true)) pending.finish() }
        Handler(Looper.getMainLooper()).postDelayed(finish, MAX_AWAKE_MS) // Android erlaubt ~10 s
        if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED) {
            SpeakerAutoPlay.onSpeakerConnected(context, device.address, finish)
        } else {
            SpeakerAutoPlay.onSpeakerDisconnected(context, device.address, finish)
        }
    }

    private companion object {
        const val MAX_AWAKE_MS = 9_000L
    }
}
