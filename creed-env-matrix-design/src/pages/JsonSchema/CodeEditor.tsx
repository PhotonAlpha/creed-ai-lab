import { forwardRef, useEffect, useImperativeHandle, useRef } from 'react';
import Editor from '@monaco-editor/react';
import type { OnMount } from '@monaco-editor/react';
import { useLayoutSettings } from '../../layoutSettings';
import { monaco } from './monaco';
import { pointerRange } from './pointer';

/** A spot to underline: a JSON Pointer into the text, or a line / column (syntax errors). */
export interface EditorMarker {
  pointer?: string;
  line?: number;
  column?: number;
  message: string;
}

export interface CodeEditorHandle {
  /** scroll to and select the marker's range */
  reveal: (marker: EditorMarker) => void;
}

interface Props {
  value: string;
  onChange?: (value: string) => void;
  language: 'json' | 'yaml';
  height?: number | string;
  readOnly?: boolean;
  markers?: EditorMarker[];
}

const OWNER = 'json-schema-page';

/**
 * Monaco with the page's error markers. `automaticLayout` matters here: the editors live in tabs that stay mounted
 * while hidden, and a Monaco measured at 0x0 never redraws on its own once the tab is shown.
 */
export const CodeEditor = forwardRef<CodeEditorHandle, Props>(function CodeEditor(
  { value, onChange, language, height = 420, readOnly = false, markers },
  ref,
) {
  const editorRef = useRef<Parameters<OnMount>[0] | null>(null);
  const { settings } = useLayoutSettings();
  const dark = settings.navTheme === 'realDark';

  const rangeOf = (model: monaco.editor.ITextModel, marker: EditorMarker): monaco.IRange => {
    if (marker.line) {
      const line = Math.min(marker.line, model.getLineCount());
      const column = Math.max(1, marker.column ?? 1);
      return { startLineNumber: line, startColumn: column, endLineNumber: line, endColumn: model.getLineMaxColumn(line) };
    }
    const range = pointerRange(model.getValue(), marker.pointer ?? '');
    if (!range) return model.getFullModelRange();
    const start = model.getPositionAt(range.offset);
    const end = model.getPositionAt(range.offset + range.length);
    return { startLineNumber: start.lineNumber, startColumn: start.column, endLineNumber: end.lineNumber, endColumn: end.column };
  };

  useImperativeHandle(ref, () => ({
    reveal: (marker) => {
      const editor = editorRef.current;
      const model = editor?.getModel();
      if (!editor || !model) return;
      const range = rangeOf(model, marker);
      editor.setSelection(range);
      editor.revealRangeInCenter(range);
      editor.focus();
    },
  }));

  // Markers belong to the text they were computed for: once the user edits, they are stale - cleared by the parent
  // (it drops the result on change), and re-applied here whenever the list changes.
  useEffect(() => {
    const model = editorRef.current?.getModel();
    if (!model) return;
    monaco.editor.setModelMarkers(model, OWNER, (markers ?? []).map((marker) => ({
      ...rangeOf(model, marker),
      message: marker.message,
      severity: monaco.MarkerSeverity.Error,
    })));
    // rangeOf reads the model, not React state: `markers` is the only input
  }, [markers]);

  return (
    <Editor
      height={height}
      language={language}
      value={value}
      theme={dark ? 'vs-dark' : 'light'}
      onChange={(next) => onChange?.(next ?? '')}
      onMount={(editor) => {
        editorRef.current = editor;
        const model = editor.getModel();
        if (model && markers?.length) {
          monaco.editor.setModelMarkers(model, OWNER, markers.map((marker) => ({
            ...rangeOf(model, marker), message: marker.message, severity: monaco.MarkerSeverity.Error,
          })));
        }
      }}
      options={{
        readOnly,
        automaticLayout: true,
        minimap: { enabled: false },
        scrollBeyondLastLine: false,
        tabSize: 2,
        fontSize: 13,
        wordWrap: 'on',
        renderValidationDecorations: 'on',
      }}
    />
  );
});
