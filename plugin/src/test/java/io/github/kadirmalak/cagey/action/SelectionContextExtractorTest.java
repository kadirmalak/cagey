package io.github.kadirmalak.cagey.action;

import static org.assertj.core.api.Assertions.assertThat;

import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

public class SelectionContextExtractorTest extends BasePlatformTestCase {

    public void testExtracts_Selected_Lines_And_Excludes_Trailing_Empty_Line() {
        myFixture.configureByText(
                "Sample.txt",
                "line 1\nline 2\nline 3\nline 4\n"
        );
        Editor editor = myFixture.getEditor();
        Document doc = editor.getDocument();
        // Select lines 2 and 3 including the trailing newline (ending at line 4 col 0).
        editor.getSelectionModel().setSelection(doc.getLineStartOffset(1), doc.getLineStartOffset(3));

        SelectionContextExtractor.SelectionSlice slice = SelectionContextExtractor.extractSelectionSlice(doc, editor);

        assertThat(slice).isEqualTo(new SelectionContextExtractor.SelectionSlice(2, 3, "line 2\nline 3\n"));
    }

    public void testFalls_Back_To_Caret_Line_When_Selection_Is_Empty() {
        myFixture.configureByText(
                "Sample.txt",
                "alpha\nbeta\ngamma"
        );
        Editor editor = myFixture.getEditor();
        editor.getCaretModel().moveToOffset(editor.getDocument().getLineStartOffset(1) + 2);

        SelectionContextExtractor.SelectionSlice slice =
                SelectionContextExtractor.extractSelectionSlice(editor.getDocument(), editor);

        assertThat(slice).isEqualTo(new SelectionContextExtractor.SelectionSlice(2, 2, "beta"));
    }

    public void testComputes_Relative_Project_Path() {
        String rel = SelectionContextExtractor.computeRelativeProjectPath(
                "/home/user/proj/",
                "/home/user/proj/src/main/App.java"
        );
        assertThat(rel).isEqualTo("src/main/App.java");
    }
}
