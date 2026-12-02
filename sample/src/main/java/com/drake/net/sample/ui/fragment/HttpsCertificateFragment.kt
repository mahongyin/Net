package com.drake.net.sample.ui.fragment

import android.view.View
import com.drake.engine.base.EngineFragment
import com.drake.net.Get
import com.drake.net.okhttp.setSSLCertificate
import com.drake.net.okhttp.trustSSLCertificate
import com.drake.net.sample.R
import com.drake.net.sample.databinding.FragmentHttpsCertificateBinding
import com.drake.net.utils.scopeNetLife
import com.drake.tooltip.toast
import okhttp3.OkHttpClient

class HttpsCertificateFragment :
    EngineFragment<FragmentHttpsCertificateBinding>(R.layout.fragment_https_certificate) {

    override fun initView() {
        binding.btnTrustCertificate.setOnClickListener(this::trustAllCertificate)
        binding.btnDefaultCertificate.setOnClickListener(this::defaultCertificate)
        binding.btnImportCertificate.setOnClickListener(this::importCertificate)
    }

    override fun initData() {
    }

    /**
     * 默认 使用系统 CA + 默认主机名校验
     * 大部分情况下还是建议在Application中配置一次全局的证书
     */
    private fun defaultCertificate(view: View) {
        scopeNetLife {
            binding.tvResponse.text = Get<String>("https://wanandroid.com/harmony/index/json") {
                // 构建新的客户端
                // 不调用 trustSSLCertificate()
                // 不调用 verifySSLCertificate()
                // 不调用 setSSLCertificate() 、sslSocketFactory()
                //Okhttp默认使用系统 CA + 默认主机名校验
                okHttpClient = OkHttpClient.Builder().build()
            }.await()
        }.catch {
            binding.tvResponse.text = "请求时出错"
        }
    }

    /**
     * 信任全部证书
     * 大部分情况下还是建议在Application中配置一次全局的证书
     */
    private fun trustAllCertificate(view: View) {
        scopeNetLife {
            binding.tvResponse.text = Get<String>("https://wanandroid.com/harmony/index/json") {
                // 构建新的客户端
                okHttpClient = OkHttpClient.Builder().trustSSLCertificate().build()
            }.await()
        }.catch {
            binding.tvResponse.text = "请求时出错"
        }
    }

    /**
     * 导入私有证书
     */
    private fun importCertificate(view: View) {
        scopeNetLife {
            Get<String>("https://wanandroid.com/harmony/index/json") {
                // 使用现在客户端
                setClient {
                    val privateCertificate = resources.assets.open("https.certificate")
                    setSSLCertificate(privateCertificate)
                }
            }.await()
        }.catch {
            binding.tvResponse.text = "作者没有证书, 只是演示代码, O(∩_∩)O哈哈~"
            toast("作者没有证书, 只是演示代码, O(∩_∩)O哈哈~")
        }
    }

}