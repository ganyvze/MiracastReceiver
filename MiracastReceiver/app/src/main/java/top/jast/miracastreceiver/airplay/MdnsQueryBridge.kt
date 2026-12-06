package top.jast.miracastreceiver.airplay

import android.content.Context
import android.net.wifi.WifiManager
import top.jast.miracastreceiver.util.ApLat
import top.jast.miracastreceiver.util.Logger
import top.jast.miracastreceiver.utils.NetworkUtils
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * mDNS 查询桥。
 *
 * 背景：部分 Android TV（实测 Sony BRAVIA / MediaTek）的 Wi-Fi 固件/光猫会吞掉
 * 发往 224.0.0.251:5353 的组播查询，系统 NsdManager 的 mDNS 响应器和普通 App
 * 都收不到，但本机组播回环和单播查询正常。表现为 AirPlay 发送端搜不到本机，
 * 而直接单播查询电视 IP:5353 却有应答。
 *
 * 做法：
 * 1. 本类绑定 5353 并加入 224.0.0.251（持有 MulticastLock），抓取系统 mDNS 已经
 *    生成好的应答报文（实例名、TXT、SRV、A 记录与正常广播完全一致，不需要自己造记录）；
 * 2. 收到外部查询时把应答原样发回：组播查询回组播并补发单播，legacy/QU 查询直接单播；
 * 3. 由于上面的查询在部分网络根本到不了本机，额外做兜底推送：
 *    - 每 1 秒把应答广播到本网段。iOS 的 mDNSResponder 只在“自己刚发过带 QU 位的
 *      查询”后的 2 秒窗口内接受广播/单播应答，3 秒一次的广播会错过窗口；
 *    - 每 1 秒单播给发现到的 mDNS 主机和本次运行见过的主机，同样是为了落在
 *      iOS 的 2 秒接受窗口内；
 *    - 每 10 秒用临时端口向广播地址发一次 _services._dns-sd._udp.local 查询，
 *      收集单播回复的主机地址（光猫会丢弃 Wi-Fi 客户端之间的组播，但广播查询
 *      仍能到达，iPad/iPhone 会正常单播回复）。
 *
 * 系统 mDNS 仍负责服务注册和名称冲突处理，本类只补偿“查询收不到”这一环。
 */
internal class MdnsQueryBridge(
    private val context: Context,
    private val serviceTypes: List<String>,
) {

    companion object {
        private const val GROUP_ADDRESS = "224.0.0.251"
        private const val GROUP_ADDRESS_V6 = "ff02::fb"
        private const val MDNS_PORT = 5353

        /** 抓取系统应答的重试间隔。 */
        private const val CAPTURE_RETRY_MS = 2_000L

        /** 重新广播已抓取应答的周期，帮助发送端刷新缓存。 */
        private const val ANNOUNCE_INTERVAL_MS = 60_000L

        /** 检测本机 IPv4 变化的周期（Wi-Fi 重连 / 网线切换后需要重新绑定）。 */
        private const val ADDRESS_CHECK_MS = 3_000L

        /**
         * 兜底广播周期：光猫/路由器会丢弃 Wi-Fi 客户端之间的 5353 组播，
         * 但允许电视主动发广播帧。iOS 只在发送 QU 查询后的 2 秒窗口内接受
         * 广播应答，因此必须保持 1 秒级频率，3 秒会错过窗口。
         */
        private const val BROADCAST_INTERVAL_MS = 1_000L

        /**
         * 单播兜底周期：对已发现的主机直接单播应答，绕过丢弃组播的 Wi-Fi 固件。
         * 同样用 1 秒频率保证落在 iOS 的 QU 接受窗口内。
         */
        private const val UNICAST_BLAST_INTERVAL_MS = 1_000L
        private const val UNICAST_TARGET_REFRESH_MS = 5_000L

        /**
         * 主机发现：光猫可能丢弃 Wi-Fi 客户端之间的组播，但广播查询仍可达。
         * 用临时端口向广播地址发 PTR 查询，iOS/Android 的 mDNS 响应器会单播
         * 回复，从而拿到发送端 IP，后续就能持续单播推送应答。
         */
        private const val DISCOVERY_INTERVAL_MS = 10_000L
        private const val DISCOVERY_WINDOW_MS = 1_500L
        private const val DISCOVERY_QUERY_TYPE = "_services._dns-sd._udp.local"

        private const val SOCKET_TIMEOUT_MS = 500

        /** A/AAAA 记录的 TTL（秒）。系统默认 120 秒，过期后发送端会重新解析。 */
        private const val ADDRESS_TTL = 4500
    }

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    /** 广播查询发现到的 mDNS 主机（iPad/iPhone/PC 等），用于 1 秒级单播兜底。 */
    private val discoveredHosts = ConcurrentHashMap.newKeySet<String>()

    private var discoveryWorker: Thread? = null

    @Volatile
    private var discoverySocket: DatagramSocket? = null

    @Volatile
    private var socket: MulticastSocket? = null

    /** IPv6 mDNS socket（ff02::fb）。部分发送端只用 IPv6 解析，必须单独加入该组。 */
    private var v6Worker: Thread? = null

    @Volatile
    private var socketV6: MulticastSocket? = null

    /** 本机 IPv6 地址（去掉 scope 后缀），用于过滤自己发出的组播查询。 */
    @Volatile
    private var localV6Addresses: Set<String> = emptySet()

    /** 已抓取的系统应答，主线程写入，IPv6 线程读取。 */
    private val captured = ConcurrentHashMap<String, ByteArray>()

    private var multicastLock: WifiManager.MulticastLock? = null

    // Android 10+ 的 SELinux 通常禁止普通 App 读取 /proc/net/arp，失败一次后就不再尝试
    private var arpReadable = true

    fun start() {
        if (!running.compareAndSet(false, true)) return
        acquireMulticastLock()
        worker = Thread({ runLoop() }, "airplay-mdns-bridge").apply {
            isDaemon = true
            start()
        }
        discoveryWorker = Thread({ discoveryLoop() }, "airplay-mdns-discover").apply {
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
            socketV6?.close()
        } catch (_: Exception) {
        }
        socketV6 = null
        try {
            discoverySocket?.close()
        } catch (_: Exception) {
        }
        discoverySocket = null
        try {
            worker?.join(1_000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        worker = null
        try {
            v6Worker?.join(1_000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        v6Worker = null
        try {
            discoveryWorker?.join(1_000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        discoveryWorker = null
        captured.clear()
        discoveredHosts.clear()
        try {
            multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            multicastLock = wifi.createMulticastLock("airplay-mdns-bridge").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Logger.w("mDNS bridge: multicast lock unavailable (${e.message})")
        }
    }

    private fun runLoop() {
        val normalizedTypes = serviceTypes.map { normalizeServiceType(it) }.distinct()
        var localIp: String? = null
        var activeSocket: MulticastSocket? = null
        var lastAddressCheck = 0L
        var lastCaptureAttempt = 0L
        var lastAnnounce = 0L
        var lastBroadcast = 0L
        var lastBlast = 0L
        var lastTargetRefresh = 0L
        var unicastTargets: List<InetAddress> = emptyList()
        var broadcastAddress: InetAddress? = null
        val knownPeers = mutableSetOf<String>()

        try {
            while (running.get()) {
                val now = System.currentTimeMillis()

                if (now - lastAddressCheck >= ADDRESS_CHECK_MS) {
                    lastAddressCheck = now
                    val ip = NetworkUtils.getLocalIpAddress(context)
                    if (ip != localIp || activeSocket == null) {
                        closeQuietly(activeSocket)
                        activeSocket = null
                        closeV6()
                        captured.clear()
                        unicastTargets = emptyList()
                        lastTargetRefresh = 0L
                        broadcastAddress = null
                        lastBroadcast = 0L
                        knownPeers.clear()
                        discoveredHosts.clear()
                        localIp = ip
                        if (ip != null) {
                            activeSocket = openSocket(ip)
                            broadcastAddress = subnetBroadcast(ip, activeSocket?.networkInterface)
                            Logger.i("mDNS bridge broadcast address: $broadcastAddress")
                            activeSocket?.networkInterface?.let { startV6(it, normalizedTypes) }
                        }
                        if (activeSocket == null) {
                            Logger.w("mDNS bridge: no usable IPv4 yet (ip=$ip)")
                        } else {
                            Logger.i("mDNS bridge listening on $ip:5353 for $normalizedTypes")
                        }
                    }
                }

                val sock = activeSocket
                val ip = localIp
                if (sock == null || ip == null) {
                    sleepQuietly(300)
                    continue
                }

                if (captured.size < normalizedTypes.size && now - lastCaptureAttempt >= CAPTURE_RETRY_MS) {
                    lastCaptureAttempt = now
                    for (type in normalizedTypes) {
                        if (!captured.containsKey(type)) sendQuery(sock, type)
                    }
                }

                try {
                    val packet = DatagramPacket(ByteArray(9000), 9000)
                    sock.receive(packet)
                    val data = packet.data.copyOf(packet.length)
                    if (data.size < 12) continue

                    val isResponse = (data[2].toInt() and 0x80) != 0
                    val fromSelf = packet.address.hostAddress == ip
                    if (!fromSelf && packet.address is Inet4Address && !packet.address.isMulticastAddress) {
                        // 记录局域网内见过的设备，作为单播兜底的目标
                        if (packet.address.isSiteLocalAddress || packet.address.isLinkLocalAddress) {
                            packet.address.hostAddress?.let { knownPeers.add(it) }
                        }
                    }
                    if (isResponse) {
                        // 只抓取本机系统 mDNS 生成的应答，避免把局域网内其他设备的记录当成自己的
                        if (fromSelf) {
                            val type = normalizedTypes.firstOrNull {
                                captured[it] == null && containsService(data, it.substringBefore('.'))
                            }
                            if (type != null) {
                                captured[type] = extendAddressTtl(data)
                                ApLat.mark("MDNS_CAPTURE", "type=$type size=${data.size}")
                                Logger.i("mDNS bridge captured $type response (${data.size}B)")
                                if (captured.size >= normalizedTypes.size) {
                                    lastAnnounce = System.currentTimeMillis()
                                    lastBlast = 0L
                                    lastBroadcast = 0L
                                    announce(sock, captured)
                                }
                            }
                        }
                        continue
                    }
                    if (fromSelf) continue

                    val questions = parseQuestions(data)
                    if (questions.isEmpty()) continue
                    ApLat.mark("MDNS_Q", "from=${packet.address.hostAddress}:${packet.port} questions=$questions")
                    if (packet.port != MDNS_PORT) {
                        // 源端口不是 5353：legacy 单播查询，按原端口单播回复
                        for ((name, qu) in questions) {
                            val type = normalizedTypes.firstOrNull { matchesService(name, it) } ?: continue
                            captured[type]?.let {
                                sendTo(sock, it, packet.address, packet.port)
                                ApLat.mark("MDNS_REPLY", "legacy -> ${packet.address.hostAddress}:${packet.port} $type")
                                Logger.i("mDNS bridge replied (legacy unicast) to ${packet.address.hostAddress}:${packet.port} for $type")
                            }
                        }
                        continue
                    }

                    val wantsMulticast = questions.none { it.second }
                    var replied = false
                    for ((name, _) in questions) {
                        val type = normalizedTypes.firstOrNull { matchesService(name, it) } ?: continue
                        val response = captured[type] ?: continue
                        // 单播兜底：即使电视到发送端的组播被路由器丢弃也能工作
                        try {
                            sendTo(sock, response, packet.address, MDNS_PORT)
                            ApLat.mark("MDNS_REPLY", "unicast -> ${packet.address.hostAddress}:5353 $type")
                            Logger.i("mDNS bridge replied to ${packet.address.hostAddress}:${packet.port} for $type")
                            replied = true
                        } catch (e: Exception) {
                            Logger.w("mDNS bridge unicast reply failed (${e.message})")
                        }
                    }
                    if (replied && wantsMulticast) {
                        for ((name, _) in questions) {
                            val type = normalizedTypes.firstOrNull { matchesService(name, it) } ?: continue
                            captured[type]?.let {
                                try {
                                    sendToGroup(sock, it)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // 正常超时：继续检查地址与抓取状态
                } catch (e: Exception) {
                    if (running.get()) Logger.w("mDNS bridge receive error (${e.message})")
                }

                if (captured.size >= normalizedTypes.size) {
                    // 用接收后的新时间，避免 500ms 超时把 1 秒广播拖成 1.5 秒
                    val fireNow = System.currentTimeMillis()
                    // 兜底推送：标准 mDNS 组播 + 子网广播。
                    // 只发 255.255.255.255 时 iOS 的 mDNSResponder 会因目的地址不符合
                    // RFC 6762 而丢弃，导致 AirPlay 点击后重新解析超时（约 5 秒）。
                    val broadcast = broadcastAddress
                    if (fireNow - lastBroadcast >= BROADCAST_INTERVAL_MS) {
                        lastBroadcast = fireNow
                        for (response in captured.values) {
                            try {
                                sendToGroup(sock, response)
                            } catch (_: Exception) {
                            }
                            if (broadcast != null) {
                                try {
                                    sendTo(sock, response, broadcast, MDNS_PORT)
                                } catch (_: Exception) {
                                }
                            }
                        }
                        ApLat.mark("MDNS_BLAST", "group+broadcast types=${captured.keys}")
                    }

                    if (fireNow - lastTargetRefresh >= UNICAST_TARGET_REFRESH_MS) {
                        lastTargetRefresh = fireNow
                        unicastTargets = buildUnicastTargets(ip, sock.networkInterface, knownPeers)
                        Logger.i("mDNS bridge unicast targets: ${unicastTargets.size}")
                    }
                    if (unicastTargets.isNotEmpty() && fireNow - lastBlast >= UNICAST_BLAST_INTERVAL_MS) {
                        lastBlast = fireNow
                        var sent = 0
                        for (target in unicastTargets) {
                            for (response in captured.values) {
                                try {
                                    sendTo(sock, response, target, MDNS_PORT)
                                    sent++
                                } catch (_: Exception) {
                                }
                            }
                        }
                        Logger.d("mDNS bridge unicast blast: $sent packets to ${unicastTargets.size} hosts")
                    }

                    if (fireNow - lastAnnounce >= ANNOUNCE_INTERVAL_MS) {
                        lastAnnounce = fireNow
                        announce(sock, captured)
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) Logger.e("mDNS bridge failed", e)
        } finally {
            closeQuietly(activeSocket)
            closeV6()
            socket = null
            Logger.i("mDNS bridge stopped")
        }
    }

    /**
     * 广播主机发现线程。
     *
     * 光猫通常会丢弃 Wi-Fi 客户端之间的 5353 组播，但广播查询仍能到达，
     * iPad/iPhone 的 mDNS 响应器收到 legacy 广播查询后会单播回复。
     * 这里用临时端口发送查询并收集回复源地址，作为 1 秒级单播兜底的目标。
     */
    private fun discoveryLoop() {
        while (running.get()) {
            var sock: DatagramSocket? = null
            try {
                val localIp = NetworkUtils.getLocalIpAddress(context)
                if (localIp != null) {
                    val local = InetAddress.getByName(localIp) as? Inet4Address
                    val network = local?.let { runCatching { NetworkInterface.getByInetAddress(it) }.getOrNull() }
                    val broadcast = subnetBroadcast(localIp, network)
                    if (broadcast != null) {
                        val ds = DatagramSocket()
                        sock = ds
                        discoverySocket = ds
                        ds.broadcast = true
                        ds.soTimeout = 200
                        val query = buildQuery(DISCOVERY_QUERY_TYPE, id = 0x6D64)
                        repeat(2) {
                            try {
                                ds.send(DatagramPacket(query, query.size, broadcast, MDNS_PORT))
                            } catch (_: Exception) {
                            }
                            sleepQuietly(100)
                        }
                        val deadline = System.currentTimeMillis() + DISCOVERY_WINDOW_MS
                        while (running.get() && System.currentTimeMillis() < deadline) {
                            val packet = DatagramPacket(ByteArray(2048), 2048)
                            try {
                                ds.receive(packet)
                            } catch (_: SocketTimeoutException) {
                                continue
                            } catch (_: Exception) {
                                break
                            }
                            val data = packet.data
                            if (packet.length < 12 || (data[2].toInt() and 0x80) == 0) continue
                            val address = packet.address
                            if (address !is Inet4Address || address.isMulticastAddress) continue
                            val host = address.hostAddress ?: continue
                            if (host == localIp) continue
                            if (!address.isSiteLocalAddress && !address.isLinkLocalAddress) continue
                            if (discoveredHosts.add(host)) {
                                Logger.i("mDNS bridge discovered host $host")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) Logger.w("mDNS bridge discovery error (${e.message})")
            } finally {
                try {
                    sock?.close()
                } catch (_: Exception) {
                }
                if (discoverySocket === sock) discoverySocket = null
            }
            sleepQuietly(DISCOVERY_INTERVAL_MS)
        }
    }

    private fun openSocket(localIp: String): MulticastSocket? {
        var sock: MulticastSocket? = null
        return try {
            val address = InetAddress.getByName(localIp) as? Inet4Address ?: return null
            val network = NetworkInterface.getByInetAddress(address) ?: return null
            sock = MulticastSocket(null)
            sock.reuseAddress = true
            sock.broadcast = true
            sock.bind(InetSocketAddress(MDNS_PORT))
            sock.networkInterface = network
            sock.timeToLive = 255
            sock.soTimeout = SOCKET_TIMEOUT_MS
            sock.joinGroup(InetSocketAddress(InetAddress.getByName(GROUP_ADDRESS), MDNS_PORT), network)
            socket = sock
            sock
        } catch (e: Exception) {
            Logger.w("mDNS bridge: cannot open 5353 socket (${e.message})")
            closeQuietly(sock)
            null
        }
    }

    // ─── IPv6 mDNS ───────────────────────────────────────────────────────────

    /**
     * 打开第二个 socket 并加入 IPv6 mDNS 组 ff02::fb。
     *
     * AirPlay 发送端（尤其 iOS）在 IPv6 可用时会向 IPv6 组发查询；只加入
     * 224.0.0.251 会漏掉这些查询，表现为“设备可见但点击后等待约 5 秒”。
     * 失败时只降级到 IPv4，不影响原有功能。
     */
    private fun startV6(network: NetworkInterface, normalizedTypes: List<String>) {
        val sock = openSocketV6(network) ?: return
        v6Worker = Thread({ runV6Loop(sock, normalizedTypes) }, "airplay-mdns-bridge-v6").apply {
            isDaemon = true
            start()
        }
    }

    private fun openSocketV6(network: NetworkInterface): MulticastSocket? {
        var sock: MulticastSocket? = null
        return try {
            val group = InetAddress.getByName(GROUP_ADDRESS_V6)
            if (group !is Inet6Address) return null
            localV6Addresses = network.interfaceAddresses
                .map { it.address }
                .filterIsInstance<Inet6Address>()
                .map { stripScope(it.hostAddress) }
                .toSet()
            sock = MulticastSocket(null)
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(MDNS_PORT))
            sock.networkInterface = network
            sock.timeToLive = 255
            sock.soTimeout = SOCKET_TIMEOUT_MS
            sock.joinGroup(InetSocketAddress(group, MDNS_PORT), network)
            socketV6 = sock
            Logger.i("mDNS bridge joined IPv6 group $GROUP_ADDRESS_V6 on ${network.name}")
            sock
        } catch (e: Exception) {
            Logger.w("mDNS bridge: no IPv6 mDNS socket (${e.message})")
            try {
                sock?.close()
            } catch (_: Exception) {
            }
            null
        }
    }

    private fun runV6Loop(sock: MulticastSocket, normalizedTypes: List<String>) {
        val group = InetAddress.getByName(GROUP_ADDRESS_V6)
        var lastBlast = 0L
        while (running.get()) {
            val now = System.currentTimeMillis()
            if (captured.isNotEmpty() && now - lastBlast >= BROADCAST_INTERVAL_MS) {
                lastBlast = now
                for (response in captured.values) {
                    try {
                        sock.send(DatagramPacket(response, response.size, group, MDNS_PORT))
                    } catch (_: Exception) {
                    }
                }
                ApLat.mark("MDNS_BLAST6", "group types=${captured.keys}")
            }
            try {
                val packet = DatagramPacket(ByteArray(9000), 9000)
                sock.receive(packet)
                val data = packet.data.copyOf(packet.length)
                if (data.size < 12) continue
                if ((data[2].toInt() and 0x80) != 0) continue
                val source = packet.address
                if (source is Inet6Address && stripScope(source.hostAddress) in localV6Addresses) continue
                val questions = parseQuestions(data)
                if (questions.isEmpty()) continue
                ApLat.mark("MDNS_Q6", "from=${source.hostAddress}:${packet.port} questions=$questions")
                var replied = false
                for ((name, _) in questions) {
                    val type = normalizedTypes.firstOrNull { matchesService(name, it) } ?: continue
                    val response = captured[type] ?: continue
                    try {
                        sock.send(DatagramPacket(response, response.size, source, packet.port))
                        replied = true
                    } catch (_: Exception) {
                    }
                }
                if (replied) {
                    for (response in captured.values) {
                        try {
                            sock.send(DatagramPacket(response, response.size, group, MDNS_PORT))
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                if (running.get()) Logger.w("mDNS bridge IPv6 loop error (${e.message})")
            }
        }
    }

    private fun closeV6() {
        try {
            socketV6?.close()
        } catch (_: Exception) {
        }
        socketV6 = null
        try {
            v6Worker?.join(200)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        v6Worker = null
        localV6Addresses = emptySet()
    }

    private fun stripScope(address: String?): String = (address ?: "").substringBefore('%')

    /** 归一化服务类型：去掉结尾的点与 `.local`，统一小写。 */
    private fun normalizeServiceType(name: String): String =
        name.trimEnd('.').lowercase().removeSuffix(".local")

    /**
     * mDNS 查询的 QNAME 可能是服务类型本身（`_airplay._tcp.local`），
     * 也可能是某个实例（`BRAVIA 7._airplay._tcp.local`），两种都要应答。
     */
    private fun matchesService(question: String, normalizedType: String): Boolean {
        val q = normalizeServiceType(question)
        return q == normalizedType || q.endsWith(".$normalizedType")
    }

    /**
     * 把 A/AAAA 记录的 TTL 从系统默认的 120 秒延长到 4500 秒。
     *
     * 本机 Wi-Fi 固件丢弃入站 5353 组播查询，发送端（iOS）在地址记录过期后
     * 点击投屏会重新解析，解析要等约 5 秒超时才回退缓存。延长地址记录的 TTL
     * 可以让发送端在常见操作间隔内始终命中缓存，直接建连。
     */
    private fun extendAddressTtl(data: ByteArray): ByteArray {
        val copy = data.copyOf()
        return try {
            val questions = u16(copy, 4)
            val records = u16(copy, 6) + u16(copy, 8) + u16(copy, 10)
            var position = 12
            repeat(questions) {
                val (_, next) = readName(copy, position)
                position = next + 4
            }
            repeat(records) {
                val (_, next) = readName(copy, position)
                if (next + 10 > copy.size) return copy
                val type = u16(copy, next)
                val rdataLength = u16(copy, next + 8)
                if (type == 1 || type == 28) {
                    copy[next + 4] = 0
                    copy[next + 5] = 0
                    copy[next + 6] = ((ADDRESS_TTL ushr 8) and 0xFF).toByte()
                    copy[next + 7] = (ADDRESS_TTL and 0xFF).toByte()
                }
                position = next + 10 + rdataLength
            }
            copy
        } catch (_: Exception) {
            copy
        }
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        if (offset + 1 < data.size) {
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        } else {
            0
        }

    /**
     * 单播兜底只发给确定在线的主机：ARP 表 + 本次运行见过的设备 + 网关。
     * 不扫描整个网段，否则向大量离线 IP 发包会触发持续的 ARP 广播。
     */
    private fun buildUnicastTargets(
        localIp: String,
        network: NetworkInterface?,
        knownPeers: Set<String>,
    ): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        targets.addAll(readArpTargets(localIp, network?.name))
        for (peer in discoveredHosts.toList()) {
            runCatching { InetAddress.getByName(peer) }.getOrNull()?.let { targets.add(it) }
        }
        for (peer in knownPeers) {
            runCatching { InetAddress.getByName(peer) }.getOrNull()?.let { targets.add(it) }
        }
        gatewayAddress(localIp, network)?.let { targets.add(it) }
        targets.removeAll { it.hostAddress == localIp }
        return targets.toList()
    }

    private fun readArpTargets(localIp: String, device: String?): List<InetAddress> {
        if (!arpReadable) return emptyList()
        return try {
            val file = File("/proc/net/arp")
            if (!file.canRead()) {
                arpReadable = false
                return emptyList()
            }
            val result = ArrayList<InetAddress>()
            file.forEachLine { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 6 || parts[0] == "IP") return@forEachLine
                if (device != null && parts[5] != device) return@forEachLine
                val flags = parts[2].removePrefix("0x").toIntOrNull(16) ?: 0
                if (flags and 0x2 == 0) return@forEachLine
                if (parts[3] == "00:00:00:00:00:00" || parts[0] == localIp) return@forEachLine
                runCatching { InetAddress.getByName(parts[0]) }.getOrNull()?.let { result.add(it) }
            }
            result
        } catch (e: Exception) {
            arpReadable = false
            Logger.w("mDNS bridge: cannot read ARP table (${e.message})")
            emptyList()
        }
    }

    /** 本网段广播地址，用于绕开 Wi-Fi 固件对 5353 组播的吞噬。 */
    private fun subnetBroadcast(localIp: String, network: NetworkInterface?): InetAddress? {
        val local = ipv4ToLong(localIp) ?: return null
        val mask = subnetMask(localIp, network) ?: return null
        return ipv4FromLong((local and mask) or (mask.inv() and 0xFFFFFFFFL))
    }

    /** 常规家庭网络里网关是网段第一个可用地址，用于单播兜底。 */
    private fun gatewayAddress(localIp: String, network: NetworkInterface?): InetAddress? {
        val local = ipv4ToLong(localIp) ?: return null
        val mask = subnetMask(localIp, network) ?: return null
        val gateway = (local and mask) + 1
        if (gateway == local) return null
        return ipv4FromLong(gateway)
    }

    private fun subnetMask(localIp: String, network: NetworkInterface?): Long? {
        if (ipv4ToLong(localIp) == null) return null
        val prefix = network?.interfaceAddresses
            ?.firstOrNull { it.address is Inet4Address && it.address.hostAddress == localIp }
            ?.networkPrefixLength?.toInt() ?: 24
        val effectivePrefix = prefix.coerceIn(24, 30)
        return (0xFFFFFFFFL shl (32 - effectivePrefix)) and 0xFFFFFFFFL
    }

    private fun ipv4FromLong(value: Long): InetAddress? = runCatching {
        InetAddress.getByAddress(
            byteArrayOf(
                ((value ushr 24) and 0xFF).toByte(),
                ((value ushr 16) and 0xFF).toByte(),
                ((value ushr 8) and 0xFF).toByte(),
                (value and 0xFF).toByte(),
            )
        )
    }.getOrNull()

    private fun ipv4ToLong(ip: String): Long? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            val byte = part.toIntOrNull() ?: return null
            if (byte !in 0..255) return null
            value = (value shl 8) or byte.toLong()
        }
        return value
    }

    private fun announce(sock: MulticastSocket, captured: Map<String, ByteArray>) {
        for (response in captured.values) {
            try {
                sendToGroup(sock, response)
            } catch (_: Exception) {
            }
        }
    }

    /** 向本机组播回环发查询：系统 mDNS 应答会被同端口的本 socket 收到。 */
    private fun sendQuery(sock: MulticastSocket, type: String) {
        try {
            val bytes = buildQuery("$type.local")
            sock.send(
                DatagramPacket(
                    bytes,
                    bytes.size,
                    InetAddress.getByName(GROUP_ADDRESS),
                    MDNS_PORT,
                )
            )
        } catch (e: Exception) {
            Logger.w("mDNS bridge query failed (${e.message})")
        }
    }

    /**
     * 构造 PTR 查询。抓取系统应答时 id 用 0（标准 mDNS）；
     * 广播发现必须用非 0 id，让响应器按 legacy 单播查询回包。
     */
    private fun buildQuery(type: String, id: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(
            byteArrayOf(
                (id ushr 8).toByte(), (id and 0xFF).toByte(),
                0, 0,
                0, 1,
                0, 0, 0, 0, 0, 0,
            )
        )
        for (label in type.split('.')) {
            if (label.isEmpty()) continue
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        out.write(byteArrayOf(0, 12, 0, 1)) // PTR / IN
        return out.toByteArray()
    }

    private fun sendToGroup(sock: MulticastSocket, data: ByteArray) {
        sock.send(
            DatagramPacket(
                data,
                data.size,
                InetAddress.getByName(GROUP_ADDRESS),
                MDNS_PORT,
            )
        )
    }

    private fun sendTo(sock: MulticastSocket, data: ByteArray, target: InetAddress, port: Int) {
        sock.send(DatagramPacket(data, data.size, target, port))
    }

    /** 解析 DNS 查询的 Question 段，返回 (小写域名, QU 位)。 */
    private fun parseQuestions(data: ByteArray): List<Pair<String, Boolean>> {
        return try {
            val count = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
            if (count <= 0 || count > 32) return emptyList()
            var position = 12
            val result = ArrayList<Pair<String, Boolean>>(count)
            repeat(count) {
                val (name, next) = readName(data, position)
                if (next + 4 > data.size) return result
                val qclass = ((data[next + 2].toInt() and 0xFF) shl 8) or (data[next + 3].toInt() and 0xFF)
                result.add(name.lowercase() to (qclass and 0x8000 != 0))
                position = next + 4
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 读取（可能带压缩指针的）DNS 名称，返回名称与名称之后的偏移。 */
    private fun readName(data: ByteArray, start: Int): Pair<String, Int> {
        val out = StringBuilder()
        var position = start
        var end = -1
        var jumps = 0
        while (position < data.size) {
            val length = data[position].toInt() and 0xFF
            if (length == 0) {
                if (end < 0) end = position + 1
                break
            }
            if (length and 0xC0 == 0xC0) {
                if (position + 1 >= data.size) break
                // 原始（未压缩）区域在这里结束；不能更早记录，因为普通标签后面
                // 还可能跟压缩指针（如 "Android_xxx" + 指向 "local" 的指针）。
                if (end < 0) end = position + 2
                val pointer = ((length and 0x3F) shl 8) or (data[position + 1].toInt() and 0xFF)
                jumps++
                if (jumps > 8 || pointer >= data.size) break
                position = pointer
                continue
            }
            if (position + 1 + length > data.size) break
            if (out.isNotEmpty()) out.append('.')
            out.append(String(data, position + 1, length, Charsets.UTF_8))
            position += 1 + length
        }
        if (end < 0) end = position
        return out.toString().trimEnd('.') to end
    }

    private fun containsService(data: ByteArray, type: String): Boolean {
        val pattern = type.toByteArray(Charsets.UTF_8)
        if (pattern.isEmpty() || data.size < pattern.size) return false
        outer@ for (i in 0..data.size - pattern.size) {
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun closeQuietly(sock: MulticastSocket?) {
        try {
            sock?.close()
        } catch (_: Exception) {
        }
    }

    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
