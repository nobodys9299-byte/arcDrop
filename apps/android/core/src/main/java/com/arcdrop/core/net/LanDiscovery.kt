package com.arcdrop.core.net

import android.content.Context
import android.net.wifi.WifiManager
import com.arcdrop.core.model.DeviceInfo
import com.arcdrop.core.model.DeviceType
import com.arcdrop.core.model.PeerDevice
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class LanDiscovery(
    context: Context,
    private val selfProvider: () -> DeviceInfo,
    private val isTrusted: (String) -> Boolean,
    private val onPeerSeen: (PeerDevice) -> Unit,
    private val onPeerBye: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val gson = Gson()
    private val running = AtomicBoolean(false)
    private var socket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var rxThread: Thread? = null
    private var txThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        runCatching {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("arcdrop-discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val ms = MulticastSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(NetUtils.DISCOVERY_PORT))
            }
            runCatching { ms.joinGroup(InetAddress.getByName(NetUtils.MULTICAST_GROUP)) }
            socket = ms
        }.onFailure {
            running.set(false)
            return
        }

        rxThread = thread(isDaemon = true, name = "arcdrop-udp-rx") {
            val buf = ByteArray(4096)
            while (running.get()) {
                val ms = socket ?: break
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    ms.receive(pkt)
                    val json = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    handlePacket(json, pkt.address.hostAddress.orEmpty())
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }

        txThread = thread(isDaemon = true, name = "arcdrop-udp-tx") {
            sendPacket("discover")
            sendPacket("announce")
            try { Thread.sleep(300) } catch (_: InterruptedException) { return@thread }
            sendPacket("discover")
            while (running.get()) {
                sendPacket("announce")
                try {
                    Thread.sleep(2200)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    fun triggerDiscover() {
        thread(isDaemon = true) {
            sendPacket("discover")
            sendPacket("announce")
            try { Thread.sleep(300) } catch (_: InterruptedException) { return@thread }
            sendPacket("discover")
        }
    }

    fun sendAnnounce() {
        thread(isDaemon = true) { sendPacket("announce") }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { sendPacket("bye") }
        runCatching { socket?.close() }
        socket = null
        rxThread?.interrupt()
        txThread?.interrupt()
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }
        multicastLock = null
    }

    private fun handlePacket(raw: String, remoteHost: String) {
        val obj = runCatching { gson.fromJson(raw, JsonObject::class.java) }.getOrNull() ?: return
        val proto = obj.get("proto")?.asString ?: return
        if (proto != NetUtils.PROTO) return
        val id = obj.get("id")?.asString ?: return
        val self = selfProvider()
        if (id == self.id) return

        val kind = obj.get("kind")?.asString ?: "announce"
        if (kind == "bye") {
            onPeerBye(id)
            return
        }

        val peer = PeerDevice(
            id = id,
            name = (obj.get("name")?.asString ?: "Device").take(48),
            type = DeviceType.fromWire(obj.get("type")?.asString),
            platform = obj.get("platform")?.asString ?: "unknown",
            host = remoteHost,
            port = obj.get("port")?.asInt ?: NetUtils.DEFAULT_HTTP_PORT,
            fingerprint = obj.get("fingerprint")?.asString ?: NetUtils.fingerprintOf(id),
            accepting = obj.get("accepting")?.asBoolean ?: true,
            trusted = isTrusted(id),
            lastSeen = System.currentTimeMillis()
        )
        onPeerSeen(peer)
        if (kind == "discover") {
            sendPacket("announce")
        }
    }

    private fun sendPacket(kind: String) {
        val ms = socket ?: return
        val self = selfProvider()
        val payload = gson.toJson(
            mapOf(
                "proto" to NetUtils.PROTO,
                "kind" to kind,
                "id" to self.id,
                "name" to self.name,
                "type" to self.type,
                "platform" to self.platform,
                "version" to self.version,
                "port" to self.port,
                "fingerprint" to self.fingerprint,
                "accepting" to self.accepting,
                "ts" to System.currentTimeMillis()
            )
        ).toByteArray(Charsets.UTF_8)

        val targets = linkedSetOf(NetUtils.MULTICAST_GROUP, "255.255.255.255")
        NetUtils.getLocalNetworks().forEach { targets.add(it.broadcast) }
        for (target in targets) {
            runCatching {
                val addr = InetAddress.getByName(target)
                ms.send(DatagramPacket(payload, payload.size, addr, NetUtils.DISCOVERY_PORT))
            }
        }
    }
}
