package com.deatrg.dnsfilter.domain.model

import java.net.URI

data class FilterList(
    val id: String,
    val name: String,
    val url: String,
    val isEnabled: Boolean = true,
    val isBuiltIn: Boolean = false
) {
    companion object {
        /**
         * 去重用 URL 归一键：scheme/host 小写 + 端口 + 原始路径/查询（路径大小写敏感，
         * 不做折叠）。仅 trim 后完全一致（或仅 scheme/host 大小写不同）的 URL 视为重复。
         * 无法按 URI 解析时回退 trim 后的原文（大小写敏感）。
         */
        fun normalizedUrlKey(url: String): String {
            val trimmed = url.trim()
            val uri = runCatching { URI(trimmed) }.getOrNull()
            val scheme = uri?.scheme?.lowercase()
            val host = uri?.host?.lowercase()
            if (scheme == null || host == null) return trimmed
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            val path = uri.rawPath ?: ""
            val query = uri.rawQuery?.let { "?$it" } ?: ""
            return "$scheme://$host$portPart$path$query"
        }
    }
}
