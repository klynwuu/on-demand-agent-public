package dev.r1reborn.agent0.core

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Reads the app's string resources straight from src/main/res (unit tests run in the module
 * directory), so pure-JVM code can be tested with the words the app really uses.
 */
object ResStrings {
    class Entry(val value: String, val translatable: Boolean)

    private fun file(dir: String, name: String): File {
        val f = File("src/main/res/$dir/$name")
        return if (f.isFile) f else File("app/src/main/res/$dir/$name")
    }

    fun load(dir: String, name: String = "strings.xml", tag: String = "string"): Map<String, Entry> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file(dir, name))
        val nodes = doc.getElementsByTagName(tag)
        val out = LinkedHashMap<String, Entry>()
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as Element
            out[e.getAttribute("name")] = Entry(unescape(e.textContent), e.getAttribute("translatable") != "false")
        }
        return out
    }

    /** Android's escapes in string resources: \n, \', \", \\ and surrounding quotes. */
    fun unescape(raw: String): String {
        var s = raw
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length - 1)
        val b = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> b.append('\n')
                    't' -> b.append('\t')
                    else -> b.append(n)
                }
                i += 2
            } else {
                b.append(c)
                i++
            }
        }
        return b.toString()
    }

    /** The recording title words of one language, as App.words() builds them on the device. */
    fun words(dir: String): TitleWords {
        val s = load(dir)
        return TitleWords(
            first = s.getValue("title_rec").value,
            part = s.getValue("title_rec_part").value,
            firstRecovered = s.getValue("title_rec_recovered").value,
            partRecovered = s.getValue("title_rec_part_recovered").value,
        )
    }

    val zh: TitleWords by lazy { words("values-zh-rCN") }
    val en: TitleWords by lazy { words("values") }
    val both: List<TitleWords> get() = listOf(zh, en)
}
