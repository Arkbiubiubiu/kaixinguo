package com.hongguotv.pad

/**
 * 封面加速：上游 `fqnovelpic.com` 的签名 `.heic` 在 Android 9/部分 TV 上无法解码，
 * 且带签名参数无法跨端复用 CDN 缓存。番茄图床同一图片路径在 `p3-novel.byteimg.com`
 * 支持无签名直接出 `.webp`（实测每张 20~35KB、电视端 ~20ms），且 webp 所有安卓版本原生硬解。
 * 非封面或解析不了的地址原样返回，由服务器 `/api/img` 兜底。
 */
object ImageUrl {
    private val COVER_RE = Regex("""/(novel(?:-pic|-images)?)/([^~?]+)(~[^.?]+)?\.(image|heic|jpeg|jpg|webp)""")

    @JvmStatic
    fun fast(url: String): String {
        if (url.isBlank()) return url
        if (url.contains("/api/img?")) return url
        val m = COVER_RE.find(url) ?: return url
        val tpl = m.groupValues[3]
        return "https://p3-novel.byteimg.com/${m.groupValues[1]}/${m.groupValues[2]}$tpl.webp"
    }
}
