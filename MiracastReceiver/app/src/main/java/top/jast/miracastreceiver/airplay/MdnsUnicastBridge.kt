package top.jast.miracastreceiver.airplay

import android.content.Context
import android.net.wifi.WifiManager
import top.jast.miracastreceiver.util.Logger
import top.jast.miracastreceiver.utils.NetworkUtils
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * mDNS 单播兼容桥。
 *
 * 背景：部分光猫/路由器（实测中国电信光猫 ChinaNet-ak7C-5G）会丢弃无线客户端之间的
 * mDNS 组播（224.0.0.251:5353）。结果是 iPhone 发出的 `_airplay._tcp` 查询到不了电视，
 * 电视的组播应答也回不到 iPhone，AirPlay 列表里看不到本机；但两边单播互通正常。
 *
 * 做法：
 * 1. 与系统 NsdManager 共用 5353 端口（SO_REUSEADDR/SO_REUSEPORT），先发查询抓取
 *    系统自己生成的 `_airplay._tcp` / `_raop._tcp` 响应报文——这样实例名、TXT、SRV、
 *    A 记录与正常广播完全一致，避免自造记录导致发送端缓存冲突；
 * 2. 收到查询时直接单播回复查询方（带 QU 位的查询本来就期望单播回复）；
 * 3. 周期性把捕获到的响应单播给本子网所有主机，绕过组播转发。
 *
 * 这是兼容兜底：正常网络下发送端会按 mDNS 规则去重，不会出现重复设备。
 * 只在 AirPlay 广播期间运行，[MdnsService] 停止时一并停止。
 */
internal class MdnsUnicastBridge(private val context: Context) {

    companion object {
        private const val MDNS_ADDR = "224.0.0.251"
        private const val MDNS_PORT = 5353

        /** 向全网段单播的周期。组播被拦截时，发送端最多等待这么久即可发现本机。 */
        private const val BLAST_INTERVAL_MS = 3_000L

        /** 还没抓到系统响应时的重试间隔（系统 NsdManager 注册可能略晚于本桥启动）。 */
        private const val CAPTURE_RETRY_MS = 5_000L

        /** 单次最多扫描的主机数，避免 /16 之类的大网段产生海量报文。 */
        private const val MAX_TARGETS = 512
    }

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var socket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    private var airplayResponse: ByteArray? = null

    @Volatile
    private var raopResponse: ByteArray? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        acquireMulticastLock()
        worker = Thread({ runLoop() }, "airplay-mdns-unicast").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        try {
            worker?.join(600)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        worker = null
        try {
            multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
        airplayResponse = null
        raopResponse = null
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            multicastLock = wifi.createMulticastLock("airplay-mdns-unicast").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Logger.w("mDNS unicast bridge: multicast lock unavailable (${e.message})")
        }
    }

    private fun runLoop() {
        var sock: MulticastSocket? = null
        try {
            val localIp = NetworkUtils.getLocalIpAddress(context) ?: run {
                Logger.w("mDNS unicast bridge: no local IPv4 — skipped")
                return
            }
            val localAddress = InetAddress.getByName(localIp) as Inet4Address
            val networkInterface = NetworkInterface.getByInetAddress(localAddress) ?: run {
                Logger.w("mDNS unicast bridge: no interface for $localIp — skipped")
                return
            }

            sock = MulticastSocket(null)
            sock.reuseAddress = true
            sock.bind(InetSocketAddress("0.0.0.0", MDNS_PORT))
            sock.networkInterface = networkInterface
            sock.soTimeout = 500
            sock.joinGroup(
                InetSocketAddress(InetAddress.getByName(MDNS_ADDR), MDNS_PORT),
                networkInterface
            )
            socket = sock

            val targets = buildTargets(localAddress, networkInterface)
            Logger.i("mDNS unicast bridge started on $localIp (${targets.size} targets)")

            val buffer = ByteArray(9000)
            var lastCaptureAttempt = 0L
            var lastBlast = 0L

            while (running.get()) {
                val now = System.currentTimeMillis()

                if ((airplayResponse == null || raopResponse == null) &&
                    now - lastCaptureAttempt >= CAPTURE_RETRY_MS
                ) {
                    lastCaptureAttempt = now
                    sendQuery(sock, "_airplay._tcp.local")
                    sendQuery(sock, "_raop._tcp.local")
                }

                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    sock.receive(packet)
                    val data = packet.data.copyOf(packet.length)
                    if (data.size >= 12) {
                        val isResponse = (data[2].toInt() and 0x80) != 0
                        if (isResponse) {
                            // 只捕获本机系统 mDNS 的应答，避免把局域网里其他 AirPlay 设备
                            // （例如 Apple TV）的记录当成自己的广播发出去
                            if (packet.address == localAddress) {
                                if (airplayResponse == null && containsAscii(data, "_airplay")) {
                                    airplayResponse = data
                                    Logger.i("mDNS unicast bridge captured _airplay response (${data.size}B)")
                                }
                                if (raopResponse == null && containsAscii(data, "_raop")) {
                                    raopResponse = data
                                    Logger.i("mDNS unicast bridge captured _raop response (${data.size}B)")
                                }
                            }
                        } else if (packet.address != localAddress) {
                            val wantsAirplay = containsAscii(data, "_airplay")
                            val wantsRaop = containsAscii(data, "_raop")
                            if (wantsAirplay || wantsRaop) {
                                if (wantsAirplay) airplayResponse?.let { sendTo(sock, it, packet.address) }
                                if (wantsRaop) raopResponse?.let { sendTo(sock, it, packet.address) }
                                Logger.d("mDNS unicast bridge replied to ${packet.address.hostAddress}")
                            }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // 正常超时：继续执行下面的周期广播
                } catch (e: Exception) {
                    if (running.get()) Logger.w("mDNS unicast bridge receive error (${e.message})")
                }

                if (now - lastBlast >= BLAST_INTERVAL_MS) {
                    lastBlast = now
                    val airplay = airplayResponse
                    val raop = raopResponse
                    if (airplay != null || raop != null) {
                        for (target in targets) {
                            if (!running.get()) break
                            try {
                                airplay?.let { sendTo(sock, it, target) }
                                raop?.let { sendTo(sock, it, target) }
                            } catch (_: Exception) {
                                // 单个目标失败不影响其他主机
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) Logger.e("mDNS unicast bridge failed", e)
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
            socket = null
            Logger.i("mDNS unicast bridge stopped")
        }
    }

    private fun sendQuery(sock: MulticastSocket, name: String) {
        try {
            val out = ByteArrayOutputStream()
            // ID=0, flags=0, QDCOUNT=1
            out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            for (label in name.trimEnd('.').split('.')) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0)
            out.write(byteArrayOf(0, 12, 0, 1)) // PTR / IN
            val bytes = out.toByteArray()
            sock.send(
                DatagramPacket(
                    bytes,
                    bytes.size,
                    InetAddress.getByName(MDNS_ADDR),
                    MDNS_PORT
                )
            )
        } catch (e: Exception) {
            Logger.w("mDNS unicast bridge query failed (${e.message})")
        }
    }

    private fun sendTo(sock: MulticastSocket, data: ByteArray, target: InetAddress) {
        sock.send(DatagramPacket(data, data.size, target, MDNS_PORT))
    }

    private fun containsAscii(data: ByteArray, needle: String): Boolean {
        val pattern = needle.toByteArray(Charsets.US_ASCII)
        if (pattern.isEmpty() || data.size < pattern.size) return false
        outer@ for (i in 0..data.size - pattern.size) {
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun buildTargets(
        localAddress: Inet4Address,
        networkInterface: NetworkInterface
    ): List<InetAddress> {
        // 用网卡自身的掩码；限制在 /24，避免大网段产生过多报文
        val prefix = networkInterface.interfaceAddresses
            .firstOrNull { it.address is Inet4Address && it.address == localAddress }
            ?.networkPrefixLength
            ?.toInt()
            ?.coerceAtLeast(24)
            ?: 24

        val ip = localAddress.address.fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 0xFF) }
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val network = ip and mask
        val broadcast = network or (mask.inv() and 0xFFFFFFFFL)

        val targets = ArrayList<InetAddress>()
        var host = network + 1
        while (host < broadcast && targets.size < MAX_TARGETS) {
            if (host != ip) {
                targets.add(
                    InetAddress.getByAddress(
                        byteArrayOf(
                            ((host ushr 24) and 0xFF).toByte(),
                            ((host ushr 16) and 0xFF).toByte(),
                            ((host ushr 8) and 0xFF).toByte(),
                            (host and 0xFF).toByte()
                        )
                    )
                )
            }
            host++
        }
        return targets
    }
}
