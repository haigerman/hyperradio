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
import androidx.media3.common.Player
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

    fun onSpeakerConnected(context: Context, address: String) {
        val app = context.applicationContext
        SpeakerStore.init(app)
        RadioRepository.init(app)
        if (!SpeakerStore.onConnected(address)) return
        // kurz warten, bis die Audioverbindung zum Lautsprecher steht (sonst kurz aus dem Handy)
        main.postDelayed({
            withController(app) { controller ->
                if (!controller.playWhenReady) {
                    startLastStation(controller)
                    SpeakerStore.markStarted(address)
                }
            }
        }, AUDIO_ROUTE_DELAY_MS)
    }

    fun onSpeakerDisconnected(context: Context, address: String) {
        val app = context.applicationContext
        SpeakerStore.init(app)
        RadioRepository.init(app)
        if (SpeakerStore.find(address) == null) return
        val otherConnected = SpeakerStore.onDisconnected(address)
        val sincePlaying = RadioRepository.lastPlayingAt.takeIf { it > 0 }?.let { SystemClock.elapsedRealtime() - it }
        if (!SpeakerStore.shouldResumeOnHandover(otherConnected, sincePlaying)) return
        // Wechsel auf einen anderen, schon verbundenen Lautsprecher: dort weiterspielen
        main.postDelayed({
            withController(app) { controller ->
                if (!controller.playWhenReady) {
                    if (controller.currentMediaItem != null) {
                        RadioRepository.armStartWatchdog()
                        if (controller.playbackState == Player.STATE_IDLE || controller.playbackState == Player.STATE_ENDED) controller.prepare()
                        controller.play()
                    } else {
                        startLastStation(controller)
                    }
                }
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

    /** Über die Mediensitzung steuern – genau wie ein Druck auf Play; Verbindung danach wieder lösen. */
    private fun withController(app: Context, block: (MediaController) -> Unit) {
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            val controller = runCatching { future.get() }.getOrNull() ?: return@addListener
            block(controller)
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
    override fun onReceive(context: Context, intent: Intent) {        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> SpeakerAutoPlay.onSpeakerConnected(context, device.address)
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> SpeakerAutoPlay.onSpeakerDisconnected(context, device.address)
        }
    }
}
