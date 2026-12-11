package com.deatrg.dnsfilter.data.remote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsProtocolCacheTest {

    @Test
    fun positiveTtlsAreClampedForAndroidResolver() {
        val response = buildPositiveResponse()
        val firstAnswerTtlOffset = 35
        val secondAnswerTtlOffset = 51
        val optMetadataOffset = 78

        assertEquals(POSITIVE_DNS_MIN_TTL_SECONDS, clampPositiveDnsTtlsInPlace(response))
        assertEquals(POSITIVE_DNS_MIN_TTL_SECONDS, readUInt32(response, firstAnswerTtlOffset))
        assertEquals(POSITIVE_DNS_MAX_TTL_SECONDS, readUInt32(response, secondAnswerTtlOffset))
        assertEquals(0x8000L, readUInt32(response, optMetadataOffset))

        assertTrue(agePositiveDnsTtlsInPlace(response, ageSeconds = 60))
        assertEquals(POSITIVE_DNS_MIN_TTL_SECONDS - 60, readUInt32(response, firstAnswerTtlOffset))
        assertEquals(POSITIVE_DNS_MAX_TTL_SECONDS - 60, readUInt32(response, secondAnswerTtlOffset))
        assertEquals(0x8000L, readUInt32(response, optMetadataOffset))
    }

    @Test
    fun blockedResponseContainsCacheableTwentyFourHourSoa() {
        val packet = ByteArray(512)
        val dnsStart = 28
        packet[dnsStart] = 0x12
        packet[dnsStart + 1] = 0x34
        packet[dnsStart + 2] = 0x01 // RD
        packet[dnsStart + 3] = 0x10 // CD
        writeUInt16(packet, dnsStart + 4, 1)
        val question = exampleQuestion()
        question.copyInto(packet, destinationOffset = dnsStart + 12)
        val questionEnd = dnsStart + 12 + question.size

        val dnsLength = patchBlockedNxDomainResponse(packet, dnsStart, questionEnd)

        assertTrue(dnsLength > questionEnd - dnsStart)
        assertEquals(0x81, packet[dnsStart + 2].toInt() and 0xFF)
        assertEquals(0x93, packet[dnsStart + 3].toInt() and 0xFF)
        assertEquals(1, readUInt16(packet, dnsStart + 4))
        assertEquals(0, readUInt16(packet, dnsStart + 6))
        assertEquals(1, readUInt16(packet, dnsStart + 8))
        assertEquals(0, readUInt16(packet, dnsStart + 10))

        val authorityOffset = questionEnd
        assertEquals(0xC00C, readUInt16(packet, authorityOffset))
        assertEquals(6, readUInt16(packet, authorityOffset + 2))
        assertEquals(1, readUInt16(packet, authorityOffset + 4))
        assertEquals(BLOCKED_DOMAIN_TTL_SECONDS, readUInt32(packet, authorityOffset + 6))
        val rdataLength = readUInt16(packet, authorityOffset + 10)
        val soaMinimumOffset = authorityOffset + 12 + rdataLength - 4
        assertEquals(BLOCKED_DOMAIN_TTL_SECONDS, readUInt32(packet, soaMinimumOffset))
    }

    @Test
    fun malformedDnsMessageIsNotRewritten() {
        assertNull(clampPositiveDnsTtlsInPlace(ByteArray(11)))
    }

    @Test
    fun perQtypeTtlBoundsApplyToVolatileTypes() {
        val response = buildPositiveResponse()
        val firstAnswerTtlOffset = 35

        // A/AAAA keep the aggressive 1-6h window (default path unchanged).
        assertEquals(POSITIVE_DNS_MIN_TTL_SECONDS, clampPositiveDnsTtlsInPlace(response, DNS_TYPE_A))

        val https = buildPositiveResponse()
        assertEquals(600L, clampPositiveDnsTtlsInPlace(https, DNS_TYPE_HTTPS))
        assertEquals(600L, readUInt32(https, firstAnswerTtlOffset))
    }

    @Test
    fun truncatedBitIsDetected() {
        val response = buildPositiveResponse()
        assertEquals(false, isTruncatedResponse(response))
        response[2] = (response[2].toInt() or 0x02).toByte()
        assertEquals(true, isTruncatedResponse(response))
    }

    @Test
    fun negativeTtlComesFromSoaMinimum() {
        val nxdomain = buildNxDomainResponse(soaTtl = 86_400, soaMinimum = 300)
        assertEquals(300L, extractNegativeTtlSeconds(nxdomain))

        val noSoa = buildNxDomainResponseWithoutAuthority()
        assertNull(extractNegativeTtlSeconds(noSoa))

        val positive = buildPositiveResponse()
        assertNull(extractNegativeTtlSeconds(positive))
    }

    @Test
    fun cnameTargetsAreMatchedLowercased() {
        val response = buildCnameResponse()
        assertTrue(anyCnameTargetMatches(response) { it == "target.example.com" })
        assertFalse(anyCnameTargetMatches(response) { it == "other.example.com" })

        val positive = buildPositiveResponse()
        assertFalse(anyCnameTargetMatches(positive) { true })
    }

    @Test
    fun staleStampCapsAllRecordTtls() {
        val response = buildPositiveResponse()
        val firstAnswerTtlOffset = 35
        val secondAnswerTtlOffset = 51
        val optMetadataOffset = 78

        assertTrue(stampStaleTtlsInPlace(response, 30))
        assertEquals(30L, readUInt32(response, firstAnswerTtlOffset))
        assertEquals(30L, readUInt32(response, secondAnswerTtlOffset))
        // OPT metadata untouched.
        assertEquals(0x8000L, readUInt32(response, optMetadataOffset))
    }

    @Test
    fun staleNegativeHitKeepsRfc2308NegativeWindow() {
        var now = 0L
        val cache = DnsResponseCache(maxEntries = 4, nowMs = { now })
        val key = "missing.example:1:1"
        val response = buildNxDomainResponse(soaTtl = 60, soaMinimum = 60)
        assertTrue(cache.putNegative(key, response, 60, cache.generation()))

        now = 61_000L
        val hit = cache.getOrStale(key, 3L * 24 * 60 * 60 * 1000)
        assertNotNull(hit)
        assertEquals(true, hit?.stale)

        // 模拟 reader 命中路径：拷贝到客户端包缓冲 → 老化 → stale 戳记。
        val dest = ByteArray(response.size)
        hit!!.response.copyInto(dest)
        assertTrue(ageNegativeDnsTtlsInPlace(dest, hit.ageSeconds))
        assertTrue(
            stampStaleTtlsInPlace(
                dest,
                STALE_DNS_TTL_SECONDS,
                stampSoaMinimum = hit.kind == DnsResponseCache.EntryKind.NEGATIVE
            )
        )

        val rrStart = 12 + exampleQuestion().size
        val headerOffset = skipDnsName(dest, rrStart, dest.size)!!
        val rdataStart = headerOffset + 10
        val rdataLength = readUInt16(dest, headerOffset + 8)
        assertEquals(STALE_DNS_TTL_SECONDS, readUInt32(dest, headerOffset + 4))
        assertEquals(STALE_DNS_TTL_SECONDS, readUInt32(dest, rdataStart + rdataLength - 4))
    }

    @Test
    fun staleStampDoesNotTouchSoaMinimumByDefault() {
        val response = buildNxDomainResponse(soaTtl = 60, soaMinimum = 60)
        val rrStart = 12 + exampleQuestion().size
        val headerOffset = skipDnsName(response, rrStart, response.size)!!
        val rdataStart = headerOffset + 10
        val rdataLength = readUInt16(response, headerOffset + 8)

        assertTrue(stampStaleTtlsInPlace(response, 30))
        assertEquals(30L, readUInt32(response, headerOffset + 4))
        assertEquals(60L, readUInt32(response, rdataStart + rdataLength - 4))
    }

    @Test
    fun minAnswerTtlReadsWithoutClamping() {
        val response = buildPositiveResponse()
        assertEquals(30L, minAnswerTtlSeconds(response))
    }

    @Test
    fun questionSectionMatchAcceptsIdenticalQuery() {
        val request = buildQueryPacket()
        val response = buildPositiveResponse()
        assertTrue(dnsQuestionSectionMatches(request, 0, request.size, response))
    }

    @Test
    fun staleDatagramWithSameIdButDifferentQuestionIsRejected() {
        val request = buildQueryPacket()
        // Same transaction ID, but a late response for a different domain
        // (pooled socket reused by a cancelled race).
        val stale = buildPositiveResponse()
        stale[12 + 1] = 'X'.code.toByte()
        assertFalse(dnsQuestionSectionMatches(request, 0, request.size, stale))
    }

    @Test
    fun questionMatchIgnoresBytesBeyondRequestLength() {
        val question = exampleQuestion()
        // Recycled packet buffer with trailing garbage past the real query.
        val request = ByteArray(256)
        request[0] = 0x12
        request[1] = 0x34
        writeUInt16(request, 4, 1)
        question.copyInto(request, destinationOffset = 12)
        request.fill(0x7F.toByte(), 12 + question.size)
        val response = buildPositiveResponse()
        assertTrue(dnsQuestionSectionMatches(request, 0, 12 + question.size, response))
    }

    @Test
    fun questionMatchRejectsQdcountMismatch() {
        val request = buildQueryPacket()
        val response = buildPositiveResponse()
        writeUInt16(response, 4, 2)
        assertFalse(dnsQuestionSectionMatches(request, 0, request.size, response))
    }

    @Test
    fun agePositiveRewritesOnlyTheEmbeddedMessageRegion() {
        val payload = buildPositiveResponse()
        // 模拟 L2 命中路径：DNS 报文嵌入更大的客户端包缓冲，前后均为无关字节。
        val packet = ByteArray(28 + payload.size + 17) { 0x7F }
        val dnsStart = 28
        payload.copyInto(packet, dnsStart)
        val expected = payload.copyOf()

        assertTrue(
            agePositiveDnsTtlsInPlace(packet, ageSeconds = 60, dnsStart = dnsStart, dnsLength = payload.size)
        )
        assertTrue(agePositiveDnsTtlsInPlace(expected, ageSeconds = 60))

        // 嵌入报文老化结果与独立报文逐字节一致
        assertArrayEquals(expected, packet.copyOfRange(dnsStart, dnsStart + payload.size))
        assertEquals(0L, readUInt32(packet, dnsStart + 35)) // 30s - 60s 归零
        // 直接 aging（未经 clamp），第二条记录保留原始 86400s TTL
        assertEquals(86_400L - 60, readUInt32(packet, dnsStart + 51))
        assertEquals(0x8000L, readUInt32(packet, dnsStart + 78)) // OPT 元数据不动
        // 区外字节保持不变
        assertArrayEquals(ByteArray(28) { 0x7F }, packet.copyOfRange(0, 28))
        assertArrayEquals(ByteArray(17) { 0x7F }, packet.copyOfRange(dnsStart + payload.size, packet.size))
    }

    @Test
    fun ageNegativeRewritesOnlyTheEmbeddedSoaRegion() {
        val payload = buildNxDomainResponse(soaTtl = 86_400, soaMinimum = 300)
        val packet = ByteArray(28 + payload.size + 11) { 0x7F }
        val dnsStart = 28
        payload.copyInto(packet, dnsStart)
        val expected = payload.copyOf()

        assertTrue(
            ageNegativeDnsTtlsInPlace(packet, ageSeconds = 90, dnsStart = dnsStart, dnsLength = payload.size)
        )
        assertTrue(ageNegativeDnsTtlsInPlace(expected, ageSeconds = 90))

        // SOA TTL 与 MINIMUM 均按剩余 min(86400, 300) - 90 = 210 改写，与独立报文一致
        assertArrayEquals(expected, packet.copyOfRange(dnsStart, dnsStart + payload.size))
        assertEquals(210L, readUInt32(packet, dnsStart + 35))
        assertEquals(210L, readUInt32(packet, dnsStart + 63))
        // 区外字节保持不变
        assertArrayEquals(ByteArray(28) { 0x7F }, packet.copyOfRange(0, 28))
        assertArrayEquals(ByteArray(11) { 0x7F }, packet.copyOfRange(dnsStart + payload.size, packet.size))
    }

    @Test
    fun stampStaleRewritesOnlyTheEmbeddedMessageRegion() {
        val payload = buildPositiveResponse()
        val packet = ByteArray(28 + payload.size + 13) { 0x7F }
        val dnsStart = 28
        payload.copyInto(packet, dnsStart)
        val expected = payload.copyOf()

        assertTrue(stampStaleTtlsInPlace(packet, 30, dnsStart = dnsStart, dnsLength = payload.size))
        assertTrue(stampStaleTtlsInPlace(expected, 30))

        assertArrayEquals(expected, packet.copyOfRange(dnsStart, dnsStart + payload.size))
        assertEquals(30L, readUInt32(packet, dnsStart + 35))
        assertEquals(30L, readUInt32(packet, dnsStart + 51))
        assertEquals(0x8000L, readUInt32(packet, dnsStart + 78))
        assertArrayEquals(ByteArray(28) { 0x7F }, packet.copyOfRange(0, 28))
        assertArrayEquals(ByteArray(13) { 0x7F }, packet.copyOfRange(dnsStart + payload.size, packet.size))
    }

    @Test
    fun parseDnsQueryIntoMatchesAllocatingParser() {
        val question = exampleQuestion()
        val packet = ByteArray(28 + 12 + question.size)
        val dnsStart = 28
        writeUInt16(packet, dnsStart + 4, 1)
        question.copyInto(packet, destinationOffset = dnsStart + 12)

        val expected = parseDnsQueryFromPacket(packet, dnsStart, packet.size)
        val reusable = MutableDnsQuestion()
        assertTrue(parseDnsQueryFromPacketInto(packet, dnsStart, packet.size, reusable))

        assertEquals(expected?.domain, reusable.domain)
        assertEquals(expected?.qtype, reusable.qtype)
        assertEquals(expected?.qclass, reusable.qclass)
        assertEquals(expected?.questionEndOffset, reusable.questionEndOffset)
    }

    @Test
    fun parseDnsQueryIntoFollowsCompressedName() {
        val dnsStart = 28
        val nameOffset = dnsStart + 32
        val packet = ByteArray(nameOffset + exampleQuestion().size)
        writeUInt16(packet, dnsStart + 4, 1)
        // QNAME 只放一个指向包内名字的压缩指针，QTYPE/QCLASS 紧随其后。
        packet[dnsStart + 12] = 0xC0.toByte()
        packet[dnsStart + 13] = 0x20
        packet[dnsStart + 14] = 0
        packet[dnsStart + 15] = 1
        packet[dnsStart + 16] = 0
        packet[dnsStart + 17] = 1
        // 名字本体（exampleQuestion 的域名部分，根标签后即结束）。
        exampleQuestion().copyInto(
            packet,
            destinationOffset = nameOffset,
            startIndex = 0,
            endIndex = 13
        )

        val out = MutableDnsQuestion()
        assertTrue(parseDnsQueryFromPacketInto(packet, dnsStart, packet.size, out))
        assertEquals("example.com", out.domain)
        assertEquals(1, out.qtype)
        assertEquals(1, out.qclass)
        assertEquals(dnsStart + 18, out.questionEndOffset)
    }

    @Test
    fun parseDnsQueryIntoRejectsTruncatedOrEmptyName() {
        val dnsStart = 28
        val packet = ByteArray(64)
        writeUInt16(packet, dnsStart + 4, 1)

        // 标签声明 5 字节但只提供 1 字节。
        packet[dnsStart + 12] = 5
        packet[dnsStart + 13] = 'a'.code.toByte()
        val out = MutableDnsQuestion()
        assertFalse(parseDnsQueryFromPacketInto(packet, dnsStart, dnsStart + 14, out))

        // 根标签（空名字）不是合法查询。
        packet[dnsStart + 12] = 0
        assertFalse(parseDnsQueryFromPacketInto(packet, dnsStart, packet.size, out))
    }

    @Test
    fun parseDnsQueryRejectsResponsePacket() {
        // QR=1 的响应报文不能被当作查询解析（reader 只处理查询）。
        val dnsStart = 28
        val packet = ByteArray(dnsStart + 12 + exampleQuestion().size)
        packet[dnsStart + 2] = 0x80.toByte() // QR 位
        writeUInt16(packet, dnsStart + 4, 1)
        exampleQuestion().copyInto(packet, destinationOffset = dnsStart + 12)

        val out = MutableDnsQuestion()
        assertFalse(parseDnsQueryFromPacketInto(packet, dnsStart, packet.size, out))
    }

    @Test
    fun parseDnsQueryRejectsCompressionPointerLoop() {
        // QNAME 为指向自身的压缩指针：跳转超限后必须拒绝而不是死循环/误解析。
        val dnsStart = 28
        val packet = ByteArray(dnsStart + 12 + 8)
        writeUInt16(packet, dnsStart + 4, 1)
        packet[dnsStart + 12] = 0xC0.toByte()
        packet[dnsStart + 13] = 12 // 指向自身（相对报文起点）
        packet[dnsStart + 14] = 0
        packet[dnsStart + 15] = 1
        packet[dnsStart + 16] = 0
        packet[dnsStart + 17] = 1

        val out = MutableDnsQuestion()
        assertFalse(parseDnsQueryFromPacketInto(packet, dnsStart, packet.size, out))
    }

    @Test
    fun cnameTargetThroughCompressionPointerIsMatched() {
        // CNAME 目标用压缩指针指向问题段域名时应能解出并命中谓词。
        val question = exampleQuestion()
        val response = ByteArray(12 + question.size + 2 + 10 + 2)
        response[0] = 0x12
        response[1] = 0x34
        response[2] = 0x81.toByte()
        response[3] = 0x80.toByte()
        writeUInt16(response, 4, 1)
        writeUInt16(response, 6, 1)
        question.copyInto(response, destinationOffset = 12)
        var offset = 12 + question.size
        writeUInt16(response, offset, 0xC00C)
        offset += 2
        writeUInt16(response, offset, 5) // CNAME
        offset += 2
        writeUInt16(response, offset, 1)
        offset += 2
        writeUInt32(response, offset, 3600)
        offset += 4
        writeUInt16(response, offset, 2)
        offset += 2
        writeUInt16(response, offset, 0xC00C)

        assertTrue(anyCnameTargetMatches(response) { it == "example.com" })
        assertFalse(anyCnameTargetMatches(response) { it == "other.example.com" })
    }

    @Test
    fun structuralValidationWalksEverySectionAndRejectsBadRdataLength() {
        val response = buildPositiveResponse()
        assertTrue(validateDnsMessageStructure(response))

        response[12 + exampleQuestion().size + 10] = 0x7F // first RDLENGTH high byte
        assertFalse(validateDnsMessageStructure(response))

        val missingAdditional = buildPositiveResponse()
        writeUInt16(missingAdditional, 10, 2)
        assertFalse(validateDnsMessageStructure(missingAdditional))
    }

    @Test
    fun structuralValidationRejectsCompressionPointerCycle() {
        val response = buildPositiveResponse()
        val answerOwner = 12 + exampleQuestion().size
        // Point the answer owner at itself; validation must terminate and reject it.
        writeUInt16(response, answerOwner, 0xC000 or answerOwner)
        assertFalse(validateDnsMessageStructure(response))
    }

    @Test
    fun cacheEligibilityRejectsCdAndAdditionalSemantics() {
        val plain = buildQueryPacket()
        assertTrue(isDnsRequestCacheEligible(plain, 0, plain.size))

        val checkingDisabled = plain.copyOf()
        checkingDisabled[3] = 0x10
        assertFalse(isDnsRequestCacheEligible(checkingDisabled, 0, checkingDisabled.size))

        val withOpt = plain.copyOf(plain.size + 11)
        writeUInt16(withOpt, 10, 1)
        var offset = plain.size
        withOpt[offset++] = 0
        writeUInt16(withOpt, offset, DNS_TYPE_OPT)
        offset += 2
        writeUInt16(withOpt, offset, 1232)
        offset += 2
        writeUInt32(withOpt, offset, 0x8000) // DO
        offset += 4
        writeUInt16(withOpt, offset, 0)
        assertFalse(isDnsRequestCacheEligible(withOpt, 0, withOpt.size))
    }

    @Test
    fun clientPatchRestoresCompleteOriginalQuestion() {
        val query = buildQueryPacket()
        query[0] = 0x55
        query[13] = 'E'.code.toByte()
        query[14] = 'X'.code.toByte()
        val response = buildPositiveResponse()

        assertTrue(patchDnsResponseForClient(response, 0, response.size, query, 0, query.size))

        assertEquals(0x55, response[0].toInt() and 0xFF)
        assertArrayEquals(
            query.copyOfRange(12, 12 + exampleQuestion().size),
            response.copyOfRange(12, 12 + exampleQuestion().size)
        )
    }

    @Test
    fun nxdomainWithCnameRemainsStructurallyValidButNeedsSoaForNegativeCache() {
        val response = buildCnameResponse()
        response[3] = 0x83.toByte()

        assertTrue(validateDnsMessageStructure(response))
        assertTrue(anyCnameTargetMatches(response) { it == "target.example.com" })
        assertNull(extractNegativeTtlSeconds(response))
    }

    @Test
    fun boundedNegativeTtlCapsByShortCnameAnswerTtl() {
        val response = buildNxDomainWithCname(cnameTtl = 60, soaTtl = 3600, soaMinimum = 3600)

        assertTrue(validateDnsMessageStructure(response))
        assertEquals(60L, minAnswerTtlSeconds(response))
        assertEquals(3600L, extractNegativeTtlSeconds(response))
        // 旧实现会按 3600 缓存整条链；封顶后以 CNAME 的 60 秒为准。
        assertEquals(60L, boundedNegativeCacheTtlSeconds(response))
        assertEquals(
            300L,
            boundedNegativeCacheTtlSeconds(buildNxDomainResponse(soaTtl = 86_400, soaMinimum = 300))
        )
    }

    private fun buildQueryPacket(): ByteArray {
        val question = exampleQuestion()
        val request = ByteArray(12 + question.size)
        request[0] = 0x12
        request[1] = 0x34
        writeUInt16(request, 4, 1)
        question.copyInto(request, destinationOffset = 12)
        return request
    }

    private fun buildPositiveResponse(): ByteArray {
        val question = exampleQuestion()
        val response = ByteArray(84)
        response[0] = 0x12
        response[1] = 0x34
        response[2] = 0x81.toByte()
        response[3] = 0x80.toByte()
        writeUInt16(response, 4, 1)
        writeUInt16(response, 6, 2)
        writeUInt16(response, 8, 0)
        writeUInt16(response, 10, 1)
        question.copyInto(response, destinationOffset = 12)

        var offset = 12 + question.size
        offset = writeAnswer(response, offset, type = 1, ttl = 30, rdata = byteArrayOf(1, 2, 3, 4))
        offset = writeAnswer(response, offset, type = 28, ttl = 86_400, rdata = ByteArray(16) { it.toByte() })
        response[offset++] = 0 // OPT root owner
        writeUInt16(response, offset, 41)
        offset += 2
        writeUInt16(response, offset, 1232)
        offset += 2
        writeUInt32(response, offset, 0x8000)
        offset += 4
        writeUInt16(response, offset, 0)
        offset += 2
        assertEquals(response.size, offset)
        return response
    }

    private fun exampleQuestion(): ByteArray {
        return byteArrayOf(
            7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(),
            'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0,
            0, 1, 0, 1
        )
    }

    private fun buildNxDomainResponse(soaTtl: Long, soaMinimum: Long): ByteArray {
        val question = exampleQuestion()
        // SOA rdata: mname(1,'a',0) + rname(1,'b',0) + 5 x u32.
        val soaRdata = byteArrayOf(1, 'a'.code.toByte(), 0, 1, 'b'.code.toByte(), 0) +
            u32(1) + u32(3600) + u32(600) + u32(604800) + u32(soaMinimum)
        val response = ByteArray(12 + question.size + 2 + 10 + soaRdata.size)
        response[0] = 0x12
        response[1] = 0x34
        response[2] = 0x81.toByte()
        response[3] = 0x83.toByte() // RCODE=3 NXDOMAIN
        writeUInt16(response, 4, 1)
        writeUInt16(response, 6, 0)
        writeUInt16(response, 8, 1)
        writeUInt16(response, 10, 0)
        question.copyInto(response, destinationOffset = 12)
        var offset = 12 + question.size
        writeUInt16(response, offset, 0xC00C)
        offset += 2
        writeUInt16(response, offset, 6) // SOA
        offset += 2
        writeUInt16(response, offset, 1)
        offset += 2
        writeUInt32(response, offset, soaTtl)
        offset += 4
        writeUInt16(response, offset, soaRdata.size)
        offset += 2
        soaRdata.copyInto(response, destinationOffset = offset)
        return response
    }

    private fun buildNxDomainResponseWithoutAuthority(): ByteArray {
        val question = exampleQuestion()
        val response = ByteArray(12 + question.size)
        response[0] = 0x12
        response[1] = 0x34
        response[2] = 0x81.toByte()
        response[3] = 0x83.toByte()
        writeUInt16(response, 4, 1)
        writeUInt16(response, 6, 0)
        writeUInt16(response, 8, 0)
        writeUInt16(response, 10, 0)
        question.copyInto(response, destinationOffset = 12)
        return response
    }

    private fun buildCnameResponse(): ByteArray {
        val question = exampleQuestion()
        val target = byteArrayOf(
            6, 'T'.code.toByte(), 'A'.code.toByte(), 'R'.code.toByte(),
            'G'.code.toByte(), 'E'.code.toByte(), 'T'.code.toByte(),
            7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(),
            'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0
        )
        val response = ByteArray(12 + question.size + 2 + 10 + target.size)
        response[0] = 0x12
        response[1] = 0x34
        response[2] = 0x81.toByte()
        response[3] = 0x80.toByte()
        writeUInt16(response, 4, 1)
        writeUInt16(response, 6, 1)
        writeUInt16(response, 8, 0)
        writeUInt16(response, 10, 0)
        question.copyInto(response, destinationOffset = 12)
        var offset = 12 + question.size
        writeUInt16(response, offset, 0xC00C)
        offset += 2
        writeUInt16(response, offset, 5) // CNAME
        offset += 2
        writeUInt16(response, offset, 1)
        offset += 2
        writeUInt32(response, offset, 3600)
        offset += 4
        writeUInt16(response, offset, target.size)
        offset += 2
        target.copyInto(response, destinationOffset = offset)
        return response
    }

    private fun buildNxDomainWithCname(cnameTtl: Long, soaTtl: Long, soaMinimum: Long): ByteArray {
        val question = exampleQuestion()
        val target = byteArrayOf(
            6, 'T'.code.toByte(), 'A'.code.toByte(), 'R'.code.toByte(),
            'G'.code.toByte(), 'E'.code.toByte(), 'T'.code.toByte(),
            7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(),
            'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(),
            'e'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0
        )
        val soaRdata = byteArrayOf(1, 'a'.code.toByte(), 0, 1, 'b'.code.toByte(), 0) +
            u32(1) + u32(3600) + u32(600) + u32(604800) + u32(soaMinimum)
        val response = ByteArray(
            12 + question.size + (2 + 10 + target.size) + (2 + 10 + soaRdata.size)
        )
        response[0] = 0x12
        response[1] = 0x34
        response[2] = 0x81.toByte()
        response[3] = 0x83.toByte() // NXDOMAIN
        writeUInt16(response, 4, 1)
        writeUInt16(response, 6, 1)
        writeUInt16(response, 8, 1)
        writeUInt16(response, 10, 0)
        question.copyInto(response, destinationOffset = 12)

        var offset = 12 + question.size
        writeUInt16(response, offset, 0xC00C)
        offset += 2
        writeUInt16(response, offset, 5) // CNAME
        offset += 2
        writeUInt16(response, offset, 1)
        offset += 2
        writeUInt32(response, offset, cnameTtl)
        offset += 4
        writeUInt16(response, offset, target.size)
        offset += 2
        target.copyInto(response, destinationOffset = offset)
        offset += target.size

        writeUInt16(response, offset, 0xC00C)
        offset += 2
        writeUInt16(response, offset, 6) // SOA
        offset += 2
        writeUInt16(response, offset, 1)
        offset += 2
        writeUInt32(response, offset, soaTtl)
        offset += 4
        writeUInt16(response, offset, soaRdata.size)
        offset += 2
        soaRdata.copyInto(response, destinationOffset = offset)
        return response
    }

    private fun u32(value: Long): ByteArray {
        val out = ByteArray(4)
        writeUInt32(out, 0, value)
        return out
    }

    private fun writeAnswer(data: ByteArray, start: Int, type: Int, ttl: Long, rdata: ByteArray): Int {
        var offset = start
        writeUInt16(data, offset, 0xC00C)
        offset += 2
        writeUInt16(data, offset, type)
        offset += 2
        writeUInt16(data, offset, 1)
        offset += 2
        writeUInt32(data, offset, ttl)
        offset += 4
        writeUInt16(data, offset, rdata.size)
        offset += 2
        rdata.copyInto(data, destinationOffset = offset)
        return offset + rdata.size
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    private fun readUInt32(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
    }

    private fun writeUInt16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeUInt32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = ((value ushr 24) and 0xFF).toByte()
        data[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        data[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 3] = (value and 0xFF).toByte()
    }
}
