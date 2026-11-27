package br.com.pointel.lucs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LucsUnitTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldBuildLuceneQueryFromSingleAndMultipleKeys() {
        assertEquals("lucene", Lucs.buildLuceneQuery("lucene"));
        assertEquals("lucene AND h2", Lucs.buildLuceneQuery("lucene", "h2"));
        assertEquals("java AND database AND data", Lucs.buildLuceneQuery(" java ", "database", " data "));
    }

    @Test
    void shouldPreserveExplicitBooleanOperatorsInLuceneQuery() {
        assertEquals("lucene OR h2", Lucs.buildLuceneQuery("lucene", "OR", "h2"));
        assertEquals("lucene AND NOT h2", Lucs.buildLuceneQuery("lucene", "AND", "NOT", "h2"));
        assertEquals("java OR (lucene AND h2)", Lucs.buildLuceneQuery("java OR (lucene AND h2)"));
    }

    @Test
    void shouldNormalizeShorthandOperatorsOutsideQuotedText() {
        assertEquals("lucene AND h2", Lucs.buildLuceneQuery("lucene & h2"));
        assertEquals("lucene OR h2", Lucs.buildLuceneQuery("lucene || h2"));
        assertEquals("lucene NOT h2", Lucs.buildLuceneQuery("lucene !h2"));
        assertEquals("\"rock & roll\" AND music", Lucs.buildLuceneQuery("\"rock & roll\"", "music"));
        assertEquals("literal \\& symbol", Lucs.buildLuceneQuery("literal \\& symbol"));
    }

    @Test
    void shouldRecognizeOnlyUnquotedAndUnescapedBooleanOperators() {
        assertEquals("\"rock OR roll\" AND music", Lucs.buildLuceneQuery("\"rock OR roll\"", "music"));
        assertEquals("\\OR AND music", Lucs.buildLuceneQuery("\\OR", "music"));
        assertEquals("rock AND (jazz OR blues)", Lucs.buildLuceneQuery("rock", "AND", "(jazz OR blues)"));
        assertEquals("\"quoted \\\" AND  text\" AND music",
                Lucs.buildLuceneQuery("\"quoted \\\" AND  text\"", "music"));
    }

    @Test
    void shouldKeepGroupsRangesAndEscapedSpacesTogetherInGuiQueries() {
        assertEquals(List.of("(red fox)", "CONTENT:[apple TO banana]", "\"rock OR roll\"", "escaped\\ space"),
                List.of(Lucs.splitSearchText("(red fox) CONTENT:[apple TO banana] \"rock OR roll\" escaped\\ space")));
        assertEquals("(red fox) AND shared",
                Lucs.buildLuceneQuery(Lucs.splitSearchText("(red fox) shared")));
        assertEquals("red AND (fox OR wolf)",
                Lucs.buildLuceneQuery(Lucs.splitSearchText("red & (fox OR wolf)")));
    }

    @Test
    void shouldCombineOnlyNonBlankTermsWhenBuildingLuceneQuery() {
        assertEquals("lucene AND h2", Lucs.buildLuceneQuery("lucene", null, " ", "h2"));
        assertEquals("java OR h2", Lucs.buildLuceneQuery("java", "OR", null, "h2"));
        assertEquals("lucene AND database", Lucs.buildLuceneQuery("lucene AND database"));
    }

    @Test
    void shouldReturnEmptyQueryForNullOrBlankKeys() {
        assertEquals("", Lucs.buildLuceneQuery());
        assertEquals("", Lucs.buildLuceneQuery((String[]) null));
        assertEquals("", Lucs.buildLuceneQuery("", "   ", null));
    }

    @Test
    void shouldConstructExpectedJdbcUrlInsideTargetFolder() {
        String url = Lucs.getJdbcUrl(tempDir);
        assertTrue(url.startsWith("jdbc:h2:file:"));
        assertTrue(url.contains(Lucs.INDEX_DIR_NAME));
        assertTrue(url.endsWith(Lucs.DB_NAME));
    }

    @Test
    void shouldThrowExceptionWhenIndexingNonExistentOrNonDirectoryPath() throws Exception {
        Path nonExistent = tempDir.resolve("missing_folder");
        assertThrows(IllegalArgumentException.class, () -> Lucs.indexFolder(nonExistent));
        assertThrows(IllegalArgumentException.class, () -> Lucs.indexFolder(null));

        Path regularFile = tempDir.resolve("single_file.txt");
        Files.writeString(regularFile, "content");
        assertThrows(IllegalArgumentException.class, () -> Lucs.indexFolder(regularFile));
    }

    @Test
    void shouldReturnEmptyListWhenSearchingUnindexedFolder() throws Exception {
        List<Lucs.SearchResult> results = Lucs.searchFolder(tempDir, "anything");
        assertTrue(results.isEmpty());
    }

    @Test
    void shouldRejectInvalidSearchPageArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> Lucs.searchFolderPage(null, 0, 1, "term"));
        assertThrows(IllegalArgumentException.class,
                () -> Lucs.searchFolderPage(tempDir, -1, 1, "term"));
        assertThrows(IllegalArgumentException.class,
                () -> Lucs.searchFolderPage(tempDir, 0, 0, "term"));
        assertThrows(IllegalArgumentException.class,
                () -> Lucs.searchFolderPage(tempDir, 0, -1, "term"));
    }

}
