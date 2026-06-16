@file:Suppress("FunctionName")

package com.drake.net.sample.ui.fragment

import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.webkit.WebSettings
import com.drake.engine.base.EngineFragment
import com.drake.net.Delete
import com.drake.net.Get
import com.drake.net.Head
import com.drake.net.NetConfig
import com.drake.net.Options
import com.drake.net.Patch
import com.drake.net.Post
import com.drake.net.Put
import com.drake.net.Trace
import com.drake.net.sample.R
import com.drake.net.sample.constants.Api
import com.drake.net.sample.databinding.FragmentSimpleRequestBinding
import com.drake.net.utils.scopeNetLife
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException


class SimpleRequestFragment :
    EngineFragment<FragmentSimpleRequestBinding>(R.layout.fragment_simple_request) {

    override fun initView() {
        setHasOptionsMenu(true)
    }

    override fun initData() {
    }

    /**
     * [okhttp3.internal.http.BridgeInterceptor]
     * BridgeInterceptor 是 OkHttp的内置组件，只要使用 OkHttpClient 发起请求，就一定会默认添加 User-Agent
     */
    fun setDefaultUserAgent(): String {
        var userAgent = WebSettings.getDefaultUserAgent(NetConfig.app)
        if (userAgent.isEmpty()) {
            userAgent = System.getProperty("http.agent")
        }
        if (userAgent.isEmpty()) {
            userAgent = "net/${okhttp3.internal.userAgent}"
        }
        return userAgent
    }

    private fun OKGET() {
        scopeNetLife {
            // 使用 Net 库的全局 OkHttpClient
            val request = Request.Builder()
                .url(Api.HOST + Api.TEXT)
                .addHeader("User-Agent", setDefaultUserAgent())
                .get()
                .build()
            NetConfig.okHttpClient.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    e.printStackTrace()
                }

                override fun onResponse(call: Call, response: Response) {
                    if (response.isSuccessful) {
                        val data = response.body?.string()
                        binding.tvFragment.text = data
                    } else {
                        binding.tvFragment.text = "请求失败，状态码：${response.code}"
                    }
                    response.close()
                }
            })
        }
    }

    private fun GET() {
        scopeNetLife {
            binding.tvFragment.text = Get<String>(Api.TEXT).await()
        }
    }

    private fun POST() {
        scopeNetLife {
            binding.tvFragment.text = Post<String>(Api.TEXT).await()
        }
    }

    private fun HEAD() {
        scopeNetLife {
            binding.tvFragment.text = Head<String>(Api.TEXT).await()
        }
    }

    private fun PUT() {
        scopeNetLife {
            binding.tvFragment.text = Put<String>(Api.TEXT).await()
        }
    }

    private fun PATCH() {
        scopeNetLife {
            binding.tvFragment.text = Patch<String>(Api.TEXT).await()
        }
    }

    private fun DELETE() {
        scopeNetLife {
            binding.tvFragment.text = Delete<String>(Api.TEXT).await()
        }
    }

    private fun TRACE() {
        scopeNetLife {
            binding.tvFragment.text = Trace<String>(Api.TEXT).await()
        }
    }

    private fun OPTIONS() {
        scopeNetLife {
            binding.tvFragment.text = Options<String>(Api.TEXT).await()
        }
    }


    /**
     * 请求参数为JSON
     */
    private fun JSON() {
        val name = "金城武"
        val age = 29
        val measurements = listOf(100, 100, 100)

        scopeNetLife {

            // 创建JSONObject对象
            // binding.tvFragment.text = Post<String>(Api.BANNER) {
            //     json(JSONObject().run {
            //         put("name", name)
            //         put("age", age)
            //         put("measurements", JSONArray(measurements))
            //     })
            // }.await()

            // 创建JSON
            binding.tvFragment.text = Post<String>(Api.TEXT) {
                json("name" to name, "age" to age, "measurements" to measurements) // 同时支持Map集合
            }.await()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        inflater.inflate(R.menu.menu_request_method, menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.okget -> OKGET()
            R.id.get -> GET()
            R.id.post -> POST()
            R.id.head -> HEAD()
            R.id.trace -> TRACE()
            R.id.options -> OPTIONS()
            R.id.delete -> DELETE()
            R.id.put -> PUT()
            R.id.patch -> PATCH()
            R.id.json -> JSON()
        }
        return super.onOptionsItemSelected(item)
    }

}
