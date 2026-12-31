package ca.gureet.rustauto.overlay

/** Picks what to write on the turn card from the texts an app gives a step, longest first. */
object StepText {
    private val NUMBER = Regex("\\d+")

    /**
     * The [variants] that may stand alone in big type: "Turn right onto J St"
     * can be just "J St", because the arrow says the rest. One that drops a
     * number the full text has can't, because no arrow says "Exit 72B".
     */
    fun standalone(variants: List<String>): List<String> {
        val all = numbers(variants.firstOrNull() ?: return emptyList())
        return variants.filter { numbers(it).containsAll(all) }
    }

    private fun numbers(text: String): Set<String> = NUMBER.findAll(text).mapTo(HashSet()) { it.value }
}
