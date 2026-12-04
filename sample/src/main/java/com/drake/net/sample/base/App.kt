package com.drake.net.sample.base

import android.app.Application
import com.chuckerteam.chucker.api.ChuckerCollector
import com.chuckerteam.chucker.api.ChuckerInterceptor
import com.drake.brv.utils.BRV
import com.drake.net.NetConfig
import com.drake.net.cookie.PersistentCookieJar
import com.drake.net.interceptor.LogRecordInterceptor
import com.drake.net.okhttp.setConverter
import com.drake.net.okhttp.setDebug
import com.drake.net.okhttp.setDialogFactory
import com.drake.net.okhttp.setRequestInterceptor
import com.drake.net.sample.BR
import com.drake.net.sample.BuildConfig
import com.drake.net.sample.R
import com.drake.net.sample.constants.Api
import com.drake.net.sample.converter.SerializationConverter
import com.drake.net.sample.interceptor.GlobalHeaderInterceptor
import com.drake.net.sample.mock.MockDispatcher
import com.drake.statelayout.StateConfig
import com.drake.tooltip.dialog.BubbleDialog
import com.scwang.smart.refresh.footer.ClassicsFooter
import com.scwang.smart.refresh.header.MaterialHeader
import com.scwang.smart.refresh.layout.SmartRefreshLayout
import github.leavesczy.monitor.MonitorInterceptor
import okhttp3.Cache
import java.util.concurrent.TimeUnit

class App : Application() {

    override fun onCreate() {
        super.onCreate()

        NetConfig.initialize(Api.HOST, this) {

            // 超时设置
            connectTimeout(30, TimeUnit.SECONDS)
            readTimeout(30, TimeUnit.SECONDS)
            writeTimeout(30, TimeUnit.SECONDS)

            // 本框架支持Http缓存协议和强制缓存模式
            cache(Cache(cacheDir, 1024 * 1024 * 128)) // 缓存设置, 当超过maxSize最大值会根据最近最少使用算法清除缓存来限制缓存大小

            // LogCat是否输出异常日志, 异常日志可以快速定位网络请求错误
            setDebug(BuildConfig.DEBUG)

            // 添加持久化Cookie管理
            cookieJar(PersistentCookieJar(this@App))

            //addInterceptor(xxxx)早于 okhttp3.internal.http.BridgeInterceptor 早于addNetworkInterceptor
            if (BuildConfig.DEBUG) { // 仅开发模式启用通知栏监听网络日志
                // 不要在这里加 ChuckerInterceptor: Chucker 3.5.2 为了记录请求体而调用 writeTo,
                // 会把 isOneShot 的 ChunkRequestBody 提前读到 EOF, 真正发送时抛
                // IOException("分片数据不完整"), 表现为"分片上传失败: null"
                // (Net 的 HttpFailureException 不携带 cause 的 message, 空消息很容易被误认为空指针)
                // 需要 Chucker 的网络日志时请升级到修复该问题的版本, 或为分片上传单独构建不带 Chucker 的 client
//                addNetworkInterceptor(
//                    ChuckerInterceptor.Builder(this@App)
//                        //.collector(ChuckerCollector(this@App))
//                        //.maxContentLength(250000L)
//                        //.redactHeaders(emptySet())
//                        .skipPaths("/upchunk", "/up") // 跳过你的上传接口
//                        //.alwaysReadResponseBody(false)
//                        .build()
//                )
                //TODO 目前一些拦截器(无视isOneShot) 影响stream式分片上传 EOF问题
//                addNetworkInterceptor(
//                    MonitorInterceptor(applicationContext)
//                )
                // AndroidStudio OkHttp Profiler 插件输出网络日志
                addNetworkInterceptor(LogRecordInterceptor(true))
            }

            // 添加请求拦截器, 可配置全局/动态参数
            setRequestInterceptor(GlobalHeaderInterceptor())

            // 数据转换器
            setConverter(SerializationConverter())

            // 自定义全局加载对话框
            setDialogFactory {
                BubbleDialog(it, "加载中....")
            }
        }

        MockDispatcher.initialize()

        initializeView()
    }

    /** 初始化第三方依赖库库 */
    private fun initializeView() {

        // 全局缺省页配置 [https://github.com/liangjingkanji/StateLayout]
        StateConfig.apply {
            emptyLayout = R.layout.layout_empty
            loadingLayout = R.layout.layout_loading
            errorLayout = R.layout.layout_error
            setRetryIds(R.id.iv)
        }


        // 初始化SmartRefreshLayout, 这是自动下拉刷新和上拉加载采用的第三方库  [https://github.com/scwang90/SmartRefreshLayout/tree/master] V2版本
        SmartRefreshLayout.setDefaultRefreshHeaderCreator { context, _ ->
            MaterialHeader(context)
        }

        SmartRefreshLayout.setDefaultRefreshFooterCreator { context, _ ->
            ClassicsFooter(context)
        }

        BRV.modelId = BR.m
    }
}

