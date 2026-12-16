package com.example.smsbatch

/**
 * 一条待发送短信：号码 + 内容 + 是否选中。
 */
data class ParsedSms(
    var phone: String,
    var content: String,
    var selected: Boolean = true
)

/** 一条解析后的短信，可编辑、勾选、APP 内发送或跳转系统短信。 */
data class DraftItem(
    var phone: String,
    var content: String,
    var selected: Boolean = true,
    var sent: Boolean = false,
    var sentVia: String = ""
)

/**
 * 按电话号码切分文本并清洗内容。
 *
 * 规则：
 * 1. 识别中国大陆手机号（1[3-9] 开头 11 位）和固话（0 开头，3/4 位区号 + 7/8 位号码），
 *    兼容 +86、86、空格和短横线分隔；
 * 2. 每个号码作为分隔符，其后到下一个号码之前的文字即为该条短信内容；
 *    onlyLabeled = true 时只识别「客户电话：」后面的号码，避免正文号码被误拆；
 * 3. 去掉空行，去掉固定文字【催告通知】和客户电话：；
 * 4. 号码归一化为纯数字（去掉 +86 和分隔符）。
 */
object SmsParser {

    private data class PhoneMatch(val delimiterRange: IntRange, val valueRange: IntRange)

    private const val PHONE_PATTERN =
        """(?:\+?86[\s-]?)?(?:1[3-9](?:[\s-]?\d){9}|0\d{2,3}(?:[\s-]?\d){7,8})"""

    private val phoneRegex = Regex(PHONE_PATTERN)
    private val labeledRegex = Regex("""客户电话\s*[:：]\s*($PHONE_PATTERN)""")
    private val mobileOnlyRegex = Regex("""^1[3-9]\d{9}$""")

    /** 是否为可接收短信的大陆手机号；固话返回 false。兼容手输 +86。 */
    fun isMobile(phone: String): Boolean {
        var digits = phone.filter { it.isDigit() }
        if (digits.length == 13 && digits.startsWith("86")) digits = digits.substring(2)
        return mobileOnlyRegex.matches(digits)
    }

    private val junkTokens = listOf(
        "【催告通知】",
        "[催告通知]",
        "客户电话：",
        "客户电话:",
        "客户电话"
    )

    fun parse(input: String, onlyLabeled: Boolean = false): List<ParsedSms> {
        val matches = if (onlyLabeled) {
            labeledRegex.findAll(input).map {
                PhoneMatch(it.range, it.groups[1]!!.range)
            }.toList()
        } else {
            phoneRegex.findAll(input).map {
                PhoneMatch(it.range, it.range)
            }.toList()
        }
        if (matches.isEmpty()) return emptyList()

        val result = mutableListOf<ParsedSms>()
        for (i in matches.indices) {
            val raw = matches[i].valueRange
            val phone = normalizePhone(input.substring(raw.first, raw.last + 1))
            val from = matches[i].delimiterRange.last + 1
            val to = if (i + 1 < matches.size) matches[i + 1].delimiterRange.first else input.length
            val content = clean(input.substring(from, to))
            if (content.isNotEmpty()) {
                result.add(ParsedSms(phone, content))
            }
        }
        return result
    }

    private fun normalizePhone(raw: String): String {
        var digits = raw.filter { it.isDigit() }
        if (digits.length == 13 && digits.startsWith("86")) {
            digits = digits.substring(2)
        }
        return digits
    }

    private fun clean(raw: String): String {
        var text = raw
        junkTokens.forEach { text = text.replace(it, "") }
        return text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .trim()
    }

    /** 同一号码的多条内容合并为一条，按行去重并保持原有顺序。 */
    fun mergeDuplicates(parsed: List<ParsedSms>): List<ParsedSms> {
        val result = mutableListOf<ParsedSms>()
        val byPhone = linkedMapOf<String, ParsedSms>()
        for (item in parsed) {
            val existing = byPhone[item.phone]
            if (existing == null) {
                result.add(ParsedSms(item.phone, item.content, item.selected))
                byPhone[item.phone] = result.last()
            } else {
                val lines = existing.content.lines() + item.content.lines()
                existing.content = lines.map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .joinToString("\n")
            }
        }
        return result
    }
}
