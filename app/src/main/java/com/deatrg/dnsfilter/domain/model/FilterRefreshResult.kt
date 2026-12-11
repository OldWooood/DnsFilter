package com.deatrg.dnsfilter.domain.model

import java.net.URI

/** 添加列表时仅接受下载器支持的绝对 HTTP/HTTPS URL。 */
fun isValidFilterListHttpUrl(url: String): Boolean {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
    return (uri.scheme.equals("http", ignoreCase = true) ||
        uri.scheme.equals("https", ignoreCase = true)) &&
        !uri.host.isNullOrBlank() &&
        uri.isAbsolute &&
        !uri.isOpaque
}

/**
 * 一次列表加载/刷新的完整结果。
 *
 * [hasUsableData] 表示当前内存中是否有可继续使用的规则（可以是本次下载或旧缓存），
 * [allListsRefreshed] 仅表示当前配置中的每个启用列表都在本次操作中成功取得并发布。
 * 下载失败后回退旧缓存时，前者仍可为 true，但后者必须为 false。
 */
data class FilterRefreshResult(
    val hasUsableData: Boolean,
    val allListsRefreshed: Boolean,
    val failedListIds: Set<String>
)

/** 添加或修改列表的结果；持久化成功与规则刷新失败可以并存。 */
sealed interface FilterListOperationResult {
    data object Success : FilterListOperationResult
    data class SavedWithErrors(val refreshResult: FilterRefreshResult) : FilterListOperationResult
    data object DuplicateUrl : FilterListOperationResult
    data object InvalidUrl : FilterListOperationResult
    data object NotFound : FilterListOperationResult
}
