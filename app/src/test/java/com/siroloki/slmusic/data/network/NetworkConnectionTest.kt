package com.siroloki.slmusic.data.network

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException

class NetworkConnectionTest {
    private val v4a = InetAddress.getByName("192.0.2.1")
    private val v4b = InetAddress.getByName("192.0.2.2")
    private val v6a = InetAddress.getByName("64:ff9b::c000:201")
    private val v6b = InetAddress.getByName("2001:db8::1")

    @Test fun ipv4FirstWithStableOrderAndStopsOnSuccess() {
        val attempted = mutableListOf<InetAddress>()
        val result = NetworkConnection.tryAddresses("fixture", 445, "SMB",
            resolver = { arrayOf(v6a, v4a, v6b, v4b) }) {
            attempted.add(it)
            if (it != v6a) throw IOException("unreachable")
            "connected"
        }
        assertEquals("connected", result)
        assertEquals(listOf(v4a, v4b, v6a), attempted)
    }

    @Test fun allFailuresKeepEveryAddressAndNestedCause() {
        val error = assertThrows(IOException::class.java) {
            NetworkConnection.tryAddresses("fixture", 21, "FTP", resolver = { arrayOf(v6a, v4a) }) {
                throw IOException("데이터 연결 실패", IOException("refused ${it.hostAddress}"))
            }
        }
        val message = error.message.orEmpty()
        assertTrue(message, message.contains("192.0.2.1:21"))
        assertTrue(message, message.contains("[${v6a.hostAddress}]:21"))
        assertTrue(message, message.contains("데이터 연결 실패"))
        assertTrue(message, message.contains("refused ${v6a.hostAddress}"))
        assertEquals(2, error.suppressed.size)
    }

    @Test fun ipv6OnlyNetworkStillConnects() {
        assertEquals(v6a, NetworkConnection.tryAddresses("fixture", 445, "SMB", resolver = { arrayOf(v6a) }) { it })
    }

    @Test fun smbSessionSetupDenialKeepsLoginHintAndOriginalStatusAtTheEndpoint() {
        val denied = SMBApiException(NtStatus.STATUS_ACCESS_DENIED.value,
            SMB2MessageCommandCode.SMB2_SESSION_SETUP, "fixture", null)
        val error = assertThrows(IOException::class.java) {
            NetworkConnection.tryAddresses("fixture", 445, "SMB", resolver = { arrayOf(v4a) }) {
                throw IOException(SmbClientHelper.reason(denied), denied)
            }
        }
        val message = error.message.orEmpty()
        assertTrue(message, message.contains("192.0.2.1:445"))
        assertTrue(message, message.contains("로그인 거부 (계정 또는 서버 보안 정책·암호화 요구 확인)"))
        assertSame(denied, error.suppressed.single().cause?.cause)
    }

    @Test fun dnsFailureIsDistinctFromConnectionFailure() {
        val error = assertThrows(IOException::class.java) {
            NetworkConnection.tryAddresses("fixture", 445, "SMB", resolver = { throw UnknownHostException("no records") }) { it }
        }
        assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("DNS"))
        assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("no records"))
    }

    private fun server(internal: String, external: String) = com.siroloki.slmusic.data.model.ServerEntity(
        name = "s", type = com.siroloki.slmusic.data.model.ServerType.FTP, host = external, port = 21, internalHost = internal)

    @Test fun internalHostIsTriedFirstWithShortTimeoutThenExternal() {
        val attempts = mutableListOf<Pair<InetAddress, Int>>()
        val result = NetworkConnection.tryServer(server("192.0.2.1", "192.0.2.2"), 21, "FTP",
            resolver = { arrayOf(InetAddress.getByName(it)) }) { address, timeout ->
            attempts.add(address to timeout)
            if (address == v4a) throw IOException("lan unreachable")
            "external"
        }
        assertEquals("external", result)
        assertEquals(listOf(v4a to NetworkConnection.INTERNAL_TIMEOUT_MS, v4b to NetworkConnection.TIMEOUT_MS), attempts)
    }

    @Test fun recentlyFailedInternalHostIsTriedLastThenRecovers() {
        val s = server("192.0.2.11", "192.0.2.12")
        var clock = 1_000_000L
        val order = mutableListOf<String>()
        fun attempt(internalWorks: Boolean) = runCatching {
            NetworkConnection.tryServer(s, 21, "FTP", resolver = { arrayOf(InetAddress.getByName(it)) }, now = { clock }) { address, _ ->
                order.add(address.hostAddress!!)
                if (address.hostAddress == "192.0.2.11" && !internalWorks) throw IOException("lan down")
                if (address.hostAddress == "192.0.2.12" && internalWorks) throw IOException("hairpin NAT")
                address.hostAddress
            }
        }
        attempt(internalWorks = false)
        order.clear()
        attempt(internalWorks = false)
        assertEquals(listOf("192.0.2.12"), order) // external first while backing off, no 2 s wait
        clock += 121_000L
        order.clear()
        assertEquals("192.0.2.11", attempt(internalWorks = true).getOrNull())
        assertEquals(listOf("192.0.2.11"), order)
    }

    @Test fun sidecarFailureDoesNotReorderVideoHosts() {
        // 2026-11-01: a failed subtitle fetch on the LAN host must not push the next video seek to the external host.
        val s = server("192.0.2.31", "192.0.2.32")
        val order = mutableListOf<String>()
        runCatching {
            NetworkConnection.tryServer(s, 21, "FTP", resolver = { arrayOf(InetAddress.getByName(it)) }, recordFailure = false) { address, _ ->
                throw IOException("421 too many connections ${address.hostAddress}")
            }
        }
        val result = NetworkConnection.tryServer(s, 21, "FTP", resolver = { arrayOf(InetAddress.getByName(it)) }) { address, _ ->
            order.add(address.hostAddress!!)
            address.hostAddress
        }
        assertEquals("192.0.2.31", result)
        assertEquals(listOf("192.0.2.31"), order)
    }

    @Test fun candidatesSkipBlankAndDuplicateHosts() {
        assertEquals(listOf("nas"), NetworkConnection.candidates(server("", "nas")).map { it.host })
        val same = NetworkConnection.candidates(server("NAS", "nas")).single()
        assertEquals("nas" to NetworkConnection.TIMEOUT_MS, same.host to same.connectTimeoutMs)
        val both = NetworkConnection.candidates(server("192.0.2.10", "nas.example.net"))
        assertEquals(listOf("내부 호스트", "외부 호스트"), both.map { it.label })
        // 2026-11-01: WebDAV address fields may carry a scheme prefix; connect to the bare host.
        assertEquals(listOf("music.example.com"), NetworkConnection.candidates(server(" https:// ", "https://music.example.com")).map { it.host })
    }

    @Test fun bothHostsFailingReportsEach() {
        val error = assertThrows(IOException::class.java) {
            NetworkConnection.tryServer(server("192.0.2.21", "192.0.2.22"), 21, "FTP", resolver = { arrayOf(InetAddress.getByName(it)) }) { a, _ ->
                throw IOException("down ${a.hostAddress}")
            }
        }
        assertTrue(error.message!!, error.message!!.contains("내부 호스트 192.0.2.21"))
        assertTrue(error.message!!, error.message!!.contains("외부 호스트 192.0.2.22"))
    }
}
