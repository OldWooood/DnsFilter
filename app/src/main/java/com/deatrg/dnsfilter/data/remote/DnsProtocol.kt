package com.deatrg.dnsfilter.data.remote

data class DnsQuestion(
    val domain: String,
    val qtype: Int,
    val qclass: Int,
    val questionEndOffset: Int = 0
)

/**
 * 复用型查询解析输出槽（单线程 Reader 复用，消除每包分配 [Pair] 与 [DnsQuestion]）。
 */
internal class MutableDnsQuestion {
    var domain: String = ""
    var qtype: Int = 0
    var qclass: Int = 0
    var questionEndOffset: Int = 0
}

internal const val POSITIVE_DNS_MIN_TTL_SECONDS = 60L * 60L
internal const val POSITIVE_DNS_MAX_TTL_SECONDS = 6L * 60L * 60L
internal const val BLOCKED_DOMAIN_TTL_SECONDS = 24L * 60L * 60L

/** Negative responses (NXDOMAIN/NODATA) are cached by SOA MINIMUM, capped to this window. */
internal const val NEGATIVE_DNS_MAX_TTL_SECONDS = 60L * 60L
/** Upstream failures (timeout/refused/SERVFAIL) are cached briefly per RFC 9520. */
internal const val SERVFAIL_CACHE_TTL_SECONDS = 10L
/** TTL stamped on stale responses served per RFC 8767. */
internal const val STALE_DNS_TTL_SECONDS = 30L
/** How long after expiry an entry may still be served stale while refreshing in background. */
internal const val STALE_DNS_MAX_WINDOW_SECONDS = 3L * 24L * 60L * 60L

internal const val DNS_RCODE_NOERROR = 0
internal const val DNS_RCODE_SERVFAIL = 2

private const val DNS_HEADER_SIZE = 12
internal const val DNS_TYPE_A = 1
internal const val DNS_TYPE_CNAME = 5
internal const val DNS_TYPE_OPT = 41
internal const val DNS_TYPE_TKEY = 249
internal const val DNS_TYPE_TSIG = 250
internal const val DNS_TYPE_SOA = 6
internal const val DNS_TYPE_AAAA = 28
internal const val DNS_TYPE_SVCB = 64
internal const val DNS_TYPE_HTTPS = 65
private const val DNS_CLASS_IN = 1
private const val DNS_TYPE_NS = 2
private const val DNS_TYPE_PTR = 12
private const val DNS_TYPE_MX = 15

private val BLOCKED_SOA_MNAME = byteArrayOf(
    9, 'd'.code.toByte(), 'n'.code.toByte(), 's'.code.toByte(), 'f'.code.toByte(),
    'i'.code.toByte(), 'l'.code.toByte(), 't'.code.toByte(), 'e'.code.toByte(), 'r'.code.toByte(),
    7, 'i'.code.toByte(), 'n'.code.toByte(), 'v'.code.toByte(), 'a'.code.toByte(),
    'l'.code.toByte(), 'i'.code.toByte(), 'd'.code.toByte(), 0
)

private val BLOCKED_SOA_RNAME = byteArrayOf(
    10, 'h'.code.toByte(), 'o'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(),
    'm'.code.toByte(), 'a'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(),
    'e'.code.toByte(), 'r'.code.toByte(),
    9, 'd'.code.toByte(), 'n'.code.toByte(), 's'.code.toByte(), 'f'.code.toByte(),
    'i'.code.toByte(), 'l'.code.toByte(), 't'.code.toByte(), 'e'.code.toByte(), 'r'.code.toByte(),
    7, 'i'.code.toByte(), 'n'.code.toByte(), 'v'.code.toByte(), 'a'.code.toByte(),
    'l'.code.toByte(), 'i'.code.toByte(), 'd'.code.toByte(), 0
)

private fun readUInt16(data: ByteArray, offset: Int): Int {
    return ((data[offset].toInt() and 0xFF) shl 8) or
        (data[offset + 1].toInt() and 0xFF)
}

private fun writeUInt16(data: ByteArray, offset: Int, value: Int) {
    data[offset] = ((value ushr 8) and 0xFF).toByte()
    data[offset + 1] = (value and 0xFF).toByte()
}

private fun readUInt32(data: ByteArray, offset: Int): Long {
    return ((data[offset].toLong() and 0xFF) shl 24) or
        ((data[offset + 1].toLong() and 0xFF) shl 16) or
        ((data[offset + 2].toLong() and 0xFF) shl 8) or
        (data[offset + 3].toLong() and 0xFF)
}

private fun writeUInt32(data: ByteArray, offset: Int, value: Long) {
    data[offset] = ((value ushr 24) and 0xFF).toByte()
    data[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    data[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    data[offset + 3] = (value and 0xFF).toByte()
}

// DNS 名称解析的复用 builder：reader 线程每包解析一次，worker 用于 CNAME 提取。
// ThreadLocal 免锁。工具链把 ThreadLocal.get() 的返回类型静态标注为可空
// （android.jar 桩注解所致，与 initialValue() 的运行时保证无关），因此用
// acquireNameBuilder() 把类型窄化回非空、保持零警告；elvis 分支运行时不可达。
private val nameBuilder = object : ThreadLocal<StringBuilder>() {
    override fun initialValue(): StringBuilder = StringBuilder(64)
}

private fun acquireNameBuilder(): StringBuilder =
    nameBuilder.get() ?: StringBuilder(64).also { nameBuilder.set(it) }

private fun appendLowercaseAscii(builder: StringBuilder, data: ByteArray, offset: Int, length: Int) {
    for (i in 0 until length) {
        val value = data[offset + i].toInt() and 0xFF
        val lower = if (value in 65..90) value + 32 else value
        builder.append(lower.toChar())
    }
}

fun skipDnsName(data: ByteArray, offset: Int, length: Int): Int? {
    var idx = offset
    var jumps = 0

    while (idx < length) {
        val len = data[idx].toInt() and 0xFF
        if (len == 0) return idx + 1
        if ((len and 0xC0) == 0xC0) {
            if (idx + 1 >= length) return null
            jumps++
            if (jumps > 8) return null
            return idx + 2
        }
        idx++
        if (idx + len > length) return null
        idx += len
    }

    return null
}

/**
 * Strict, read-only structural validation for a complete DNS message.
 *
 * Unlike the hot-path query parser this walks every question and every RR in
 * QD/AN/NS/AR, checks compression targets and cycles, and proves every RR
 * header/RDATA lies inside the datagram before a caller mutates TTLs or CNAMEs.
 */
internal fun validateDnsMessageStructure(
    data: ByteArray,
    dnsStart: Int = 0,
    dnsLength: Int = data.size - dnsStart
): Boolean {
    if (dnsStart < 0 || dnsLength < DNS_HEADER_SIZE || dnsStart > data.size - dnsLength) return false
    val end = dnsStart + dnsLength
    var offset = dnsStart + DNS_HEADER_SIZE
    repeat(readUInt16(data, dnsStart + 4)) {
        offset = skipValidatedDnsName(data, offset, dnsStart, end) ?: return false
        if (offset > end - 4) return false
        offset += 4
    }
    val recordCount = readUInt16(data, dnsStart + 6) +
        readUInt16(data, dnsStart + 8) + readUInt16(data, dnsStart + 10)
    repeat(recordCount) {
        offset = skipValidatedDnsName(data, offset, dnsStart, end) ?: return false
        if (offset > end - 10) return false
        val type = readUInt16(data, offset)
        val rdataLength = readUInt16(data, offset + 8)
        val rdataStart = offset + 10
        if (rdataStart > end - rdataLength) return false
        val rdataEnd = rdataStart + rdataLength
        when (type) {
            DNS_TYPE_CNAME, DNS_TYPE_NS, DNS_TYPE_PTR -> {
                if (skipValidatedDnsName(data, rdataStart, dnsStart, rdataEnd) != rdataEnd) return false
            }
            DNS_TYPE_SOA -> {
                val afterMname = skipValidatedDnsName(data, rdataStart, dnsStart, rdataEnd) ?: return false
                val afterRname = skipValidatedDnsName(data, afterMname, dnsStart, rdataEnd) ?: return false
                if (afterRname != rdataEnd - 20) return false
            }
            DNS_TYPE_MX -> {
                if (rdataLength < 3 ||
                    skipValidatedDnsName(data, rdataStart + 2, dnsStart, rdataEnd) != rdataEnd
                ) return false
            }
        }
        offset = rdataEnd
    }
    // A UDP/TCP DNS message has one exact length; unexplained trailing bytes are malformed.
    return offset == end
}

/** Returns the end of the name's on-wire encoding, following pointers only for validation. */
private fun skipValidatedDnsName(data: ByteArray, start: Int, base: Int, end: Int): Int? {
    if (start < base || start >= end) return null
    var offset = start
    var encodedEnd = -1
    var expandedLength = 0
    var pointerJumps = 0
    while (true) {
        if (offset < base || offset >= end) return null
        val length = data[offset].toInt() and 0xFF
        when {
            length == 0 -> return if (encodedEnd >= 0) encodedEnd else offset + 1
            (length and 0xC0) == 0xC0 -> {
                if (offset + 1 >= end) return null
                if (encodedEnd < 0) encodedEnd = offset + 2
                // Labels always advance; only pointers can form a cycle. A small hop
                // bound rejects cycles without allocating a visited set per name.
                if (++pointerJumps > 8) return null
                val pointer = ((length and 0x3F) shl 8) or (data[offset + 1].toInt() and 0xFF)
                offset = base + pointer
            }
            (length and 0xC0) != 0 -> return null
            else -> {
                if (offset + 1 > end - length) return null
                expandedLength += length + 1
                if (expandedLength > 255) return null
                offset += length + 1
            }
        }
    }
}

/**
 * Only plain, single-question queries may share L2 entries or in-flight work.
 * EDNS/OPT (including DO), CD/AD and every additional-section variant bypass
 * sharing so requests with different DNSSEC or additional semantics can never
 * consume each other's response.
 */
internal fun isDnsRequestCacheEligible(data: ByteArray, offset: Int, length: Int): Boolean {
    if (offset < 0 || length < DNS_HEADER_SIZE || offset > data.size - length) return false
    val flags = readUInt16(data, offset + 2)
    if ((flags and 0x8000) != 0 || (flags and 0x7800) != 0 || (flags and 0x0070) != 0) return false
    if (readUInt16(data, offset + 4) != 1 || readUInt16(data, offset + 6) != 0 ||
        readUInt16(data, offset + 8) != 0 || readUInt16(data, offset + 10) != 0
    ) return false
    val questionEnd = (skipDnsName(data, offset + DNS_HEADER_SIZE, offset + length) ?: return false) + 4
    return questionEnd == offset + length
}

/**
 * Whether the question section (QDCOUNT + encoded QNAME/QTYPE/QCLASS) of a
 * standalone DNS [response] is byte-identical to the query at
 * [requestOffset]..[requestOffset]+[requestLength] in [request].
 *
 * Used to reject stale datagrams on pooled UDP sockets: a previous cancelled
 * query's late response can share the 16-bit transaction ID. Only the common
 * single-question case is compared byte-wise; multi-question messages (which
 * never occur from the resolver) fall back to the QDCOUNT check.
 */
internal fun dnsQuestionSectionMatches(
    request: ByteArray,
    requestOffset: Int,
    requestLength: Int,
    response: ByteArray
): Boolean {
    if (requestLength < 12 || response.size < 12) return false
    if (requestOffset < 0 || request.size - requestOffset < requestLength) return false
    val requestQdcount = ((request[requestOffset + 4].toInt() and 0xFF) shl 8) or
        (request[requestOffset + 5].toInt() and 0xFF)
    val responseQdcount = ((response[4].toInt() and 0xFF) shl 8) or
        (response[5].toInt() and 0xFF)
    if (requestQdcount != responseQdcount) return false
    if (requestQdcount != 1) return true

    val requestLimit = requestOffset + requestLength
    val requestNameEnd = skipDnsName(request, requestOffset + 12, requestLimit) ?: return false
    val requestQuestionEnd = requestNameEnd + 4
    if (requestQuestionEnd > requestLimit) return false
    val responseNameEnd = skipDnsName(response, 12, response.size) ?: return false
    val responseQuestionEnd = responseNameEnd + 4
    if (responseQuestionEnd > response.size) return false
    val questionLength = requestQuestionEnd - (requestOffset + 12)
    if (questionLength != responseQuestionEnd - 12) return false
    for (i in 0 until questionLength) {
        if (request[requestOffset + 12 + i] != response[12 + i]) return false
    }
    return true
}

/**
 * Per-qtype TTL policy. A/AAAA keep the aggressive 1-6h window for the Android
 * Resolver L1; volatile types (HTTPS/SVCB/others, often CDN-routed) use a
 * shorter 10min-2h window so failovers propagate faster.
 */
internal fun ttlBoundsForQtype(qtype: Int): Pair<Long, Long> = when (qtype) {
    DNS_TYPE_A, DNS_TYPE_AAAA -> POSITIVE_DNS_MIN_TTL_SECONDS to POSITIVE_DNS_MAX_TTL_SECONDS
    else -> 600L to 7200L
}

/**
 * Applies the speed-first Android Resolver TTL policy to every real resource record.
 * OPT uses the TTL-shaped field for EDNS metadata and must never be rewritten.
 */
internal fun clampPositiveDnsTtlsInPlace(response: ByteArray, qtype: Int = DNS_TYPE_A): Long? {
    if (response.size < DNS_HEADER_SIZE) return null
    val flags = readUInt16(response, 2)
    val rcode = flags and 0x0F
    val answerCount = readUInt16(response, 6)
    if (rcode != 0 || answerCount == 0) return null

    val (minTtl, maxTtl) = ttlBoundsForQtype(qtype)
    return rewriteDnsTtlsInPlace(
        response, answerCount, ageSeconds = 0, clampToPolicy = true,
        minTtlSeconds = minTtl, maxTtlSeconds = maxTtl
    )
}

/** Decrements cached record TTLs without extending their original effective lifetime. */
internal fun agePositiveDnsTtlsInPlace(
    response: ByteArray,
    ageSeconds: Long,
    dnsStart: Int = 0,
    dnsLength: Int = response.size - dnsStart
): Boolean {
    if (dnsLength < DNS_HEADER_SIZE) return false
    val flags = readUInt16(response, dnsStart + 2)
    val rcode = flags and 0x0F
    val answerCount = readUInt16(response, dnsStart + 6)
    if (rcode != 0 || answerCount == 0) return false

    return rewriteDnsTtlsInPlace(
        data = response,
        answerCount = answerCount,
        ageSeconds = ageSeconds.coerceAtLeast(0),
        clampToPolicy = false,
        dnsStart = dnsStart,
        dnsLength = dnsLength
    ) != null
}

private fun rewriteDnsTtlsInPlace(
    data: ByteArray,
    answerCount: Int,
    ageSeconds: Long,
    clampToPolicy: Boolean,
    minTtlSeconds: Long = POSITIVE_DNS_MIN_TTL_SECONDS,
    maxTtlSeconds: Long = POSITIVE_DNS_MAX_TTL_SECONDS,
    dnsStart: Int = 0,
    dnsLength: Int = data.size - dnsStart
): Long? {
    // dnsStart: DNS 报文在宿主缓冲内的起点（缓存命中路径把应答就地写进客户端
    // 包缓冲，此时不再是从 0 开始的独立报文）；默认 0 保持独立报文语义。
    val dnsEnd = dnsStart + dnsLength
    val questionCount = readUInt16(data, dnsStart + 4)
    val recordCount = readUInt16(data, dnsStart + 6) +
        readUInt16(data, dnsStart + 8) +
        readUInt16(data, dnsStart + 10)

    var offset = dnsStart + DNS_HEADER_SIZE
    repeat(questionCount) {
        offset = (skipDnsName(data, offset, dnsEnd) ?: return null) + 4
        if (offset > dnsEnd) return null
    }

    var minAnswerTtl: Long? = null
    repeat(recordCount) { recordIndex ->
        val headerOffset = skipDnsName(data, offset, dnsEnd) ?: return null
        if (headerOffset + 10 > dnsEnd) return null
        val type = readUInt16(data, headerOffset)
        val ttlOffset = headerOffset + 4
        val rdataLength = readUInt16(data, headerOffset + 8)
        val nextOffset = headerOffset + 10 + rdataLength
        if (nextOffset > dnsEnd) return null

        if (type != DNS_TYPE_OPT && type != DNS_TYPE_TKEY && type != DNS_TYPE_TSIG) {
            val originalTtl = readUInt32(data, ttlOffset)
            val effectiveTtl = if (clampToPolicy) {
                originalTtl.coerceIn(minTtlSeconds, maxTtlSeconds)
            } else {
                originalTtl
            }
            val remainingTtl = (effectiveTtl - ageSeconds).coerceAtLeast(0)
            writeUInt32(data, ttlOffset, remainingTtl)
            if (recordIndex < answerCount) {
                minAnswerTtl = minAnswerTtl?.let { minOf(it, remainingTtl) } ?: remainingTtl
            }
        }
        offset = nextOffset
    }
    return minAnswerTtl
}

/** Whether a structurally validated response carries an OPT pseudo-record. */
internal fun dnsResponseHasOpt(response: ByteArray): Boolean {
    if (response.size < DNS_HEADER_SIZE) return false
    val end = response.size
    var offset = DNS_HEADER_SIZE
    repeat(readUInt16(response, 4)) {
        offset = (skipDnsName(response, offset, end) ?: return false) + 4
        if (offset > end) return false
    }
    val recordCount = readUInt16(response, 6) + readUInt16(response, 8) + readUInt16(response, 10)
    repeat(recordCount) {
        val headerOffset = skipDnsName(response, offset, end) ?: return false
        if (headerOffset > end - 10) return false
        if (readUInt16(response, headerOffset) == DNS_TYPE_OPT) return true
        val rdataLength = readUInt16(response, headerOffset + 8)
        offset = headerOffset + 10 + rdataLength
        if (offset > end) return false
    }
    return false
}

/** RCODE of a standalone DNS message, or null when malformed. */
internal fun dnsResponseRcode(response: ByteArray): Int? {
    if (response.size < DNS_HEADER_SIZE) return null
    return readUInt16(response, 2) and 0x0F
}

/** ANCOUNT of a standalone DNS message, or null when malformed. */
internal fun dnsResponseAnswerCount(response: ByteArray): Int? {
    if (response.size < DNS_HEADER_SIZE) return null
    return readUInt16(response, 6)
}

/** Whether the UDP response has the TC bit set and must be retried over TCP (RFC 7766). */
internal fun isTruncatedResponse(response: ByteArray): Boolean {
    if (response.size < DNS_HEADER_SIZE) return false
    return (response[2].toInt() and 0x02) != 0
}

/** Minimum TTL across answer RRs (excluding OPT/TKEY/TSIG); null when malformed or answerless. */
internal fun minAnswerTtlSeconds(response: ByteArray): Long? {
    if (response.size < DNS_HEADER_SIZE) return null
    val answerCount = readUInt16(response, 6)
    if (answerCount == 0) return null
    return rewriteDnsTtlsInPlace(response, answerCount, ageSeconds = 0, clampToPolicy = false)
        ?: 0L
}

/**
 * Negative caching TTL per RFC 2308: min(SOA TTL, SOA MINIMUM), capped to
 * [NEGATIVE_DNS_MAX_TTL_SECONDS]. NXDOMAIN may legally contain a CNAME chain.
 * Returns null for non-negative responses, NXDOMAIN/NODATA without SOA,
 * MINIMUM == 0, or malformed messages; an absent SOA is deliberately not
 * replaced with a synthetic caching TTL.
 */
internal fun extractNegativeTtlSeconds(
    response: ByteArray,
    maxTtlSeconds: Long = NEGATIVE_DNS_MAX_TTL_SECONDS
): Long? {
    if (response.size < DNS_HEADER_SIZE) return null
    val rcode = readUInt16(response, 2) and 0x0F
    val answerCount = readUInt16(response, 6)
    val isNxDomain = rcode == 3
    val isNoData = rcode == 0 && answerCount == 0
    if (!isNxDomain && !isNoData) return null

    val soaTtl = findFirstSoaTtl(response) ?: return null
    if (soaTtl <= 0) return null
    return soaTtl.coerceIn(1, maxTtlSeconds)
}

/**
 * Negative-cache lifetime for storing [response]: the RFC 2308 SOA-derived TTL,
 * additionally capped by the smallest answer TTL when the negative response
 * carries answers (an NXDOMAIN behind a CNAME chain). Without the cap the entry
 * would stay "fresh" long after its CNAME TTL elapsed, serving the chain with
 * zeroed answer TTLs until the SOA window expires.
 */
internal fun boundedNegativeCacheTtlSeconds(response: ByteArray): Long? {
    val negativeTtl = extractNegativeTtlSeconds(response) ?: return null
    if (readUInt16(response, 6) == 0) return negativeTtl
    val answerTtl = minAnswerTtlSeconds(response) ?: return negativeTtl
    return minOf(negativeTtl, answerTtl).takeIf { it > 0 }
}

private data class AuthorityPosition(val recordOffset: Int, val answerCount: Int)

/** Walks QD + AN sections and returns the offset of the first authority record, or null. */
private fun authorityStart(
    response: ByteArray,
    dnsStart: Int = 0,
    dnsLength: Int = response.size - dnsStart
): AuthorityPosition? {
    val end = dnsStart + dnsLength
    val questionCount = readUInt16(response, dnsStart + 4)
    val answerCount = readUInt16(response, dnsStart + 6)
    val authorityCount = readUInt16(response, dnsStart + 8)
    if (authorityCount == 0) return null
    var offset = dnsStart + DNS_HEADER_SIZE
    repeat(questionCount) {
        offset = (skipDnsName(response, offset, end) ?: return null) + 4
        if (offset > end) return null
    }
    repeat(answerCount) {
        val headerOffset = skipDnsName(response, offset, end) ?: return null
        if (headerOffset + 10 > end) return null
        val rdataLength = readUInt16(response, headerOffset + 8)
        offset = headerOffset + 10 + rdataLength
        if (offset > end) return null
    }
    return AuthorityPosition(offset, answerCount)
}

/** Finds the first SOA in the authority section; returns min(record TTL, MINIMUM). */
private fun findFirstSoaTtl(response: ByteArray): Long? {
    val end = response.size
    val authorityCount = readUInt16(response, 8)
    val start = authorityStart(response) ?: return null
    var offset = start.recordOffset
    repeat(authorityCount) {
        val headerOffset = skipDnsName(response, offset, end) ?: return null
        if (headerOffset + 10 > end) return null
        val type = readUInt16(response, headerOffset)
        val ttl = readUInt32(response, headerOffset + 4)
        val rdataLength = readUInt16(response, headerOffset + 8)
        val rdataStart = headerOffset + 10
        val nextOffset = rdataStart + rdataLength
        if (nextOffset > end) return null
        if (type == DNS_TYPE_SOA && rdataLength >= 20) {
            // MINIMUM is the last 4 bytes of the SOA rdata.
            val minimum = readUInt32(response, nextOffset - 4)
            return minOf(ttl, minimum)
        }
        offset = nextOffset
    }
    return null
}

/**
 * Ages a cached negative response in place. NXDOMAIN can contain CNAMEs, so
 * answer TTLs are aged as well as authority SOA TTL/MINIMUM. Returns false
 * when malformed (callers only store structurally validated responses).
 */
internal fun ageNegativeDnsTtlsInPlace(
    response: ByteArray,
    ageSeconds: Long,
    dnsStart: Int = 0,
    dnsLength: Int = response.size - dnsStart
): Boolean {
    if (dnsStart < 0 || dnsLength < DNS_HEADER_SIZE || dnsStart > response.size - dnsLength) return false
    val end = dnsStart + dnsLength
    val answerCount = readUInt16(response, dnsStart + 6)
    val recordCount = answerCount + readUInt16(response, dnsStart + 8) + readUInt16(response, dnsStart + 10)
    var offset = dnsStart + DNS_HEADER_SIZE
    repeat(readUInt16(response, dnsStart + 4)) {
        offset = (skipDnsName(response, offset, end) ?: return false) + 4
        if (offset > end) return false
    }
    var touched = false
    repeat(recordCount) { recordIndex ->
        val headerOffset = skipDnsName(response, offset, end) ?: return false
        if (headerOffset > end - 10) return false
        val type = readUInt16(response, headerOffset)
        val rdataLength = readUInt16(response, headerOffset + 8)
        val rdataStart = headerOffset + 10
        if (rdataStart > end - rdataLength) return false
        val nextOffset = rdataStart + rdataLength
        if (type != DNS_TYPE_OPT && type != DNS_TYPE_TKEY && type != DNS_TYPE_TSIG) {
            val ttl = readUInt32(response, headerOffset + 4)
            val age = ageSeconds.coerceAtLeast(0)
            if (type == DNS_TYPE_SOA && rdataLength >= 20) {
                val minimum = readUInt32(response, nextOffset - 4)
                val remaining = (minOf(ttl, minimum) - age).coerceAtLeast(0)
                writeUInt32(response, headerOffset + 4, remaining)
                writeUInt32(response, nextOffset - 4, remaining)
            } else {
                writeUInt32(response, headerOffset + 4, (ttl - age).coerceAtLeast(0))
            }
            // A well-formed cacheable negative has SOA; answer-only aging also
            // makes this helper safe for an uncacheable negative served directly.
            if (recordIndex < answerCount || type == DNS_TYPE_SOA) touched = true
        }
        offset = nextOffset
    }
    return touched
}

/**
 * Stamps every real RR TTL to [staleTtlSeconds] so RFC 8767 serve-stale answers
 * are cached downstream only briefly while a background refresh runs.
 *
 * [stampSoaMinimum] additionally rewrites the SOA MINIMUM field inside the
 * authority record. RFC 2308 defines the negative-cache TTL as
 * min(SOA TTL, SOA MINIMUM), so a stale NXDOMAIN/NODATA answer stays cacheable
 * downstream only when both fields are stamped (aging already zeroes MINIMUM).
 */
internal fun stampStaleTtlsInPlace(
    response: ByteArray,
    staleTtlSeconds: Long = STALE_DNS_TTL_SECONDS,
    dnsStart: Int = 0,
    dnsLength: Int = response.size - dnsStart,
    stampSoaMinimum: Boolean = false
): Boolean {
    if (dnsLength < DNS_HEADER_SIZE) return false
    val end = dnsStart + dnsLength
    val questionCount = readUInt16(response, dnsStart + 4)
    val recordCount = readUInt16(response, dnsStart + 6) +
        readUInt16(response, dnsStart + 8) +
        readUInt16(response, dnsStart + 10)
    var offset = dnsStart + DNS_HEADER_SIZE
    repeat(questionCount) {
        offset = (skipDnsName(response, offset, end) ?: return false) + 4
        if (offset > end) return false
    }
    var touched = false
    repeat(recordCount) {
        val headerOffset = skipDnsName(response, offset, end) ?: return false
        if (headerOffset + 10 > end) return false
        val type = readUInt16(response, headerOffset)
        val rdataLength = readUInt16(response, headerOffset + 8)
        val nextOffset = headerOffset + 10 + rdataLength
        if (nextOffset > end) return false
        if (type != DNS_TYPE_OPT && type != DNS_TYPE_TKEY && type != DNS_TYPE_TSIG) {
            writeUInt32(response, headerOffset + 4, staleTtlSeconds)
            if (stampSoaMinimum && type == DNS_TYPE_SOA && rdataLength >= 20) {
                // MINIMUM 是 SOA RDATA 的最后 4 个字节（RFC 2308）。
                writeUInt32(response, nextOffset - 4, staleTtlSeconds)
            }
            touched = true
        }
        offset = nextOffset
    }
    return touched
}

/**
 * Shared DNS name label walker. [pointerBase] is the offset of the DNS message
 * inside [data], so compression pointers (relative to the message start) resolve
 * correctly for both standalone messages (base 0) and names embedded in a packet
 * buffer. [end] bounds every read.
 *
 * Fills [out] with the lowercased name and returns the offset just past the
 * name's on-wire encoding in its current section (after the first compression
 * pointer, or after the root label). Returns null for a malformed/truncated
 * label. A name that runs to [end] without a root label yields the labels read
 * so far, matching the historical parsers.
 *
 * [rejectPointersPastEnd] is used by standalone-message callers, which treat a
 * pointer target outside the message as malformed; packet callers keep relying
 * on the loop bound (historical behavior).
 */
private fun readDnsNameInto(
    data: ByteArray,
    start: Int,
    end: Int,
    pointerBase: Int,
    rejectPointersPastEnd: Boolean,
    out: StringBuilder
): Int? {
    var idx = start
    var jumped = false
    var nextOffset = start
    var jumps = 0

    while (idx < end) {
        val len = data[idx].toInt() and 0xFF
        if (len == 0) {
            if (!jumped) nextOffset = idx + 1
            break
        }
        if ((len and 0xC0) == 0xC0) {
            if (idx + 1 >= end) return null
            val pointer = ((len and 0x3F) shl 8) or (data[idx + 1].toInt() and 0xFF)
            if (rejectPointersPastEnd && pointerBase + pointer >= end) return null
            if (!jumped) nextOffset = idx + 2
            idx = pointerBase + pointer
            jumped = true
            jumps++
            if (jumps > 8) return null
            continue
        }
        idx++
        if (idx + len > end) return null
        if (out.isNotEmpty()) out.append('.')
        appendLowercaseAscii(out, data, idx, len)
        idx += len
        if (!jumped) nextOffset = idx
    }
    return nextOffset
}

private fun readMessageNameString(data: ByteArray, start: Int, end: Int): String? {
    val name = acquireNameBuilder()
    name.setLength(0)
    readDnsNameInto(
        data = data,
        start = start,
        end = end,
        pointerBase = 0,
        rejectPointersPastEnd = true,
        out = name
    ) ?: return null
    if (name.isEmpty()) return null
    return name.toString()
}

/**
 * Checks whether any CNAME target in the answer section matches [predicate]
 * without allocating a temporary list. Capped to [maxTargets] against hostile chains.
 */
internal fun anyCnameTargetMatches(
    response: ByteArray,
    maxTargets: Int = 16,
    predicate: (String) -> Boolean
): Boolean {
    if (response.size < DNS_HEADER_SIZE) return false
    val end = response.size
    val questionCount = readUInt16(response, 4)
    val answerCount = readUInt16(response, 6)
    if (answerCount == 0) return false
    var offset = DNS_HEADER_SIZE
    repeat(questionCount) {
        offset = (skipDnsName(response, offset, end) ?: return false) + 4
        if (offset > end) return false
    }
    var checked = 0
    repeat(answerCount) {
        val headerOffset = skipDnsName(response, offset, end) ?: return false
        if (headerOffset + 10 > end) return false
        val type = readUInt16(response, headerOffset)
        val rdataLength = readUInt16(response, headerOffset + 8)
        val rdataStart = headerOffset + 10
        val nextOffset = rdataStart + rdataLength
        if (nextOffset > end) return false
        if (type == DNS_TYPE_CNAME && checked < maxTargets) {
            checked++
            val target = readMessageNameString(response, rdataStart, end)
            if (target != null && predicate(target)) return true
        }
        offset = nextOffset
    }
    return false
}

/**
 * Builds an RFC 2308-cacheable NXDOMAIN response with a 24-hour SOA TTL.
 * Returns the DNS message length, or a question-only NXDOMAIN if the packet
 * buffer cannot hold the authority record.
 */
internal fun patchBlockedNxDomainResponse(
    packet: ByteArray,
    dnsStart: Int,
    questionEndOffset: Int
): Int {
    if (dnsStart < 0 || questionEndOffset < dnsStart + DNS_HEADER_SIZE || questionEndOffset > packet.size) {
        return 0
    }

    val rdBit = packet[dnsStart + 2].toInt() and 0x01
    val opcode = packet[dnsStart + 2].toInt() and 0x78
    val checkingDisabled = packet[dnsStart + 3].toInt() and 0x10
    packet[dnsStart + 2] = (0x80 or opcode or rdBit).toByte()
    packet[dnsStart + 3] = (0x80 or checkingDisabled or 0x03).toByte()
    writeUInt16(packet, dnsStart + 4, 1)
    writeUInt16(packet, dnsStart + 6, 0)
    writeUInt16(packet, dnsStart + 8, 0)
    writeUInt16(packet, dnsStart + 10, 0)

    val rdataLength = BLOCKED_SOA_MNAME.size + BLOCKED_SOA_RNAME.size + 20
    val recordLength = 2 + 10 + rdataLength
    if (questionEndOffset > packet.size - recordLength) {
        return questionEndOffset - dnsStart
    }

    writeUInt16(packet, dnsStart + 8, 1)
    var offset = questionEndOffset
    // The SOA owner is the queried name at DNS message offset 12.
    packet[offset++] = 0xC0.toByte()
    packet[offset++] = 0x0C
    writeUInt16(packet, offset, DNS_TYPE_SOA)
    offset += 2
    writeUInt16(packet, offset, DNS_CLASS_IN)
    offset += 2
    writeUInt32(packet, offset, BLOCKED_DOMAIN_TTL_SECONDS)
    offset += 4
    writeUInt16(packet, offset, rdataLength)
    offset += 2
    BLOCKED_SOA_MNAME.copyInto(packet, destinationOffset = offset)
    offset += BLOCKED_SOA_MNAME.size
    BLOCKED_SOA_RNAME.copyInto(packet, destinationOffset = offset)
    offset += BLOCKED_SOA_RNAME.size
    writeUInt32(packet, offset, 1) // Serial
    offset += 4
    writeUInt32(packet, offset, BLOCKED_DOMAIN_TTL_SECONDS) // Refresh
    offset += 4
    writeUInt32(packet, offset, 60L * 60L) // Retry
    offset += 4
    writeUInt32(packet, offset, 7L * 24L * 60L * 60L) // Expire
    offset += 4
    writeUInt32(packet, offset, BLOCKED_DOMAIN_TTL_SECONDS) // Negative cache TTL
    offset += 4
    return offset - dnsStart
}

/**
 * Restores the client's transaction ID and RD bit on an upstream response
 * that was copied into the client packet buffer.
 */
internal fun patchDnsResponseForClient(
    packet: ByteArray,
    dnsStart: Int,
    transactionId0: Byte,
    transactionId1: Byte,
    recursionDesired: Int
) {
    packet[dnsStart] = transactionId0
    packet[dnsStart + 1] = transactionId1
    packet[dnsStart + 2] = (
        (packet[dnsStart + 2].toInt() and 0xFE) or recursionDesired
    ).toByte()
}

/**
 * Restores TXID/RD and the complete original Question after an upstream or
 * shared response has been copied into a client buffer. In particular this
 * preserves 0x20 QNAME casing for cache hits and coalesced waiters.
 * Returns false when either question is malformed or their wire lengths differ.
 */
internal fun canPatchDnsResponseForClient(
    packet: ByteArray,
    dnsStart: Int,
    responseLength: Int,
    query: ByteArray,
    queryOffset: Int,
    queryLength: Int
): Boolean {
    if (dnsStart < 0 || responseLength < DNS_HEADER_SIZE || dnsStart > packet.size - responseLength ||
        queryOffset < 0 || queryLength < DNS_HEADER_SIZE || queryOffset > query.size - queryLength
    ) return false
    if (readUInt16(packet, dnsStart + 4) != 1 || readUInt16(query, queryOffset + 4) != 1) return false
    val responseNameEnd = skipDnsName(packet, dnsStart + DNS_HEADER_SIZE, dnsStart + responseLength) ?: return false
    val queryNameEnd = skipDnsName(query, queryOffset + DNS_HEADER_SIZE, queryOffset + queryLength) ?: return false
    val responseQuestionEnd = responseNameEnd + 4
    val queryQuestionEnd = queryNameEnd + 4
    return responseQuestionEnd <= dnsStart + responseLength && queryQuestionEnd <= queryOffset + queryLength &&
        responseQuestionEnd - dnsStart == queryQuestionEnd - queryOffset
}

internal fun patchDnsResponseForClient(
    packet: ByteArray,
    dnsStart: Int,
    responseLength: Int,
    query: ByteArray,
    queryOffset: Int,
    queryLength: Int
): Boolean {
    if (!canPatchDnsResponseForClient(packet, dnsStart, responseLength, query, queryOffset, queryLength)) {
        return false
    }
    val queryNameEnd = skipDnsName(query, queryOffset + DNS_HEADER_SIZE, queryOffset + queryLength) ?: return false
    val queryQuestionEnd = queryNameEnd + 4
    val questionLength = queryQuestionEnd - (queryOffset + DNS_HEADER_SIZE)
    query.copyInto(
        packet,
        destinationOffset = dnsStart + DNS_HEADER_SIZE,
        startIndex = queryOffset + DNS_HEADER_SIZE,
        endIndex = queryOffset + DNS_HEADER_SIZE + questionLength
    )
    patchDnsResponseForClient(
        packet,
        dnsStart,
        query[queryOffset],
        query[queryOffset + 1],
        query[queryOffset + 2].toInt() and 0x01
    )
    return true
}

/**
 * Builds a question-only error response with the given RCODE.
 * Returns the DNS message length.
 */
internal fun patchDnsErrorResponse(
    packet: ByteArray,
    dnsStart: Int,
    questionEndOffset: Int,
    errorCode: Int
): Int {
    val rdBit = packet[dnsStart + 2].toInt() and 0x01
    packet[dnsStart + 2] = (0x80 or rdBit).toByte()
    packet[dnsStart + 3] = (0x80 or (errorCode and 0x0F)).toByte()

    // QDCOUNT = 1; ANCOUNT, NSCOUNT and ARCOUNT = 0.
    packet[dnsStart + 4] = 0
    packet[dnsStart + 5] = 1
    packet[dnsStart + 6] = 0
    packet[dnsStart + 7] = 0
    packet[dnsStart + 8] = 0
    packet[dnsStart + 9] = 0
    packet[dnsStart + 10] = 0
    packet[dnsStart + 11] = 0

    return questionEndOffset - dnsStart
}

/**
 * Builds an error response with RCODE=0 plus the TC (truncated) flag set,
 * telling the client to retry over TCP.
 */
internal fun patchDnsTruncatedResponse(
    packet: ByteArray,
    dnsStart: Int,
    questionEndOffset: Int
): Int {
    val responseLength = patchDnsErrorResponse(packet, dnsStart, questionEndOffset, DNS_RCODE_NOERROR)
    packet[dnsStart + 2] = (packet[dnsStart + 2].toInt() or 0x02).toByte()
    return responseLength
}

/**
 * Allocating convenience wrapper around [parseDnsQueryFromPacketInto]. The
 * reader hot path uses the Into variant; this wrapper stays for callers/tests
 * that want a standalone [DnsQuestion].
 */
fun parseDnsQueryFromPacket(
    packet: ByteArray,
    dnsStart: Int,
    packetLength: Int
): DnsQuestion? {
    val out = MutableDnsQuestion()
    return if (parseDnsQueryFromPacketInto(packet, dnsStart, packetLength, out)) {
        DnsQuestion(out.domain, out.qtype, out.qclass, out.questionEndOffset)
    } else {
        null
    }
}

/**
 * 低分配解析 DNS 查询：复用 [out]，不再创建 [Pair] 与 [DnsQuestion]。
 * 域名 String 仍由 `toString()` 产生（缓存 key / 拦截判断需要），因此热路径
 * 是“少分配”而不是严格零分配。
 */
internal fun parseDnsQueryFromPacketInto(
    packet: ByteArray,
    dnsStart: Int,
    packetLength: Int,
    out: MutableDnsQuestion
): Boolean {
    if (packetLength - dnsStart < 12) return false

    val flags = ((packet[dnsStart + 2].toInt() and 0xFF) shl 8) or
            (packet[dnsStart + 3].toInt() and 0xFF)
    val qrBit = (flags shr 15) and 1
    if (qrBit != 0) return false

    val name = acquireNameBuilder()
    name.setLength(0)
    val nextOffset = readDnsNameInto(
        data = packet,
        start = dnsStart + 12,
        end = packetLength,
        pointerBase = dnsStart,
        rejectPointersPastEnd = false,
        out = name
    ) ?: return false

    if (name.isEmpty()) return false
    if (nextOffset + 4 > packetLength) return false

    out.domain = name.toString()
    out.qtype = ((packet[nextOffset].toInt() and 0xFF) shl 8) or
            (packet[nextOffset + 1].toInt() and 0xFF)
    out.qclass = ((packet[nextOffset + 2].toInt() and 0xFF) shl 8) or
            (packet[nextOffset + 3].toInt() and 0xFF)
    out.questionEndOffset = nextOffset + 4
    return true
}
