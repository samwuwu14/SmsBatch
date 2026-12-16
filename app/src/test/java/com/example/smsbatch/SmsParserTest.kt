package com.example.smsbatch

import org.junit.Assert.assertEquals
import org.junit.Test

class SmsParserTest {

    @Test
    fun parsesMultipleMessagesAndCleansJunk() {
        val input = """
            客户电话：13800138000
            【催告通知】
            尊敬的客户，请尽快处理欠款。

            客户电话：13900139000
            【催告通知】
            您好，温馨提醒您及时还款。
        """.trimIndent()

        val result = SmsParser.parse(input)

        assertEquals(2, result.size)
        assertEquals("13800138000", result[0].phone)
        assertEquals("尊敬的客户，请尽快处理欠款。", result[0].content)
        assertEquals("13900139000", result[1].phone)
        assertEquals("您好，温馨提醒您及时还款。", result[1].content)
    }

    @Test
    fun normalizesPlus86AndSeparators() {
        val input = "客户电话：+86 138-0013-8000\n【催告通知】\n您好"

        val result = SmsParser.parse(input)

        assertEquals(1, result.size)
        assertEquals("13800138000", result[0].phone)
        assertEquals("您好", result[0].content)
    }

    @Test
    fun removesEmptyLines() {
        val input = "13700137000\n\n【催告通知】\n\n第一行\n\n第二行\n"

        val result = SmsParser.parse(input)

        assertEquals(1, result.size)
        assertEquals("第一行\n第二行", result[0].content)
    }

    @Test
    fun onlyLabeledIgnoresPhoneNumbersInsideContent() {
        val input = "客户电话：13800138000\n内容里有客服 13900139000 请注意\n\n客户电话：13700137000\n您好"

        val result = SmsParser.parse(input, onlyLabeled = true)

        assertEquals(2, result.size)
        assertEquals("13800138000", result[0].phone)
        assertEquals("内容里有客服 13900139000 请注意", result[0].content)
        assertEquals("13700137000", result[1].phone)
        assertEquals("您好", result[1].content)
    }

    @Test
    fun parsesLandlineNumbers() {
        val input = "客户电话：010-12345678\n【催告通知】\n您好，请回电。\n\n客户电话：0755 12345678\n您好，请处理。"

        val result = SmsParser.parse(input)

        assertEquals(2, result.size)
        assertEquals("01012345678", result[0].phone)
        assertEquals("您好，请回电。", result[0].content)
        assertEquals("075512345678", result[1].phone)
        assertEquals("您好，请处理。", result[1].content)
    }

    @Test
    fun parsesMixedMobileAndLandline() {
        val input = "13800138000\n第一条\n010-87654321\n第二条"

        val result = SmsParser.parse(input)

        assertEquals(2, result.size)
        assertEquals("13800138000", result[0].phone)
        assertEquals("第一条", result[0].content)
        assertEquals("01087654321", result[1].phone)
        assertEquals("第二条", result[1].content)
    }

    @Test
    fun mergeDuplicatesDeduplicatesLinesAndKeepsOrder() {
        val parsed = listOf(
            ParsedSms("13800138000", "第一行\n共同内容"),
            ParsedSms("13900139000", "其他内容"),
            ParsedSms("13800138000", "共同内容\n第二行")
        )

        val result = SmsParser.mergeDuplicates(parsed)

        assertEquals(2, result.size)
        assertEquals("13800138000", result[0].phone)
        assertEquals("第一行\n共同内容\n第二行", result[0].content)
        assertEquals("13900139000", result[1].phone)
        assertEquals("其他内容", result[1].content)
    }

    @Test
    fun isMobileDistinguishesLandline() {
        assertEquals(true, SmsParser.isMobile("13800138000"))
        assertEquals(true, SmsParser.isMobile("+86 13800138000"))
        assertEquals(false, SmsParser.isMobile("01012345678"))
        assertEquals(false, SmsParser.isMobile("075512345678"))
    }
}
