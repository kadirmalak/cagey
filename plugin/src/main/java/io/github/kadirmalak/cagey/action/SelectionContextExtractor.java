package io.github.kadirmalak.cagey.action;

import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.SelectionModel;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import io.github.kadirmalak.cagey.docker.ProjectContainerResolver;
import io.github.kadirmalak.cagey.protocol.CodeContext;

public final class SelectionContextExtractor {

    public record SelectionSlice(
            int startLine,
            int endLine,
            String text
    ) {
    }

    private SelectionContextExtractor() {
    }

    /**
     * Extracts selected lines, or falls back to the current caret line when nothing is selected.
     * Line numbers are 1-based inclusive.
     */
    public static SelectionSlice extractSelectionSlice(Document document, Editor editor) {
        SelectionModel selectionModel = editor.getSelectionModel();
        if (selectionModel.hasSelection()) {
            int startOffset = selectionModel.getSelectionStart();
            int rawEndOffset = selectionModel.getSelectionEnd();
            int startLineZero = document.getLineNumber(startOffset);
            int rawEndLineZero = document.getLineNumber(rawEndOffset);
            // If selection ends at column 0 of the next line, exclude that trailing empty line.
            int adjustedEndOffset = (rawEndOffset > startOffset
                    && document.getLineStartOffset(rawEndLineZero) == rawEndOffset)
                    ? rawEndOffset - 1
                    : rawEndOffset;
            int endLineZero = document.getLineNumber(adjustedEndOffset);
            String selectedText = selectionModel.getSelectedText();
            return new SelectionSlice(
                    startLineZero + 1,
                    endLineZero + 1,
                    selectedText != null ? selectedText : ""
            );
        }

        int maxLineIndex = Math.max(0, document.getLineCount() - 1);
        int caretLineZero = Math.min(Math.max(0, editor.getCaretModel().getLogicalPosition().line), maxLineIndex);
        String lineText = "";
        if (document.getLineCount() > 0) {
            int lineStart = document.getLineStartOffset(caretLineZero);
            int lineEnd = document.getLineEndOffset(caretLineZero);
            lineText = document.getText(new TextRange(lineStart, lineEnd));
        }
        return new SelectionSlice(caretLineZero + 1, caretLineZero + 1, lineText);
    }

    public static String computeRelativeProjectPath(String projectBasePath, String filePath) {
        String normalizedFile = ProjectContainerResolver.normalizeProjectPath(filePath);
        String normalizedBase = ProjectContainerResolver.normalizeProjectPath(projectBasePath);
        if (normalizedBase.isEmpty()) {
            return normalizedFile;
        }
        String prefix = normalizedBase.equals("/") ? "/" : normalizedBase + "/";
        if (normalizedFile.startsWith(prefix)) {
            return normalizedFile.substring(prefix.length());
        }
        return normalizedFile;
    }

    public static CodeContext extractCodeContext(
            Project project,
            Editor editor,
            VirtualFile file,
            String containerWorkspacePath
    ) {
        Document doc = editor.getDocument();
        SelectionSlice slice = extractSelectionSlice(doc, editor);
        String relativePath = computeRelativeProjectPath(project.getBasePath(), file.getPath());

        PsiFile psiFile = PsiDocumentManager.getInstance(project).getPsiFile(doc);
        String language;
        if (psiFile != null) {
            language = psiFile.getLanguage().getDisplayName();
        } else {
            language = file.getExtension() != null ? file.getExtension() : "";
        }

        boolean hasUnsaved = FileDocumentManager.getInstance().isDocumentUnsaved(doc);
        return new CodeContext(
                relativePath,
                containerWorkspacePath,
                slice.startLine(),
                slice.endLine(),
                language,
                slice.text(),
                hasUnsaved
        );
    }
}
