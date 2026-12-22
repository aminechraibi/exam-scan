package com.example.examscan

import com.example.examscan.data.PageEntity
import com.example.examscan.data.PaperEntity
import com.example.examscan.data.PaperWithPages
import com.example.examscan.ui.ExamUiRules
import com.example.examscan.ui.PaperFilter
import com.example.examscan.ui.PaperSort
import com.example.examscan.ui.PaperStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExamUiRulesTest {
    @Test fun creationRequiresNameAndPageCountBetweenOneAndFifty() {
        assertFalse(ExamUiRules.canCreateExam("", "2"))
        assertFalse(ExamUiRules.canCreateExam("Math", "0"))
        assertFalse(ExamUiRules.canCreateExam("Math", "-1"))
        assertFalse(ExamUiRules.canCreateExam("Math", "51"))
        assertFalse(ExamUiRules.canCreateExam("Math", "not a number"))
        assertTrue(ExamUiRules.canCreateExam("Math", "1"))
        assertTrue(ExamUiRules.canCreateExam("Math", "50"))
    }

    @Test fun exportRequiresAtLeastOnePage() {
        assertFalse(ExamUiRules.canExport(emptyList()))
        assertFalse(ExamUiRules.canExport(listOf(0, 0)))
        assertTrue(ExamUiRules.canExport(listOf(0, 1)))
    }

    @Test fun completenessRequiresExactPositiveExpectedCount() {
        assertFalse(ExamUiRules.isComplete(0, 0))
        assertFalse(ExamUiRules.isComplete(1, 2))
        assertTrue(ExamUiRules.isComplete(2, 2))
        assertFalse(ExamUiRules.isComplete(3, 2))
    }

    @Test fun paperStatusDistinguishesIncompleteCompleteAndExcess() {
        assertEquals(PaperStatus.INCOMPLETE, ExamUiRules.paperStatus(1, 2))
        assertEquals(PaperStatus.COMPLETE, ExamUiRules.paperStatus(2, 2))
        assertEquals(PaperStatus.EXCESS, ExamUiRules.paperStatus(3, 2))
    }

    @Test fun filterSearchSortAndStatsWorkTogether() {
        val dupHash = "abc123"
        val p1 = PaperWithPages(
            PaperEntity(id = 1, examId = 1, paperNumber = 1, displayName = "Alice", createdAt = 100, sortOrder = 2),
            listOf(PageEntity(id = 1, paperId = 1, pageNumber = 1, originalPath = "a", labeledPath = "b", contentHash = dupHash))
        )
        val p2 = PaperWithPages(
            PaperEntity(id = 2, examId = 1, paperNumber = 2, displayName = "Bob", createdAt = 200, sortOrder = 1),
            listOf(
                PageEntity(id = 2, paperId = 2, pageNumber = 1, originalPath = "c", labeledPath = "d", contentHash = "u1"),
                PageEntity(id = 3, paperId = 2, pageNumber = 2, originalPath = "e", labeledPath = "f", contentHash = "u2")
            )
        )
        val p3 = PaperWithPages(
            PaperEntity(id = 3, examId = 1, paperNumber = 3, createdAt = 300, sortOrder = 3),
            listOf(
                PageEntity(id = 4, paperId = 3, pageNumber = 1, originalPath = "g", labeledPath = "h", contentHash = dupHash),
                PageEntity(id = 5, paperId = 3, pageNumber = 2, originalPath = "i", labeledPath = "j", contentHash = "u3"),
                PageEntity(id = 6, paperId = 3, pageNumber = 3, originalPath = "k", labeledPath = "l", contentHash = "u4")
            )
        )
        val all = listOf(p1, p2, p3)
        val dups = setOf(dupHash)

        val stats = ExamUiRules.computeExamStats(all, 2, dups)
        assertEquals(3, stats.totalPapers)
        assertEquals(1, stats.completePapers)
        assertEquals(1, stats.incompletePapers)
        assertEquals(1, stats.excessPapers)
        assertEquals(6, stats.totalPages)
        assertEquals(2, stats.duplicatePages)

        assertEquals(listOf(2L), ExamUiRules.filterAndSortPapers(all, 2, "", PaperFilter.COMPLETE, PaperSort.NEWEST, dups).map { it.paper.id })
        assertEquals(listOf(1L), ExamUiRules.filterAndSortPapers(all, 2, "", PaperFilter.INCOMPLETE, PaperSort.NEWEST, dups).map { it.paper.id })
        assertEquals(listOf(3L), ExamUiRules.filterAndSortPapers(all, 2, "", PaperFilter.EXCESS, PaperSort.NEWEST, dups).map { it.paper.id })
        assertEquals(listOf(3L, 1L), ExamUiRules.filterAndSortPapers(all, 2, "", PaperFilter.DUPLICATES, PaperSort.NEWEST, dups).map { it.paper.id })
        assertEquals(listOf(1L), ExamUiRules.filterAndSortPapers(all, 2, "alice", PaperFilter.ALL, PaperSort.NEWEST, dups).map { it.paper.id })
        assertEquals(listOf(2L, 1L, 3L), ExamUiRules.filterAndSortPapers(all, 2, "", PaperFilter.ALL, PaperSort.CUSTOM_ORDER, dups).map { it.paper.id })
    }
}
