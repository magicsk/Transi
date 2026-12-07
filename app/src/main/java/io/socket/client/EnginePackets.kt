package io.socket.client

import io.socket.engineio.client.Socket as Engine

/**
 * Calls [listener], on the connection's thread, for every packet the connection receives, the server's pings
 * included. Socket.IO's Manager forwards no pings, and keeps its engine, which a reconnection replaces, to its package.
 */
// ponytail: reaches into socket.io-client 2.1's package-private engine; use the Manager's own ping event if an update
// adds one.
fun Manager.onEnginePacket(listener: () -> Unit) {
    on(Manager.EVENT_OPEN) { engine?.on(Engine.EVENT_PACKET) { listener() } }
}
