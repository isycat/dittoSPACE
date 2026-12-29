package space.ditto.web.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import org.w3c.dom.DOMRect
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import space.ditto.web.Ui

/** A period picked with one press, such as the last seven days. */
class DateShortcut(val label: String, val from: String, val to: String)

/** What the open date picker edits. [end] is null while a single day is picked. */
class DateRequest(
    val anchor: DOMRect,
    val start: String,
    val end: String?,
    val mayBeEmpty: Boolean,
    val shortcuts: List<DateShortcut>,
    val onPick: (String, String) -> Unit,
)

private fun anchorOf(e: Event): DOMRect? = (e.target as? Element)?.closest("button")?.getBoundingClientRect()

/** Opens the picker for one day under the button that was pressed. [onPick] gets an ISO date, or "" after Clear. */
fun openDatePicker(e: Event, day: String, mayBeEmpty: Boolean = true, onPick: (String) -> Unit) {
    val at = anchorOf(e) ?: return
    Ui.datePick = DateRequest(at, day, null, mayBeEmpty, emptyList()) { d, _ -> onPick(d) }
}

/** Opens the picker for a period. */
fun openPeriodPicker(e: Event, from: String, to: String, shortcuts: List<DateShortcut>, onPick: (String, String) -> Unit) {
    val at = anchorOf(e) ?: return
    Ui.datePick = DateRequest(at, from, to, false, shortcuts, onPick)
}

/** The one date picker of the app, drawn over everything. */
@Composable
fun DatePickerLayer() {
    val r = Ui.datePick ?: return
    key(r) {
        // On a phone the layer dims the page.
        MenuScrim("datescrim", sheet = window.innerWidth < 600) { Ui.datePick = null }
        PickerPanel(r)
    }
}

@Composable
private fun PickerPanel(r: DateRequest) {
    val period = r.end != null
    val today = remember { todayIso() }
    var start by remember { mutableStateOf(r.start) }
    /** Null while a period has its first end only. */
    var end by remember { mutableStateOf(r.end) }
    val opened = (r.end ?: r.start).ifEmpty { today }
    var lit by remember { mutableStateOf(opened) }
    var pointed by remember { mutableStateOf<String?>(null) }
    val (year, month, _) = parseIsoParts(lit) ?: parseIsoParts(today)!!

    fun done(from: String, to: String) { Ui.datePick = null; val (a, b) = normalizeDateRange(from, to); r.onPick(a, b) }
    fun confirm() = done(start, if (period) end ?: start else start)
    fun press(iso: String) {
        lit = iso
        when {
            !period -> start = iso
            end != null -> { start = iso; end = null; pointed = null }
            else -> { val (a, b) = normalizeDateRange(start, iso); start = a; end = b }
        }
    }
    val (from, to) = when {
        !period -> start to start
        else -> normalizeDateRange(start, end ?: pointed ?: start)
    }

    val behavior = dialogBehavior(
        dragHandleSelector = ".datehead",
        onEnter = { if (start.isNotEmpty()) confirm() },
        onEscape = { Ui.datePick = null },
    )
    Div({
        classes("pop", "datepop"); attr("role", "dialog"); attr("aria-modal", "true")
        attr("aria-label", if (period) "Choose a period" else "Choose a date")
        onClick { it.stopPropagation() }
        onKeyDown { e ->
            if (e.key == "Escape") return@onKeyDown
            e.stopPropagation()
        }
        ref { el ->
            place(el, r.anchor)
            behavior(el)
        }
    }) {
        Div({ classes("datefields") }) {
            TypedDay(if (period) "Start" else "Date", start, onEnter = ::confirm) { start = it; if (it.isNotEmpty()) lit = it }
            if (period) TypedDay("End", end.orEmpty(), onEnter = ::confirm) { if (it.isNotEmpty()) { end = it; lit = it } }
        }
        Div({ classes("datehead") }) {
            Stepper(
                "month", MONTH_SHORT[month - 1], { lit = addMonthsIso(lit, it) },
                { MONTH_FULL.mapIndexed { i, name -> MenuItem("", name, checked = i == month - 1) { lit = addMonthsIso(lit, i + 1 - month) } } },
            )
            Stepper(
                "year", year.toString(), { lit = addMonthsIso(lit, it * 12) },
                { (year - 6..year + 6).map { y -> MenuItem("", y.toString(), checked = y == year) { lit = addMonthsIso(lit, (y - year) * 12) } } },
            )
        }
        Div({ classes("dategrid", "dateweek"); attr("aria-hidden", "true") }) {
            WEEKDAY_FULL.forEach { Span { Text(it.take(1)) } }
        }
        val first = isoFromParts(year, month, 1)
        val gridStart = addDaysIso(first, -weekdayMon0(first))
        val weeks = (weekdayMon0(first) + monthDaysCount(year, month) + 6) / 7
        Div({
            classes("dategrid"); attr("role", "grid")
            onMouseLeave { pointed = null }
            onKeyDown { e ->
                val step = when (e.key) {
                    "ArrowLeft" -> addDaysIso(lit, -1)
                    "ArrowRight" -> addDaysIso(lit, 1)
                    "ArrowUp" -> addDaysIso(lit, -7)
                    "ArrowDown" -> addDaysIso(lit, 7)
                    "PageUp" -> addMonthsIso(lit, -1)
                    "PageDown" -> addMonthsIso(lit, 1)
                    else -> return@onKeyDown
                }
                e.preventDefault()
                lit = step
                if (period && end == null) pointed = step
                window.requestAnimationFrame { (document.querySelector(".datepop [data-day='$step']") as? HTMLElement)?.focus() }
            }
        }) {
            for (i in 0 until weeks * 7) {
                val iso = addDaysIso(gridStart, i)
                val (_, m, d) = parseIsoParts(iso)!!
                val isEnd = start.isNotEmpty() && (iso == from || iso == to)
                Button({
                    classes("dateday"); attr("type", "button"); attr("data-day", iso)
                    attr("tabindex", if (iso == lit) "0" else "-1")
                    attr("aria-label", "${WEEKDAY_FULL[i % 7]} ${dayLabel(iso, alwaysYear = true)}")
                    attr("aria-pressed", isEnd.toString())
                    if (m != month) classes("other")
                    if (iso == today) classes("today")
                    if (isEnd) classes("end")
                    if (from != to) {
                        if (iso in from..to) classes("band")
                        if (iso == from) classes("first")
                        if (iso == to) classes("last")
                    }
                    onMouseEnter { if (period && end == null) pointed = iso }
                    onClick { press(iso) }
                    onDoubleClick { if (!period) done(iso, iso) }
                }) { Span { Text(d.toString()) } }
            }
        }
        if (r.shortcuts.isNotEmpty()) Div({ classes("dateshort") }) {
            r.shortcuts.forEach { s ->
                Button({
                    classes("chip"); attr("type", "button"); attr("aria-pressed", (s.from == start && s.to == end).toString())
                    onClick { done(s.from, s.to) }
                }) { Text(s.label) }
            }
        }
        Div({ classes("datefoot") }) {
            if (r.mayBeEmpty) FootButton("Clear", off = r.start.isEmpty() && start.isEmpty(), disabledReason = "No date set") { done("", "") }
            Span({ classes("grow") })
            FootButton("Cancel") { Ui.datePick = null }
            FootButton(if (period) "Apply" else "OK", off = start.isEmpty(), disabledReason = "Pick a date first") { confirm() }
        }
    }
}

@Composable
private fun FootButton(label: String, off: Boolean = false, disabledReason: String? = null, onPress: () -> Unit) {
    Button({
        classes("btn", "txt"); attr("type", "button")
        if (off) {
            attr("disabled", "")
            disabledReason?.let { attr("title", it) }
        }
        onClick { onPress() }
    }) { Text(label) }
}

/** A date as text. It keeps what is typed as it is and hands on every whole date. */
@Composable
private fun TypedDay(label: String, iso: String, onEnter: () -> Unit, onDay: (String) -> Unit) {
    var text by remember { mutableStateOf(typedDate(iso)) }
    var seen by remember { mutableStateOf(iso) }
    if (iso != seen) { seen = iso; if (parseTyped(text) != iso) text = typedDate(iso) }
    val wrong = text.isNotBlank() && text.length >= 8 && parseTyped(text) == null
    E("label", "inp datefield" + if (wrong) " bad" else "") {
        E("span", "lab") { Text(label) }
        Input(InputType.Text) {
            attr("inputmode", "numeric"); attr("autocomplete", "off"); attr("placeholder", typedHint); attr("aria-invalid", wrong.toString())
            value(text)
            onInput { e -> text = e.value; parseTyped(e.value)?.let { seen = it; onDay(it) } }
            onFocus { (it.target as? org.w3c.dom.HTMLInputElement)?.select() }
            onBlur { if (parseTyped(text) == null) text = typedDate(iso) }
            onKeyDown { e -> if (e.key == "Enter" && parseTyped(text) != null) { e.preventDefault(); onEnter() } }
        }
    }
}

/** An arrow back, a menu of all choices and an arrow on. */
@Composable
private fun Stepper(what: String, shown: String, step: (Int) -> Unit, choices: () -> List<MenuItem>) {
    Div({ classes("datestep") }) {
        Button({ classes("ib"); attr("type", "button"); attr("title", "Previous $what"); attr("aria-label", "Previous $what"); onClick { step(-1) } }) { Icon("chevron_left") }
        Button({
            classes("btn", "txt"); attr("type", "button"); attr("aria-haspopup", "menu"); attr("title", "Choose $what"); attr("aria-label", "Choose the $what, $shown now")
            onClick { openMenu(it.nativeEvent, choices()) }
        }) { Text(shown); Icon("expand_more", "s") }
        Button({ classes("ib"); attr("type", "button"); attr("title", "Next $what"); attr("aria-label", "Next $what"); onClick { step(1) } }) { Icon("chevron_right") }
    }
}

private const val EDGE = 8.0

private fun place(el: HTMLElement, at: DOMRect) {
    val w = el.offsetWidth.toDouble(); val h = el.offsetHeight.toDouble()
    val vw = window.innerWidth.toDouble(); val vh = window.innerHeight.toDouble()
    val below = at.bottom + 4 + h <= vh - EDGE
    val top = if (below) at.bottom + 4 else if (at.top - 4 - h >= EDGE) at.top - 4 - h else vh - h - EDGE
    el.style.left = "${at.left.coerceIn(EDGE, (vw - w - EDGE).coerceAtLeast(EDGE))}px"
    el.style.top = "${top.coerceAtLeast(EDGE)}px"
}

/** A date in a form: shows the day, opens the picker, and has a cross that empties it. */
@Composable
fun DateField(day: String, label: String, cls: String = "inp pick", empty: String = "None", onPick: (String) -> Unit) {
    E("span", "datewrap") {
        Button({
            classes(*cls.split(' ').filter { it.isNotEmpty() }.toTypedArray()); attr("type", "button"); attr("aria-haspopup", "dialog")
            attr("aria-label", if (day.isEmpty()) label else "$label, ${dayLabel(day)}")
            if (day.isNotEmpty()) classes("hasx")
            onClick { e -> e.stopPropagation(); openDatePicker(e.nativeEvent, day, onPick = onPick) }
        }) {
            Icon("schedule", "s")
            Span({ if (day.isEmpty()) classes("mut") }) { Text(if (day.isEmpty()) empty else dayLabel(day)) }
        }
        if (day.isNotEmpty()) Button({
            classes("datex"); attr("type", "button"); attr("title", "Clear ${label.lowercase()}"); attr("aria-label", "Clear ${label.lowercase()}")
            onClick { e -> e.stopPropagation(); onPick("") }
        }) { Icon("close", "s") }
    }
}
