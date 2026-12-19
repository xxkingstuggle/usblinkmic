package com.zjx.usblinkmic.platform

import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor

internal class SessionNoiseSuppression(private val log: (String) -> Unit) : AutoCloseable {
    internal interface Effect {
        fun enable(): Int
        fun enabled(): Boolean
        fun release()
    }

    private var effect: Effect? = null
    private var status = "未请求降噪"

    fun prepare(sessionId: Int, requested: () -> Boolean) = configure(requested) {
        if (sessionId <= 0 || !NoiseSuppressor.isAvailable()) return@configure null
        val processor = NoiseSuppressor.create(sessionId) ?: return@configure null
        object : Effect {
            override fun enable() = processor.setEnabled(true)
            override fun enabled() = processor.enabled
            override fun release() = processor.release()
        }
    }

    fun configure(requested: () -> Boolean, create: () -> Effect?) {
        try {
            if (!requested()) return
            status = "降噪不可用，继续拾音"
            val processor = create() ?: return
            effect = processor
            val result = processor.enable()
            if (result != AudioEffect.SUCCESS) {
                log("setEnabled=$result")
                close()
            }
        } catch (error: RuntimeException) {
            status = "降噪不可用，继续拾音"
            log("prepare=${error.javaClass.simpleName}")
            close()
        }
    }

    fun verify(): String {
        val processor = effect ?: return status
        try {
            if (processor.enabled()) return "系统降噪已启用"
            log("enabled=false")
        } catch (error: RuntimeException) {
            log("verify=${error.javaClass.simpleName}")
        }
        close()
        return status
    }

    override fun close() {
        val processor = effect ?: return
        effect = null
        try {
            processor.release()
        } catch (error: RuntimeException) {
            log("release=${error.javaClass.simpleName}")
        }
    }
}
