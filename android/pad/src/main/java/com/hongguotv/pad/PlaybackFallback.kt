package com.hongguotv.pad

/**
 * 起播/重试选档与首播超时自愈策略（纯逻辑，可离线单测）。
 *
 * 背景（2026-12-29 电视实测）：连续连播中某集网络超时触发重取流后，
 * `ts.filter { it.playable }.firstOrNull()` 永远挑最高档，而最高档往往是 HEVC 高 Profile/Level
 * （实测小米电视报 hvc1.1.6.L186 NoSupport / Format exceeds selected codec's capabilities），
 * 解码器既不报错也不出画，首播又不在 StallWatchdog 覆盖范围（position=0 跳过），永久卡在 0:00。
 */
internal object PlaybackFallback {
    /** 单集最多自动换档自愈次数，超过后才亮出「重试」按钮让用户拍板。 */
    const val MAX_AUTO_HEAL = 3

    /** 首播/重起播首帧最大等待毫秒：超过仍未出画即主动换流。 */
    const val FIRST_FRAME_TIMEOUT_MS = 14_000L
    /** 起播后 25 秒仍卡在 0 秒（连缓冲都没拉起来，状态可能停在 BUFFERING）：也触发自动换流。 */
    const val BUFFER_STUCK_TIMEOUT_MS = 25_000L

    /**
     * 判断档位是否为优先梯队（传统 H.264 或未知编码的普通 MP4 档），
     * 字节接口的 `bytevc1` 实测容器编码是 HEVC（hvc1），`bytevc2` 是 VVC/AV1（playable 已排除）；
     * 明确标 h264 / avc 的才是 H.264。当服务器只下发 bytevc1（HEVC）一档时，不在这里一刀切死，
     * 先靠容器头的 HEVC 等级修正（HevcLevelFix）直接硬解；只有真报解码错误才进黑名单换档。
     */
    fun isPreferredCodec(codec: String): Boolean {
        val c = codec.lowercase()
        if (c.isBlank()) return true
        if (c.contains("h264") || c.contains("avc") || c.contains("x264")) return true
        if (c.contains("bytevc2") || c.contains("bvc2") || c.contains("av1") || c.contains("av01")) return false
        return !(c.contains("bytevc1") || c.contains("hevc") || c.contains("h265") ||
            c.contains("x265") || c.contains("hvc1") || c.contains("hev1"))
    }

    /**
     * 按「编码梯队 + 分辨率上限 + 已踩雷黑名单」挑选档位。
     * @param tiers 接口返回的档位（已按 height 降序）
     * @param defWant 期望清晰度（0 = 不限，取最高）
     * @param avoidCodecs 本次会话已确认解码器/网络踩雷的编码类型（小写包含匹配）
     * @param avoidHeights 本次会话已失败过的具体分辨率档位（同编码不同高度可再试一次）
     * @param wantNonHevcOnly 是否只允许优先梯队（首次自动降级 H.264 时传 true）
     */
    fun pickTier(
        tiers: List<PlayTier>,
        defWant: Int = 0,
        avoidCodecs: Set<String> = emptySet(),
        avoidHeights: Set<Int> = emptySet(),
        wantNonHevcOnly: Boolean = false,
        preferFallbackCodec: Boolean = wantNonHevcOnly,
    ): PlayTier? {
        val base = tiers.filter { it.playable && (defWant <= 0 || it.height <= defWant) }
        fun notAvoided(t: PlayTier): Boolean {
            val c = t.codec.lowercase()
            if (avoidCodecs.any { it.isNotBlank() && c.contains(it) }) return false
            return true
        }
        val nonHevcPool = base.filter { isPreferredCodec(it.codec) && notAvoided(it) && it.height !in avoidHeights }
        if (preferFallbackCodec && nonHevcPool.isNotEmpty()) {
            if (nonHevcPool.isNotEmpty()) return nonHevcPool.firstOrNull()
        }
        val secondPool = base.filter { notAvoided(it) && it.height !in avoidHeights }
        if (secondPool.isNotEmpty()) return secondPool.firstOrNull()
        // 黑名单把候选全排除了时，退一步至少允许同编码不同高度，绝不返回 null 让人干等
        val relaxed = base.filter { notAvoided(it) }
        return relaxed.firstOrNull() ?: base.firstOrNull()
    }

    /**
     * 判断一次播放器异常是否属于「重取一次同档」很可能还是失败、应该直接换编码/降档的错误：
     * - 超时 / Source error（流代理断流）：重试保留换档判断
     * - MediaCodec / 解码器初始化失败 / Format 不支持：立即换非 HEVC 档
     */
    fun isCodecCapabilityError(message: String, errorCode: Int = 0): Boolean {
        val m = message.lowercase()
        return errorCode == 4001 || errorCode == 4004 || // ERROR_CODE_DECODER_INIT_FAILED / DECODING_FORMAT_UNSUPPORTED
            m.contains("decoderc") || m.contains("mediacodec") || m.contains("codec_capability") ||
            m.contains("decoder_init") || m.contains("exceeds") || m.contains("nosupport") ||
            m.contains("decoder") && m.contains("fail")
    }

    fun isNetworkStreamError(message: String, errorCode: Int): Boolean {
        val m = message.lowercase()
        return errorCode == 2002 || errorCode == 2001 || errorCode == 1001 || // SOURCE_IO / TIMEOUT / NETWORK
            m.contains("timeout") || m.contains("source error") || m.contains("http") ||
            m.contains("broken pipe") || m.contains("eof") || m.contains("closed")
    }
}
