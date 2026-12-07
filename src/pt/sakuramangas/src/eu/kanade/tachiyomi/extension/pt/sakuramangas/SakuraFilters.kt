package eu.kanade.tachiyomi.extension.pt.sakuramangas

import eu.kanade.tachiyomi.source.model.Filter

internal open class SelectFilter(
    name: String,
    private val options: Array<Pair<String, String>>,
) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value: String get() = options[state].second
}

internal class SortFilter :
    SelectFilter(
        "Ordenar por",
        arrayOf(
            "Populares" to "3",
            "Recentes" to "1",
            "Melhor avaliados" to "2",
            "A-Z" to "4",
            "Z-A" to "5",
        ),
    )

internal class StatusFilter :
    SelectFilter(
        "Status",
        arrayOf(
            "Todos" to "",
            "Em andamento" to "Em andamento",
            "Concluído" to "Concluído",
            "Finalizado" to "Finalizado",
            "Hiato" to "Hiato",
        ),
    )

internal class DemographyFilter :
    SelectFilter(
        "Demografia",
        arrayOf(
            "Todas" to "",
            "Shounen" to "Shounen",
            "Seinen" to "Seinen",
            "Shoujo" to "Shoujo",
            "Josei" to "Josei",
        ),
    )
