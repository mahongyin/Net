package com.drake.net.sample.ui.fragment

import android.annotation.SuppressLint
import android.os.Environment
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import com.drake.engine.base.EngineFragment
import com.drake.net.Get
import com.drake.net.component.Progress
import com.drake.net.interfaces.ProgressListener
import com.drake.net.sample.R
import com.drake.net.sample.databinding.FragmentDownloadFileBinding
import com.drake.net.scope.NetCoroutineScope
import com.drake.net.utils.scopeNetLife
import java.io.File


class DownloadFileFragment :
    EngineFragment<FragmentDownloadFileBinding>(R.layout.fragment_download_file) {

    private enum class DownloadState { IDLE, DOWNLOADING, PAUSED }

    private var downloadState = DownloadState.IDLE
    private var downloadScope: NetCoroutineScope? = null

    @SuppressLint("SetTextI18n")
    override fun initView() {
        binding.downloadFile.setOnClickListener {
            when (downloadState) {
                DownloadState.IDLE, DownloadState.PAUSED -> startDownload()
                DownloadState.DOWNLOADING -> {
                    cancelDownload()
                    downloadState = DownloadState.IDLE
                    binding.seek.progress = 0
                    binding.tvProgress.text = ""
                    updateButtons()
                }
            }
        }

        binding.downloadPause.setOnClickListener {
            when (downloadState) {
                DownloadState.DOWNLOADING -> {
                    cancelDownload()
                    downloadState = DownloadState.PAUSED
                }
                DownloadState.PAUSED -> startDownload()
                DownloadState.IDLE -> return@setOnClickListener
            }
            updateButtons()
        }
    }

    @SuppressLint("SetTextI18n")
    private fun startDownload() {
        downloadState = DownloadState.DOWNLOADING
        updateButtons()
        val scope = scopeNetLife {
            val file =
                Get<File>("https://dl.coolapk.com/down?pn=com.coolapk.market&id=NDU5OQ&h=46bb9d98&from=from-web") {
                    setDownloadFileName("net.apk")
                    setDownloadDir(requireContext().getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: requireContext().filesDir)
                    setDownloadMd5Verify()
                    setDownloadTempFile()
                    setDownloadResume()// 断点续传
                    addDownloadListener(object : ProgressListener() {
                        override fun onProgress(p: Progress) {
                            binding.seek?.post {
                                val progress = p.progress()
                                binding.seek.progress = progress
                                binding.tvProgress.text =
                                    "下载进度: $progress% 下载速度: ${p.speedSize()}     " +
                                            "\n\n文件大小: ${p.totalSize()}  已下载: ${p.currentSize()}  剩余大小: ${p.remainSize()}" +
                                            "\n\n已使用时间: ${p.useTime()}  剩余时间: ${p.remainTime()}"
                            }
                        }
                    })
                }.await()

            // 下载完成才会执行此处(所有网络请求使用await都会等待请求完成), 只是监听文件下载完成请不要使用[addDownloadListener]
            downloadState = DownloadState.IDLE
            downloadScope = null
            updateButtons()
            binding.tvProgress.text = "下载完成: ${file.absolutePath}"
        }
        scope.catch { e ->
            if (downloadState == DownloadState.DOWNLOADING) {
                downloadState = DownloadState.IDLE
                updateButtons()
                binding.tvProgress.text = "下载失败: ${e.message}"
            }
            handleError(e)
        }
        downloadScope = scope
    }

    private fun cancelDownload() {
        downloadScope?.cancel()
        downloadScope = null
    }

    private fun updateButtons() {
        binding.downloadFile.text =
            if (downloadState == DownloadState.DOWNLOADING) "取消下载" else "下载"
        binding.downloadPause.text =
            if (downloadState == DownloadState.PAUSED) "继续" else "暂停"
        binding.downloadPause.isEnabled = downloadState != DownloadState.IDLE
    }

    override fun initData() {
    }
}
