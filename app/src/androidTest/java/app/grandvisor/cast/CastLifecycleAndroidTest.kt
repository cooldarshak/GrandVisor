package app.grandvisor.cast

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.AppState
import app.grandvisor.Channel
import app.grandvisor.FeedPlayer
import app.grandvisor.PlayInfo
import app.grandvisor.Tile
import app.grandvisor.cast.local.CastConnectionService
import app.grandvisor.cast.local.ExternalPresentationOutput
import app.grandvisor.cast.local.FcastProtocol
import app.grandvisor.cast.local.PitwallDevice
import app.grandvisor.cast.local.PitwallRememberedPeers
import app.grandvisor.cast.local.PitwallTls
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Actual AppState sender, actual FCast TCP framing and mutual TLS, actual
 * Media3 track selectors and connected-device service. The offline TV endpoint
 * acknowledges only a synthetic load; it never requests an F1 licence or media.
 * Run on isolated debug instrumentation data, never a signed-in user device.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class CastLifecycleAndroidTest {
    @Test fun screenOffTrustedReconnectAndStopKeepTheActualAppSenderControllerOnly() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val activity = instrument.startActivitySync(Intent(instrument.targetContext,
            SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var app: AppState? = null
        var feed: FeedPlayer? = null
        val alias = "pitwall_tls_test_cast_" + UUID.randomUUID().toString().replace("-", "")
        val peers = activity.getSharedPreferences("pitwall_tls_remembered_v1", Context.MODE_PRIVATE)
        val priorPeers = peers.getStringSet("certificate_pairs", emptySet()).orEmpty().toSet()
        val priorBlocked = peers.getStringSet("manual_reconnect_required", emptySet()).orEmpty().toSet()
        val tvIdentity = PitwallTls.identityForAlias(alias)
        val phoneIdentity = PitwallTls.identity()
        val trust = PitwallRememberedPeers.key(phoneIdentity.certificate.encoded, tvIdentity.certificate.encoded)
        val loopback = InetAddress.getByName("127.0.0.1")
        val server = PitwallTls.controlServer(tvIdentity, 0, arrayOf("TLSv1.2")).apply { soTimeout = 15000 }
        var first: Socket? = null
        var second: Socket? = null
        fun <T> main(action: () -> T): T {
            val value = AtomicReference<T>()
            instrument.runOnMainSync { value.set(action()) }
            return value.get()
        }
        fun until(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 15000L
            while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(30)
            assertTrue(label, condition())
        }
        fun awaitPacket(socket: Socket, opcode: Int): FcastProtocol.Packet {
            repeat(100) {
                val p = requireNotNull(FcastProtocol.read(socket.getInputStream())) { "FCast peer closed before opcode $opcode" }
                if (p.opcode == opcode) return p
            }
            error("FCast opcode $opcode not observed")
        }
        fun send(socket: Socket, opcode: Int, body: JSONObject? = null) =
            FcastProtocol.write(socket.getOutputStream(), FcastProtocol.Packet(opcode, body))
        fun negotiate(socket: Socket, retry: Boolean): JSONObject {
            socket.soTimeout = 15000
            awaitPacket(socket, FcastProtocol.VERSION)
            send(socket, FcastProtocol.VERSION, JSONObject().put("version",3))
            val hello = requireNotNull(awaitPacket(socket,FcastProtocol.INITIAL).body)
            assertEquals(retry, hello.getBoolean("pitwallAutomaticRetry"))
            send(socket,FcastProtocol.INITIAL, JSONObject().put("pitwallScene",1).put("pitwallOverlays",1)
                .put("pitwallWidevine",1).put("pitwallDirect",1).put("pitwallRememberedPeers",1))
            return requireNotNull(awaitPacket(socket,FcastProtocol.PLAY).body)
        }
        fun playbackId(play: JSONObject) = play.getJSONObject("metadata").getJSONObject("custom").getString("playbackId")
        fun acknowledge(socket: Socket, id: String, seconds: Double) {
            send(socket,FcastProtocol.RENDERING,JSONObject().put("playbackId",id).put("sources",1))
            send(socket,FcastProtocol.PLAYBACK_UPDATE,JSONObject().put("playbackId",id).put("state",2)
                .put("time",seconds).put("duration",600).put("speed",1).put("clockEpoch",0))
        }
        fun awaitSceneMove(socket: Socket, id: String, x: Double) {
            repeat(4) {
                val scene = requireNotNull(awaitPacket(socket, FcastProtocol.SCENE).body)
                assertEquals(id, scene.getString("playbackId"))
                if (scene.getJSONArray("windows").getJSONObject(0).getDouble("x") == x) return
            }
            error("Updated Cast layout was not sent")
        }
        fun assertSuspended() = main {
            val owner = checkNotNull(feed)
            assertTrue(checkNotNull(app).castControllerOnly)
            assertFalse(owner.player.playWhenReady)
            assertFalse(owner.showingVideo)
            assertEquals(0f, owner.player.volume, 0f)
            assertTrue(owner.player.trackSelectionParameters.disabledTrackTypes.containsAll(
                setOf(C.TRACK_TYPE_VIDEO,C.TRACK_TYPE_AUDIO,C.TRACK_TYPE_TEXT)))
        }
        try {
            // Provision only this ephemeral certificate pair; production
            // reconnect still authenticates and checks the exact remembered key.
            PitwallRememberedPeers.remember(activity,trust)
            main {
                val owner = FeedPlayer(activity,PlayInfo("https://offline.invalid/hud.mpd",null,"DASH"),
                    "","","PitwallOfflineCastProof",false,false,"en",startWithVideo=false,offlineHudProof=true)
                feed = owner
                owner.setAudible(true)
                app = AppState(activity,scope,"PitwallOfflineCastProof","0") {}.apply {
                    installOfflineCastProof(Tile(991,999999991L,Channel("Offline",1),owner).apply { audible = true })
                    connectLocalCast(PitwallDevice("offline","Offline proof",loopback,server.localPort))
                }
            }
            val accepted = PitwallTls.accept(tvIdentity,server.accept())
            first = accepted.socket
            val initial = negotiate(accepted.socket,false)
            val oldId = playbackId(initial)
            assertEquals(0, initial.getInt("volume"))
            assertEquals(1f, main { checkNotNull(feed).player.volume }, 0f)
            acknowledge(accepted.socket, "stale-initial-load", 17.0)
            send(accepted.socket, FcastProtocol.PING)
            awaitPacket(accepted.socket, FcastProtocol.PONG)
            assertFalse(main { checkNotNull(app).castPlaybackHandedOff })
            main { checkNotNull(app).stopRadio() }
            assertEquals(1f, main { checkNotNull(feed).player.volume }, 0f)

            main { checkNotNull(app).toggleMuteAll() }
            assertEquals(0, requireNotNull(awaitPacket(accepted.socket, FcastProtocol.SET_VOLUME).body).getInt("volume"))
            assertEquals(0f, main { checkNotNull(feed).player.volume }, 0f)
            main { checkNotNull(app).toggleMuteAll() }
            assertEquals(0, requireNotNull(awaitPacket(accepted.socket, FcastProtocol.SET_VOLUME).body).getInt("volume"))
            assertEquals(1f, main { checkNotNull(feed).player.volume }, 0f)
            acknowledge(accepted.socket,oldId,123.45)
            assertEquals(1, requireNotNull(awaitPacket(accepted.socket, FcastProtocol.SET_VOLUME).body).getInt("volume"))
            until("Actual first load handoff") { main { app?.castPlaybackHandedOff == true && app?.castFramePositionMs == 123450L } }
            until("Actual connected-device service active") { CastConnectionService.activeGenerationForProof() != null }
            val serviceGeneration = CastConnectionService.activeGenerationForProof()
            val retirementBaseline = CastConnectionService.retirementCountForProof()
            assertSuspended()
            main { checkNotNull(app).tiles.single().x = 24f }
            awaitSceneMove(accepted.socket, oldId, 24.0)
            assertSuspended()
            main { checkNotNull(app).retryFullSceneCast() }
            val refusedId = playbackId(requireNotNull(awaitPacket(accepted.socket, FcastProtocol.PLAY).body))
            assertNotEquals(oldId, refusedId)
            main { checkNotNull(app).retryFullSceneCast() }
            send(accepted.socket, FcastProtocol.ERROR, requireNotNull(
                FcastProtocol.retainedLoadError(oldId, refusedId, "Offline validation rejected the candidate")
            ))
            send(accepted.socket, FcastProtocol.PLAYBACK_UPDATE, JSONObject().put("playbackId", oldId)
                .put("state", 2).put("time", 123.45).put("duration", 600).put("speed", 1).put("clockEpoch", 0))
            until("A refused direct retry kept the confirmed TV load and receiver clock") {
                main { app?.castPlaybackConfirmed == true && app?.castFramePositionMs == 123_450L }
            }
            assertEquals(serviceGeneration, CastConnectionService.activeGenerationForProof())
            assertSuspended()
            main { checkNotNull(app).pauseForBackground() } // exact MainActivity screen-off/onStop handler
            assertSuspended()
            assertEquals(serviceGeneration, CastConnectionService.activeGenerationForProof())
            accepted.socket.close()
            until("Controller retained during trusted retry") { main {
                app?.castStatus?.contains("Reconnecting securely") == true && app?.castPlaybackHandedOff == true
            } }
            assertSuspended()
            main { checkNotNull(app).pauseForBackground() }
            assertEquals(123450L,main { checkNotNull(app).castFramePositionMs })
            val reconnected = PitwallTls.accept(tvIdentity,server.accept())
            second = reconnected.socket
            assertEquals(accepted.session.trustKey,reconnected.session.trustKey)
            val next = negotiate(reconnected.socket,true)
            val newId = playbackId(next)
            assertNotEquals(oldId,newId)
            assertEquals(1, next.getInt("volume"))
            assertEquals(123.45,next.getDouble("time"),.1)
            // A stale load acknowledgement must not adopt the replacement.
            acknowledge(reconnected.socket,oldId,17.0)
            SystemClock.sleep(150)
            assertFalse(main { checkNotNull(app).castPlaybackConfirmed })
            assertEquals(123450L,main { checkNotNull(app).castFramePositionMs })
            assertSuspended()
            acknowledge(reconnected.socket,newId,124.0)
            until("Actual replacement load confirmed") { main {
                app?.castPlaybackConfirmed == true && app?.castFramePositionMs == 124000L
            } }
            assertEquals(serviceGeneration,CastConnectionService.activeGenerationForProof())
            assertSuspended()
            main {
                val owner = checkNotNull(app)
                owner.requestExternalDisplayPlayback()
                assertTrue(owner.castPlaybackConfirmed && owner.castPlaybackHandedOff)
                assertFalse(owner.externalDisplayActive)
                owner.clearExternalDisplayRequest()
                assertFalse(owner.activateExternalDisplay(ExternalPresentationOutput(42, false), "Abandoned proof display"))
                assertTrue(owner.castPlaybackConfirmed && owner.castPlaybackHandedOff)
            }
            assertEquals(serviceGeneration, CastConnectionService.activeGenerationForProof())
            main { checkNotNull(app).stopFullSceneCast() }
            until("Service stopped and actual foreground/lock retirement verified") {
                CastConnectionService.activeGenerationForProof() == null &&
                    CastConnectionService.retirementCountForProof() > retirementBaseline
            }
            assertFalse(main { checkNotNull(app).retainForCast() })
            assertFalse(main { checkNotNull(app).castPlaybackHandedOff })
            assertTrue(main { checkNotNull(feed).castSenderFields().contains("remoteSuspended=false") })
            // Receiver stop is guaranteed by the terminal transport closure;
            // the optional queued STOP packet may arrive first.
            reconnected.socket.soTimeout = 5000
            var eof = false
            try {
                for (i in 0 until 100) {
                    if (FcastProtocol.read(reconnected.socket.getInputStream()) == null) { eof = true; break }
                }
            } catch (_: java.net.SocketException) { eof = true }
            assertTrue("TV transport did not close",eof)
            main { checkNotNull(app).pauseForBackground() }
            assertFalse(main { checkNotNull(app).retainForCast() })
        } finally {
            main {
                app?.close()
                app?.tiles?.clear()
                feed?.release()
                scope.cancel()
                activity.finish()
            }
            runCatching { first?.close() }; runCatching { second?.close() }; runCatching { server.close() }
            peers.edit().putStringSet("certificate_pairs",priorPeers)
                .putStringSet("manual_reconnect_required",priorBlocked).commit()
            runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) } }
        }
    }
}
