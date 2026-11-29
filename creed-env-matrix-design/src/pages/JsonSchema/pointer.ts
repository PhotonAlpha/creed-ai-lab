/**
 * Where a validator error points, in the editor's text (validation side; the pointer parsing itself is common). The backend answers JSON Pointers (`/items/0/price`); the
 * editor needs offsets. jsonc-parser builds the same tree the editor shows, so a pointer maps onto the exact token.
 */
import { findNodeAtLocation, parseTree } from 'jsonc-parser';
import type { Node } from 'jsonc-parser';
import { pointerSegments } from '../../common/jsonSchema/index.ts';

export interface TextRange {
  offset: number;
  length: number;
}

/**
 * The value at `pointer`, or the deepest ancestor that exists (a `required` error points at the object that lacks
 * the property). For a property value the range covers `"key": value`, so the squiggle starts at the key.
 */
export function pointerRange(text: string, pointer: string): TextRange | null {
  const root = parseTree(text);
  if (!root) return null;
  const segments = pointerSegments(pointer);
  for (let depth = segments.length; depth >= 0; depth--) {
    const node = findNodeAtLocation(root, segments.slice(0, depth));
    if (node) return rangeOf(node);
  }
  return rangeOf(root);
}

function rangeOf(node: Node): TextRange {
  const parent = node.parent;
  if (parent?.type === 'property') return { offset: parent.offset, length: parent.length };
  return { offset: node.offset, length: node.length };
}
