package kz.azamat.airesistor

/** Порядок классов модели и порядок цветов в ручном редакторе. */
object BandColors {
    val modelNames = listOf(
        "black", "blue", "brown", "gold", "green", "grey",
        "orange", "purple", "red", "silver", "white", "yellow"
    )

    val editorNames = listOf(
        "black", "brown", "red", "orange", "yellow", "green",
        "blue", "purple", "grey", "white", "gold", "silver"
    )

    fun classIndex(name: String): Int = modelNames.indexOf(name)
}
