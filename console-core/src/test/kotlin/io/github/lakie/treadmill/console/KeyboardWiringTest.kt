package io.github.lakie.treadmill.console

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Сторож екранної клавіатури (за вихідним кодом `:app`): кожне поле вводу створюється лише через
 * `Keyboard.field` (там `imeOptions` = ✓ і сховати), клавіатура ховається при навігації, діалогах,
 * старті руху й дотику поза полем; головна активність — `stateAlwaysHidden|adjustPan`.
 */
class KeyboardWiringTest {
    private val app = File("../app/src/main")
    private val kotlinDir = File(app, "kotlin/io/github/lakie/treadmill/app")

    private fun code(f: File) = f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")

    @Test
    fun `every EditText in the app goes through Keyboard field with imeOptions`() {
        val sources = kotlinDir.walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(sources.size > 20)
        val helper = File(kotlinDir, "ui/Keyboard.kt")
        val offenders = sources.filter { it != helper }.flatMap { f ->
            Regex("""\b(EditText|AutoCompleteTextView|SearchView)\s*\(""").findAll(code(f)).map { "${f.name}: ${it.value}" }.toList()
        }
        assertEquals(emptyList(), offenders, "поле вводу — лише Keyboard.field(...)")
        val h = code(helper)
        assertTrue("EditText(context)" in h)
        assertTrue("imeOptions = EditorInfo.IME_ACTION_DONE" in h)
        assertTrue("setOnEditorActionListener" in h && "hide(v)" in h)
        assertTrue("hideSoftInputFromWindow" in h && "clearFocus()" in h)
        // Немає ручного перевизначення imeOptions поза хелпером.
        assertTrue(sources.filter { it != helper }.none { "imeOptions" in code(it) })
        // Поля справді є (профілі, налаштування, автооновлення, плагіни).
        assertTrue(sources.count { "Keyboard.field(" in code(it) } >= 4)
    }

    @Test
    fun `keyboard is hidden on navigation, page change, belt start, dialogs and touch outside`() {
        val shell = code(File(kotlinDir, "ui/Shell.kt"))
        val nav = shell.substring(shell.indexOf("fun navigate(page: Page)")).substringBefore("\n    }")
        assertTrue("Keyboard.hide(a)" in nav, "navigate")
        assertTrue(Regex("""if \(shown != screen\.page\) \{\s*Keyboard\.hide\(a\)""").containsMatchIn(shell), "зміна сторінки")
        assertTrue("if (moving && !keyboardMoving) Keyboard.hide(a)" in shell, "старт руху")
        val main = code(File(kotlinDir, "MainActivity.kt"))
        assertTrue("Keyboard.onTouch(this, ev)" in main, "дотик поза полем")
        assertTrue(Regex("""onWindowFocusChanged[\s\S]{0,200}Keyboard\.hide\(this\)""").containsMatchIn(main), "діалоги")
        val manifest = File(app, "AndroidManifest.xml").readText()
        val activity = manifest.substring(manifest.indexOf("android:name=\".app.MainActivity\"")).substringBefore(">")
        assertTrue("android:windowSoftInputMode=\"stateAlwaysHidden|adjustPan\"" in activity, activity)
    }

    @Test
    fun `profile chooser has no focusable field until the human taps Change or Add`() {
        val src = code(File(kotlinDir, "ui/ProfilesPage.kt"))
        // Корінь сторінки й Shell забирають фокус за замовчуванням.
        for (f in listOf(src, code(File(kotlinDir, "ui/Shell.kt")))) {
            assertTrue("isFocusableInTouchMode = true" in f && "descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS" in f)
        }
        // Форма ховається через showForm(false) уже в init; поля фокусні лише разом із формою.
        val init = src.substring(src.indexOf("    init {")).substringBefore("\n    }")
        assertTrue("showForm(false)" in init && "form.visibility = View.GONE" !in init)
        val show = src.substring(src.indexOf("private fun showForm(show: Boolean)")).substringBefore("\n    }")
        assertTrue("isFocusable = show" in show && "isFocusableInTouchMode = show" in show && "Keyboard.hide(a)" in show)
        // showForm(true) — лише з edit(), а edit() — лише з кнопок «Змінити» / «+ Додати».
        assertEquals(1, Regex("""showForm\(true\)""").findAll(src).count())
        assertTrue(Regex("""private fun edit\(p: Profile\?\)[\s\S]*?showForm\(true\)""").containsMatchIn(src))
        val editCalls = Regex("""\bedit\((p|null)\)""").findAll(src).count()
        assertEquals(2, editCalls, "edit(p) з «Змінити», edit(null) з «Додати»")
        assertTrue(Regex("""button\("Змінити"[^\n]*\{ edit\(p\) \}""").containsMatchIn(src))
        assertTrue(Regex("""Додати"[^\n]*\{ edit\(null\) \}""").containsMatchIn(src))
        // Жодного requestFocus у поле.
        assertTrue(Regex("""second\.requestFocus""").find(src) == null)
        assertTrue(Regex("""override fun onHide\(\) \{\s*Keyboard\.hide\(a\)""").containsMatchIn(src))
    }
}
