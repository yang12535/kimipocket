package com.kimbox.upstreamcompat

import org.junit.Assert.*
import org.junit.Test

class DeviceRouteTest {
    private val port = 17234

    @Test fun localFakeDeviceMatchesWithOrWithoutRcQuery() {
        assertEquals(DeviceNav.LocalFakeDevice("linux-id"), DeviceRoute.classify("http://127.0.0.1:17234/devices/linux-id/", port))
        assertEquals(DeviceNav.LocalFakeDevice("linux-id"), DeviceRoute.classify("http://localhost:17234/devices/linux-id?rc=1", port))
        assertEquals(DeviceNav.LocalFakeDevice("linux-id"), DeviceRoute.classify("http://127.0.0.1:17234/devices/linux-id/?mTab=devices#token=x", port))
    }

    @Test fun rejectsOtherPortsOriginsUserInfoAndInvalidSegments() {
        for (bad in listOf(
            "http://127.0.0.1:9999/devices/linux-id/",
            "http://127.0.0.1/devices/linux-id/",
            "https://127.0.0.1:17234/devices/linux-id/",
            "http://user@127.0.0.1:17234/devices/linux-id/",
            "http://evil.example:17234/devices/linux-id/",
            "http://127.0.0.1:17234/devices/",
            "http://127.0.0.1:17234/devices//",
            "http://127.0.0.1:17234/devices/../",
            "http://127.0.0.1:17234/devices/%2e%2e/",
            "http://127.0.0.1:17234/devices/a%2Fb/",
            "http://127.0.0.1:17234/devices/%0a/",
            "http://127.0.0.1:17234/devices/%ZZ/",
            "http://127.0.0.1:17234/devices/${"x".repeat(129)}/",
            "http://127.0.0.1:17234/api/v1/sessions",
            "http://127.0.0.1:17234/devicesXYZ/id/",
        )) {
            assertNull(bad, DeviceRoute.classify(bad, port))
        }
        assertNull(DeviceRoute.classify("http://127.0.0.1:17234/devices/linux-id/", null))
    }

    @Test fun rejectsDeeperSubroutesAndMalformedUtf8() {
        // 会话/设置等深链有额外路径段，不能截断成 /devices/<id> 后丢掉后缀。
        for (bad in listOf(
            "http://127.0.0.1:17234/devices/linux-id/sessions/s1",
            "http://127.0.0.1:17234/devices/linux-id/sessions/s1/",
            "http://127.0.0.1:17234/devices/linux-id/settings",
            "https://code-rc.kimi.com/devices/abc/sessions/sid1/?rc=1",
            "http://127.0.0.1:17234/devices/linux-id//",
            "http://127.0.0.1:17234/devices/%FF/",
            "http://127.0.0.1:17234/devices/%C3%28/",
            "http://127.0.0.1:17234/devices/%E4%B8/",
            "http://127.0.0.1:17234/devices/%C0%AF/",
        )) {
            assertNull(bad, DeviceRoute.classify(bad, port))
        }
        assertEquals(DeviceNav.LocalFakeDevice("中文 dev"),
            DeviceRoute.classify("http://127.0.0.1:17234/devices/%E4%B8%AD%E6%96%87%20dev/", port))
    }

    @Test fun segmentDecodingNeverTurnsPlusIntoSpace() {
        assertEquals(DeviceNav.LocalFakeDevice("a+b c"), DeviceRoute.classify("http://127.0.0.1:17234/devices/a+b%20c/", port))
        assertEquals("a%2Bb%20c", DeviceRoute.encodeSegment("a+b c"))
    }

    @Test fun officialRcLinksMatchOnlyOfficialHttpsHosts() {
        assertEquals(DeviceNav.OfficialRcDevice("abc", "code-rc.kimi.com"),
            DeviceRoute.classify("https://code-rc.kimi.com/devices/abc/?rc=1&return_origin=http%3A%2F%2F127.0.0.1%3A17234", port))
        assertEquals(DeviceNav.OfficialRcDevice("abc", "code-rc.kimi.ai"),
            DeviceRoute.classify("https://code-rc.kimi.ai/devices/abc/", port))
        assertNull(DeviceRoute.classify("http://code-rc.kimi.com/devices/abc/", port))
        assertNull(DeviceRoute.classify("https://code-rc.kimi.com:8443/devices/abc/", port))
        assertNull(DeviceRoute.classify("https://code-rc.kimi.com.evil.example/devices/abc/", port))
    }

    @Test fun targetOriginAndPageUrlExcludeReturnOriginAndToken() {
        assertEquals("https://code-rc.kimi.ai", DeviceTarget.chooseOrigin(null, null, "global"))
        assertEquals("https://code-rc.kimi.com", DeviceTarget.chooseOrigin(null, null, "mainland-cn"))
        assertNull(DeviceTarget.chooseOrigin(null, null, ""))
        assertNull(DeviceTarget.chooseOrigin("http://127.0.0.1:17234", null, "unknown"))
        assertEquals("https://code-rc.kimi.ai", DeviceTarget.chooseOrigin("https://code-rc.kimi.com/tunnel", "code-rc.kimi.ai", "global"))
        assertEquals("https://code-rc.kimi.com", DeviceTarget.chooseOrigin("https://code-rc.kimi.com/tunnel", null, "global"))
        val url = DeviceTarget.remotePageUrl("https://code-rc.kimi.com", "dev/1")
        assertEquals("https://code-rc.kimi.com/devices/dev%2F1/?rc=1&from=kimi_code_cli", url)
        assertFalse("return_origin" in url)
        assertFalse("token=" in url)
    }

    @Test fun officialRcMobileViewQueryPreservedWhileSensitiveAndMalformedParamsDropped() {
        val url = "https://code-rc.kimi.com/devices/abc/?mView=project&mId=proj%2F1&mTab=files" +
            "&token=secret&return_origin=http%3A%2F%2F127.0.0.1%3A17234#frag"
        val nav = DeviceRoute.classify(url, port)
        assertEquals(DeviceNav.OfficialRcDevice("abc", "code-rc.kimi.com", "mView=project&mId=proj%2F1&mTab=files"), nav)
        nav as DeviceNav.OfficialRcDevice
        val built = DeviceTarget.remotePageUrl("https://code-rc.kimi.com", nav.deviceId, nav.safeQuery)
        assertEquals("https://code-rc.kimi.com/devices/abc/?rc=1&from=kimi_code_cli&mView=project&mId=proj%2F1&mTab=files", built)
        assertFalse("token" in built)
        assertFalse("return_origin" in built)

        // 坏 % 编码、原始等号/引号、超长值被拒绝；重复键只取首个合法值。
        assertEquals("mView=chat", DeviceRoute.sanitizeMobileQuery("mId=%ZZ&mView=a=b&mView=chat&mView=second"))
        assertEquals("mId=ok", DeviceRoute.sanitizeMobileQuery("mId=ok&mId=%"))
        assertEquals("", DeviceRoute.sanitizeMobileQuery("mTab=${"x".repeat(201)}&token=abc"))
        assertEquals("", DeviceRoute.sanitizeMobileQuery(null))
        assertEquals("", DeviceRoute.sanitizeMobileQuery(""))
        // remotePageUrl 内部也会再跑一遍清洗，直接传未过滤字符串不会漏 token/return_origin。
        val direct = DeviceTarget.remotePageUrl("https://code-rc.kimi.ai", "abc", "mView=chat&token=leak&return_origin=http://x")
        assertEquals("https://code-rc.kimi.ai/devices/abc/?rc=1&from=kimi_code_cli&mView=chat", direct)
    }
}
