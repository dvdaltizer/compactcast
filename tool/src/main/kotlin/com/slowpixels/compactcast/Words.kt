package com.slowpixels.compactcast

/**
 * The tool's words. Every sentence a listener sees has a name ([S], [P] in Txt.kt), the Kompakt app's own where the
 * Kompakt says it, made by scripts/make_words.py; none is written in the Kotlin. English for now: the names are the
 * Kompakt's, so its eight other languages can follow by the same names.
 *
 * Not translated, on purpose: what's sent to the AI (its prompts), the system log and the names of companies and
 * services.
 */
object Words {
    fun of(id: Int, vararg args: Any?): String = format(En.strings[id], args)

    /** The form of the sentence that goes with [count], which isn't passed on to it: name it among [args] if it's shown. */
    fun many(id: Int, count: Int, vararg args: Any?): String = format(En.plurals[id][if (count == 1) 0 else 1], args)

    /** A count as the phone's language writes it ("2,786"), to pass to [many] as a %1$s. */
    fun number(n: Number): String = java.text.NumberFormat.getIntegerInstance().format(n)

    private fun format(s: String, args: Array<out Any?>) = if (args.isEmpty()) s else String.format(java.util.Locale.getDefault(), s, *args)
}
