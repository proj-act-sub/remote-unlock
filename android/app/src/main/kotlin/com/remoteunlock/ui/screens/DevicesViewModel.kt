package com.remoteunlock.ui.screens

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.remoteunlock.data.Peer
import com.remoteunlock.data.PeerStore
import com.remoteunlock.tunnel.TunnelClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Base64

class DevicesViewModel(app: Application) : AndroidViewModel(app) {
    private val peerStore = PeerStore(app)

    val peers: StateFlow<List<Peer>> = peerStore.peersFlow.stateIn(
        scope        = viewModelScope,
        started      = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    private val _unlockState = MutableStateFlow<Map<String, UnlockState>>(emptyMap())
    val unlockState: StateFlow<Map<String, UnlockState>> = _unlockState.asStateFlow()

    fun unlock(peer: Peer) {
        viewModelScope.launch {
            _unlockState.value = _unlockState.value + (peer.id to UnlockState.Loading)
            try {
                val client = TunnelClient(
                    host               = peer.host,
                    port               = peer.port,
                    responderStaticPub = Base64.getUrlDecoder().decode(peer.x25519Pub),
                    pairingToken       = null,
                    peerName           = peer.name
                )
                val ok = client.sendUnlockCommand()
                val newState = if (ok) UnlockState.Success else UnlockState.Error
                _unlockState.value = _unlockState.value + (peer.id to newState)
            } catch (e: Exception) {
                _unlockState.value = _unlockState.value + (peer.id to UnlockState.Error)
            }

            // FIX #6: auto-reset after 3 s so the Unlock button is available again.
            // Without this, a Success (or Error) state was permanent for the ViewModel
            // lifetime — users had to kill and relaunch the app to unlock a second time.
            delay(3_000)
            _unlockState.value = _unlockState.value - peer.id
        }
    }
}
