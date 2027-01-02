package com.example.zhipuquota.data

/**
 * web_fetch 的 HTML 内容加工（纯 Kotlin，无 Android 依赖，可单测）：
 * - HtmlMarkdown：HTML → Markdown（保留链接/表格/代码块/列表/标题）
 * - HttpBodyDecoder：响应字节按 声明编码 解码（头 charset → BOM → meta → UTF-8）
 */

/** HTML → Markdown：正则分块转换。网页千奇百怪，追求常见结构正确而非完备。 */
internal object HtmlMarkdown {

    fun toMarkdown(html: String): String {
        var s = html.replace("\r\n", "\n").replace("\r", "\n")
        // 1) 整块移除：脚本样式与非正文区域
        s = Regex("""(?is)<(script|style|head|nav|footer|noscript|svg|iframe|form|button|select|template)[^>]*>.*?</\1>""")
            .replace(s, " ")
        s = Regex("""(?is)<!--.*?-->""").replace(s, " ")
        // 2) 保险箱：块转换结果暂存，避免被后续行内/剥标签处理破坏。
        //    占位符用 SOH 控制字符包裹：正文不会出现，纯数字会被自然文本撞坏
        val vault = mutableListOf<String>()
        val sep = 1.toChar().toString()
        fun stash(content: String): String {
            vault += content
            return "$sep${vault.size - 1}$sep"
        }
        // pre 代码块：内部不做任何结构转换，只剥标签 + 解实体
        s = Regex("""(?is)<pre[^>]*>(.*?)</pre>""").replace(s) { m ->
            val code = decodeEntities(stripTags(m.groupValues[1])).trim()
            val fence = if (code.contains("```")) "````" else "```"
            stash("$fence\n$code\n$fence")
        }
        // 表格 → 管道表
        s = Regex("""(?is)<table[^>]*>(.*?)</table>""").replace(s) { m -> stash(tableToMd(m.groupValues[1])) }
        // 3) 有序列表编号（先于全局 li 处理，避免双重前缀）
        s = Regex("""(?is)<ol[^>]*>(.*?)</ol>""").replace(s) { m ->
            var i = 0
            Regex("""(?is)<li[^>]*>""").replace(m.groupValues[1]) { "${++i}. " }
        }
        // 4) 块级标签 → 换行/结构标记
        s = Regex("""(?i)<br\s*/?>""").replace(s, "\n")
        s = Regex("""(?i)</(p|div|section|article|li|tr|h[1-6]|blockquote|ul|ol|table|dl|dt|dd)>""").replace(s, "\n")
        s = Regex("""(?i)<hr\s*/?>""").replace(s, "\n\n---\n\n")
        s = Regex("""(?i)<h([1-6])[^>]*>""").replace(s) { "\n" + "#".repeat(it.groupValues[1].toInt()) + " " }
        s = Regex("""(?i)<li[^>]*>""").replace(s, "- ")
        s = Regex("""(?i)<blockquote[^>]*>""").replace(s, "\n> ")
        // 5) 行内元素：链接/图片/强调/行内码
        s = Regex("""(?is)<a\s[^>]*href="([^"]+)"[^>]*>(.*?)</a>""").replace(s) { m ->
            val txt = decodeEntities(stripTags(m.groupValues[2])).trim().replace("\n", " ")
            if (txt.isEmpty()) "" else "[${txt}](${m.groupValues[1]})"
        }
        s = Regex("""(?is)<img\s[^>]*src="([^"]+)"[^>]*>""").replace(s) { m ->
            val alt = Regex("""(?i)alt="([^"]*)"""").find(m.value)?.groupValues?.get(1) ?: ""
            "![${decodeEntities(alt)}](${m.groupValues[1]})"
        }
        s = Regex("""(?i)</?(strong|b)>""").replace(s, "**")
        s = Regex("""(?i)</?(em|i)>""").replace(s, "*")
        s = Regex("""(?i)</?code>""").replace(s, "`")
        // 6) 剥掉其余标签 + 解实体 + 空白整理
        s = decodeEntities(stripTags(s))
        s = s.lines().joinToString("\n") { it.trim() }.replace(Regex("\n{3,}"), "\n\n")
        // 7) 还原保险箱
        for (i in vault.indices) s = s.replace("$sep$i$sep", vault[i])
        return s.trim()
    }

    /** <table> 内部 → 管道表；首行为 th 时输出表头分隔行。 */
    private fun tableToMd(inner: String): String {
        data class Cell(val head: Boolean, val text: String)
        val rows = Regex("""(?is)<tr[^>]*>(.*?)</tr>""").findAll(inner).map { m ->
            Regex("""(?is)<(th|td)[^>]*>(.*?)</\1>""").findAll(m.groupValues[1]).map {
                Cell(
                    it.groupValues[1].equals("th", true),
                    decodeEntities(stripTags(it.groupValues[2]))
                        .replace(Regex("""\s+"""), " ").trim().replace("|", "\\|")
                )
            }.toList()
        }.filter { it.isNotEmpty() }.toList()
        if (rows.isEmpty()) return ""
        val first = rows.first()
        val hasHead = first.isNotEmpty() && first.count { it.head } * 2 >= first.size
        val sb = StringBuilder()
        rows.forEachIndexed { ri, cells ->
            sb.append("| ").append(cells.joinToString(" | ") { it.text }).append(" |")
            if (ri == 0 && hasHead) sb.append("\n|").append(cells.joinToString("|") { "---" }).append("|")
            sb.append("\n")
        }
        return sb.toString().trim('\n')
    }

    private fun stripTags(s: String): String = Regex("""<[^>]+>""").replace(s, " ")

    /** 常用命名实体 + 数字实体（十进制/十六进制，含增补平面码点）。 */
    private val namedEntities = mapOf(
        "nbsp" to " ", "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "mdash" to "—", "ndash" to "–", "hellip" to "…", "ldquo" to "“", "rdquo" to "”",
        "lsquo" to "‘", "rsquo" to "’", "middot" to "·", "bull" to "•", "copy" to "©",
        "reg" to "®", "trade" to "™", "deg" to "°", "times" to "×", "divide" to "÷",
        "emsp" to " ", "ensp" to " ", "laquo" to "«", "raquo" to "»", "plusmn" to "±"
    )

    internal fun decodeEntities(s: String): String {
        var r = Regex("""&#x([0-9A-Fa-f]+);""").replace(s) { m ->
            codePoint(m.groupValues[1].toIntOrNull(16)) ?: m.value
        }
        r = Regex("""&#(\d+);""").replace(r) { m -> codePoint(m.groupValues[1].toIntOrNull()) ?: m.value }
        return Regex("""&([A-Za-z][A-Za-z0-9]*);""").replace(r) { m -> namedEntities[m.groupValues[1]] ?: m.value }
    }

    private fun codePoint(v: Int?): String? =
        v?.takeIf { it in 1..0x10FFFF }?.let { runCatching { StringBuilder().appendCodePoint(it).toString() }.getOrNull() }
}

/** 响应体字节 → 文本：HTTP 头 charset → BOM →（HTML 时）meta 声明 → UTF-8 兜底。 */
internal object HttpBodyDecoder {

    fun decode(bytes: ByteArray, contentType: String?, isHtml: Boolean): String {
        // 1) Content-Type 头里的 charset 最权威
        contentType?.let { ct ->
            Regex("""(?i)charset=([\w-]+)""").find(ct)?.groupValues?.get(1)?.let { name ->
                runCatching { return String(bytes, java.nio.charset.Charset.forName(name)) }
            }
        }
        // 2) BOM
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        // 3) HTML meta 声明：GBK 系页面头部是 ASCII 兼容字节，按 ISO-8859-1 读前 2KB 扫描不丢信息
        if (isHtml) {
            val head = String(bytes.copyOfRange(0, minOf(bytes.size, 2048)), Charsets.ISO_8859_1)
            val name = Regex("""(?i)charset\s*=\s*["']?\s*([\w-]+)""").find(head)?.groupValues?.get(1)
            if (name != null && !name.equals("utf-8", true) && !name.equals("utf8", true)) {
                runCatching { return String(bytes, java.nio.charset.Charset.forName(name)) }
            }
        }
        // 4) 兜底 UTF-8
        return String(bytes, Charsets.UTF_8)
    }
}
