package com.remoteunlock.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "peers")

/**
 * Persists paired desktop records using Jetpack DataStore (Preferences).
 *
 * NOTE: standard datastore-preferences stores data in **plain text** on disk.
 * The keypair that actually protects the security boundary lives in the
 * AndroidKeyStore (hardware-backed); the peer records stored here contain
 * only the public key and connection metadata — no secrets.
 * If you require at-rest encryption of the peer list, integrate
 * androidx.security:security-crypto with EncryptedSharedPreferences instead.
 */
class PeerStore(private val context: Context) {

    private val PEERS_KEY = stringPreferencesKey("peers_json")

    // FIX #5: wrap decodeFromString in try-catch so a corrupt or schema-migrated
    // JSON value doesn't propagate an exception through the Flow and crash the UI.
    val peersFlow: Flow<List<Peer>> = context.dataStore.data.map { prefs ->
        val json = prefs[PEERS_KEY] ?: "[]"
        try {
            Json.decodeFromString<List<Peer>>(json)
        } catch (e: Exception) {
            Log.e("PeerStore", "Failed to decode peer list — resetting to empty", e)
            emptyList()
        }
    }

    suspend fun addPeer(peer: Peer) {
        context.dataStore.edit { prefs ->
            val current: List<Peer> = prefs[PEERS_KEY]
                ?.let { runCatching { Json.decodeFromString<List<Peer>>(it) }.getOrNull() }
                ?: emptyList()
            val updated = current.filterNot { it.id == peer.id } + peer
            prefs[PEERS_KEY] = Json.encodeToString(updated)
        }
    }

    suspend fun removePeer(id: String) {
        context.dataStore.edit { prefs ->
            val current: List<Peer> = prefs[PEERS_KEY]
                ?.let { runCatching { Json.decodeFromString<List<Peer>>(it) }.getOrNull() }
                ?: emptyList()
            prefs[PEERS_KEY] = Json.encodeToString(current.filterNot { it.id == id })
        }
    }
}
