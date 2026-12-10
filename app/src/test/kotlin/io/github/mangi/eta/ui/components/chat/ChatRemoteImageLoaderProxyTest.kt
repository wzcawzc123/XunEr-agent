/*
 * 移植自 FvcJier/Eta_FJ（https://github.com/FvcJier/Eta_FJ）
 * 原作者：FvcJier（基于 Mangi-11/Eta，GPL-3.0）
 * 二改：是你吗薰儿
 */
package io.github.mangi.eta.ui.components.chat

import java.net.InetSocketAddress
import java.net.Proxy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预览取图的代理准入判定。
 *
 * 真机实证（5.10.2）：FlClash 以 tun0 per-network 代理下发 `HttpProxy: [127.0.0.1] 7890`，
 * Android 的 ProxySelector 返回的 InetSocketAddress 是 unresolved（address=null、
 * hostString="127.0.0.1"）。5.10.1 只认主机名 "localhost"，把这类本地回环代理判成远程代理
 * 一票否决，非 Pixiv 缩略图因此全部静默空白（Pixiv 走另一条链路所以正常）。
 */
class ChatRemoteImageLoaderProxyTest {

    private fun unresolved(host: String, port: Int = 7890): Proxy =
        Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))

    private fun resolved(host: String, port: Int = 7890): Proxy =
        Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))

    @Test
    fun `direct connection is always acceptable`() {
        assertTrue(ChatRemoteImageLoader.isAcceptablePreviewProxy(Proxy.NO_PROXY))
    }

    @Test
    fun `unresolved literal loopback ipv4 is accepted`() {
        // 回归：FlClash 实际下发形态，5.10.1 在此返回 false 导致缩略图空白
        assertTrue(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("127.0.0.1")))
        assertTrue(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("127.1.2.3")))
        assertTrue(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("127.255.255.254")))
    }

    @Test
    fun `unresolved localhost hostname is accepted`() {
        assertTrue(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("localhost")))
        assertTrue(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("LocalHost")))
    }

    @Test
    fun `unresolved literal loopback ipv6 is accepted`() {
        assertTrue(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("::1")))
    }

    @Test
    fun `resolved loopback addresses are accepted`() {
        assertTrue(ChatRemoteImageLoader.isAcceptablePreviewProxy(resolved("127.0.0.1")))
        assertTrue(ChatRemoteImageLoader.isAcceptablePreviewProxy(resolved("::1")))
    }

    @Test
    fun `remote proxies are still rejected`() {
        // SSRF 面不变：远程代理仍须拒绝，否则解析会挪到代理侧绕过本地公网 DNS 过滤
        assertFalse(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("10.0.0.5")))
        assertFalse(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("192.168.1.2")))
        assertFalse(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("8.8.8.8")))
        assertFalse(ChatRemoteImageLoader.isAcceptablePreviewProxy(unresolved("proxy.example.com")))
        assertFalse(ChatRemoteImageLoader.isAcceptablePreviewProxy(resolved("192.168.1.2")))
    }

    @Test
    fun `ninety-nine prefix and malformed literals are not loopback`() {
        // 127 前缀但不是 127.0.0.0/8 的写法一律不放行，避免宽松匹配扩大准入面
        assertFalse(ChatRemoteImageLoader.isLoopbackLiteral("127.0.0"))
        assertFalse(ChatRemoteImageLoader.isLoopbackLiteral("127.0.0.1.5"))
        assertFalse(ChatRemoteImageLoader.isLoopbackLiteral("127.0.0.256"))
        assertFalse(ChatRemoteImageLoader.isLoopbackLiteral("1270.0.0.1"))
        assertFalse(ChatRemoteImageLoader.isLoopbackLiteral("128.0.0.1"))
        assertFalse(ChatRemoteImageLoader.isLoopbackLiteral("::2"))
        assertFalse(ChatRemoteImageLoader.isLoopbackLiteral(""))
    }
}
