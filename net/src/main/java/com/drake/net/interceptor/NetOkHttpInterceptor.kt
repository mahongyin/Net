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

package com.drake.net.interceptor

import com.drake.net.NetConfig
import com.drake.net.body.toNetRequestBody
import com.drake.net.body.toNetResponseBody
import com.drake.net.cache.CacheMode
import com.drake.net.cache.ForceCache
import com.drake.net.exception.HttpFailureException
import com.drake.net.exception.NetConnectException
import com.drake.net.exception.NetException
import com.drake.net.exception.NetSocketTimeoutException
import com.drake.net.exception.NetUnknownHostException
import com.drake.net.exception.NoCacheException
import com.drake.net.request.createDownloadResumeInfo
import com.drake.net.request.tagOf
import com.drake.net.response.isRangeResponse
import com.drake.net.tag.NetTag
import okhttp3.CacheControl
import okhttp3.Interceptor
import okhttp3.Response
import java.lang.ref.WeakReference
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Net代理OkHttp的拦截器
 */
object NetOkHttpInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val resumeInfo = request.createDownloadResumeInfo()
        if (resumeInfo != null) {
            request = request.newBuilder().apply {
                tag(NetTag.DownloadResumeInfo::class.java, resumeInfo)
                if (resumeInfo.offset > 0) {
                    addHeader("Range", "bytes=${resumeInfo.offset}-")
                    resumeInfo.validator?.let { addHeader("If-Range", it) }
                }
            }.build()
        }
        val reqBody = request.body?.toNetRequestBody(request.tagOf<NetTag.UploadListeners>())
        val cache = request.tagOf<ForceCache>() ?: NetConfig.forceCache
        val cacheMode = request.tagOf<CacheMode>()
        request = request.newBuilder().apply {
            if (cache != null && cacheMode != null) {
                cacheControl(CacheControl.Builder().noCache().noStore().build())
            }
        }.method(request.method, reqBody).build()

        var response: Response? = null
        try {
            appendRunningCall(chain)
            response = if (cache != null) {
                when (cacheMode) {
                    CacheMode.READ -> cache.get(request) ?: throw NoCacheException(request)
                    CacheMode.READ_THEN_REQUEST -> cache.get(request) ?: chain.proceed(request).run {
                        cache.put(this)
                    }

                    CacheMode.REQUEST_THEN_READ -> try {
                        chain.proceed(request).run {
                            cache.put(this)
                        }
                    } catch (e: Exception) {
                        cache.get(request) ?: throw NoCacheException(request)
                    }

                    CacheMode.WRITE -> chain.proceed(request).run {
                        cache.put(this)
                    }

                    else -> chain.proceed(request)
                }
            } else {
                chain.proceed(request)
            }
            val resumeOffset = if (resumeInfo != null && response.isRangeResponse(resumeInfo.offset)) {
                resumeInfo.offset
            } else 0L
            val respBody = response.body?.toNetResponseBody(
                request.tagOf<NetTag.DownloadListeners>(),
                resumeOffset
            ) {
                removeRunningCall(chain)
            }
            response = response.newBuilder().body(respBody).build()
            return response
        } catch (e: SocketTimeoutException) {
            throw NetSocketTimeoutException(request, e.message, e)
        } catch (e: ConnectException) {
            // ConnectException 的 message 是 "Failed to connect to /ip:port", 丢掉它调用方只能看到 null
            throw NetConnectException(request, e.message ?: e.javaClass.simpleName, e)
        } catch (e: UnknownHostException) {
            throw NetUnknownHostException(request, message = e.message)
        } catch (e: NetException) {
            throw e
        } catch (e: Throwable) {
            // message 必须兜底: 只传 cause 会让 message 为 null, 调用方 catch 到后只能打印
            // "分片上传失败: null"(例如流式 body 读到 EOF), 连异常类型都看不到, 无法定位
            throw HttpFailureException(request, e.message ?: e.javaClass.simpleName, e)
        } finally {
            if (response?.body == null) {
                removeRunningCall(chain)
            }
        }
    }

    /**
     * 将请求添加到请求队列
     */
    private fun appendRunningCall(chain: Interceptor.Chain) {
        NetConfig.runningCalls.add(WeakReference(chain.call()))
    }

    /**
     * 将请求从请求队列移除
     */
    private fun removeRunningCall(chain: Interceptor.Chain) {
        val iterator = NetConfig.runningCalls.iterator()
        while (iterator.hasNext()) {
            val call = iterator.next().get()
            if (call == null) {
                iterator.remove()
                continue
            }
            if (call == chain.call()) {
                iterator.remove()
                return
            }
        }
    }
}