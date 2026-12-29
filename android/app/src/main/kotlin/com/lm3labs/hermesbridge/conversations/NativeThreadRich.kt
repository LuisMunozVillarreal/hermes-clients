package com.lm3labs.hermesbridge.conversations

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.*
import android.view.View
import android.widget.*
import androidx.core.view.isVisible
import androidx.core.view.setPadding
import com.lm3labs.hermesbridge.R
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI

internal fun nativeThreadLink(url: String): Boolean = runCatching {
    val uri = URI(url)
    uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.rawUserInfo == null
}.getOrDefault(false)

private fun SpannableStringBuilder.style(start: Int, span: Any, end: Int = length) {
    if (end > start) setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
}

// Only text and presentation spans. No attributes, navigation, embedded objects or resource resolution.
internal fun nativeThreadHtml(source: String): Spanned {
    val out = SpannableStringBuilder()
    val open = mutableMapOf<String, Int>()
    val tags = Regex("""(?is)<\s*(/?)\s*([a-z0-9!]+)[^>]*>""")
    fun text(value: String) {
        out.append(value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&nbsp;", " ").replace("&#39;", "'").replace("&amp;", "&"))
    }
    var start = 0
    var skip: String? = null
    for (match in tags.findAll(source)) {
        val name = match.groupValues[2].lowercase()
        val close = match.groupValues[1].isNotEmpty()
        if (skip == null) text(source.substring(start, match.range.first))
        start = match.range.last + 1
        if (skip != null) {
            if (close && name == skip) skip = null
            continue
        }
        if (!close && name in setOf("script", "style", "head", "iframe", "svg", "object")) { skip = name; continue }
        val heading = name in listOf("h1", "h2", "h3", "h4", "h5", "h6")
        if (name == "br" || ((heading || name in listOf("li", "p", "div", "tr", "pre", "section")) &&
                out.isNotEmpty() && out.last() != '\n')) out.append('\n')
        if (!close) {
            if (name == "li") out.append("• ")
            if (name == "td" || name == "th") out.append("  ")
            open[name] = out.length
        } else {
            val pos = open.remove(name) ?: continue
            when (name) {
                "strong", "b", "th" -> out.style(pos, StyleSpan(Typeface.BOLD))
                "em", "i" -> out.style(pos, StyleSpan(Typeface.ITALIC))
                "code", "pre", "kbd" -> out.style(pos, TypefaceSpan("monospace"))
                "s", "del" -> out.style(pos, StrikethroughSpan())
                "u" -> out.style(pos, UnderlineSpan())
                "sup" -> out.style(pos, SuperscriptSpan())
                "sub" -> out.style(pos, SubscriptSpan())
                else -> if (heading) { out.style(pos, StyleSpan(Typeface.BOLD)); out.style(pos, RelativeSizeSpan(1.25f)) }
            }
        }
    }
    if (skip == null) text(source.substring(start))
    return out
}

private val tokens = Regex("""`([^`]+)`|!?\[([^\]]{0,512})]\(([^\s)]{1,2048})\)|https?://[^\s<>]+|\*\*(.+?)\*\*|__(.+?)__|~~(.+?)~~|\*([^*]+)\*|(?<!\w)_([^_]+)_(?!\w)|\[\^([^\]]{1,80})]|\${'$'}\${'$'}(.+?)\${'$'}\${'$'}|\${'$'}([^${'$'}]+)\${'$'}|\\\((.+?)\\\)|\\\[(.+?)\\]""")
private val formulaSymbols = mapOf("\\pi" to "π", "\\alpha" to "α", "\\beta" to "β", "\\theta" to "θ", "\\infty" to "∞",
    "\\sqrt" to "√", "\\times" to "×", "\\cdot" to "·", "\\sum" to "∑", "\\int" to "∫", "\\leq" to "≤", "\\geq" to "≥")
private fun math(text: String): CharSequence {
    val simple = Regex("""\\frac\{([^{}]+)}\{([^{}]+)}""").replace(text, "($1)⁄($2)")
    val value = formulaSymbols.entries.fold(simple) { s, entry -> s.replace(entry.key, entry.value) }
    val out = SpannableStringBuilder()
    var offset = 0
    for (m in Regex("""([_^])(?:\{([^{}]+)}|([a-zA-Z0-9]))""").findAll(value)) {
        out.append(value.substring(offset, m.range.first))
        val pos = out.length
        out.append(m.groupValues[2] + m.groupValues[3])
        out.style(pos, if (m.groupValues[1] == "^") SuperscriptSpan() else SubscriptSpan())
        out.style(pos, RelativeSizeSpan(.8f))
        offset = m.range.last + 1
    }
    return out.append(value.substring(offset))
}

private fun NativeThreadUi.inline(value: String, notes: Map<String, String>): CharSequence {
    if (value.length > 8192) return value
    val out = SpannableStringBuilder()
    var offset = 0
    for (match in tokens.findAll(value)) {
        out.append(value.substring(offset, match.range.first))
        val pos = out.length
        val group = (1 until match.groups.size).firstOrNull { match.groups[it] != null } ?: 0
        val body = match.groupValues[group]
        out.append(if (group >= 10) math(body) else body)
        when (group) {
            0, 2 -> {
                val url = if (group == 0) body else match.groupValues[3]
                if (body.isEmpty()) out.append(url)
                if (nativeThreadLink(url)) out.style(pos, object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        if (!active()) return
                        val base = host.api.origin.trimEnd('/') + WorkspacePolicy.UI_PATH + "#"
                        if (url.startsWith(base)) {
                            val params = Uri.parse("?" + url.removePrefix(base))
                            val session = params.getQueryParameter("session")
                            if (!session.isNullOrBlank()) {
                                host.open(session, params.getQueryParameter("message"))
                                return
                            }
                        }
                        dialog(AlertDialog.Builder(context).setTitle("Open external link?").setMessage(url)
                            .setNegativeButton("Cancel", null).setPositiveButton("Open") { _, _ ->
                                runAction("Could not open the link.") {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                                }
                            })
                    }
                })
            }
            1 -> { out.style(pos, TypefaceSpan("monospace")); out.style(pos, BackgroundColorSpan(color(R.color.surface_container))) }
            4, 5 -> out.style(pos, StyleSpan(Typeface.BOLD))
            6 -> out.style(pos, StrikethroughSpan())
            7, 8 -> out.style(pos, StyleSpan(Typeface.ITALIC))
            9 -> {
                out.style(pos, SuperscriptSpan())
                notes[body]?.let { note -> out.style(pos, object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        if (active()) dialog(AlertDialog.Builder(context).setTitle("Footnote $body").setMessage(note).setPositiveButton("Close", null))
                    }
                }) }
            }
            else -> out.style(pos, TypefaceSpan("serif"))
        }
        offset = match.range.last + 1
    }
    return out.append(value.substring(offset))
}

private fun NativeThreadUi.prose(text: CharSequence) = label(text).apply {
    setTextIsSelectable(true)
    if (text is Spanned && text.getSpans(0, text.length, ClickableSpan::class.java).isNotEmpty()) {
        movementMethod = LinkMovementMethod.getInstance()
    }
}

private val fence = Regex("""^\s{0,3}(`{3,}|~{3,})\s*([^\s]*)[^\n]*$""")
private val heading = Regex("""^(#{1,6})\s+(.*)""")
private val divider = Regex("""\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)+\|?""")
private val task = Regex("""^(\s*)[-*+]\s+(?:\[([ xX])]\s+)?""")
private val note = Regex("""^\[\^([^]]+)]:\s*(.*)""")

internal fun NativeThreadUi.rich(parent: LinearLayout, source: String) {
    if (source.isBlank()) return
    if (source.length > 150000 || source.count { it == '\n' } > 2000) { parent.addView(prose(source)); return }
    if (Regex("""(?i)^\s*<(?:!doctype\s+html\b|html\b)""").containsMatchIn(source)) {
        parent.addView(codePanel("html", source)); return
    }
    val lines = source.lines()
    val notes = lines.mapNotNull { note.matchEntire(it)?.groupValues?.let { g -> g[1] to g[2] } }.toMap()
    val paragraph = SpannableStringBuilder()
    var container = parent
    fun flush() {
        if (paragraph.isNotBlank()) container.addView(prose(SpannableStringBuilder(paragraph)))
        paragraph.clear(); paragraph.clearSpans()
    }
    var i = 0
    while (i < lines.size) {
        val line = lines[i++]
        val start = fence.matchEntire(line)
        if (start != null) {
            flush()
            val marker = start.groupValues[1]
            val from = i
            while (i < lines.size && !lines[i].trim().startsWith(marker)) i++
            container.addView(codePanel(start.groupValues[2].lowercase(), lines.subList(from, i).joinToString("\n")))
            i++; continue
        }
        if (line.trim() in listOf("<details>", "<details open>") && container === parent) {
            flush()
            val summary = lines.getOrNull(i)?.trim()?.takeIf { it.startsWith("<summary>") }
            if (summary != null) i++
            val box = column().apply { isVisible = line.contains("open") }
            parent.addView(button(summary?.removePrefix("<summary>")?.removeSuffix("</summary>") ?: "Details") { box.isVisible = !box.isVisible })
            parent.addView(box); container = box; continue
        }
        if (line.trim() == "</details>") { flush(); container = parent; continue }
        if ('|' in line && i < lines.size && divider.matches(lines[i].trim()) && line.count { it == '|' } < 32) {
            flush()
            val table = TableLayout(context)
            fun addRow(value: String, header: Boolean) {
                val row = TableRow(context)
                for (cell in value.trim().trim('|').split('|').take(32)) {
                    row.addView(prose(inline(cell.trim(), notes)).apply {
                        maxWidth = dp(280); setPadding(dp(8))
                        if (header) { setTypeface(null, Typeface.BOLD); setBackgroundColor(color(R.color.surface_container)) }
                    })
                }
                table.addView(row)
            }
            addRow(line, true); i++
            while (i < lines.size && '|' in lines[i] && table.childCount < 100) addRow(lines[i++], false)
            container.addView(strip(table)); continue
        }
        val title = heading.matchEntire(line)
        val bullet = task.find(line)
        val quote = line.startsWith('>')
        val text = when {
            title != null -> title.groupValues[2]
            quote -> line.drop(1).trimStart()
            bullet != null -> bullet.groupValues[1] + when (bullet.groupValues[2]) {
                "" -> "• "; " " -> "☐ "; else -> "☑ "
            } + line.drop(bullet.value.length)
            line == "---" || line == "***" -> "──────────"
            else -> line
        }
        if (paragraph.isNotEmpty()) paragraph.append('\n')
        val pos = paragraph.length
        paragraph.append(inline(text, notes))
        if (title != null) {
            paragraph.style(pos, StyleSpan(Typeface.BOLD))
            paragraph.style(pos, RelativeSizeSpan(1.55f - .08f * title.groupValues[1].length))
        }
        if (quote) paragraph.style(pos, QuoteSpan(color(R.color.primary)))
    }
    flush()
}

private fun NativeThreadUi.jsonNode(key: String, value: Any?, depth: Int = 0): View {
    val count = when (value) {
        is JSONArray -> value.length()
        is JSONObject -> value.length()
        else -> return label(key + (if (value is String) JSONObject.quote(value) else value.toString()), 14f)
    }
    val box = column()
    val child = column().apply { setPadding(dp(12), 0, 0, 0); isVisible = false }
    val title = key + if (value is JSONArray) "[$count]" else "{$count}"
    val toggle = button(title) {
        child.isVisible = !child.isVisible
        if (child.childCount == 0) {
            if (depth >= 12 || count > 100) child.addView(label("See source for this branch."))
            else if (value is JSONObject) value.keys().forEach { child.addView(jsonNode("$it: ", value.opt(it), depth + 1)) }
            else for (i in 0 until count) child.addView(jsonNode("$i: ", (value as JSONArray).opt(i), depth + 1))
        }
    }
    box.addView(toggle); box.addView(child)
    if (depth == 0) toggle.performClick()
    return box
}

private fun NativeThreadUi.diagram(text: String): View? {
    if (text.length > 10000) return null
    val lines = text.split(';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.size !in 2..80 || !Regex("(graph|flowchart) (TD|TB|LR|RL|BT)").matches(lines.first())) return null
    val box = column()
    val names = mutableMapOf<String, String>()
    val node = Regex("""([\w-]+)(?:\[(.+)]|\((.+)\)|\{(.+)})?""")
    val edges = lines.drop(1).map { line ->
        val parts = line.split("-->")
        if (parts.size < 2) return null
        parts.map { raw ->
            val m = node.matchEntire(raw.trim()) ?: return null
            val id = m.groupValues[1]
            m.groupValues.drop(2).firstOrNull { it.isNotEmpty() }?.let { names[id] = it }
            id
        }
    }
    for (path in edges) {
        val chain = row()
        path.forEachIndexed { i, id ->
            if (i != 0) chain.addView(label(" → "))
            chain.addView(label(names[id] ?: id).apply { setPadding(dp(8)); setBackgroundColor(color(R.color.primary_container)) })
        }
        box.addView(strip(chain))
    }
    return box
}

private fun NativeThreadUi.codePanel(language: String, text: String): View {
    val box = column().apply { setBackgroundColor(color(R.color.surface_container)) }
    val bar = row()
    val diff = language == "diff" || language == "patch"
    val html = language in listOf("html", "htm", "artifact")
    val styled = SpannableStringBuilder(text)
    if (text.length < 50000 && language.isNotEmpty()) {
        val pattern = if (diff) Regex("(?m)^[+-].*") else Regex("""\b(val|var|class|fun|def|return|function|if|else|for|in|const|let|true|false|null|import|async|await|public|private|static|void|int|new|while)\b""")
        pattern.findAll(text).take(1500).forEach {
            styled.style(it.range.first, ForegroundColorSpan(color(if (diff && it.value.startsWith('-')) R.color.error else R.color.primary)), it.range.last + 1)
        }
    }
    val source = strip(column().apply { addView(prose(styled).apply { typeface = Typeface.MONOSPACE; textSize = 14f }) })
    bar.addView(label(language.ifBlank { "Code" }, 13f))
    bar.addView(button("Copy") { copy(text) })
    box.addView(strip(bar)); box.addView(source)
    if (diff) bar.addView(button("Changes") { source.isVisible = !source.isVisible })
    val preview = when {
        html -> prose(nativeThreadHtml(text))
        language == "mermaid" -> diagram(text)
        language == "json" && text.length <= 100000 && text.count { it == '[' || it == '{' } <= 128 ->
            runCatching { JSONTokener(text).nextValue() }.getOrNull()?.let { jsonNode("", it) }
        else -> null
    }
    if (preview != null) {
        box.addView(preview)
        val title = when (language) { "json" -> "Tree"; "mermaid" -> "Diagram"; else -> "Preview" }
        preview.isVisible = !html; source.isVisible = html
        bar.addView(button(if (html) title else "Source") {
            preview.isVisible = !preview.isVisible
            source.isVisible = !preview.isVisible
            it.text = if (preview.isVisible) "Source" else title
        })
        if (html) bar.addView(button("Fullscreen") {
            val dialog = dialog(AlertDialog.Builder(context).setTitle("Static HTML preview")
                .setView(ScrollView(context).apply { addView(prose(nativeThreadHtml(text))) }).setPositiveButton("Close", null))
            dialog.window?.setLayout(-1, -1)
        })
    }
    return box
}
