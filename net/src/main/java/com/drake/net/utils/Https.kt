/*
 * MIT License
 *
 * Copyright (c) 2023 劉強東 https://github.com/liangjingkanji
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.drake.net.utils

import com.drake.net.Net
import okhttp3.internal.tls.OkHostnameVerifier
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.*


object Https {

    /**
     * 此类是用于主机名验证的基接口。 在握手期间，如果 URL 的主机名和服务器的标识主机名不匹配，
     * 则验证机制可以回调此接口的实现程序来确定是否应该允许此连接。策略可以是基于证书的或依赖于其他验证方案。
     * 当验证 URL 主机名使用的默认规则失败时使用这些回调。如果主机名是可接受的，则返回 true
     */
    val UnSafeHostnameVerifier = HostnameVerifier { _, _ -> true }

    /**
     * 为了解决客户端不信任服务器数字证书的问题，网络上大部分的解决方案都是让客户端不对证书做任何检查，
     * 这是一种有很大安全漏洞的办法
     */
    val UnSafeTrustManager: X509TrustManager = object : X509TrustManager {
        @Throws(CertificateException::class)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        }

        @Throws(CertificateException::class)
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> {
            return arrayOf()
        }
    }

    /**
     * 委托默认实现 校验主机名
     */
    val VerifyHostnameVerifier = HostnameVerifier { hostname, session ->
        // 使用默认的主机名校验
        //HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
        //okhttp 默认的主机名校验实现，也是严格校验的
        OkHostnameVerifier.verify(hostname, session)
    }

    /**
     * 只校验了 证书链非空检查和有效期检查  【】攻击者只要准备一张未过期、主机名匹配的自签名证书，就可能通过校验。
     * 没有校验证书链签名是否可信；
     * 没有使用系统信任证书库；
     * 没有验证证书是否由可信 CA 签发；
     * 没有做证书钉扎；"具体证书"
     * 没有做吊销状态检查；
     * getAcceptedIssuers() 返回空数组。
     */
    val VerifyTrustManager: X509TrustManager = object : X509TrustManager {

        override fun checkClientTrusted(
            chain: Array<out X509Certificate?>?,
            authType: String?
        ) {
            if (chain.isNullOrEmpty()) {
                throw CertificateException("Certificate chain is empty")
            }
            // 只检查了证书是否过期， 没有验签、没有 chain.build()、没有 check 到 trusted root
            for (cert in chain) {
                cert?.checkValidity()
            }
        }

        override fun checkServerTrusted(
            chain: Array<out X509Certificate?>?,
            authType: String?
        ) {
            if (chain.isNullOrEmpty()) {
                throw CertificateException("Certificate chain is empty")
            }
            // 只检查了证书是否过期， 没有验签、没有 chain.build()、没有 check 到 trusted root
            for (cert in chain) {
                cert?.checkValidity()
            }
        }

        override fun getAcceptedIssuers(): Array<out X509Certificate?> {//白名单？ 空就是不验证，直接信任所有证书
            // 验证链的顶端是否在系统信任库里（getAcceptedIssuers() 还直接返回空数组）
            return arrayOf()
        }
    }
}

internal fun prepareKeyManager(bksFile: InputStream?, password: String?): Array<KeyManager>? {
    try {
        if (bksFile == null || password == null) return null
        val clientKeyStore = KeyStore.getInstance("BKS")
        clientKeyStore.load(bksFile, password.toCharArray())
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(clientKeyStore, password.toCharArray())
        return kmf.keyManagers
    } catch (e: Exception) {
        Net.debug(e)
    }
    return null
}

internal fun prepareTrustManager(vararg certificates: InputStream?): Array<TrustManager>? {
    if (certificates.isEmpty()) return null
    try {
        val certificateFactory = CertificateFactory.getInstance("X.509")
        // 创建一个默认类型的KeyStore，存储我们信任的证书
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
        keyStore.load(null)
        for ((index, certStream) in certificates.withIndex()) {
            val certificateAlias = (index).toString()
            // 证书工厂根据证书文件的流生成证书 cert
            val cert = certificateFactory.generateCertificate(certStream)
            // 将cert作为可信证书放入到keyStore中
            keyStore.setCertificateEntry(certificateAlias, cert)
            try {
                certStream?.close()
            } catch (e: IOException) {
                Net.debug(e)
            }
        }
        // 我们创建一个默认类型的TrustManagerFactory
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        // 用我们之前的keyStore实例初始化TrustManagerFactory，这样tmf就会信任keyStore中的证书
        tmf.init(keyStore)
        // 通过tmf获取TrustManager数组，TrustManager也会信任keyStore中的证书
        return tmf.trustManagers
    } catch (e: Exception) {
        Net.debug(e)
    }
    return null
}

internal fun chooseTrustManager(trustManagers: Array<TrustManager>): X509TrustManager? {
    for (trustManager in trustManagers) {
        if (trustManager is X509TrustManager) {
            return trustManager
        }
    }
    return null
}