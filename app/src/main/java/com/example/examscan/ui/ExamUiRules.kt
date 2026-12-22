package com.example.examscan.ui

import com.example.examscan.data.PaperWithPages

enum class PaperStatus { COMPLETE, INCOMPLETE, EXCESS }

enum class PaperFilter(val label: String) {
    ALL("All"),
    COMPLETE("Complete"),
    INCOMPLETE("Incomplete"),
    EXCESS("Excess"),
    DUPLICATES("Duplicates")
}

enum class PaperSort(val label: String) {
    NEWEST("Newest first"),
    PAPER_NUMBER("Paper number"),
    CUSTOM_ORDER("Custom order"),
    MOST_PAGES("Most pages"),
    FEWEST_PAGES("Fewest pages")
}

data class ExamStats(
    val totalPapers: Int,
    val completePapers: Int,
    val incompletePapers: Int,
    val excessPapers: Int,
    val totalPages: Int,
    val duplicatePages: Int
)

internal object ExamUiRules {
    fun canCreateExam(name: String, pagesText: String): Boolean =
        name.isNotBlank() && pagesText.toIntOrNull() in 1..50

    fun canExport(pageCounts: List<Int>): Boolean = pageCounts.any { it > 0 }

    fun isComplete(actualPages: Int, expectedPages: Int): Boolean =
        expectedPages > 0 && actualPages == expectedPages

    fun paperStatus(actualPages: Int, expectedPages: Int): PaperStatus = when {
        expectedPages <= 0 || actualPages < expectedPages -> PaperStatus.INCOMPLETE
        actualPages > expectedPages -> PaperStatus.EXCESS
        else -> PaperStatus.COMPLETE
    }

    fun computeExamStats(
        papers: List<PaperWithPages>,
        expectedPages: Int,
        duplicateHashes: Set<String>
    ): ExamStats {
        var complete = 0
        var incomplete = 0
        var excess = 0
        var totalPages = 0
        var dupPages = 0
        papers.forEach { pw ->
            totalPages += pw.pages.size
            when (paperStatus(pw.pages.size, expectedPages)) {
                PaperStatus.COMPLETE -> complete++
                PaperStatus.INCOMPLETE -> incomplete++
                PaperStatus.EXCESS -> excess++
            }
            dupPages += pw.pages.count { it.contentHash.isNotEmpty() && it.contentHash in duplicateHashes }
        }
        return ExamStats(
            totalPapers = papers.size,
            completePapers = complete,
            incompletePapers = incomplete,
            excessPapers = excess,
            totalPages = totalPages,
            duplicatePages = dupPages
        )
    }

    fun filterAndSortPapers(
        papers: List<PaperWithPages>,
        expectedPages: Int,
        query: String,
        filter: PaperFilter,
        sort: PaperSort,
        duplicateHashes: Set<String>
    ): List<PaperWithPages> {
        val trimmed = query.trim().lowercase()
        val filtered = papers.filter { pw ->
            val matchesQuery = trimmed.isEmpty() ||
                pw.paper.effectiveTitle().lowercase().contains(trimmed) ||
                "paper ${pw.paper.paperNumber}".contains(trimmed) ||
                pw.paper.paperNumber.toString() == trimmed
            if (!matchesQuery) return@filter false

            val status = paperStatus(pw.pages.size, expectedPages)
            val hasDup = pw.pages.any { it.contentHash.isNotEmpty() && it.contentHash in duplicateHashes }
            when (filter) {
                PaperFilter.ALL -> true
                PaperFilter.COMPLETE -> status == PaperStatus.COMPLETE
                PaperFilter.INCOMPLETE -> status == PaperStatus.INCOMPLETE
                PaperFilter.EXCESS -> status == PaperStatus.EXCESS
                PaperFilter.DUPLICATES -> hasDup
            }
        }

        return when (sort) {
            PaperSort.NEWEST -> filtered.sortedByDescending { it.paper.createdAt }
            PaperSort.PAPER_NUMBER -> filtered.sortedBy { it.paper.paperNumber }
            PaperSort.CUSTOM_ORDER -> filtered.sortedWith(
                compareBy<PaperWithPages> { it.paper.sortOrder }.thenBy { it.paper.paperNumber }
            )
            PaperSort.MOST_PAGES -> filtered.sortedWith(
                compareByDescending<PaperWithPages> { it.pages.size }.thenBy { it.paper.paperNumber }
            )
            PaperSort.FEWEST_PAGES -> filtered.sortedWith(
                compareBy<PaperWithPages> { it.pages.size }.thenBy { it.paper.paperNumber }
            )
        }
    }
}
