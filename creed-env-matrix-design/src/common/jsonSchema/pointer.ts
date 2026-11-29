/**
 * JSON Pointer (RFC 6901), the one implementation: OpenAPI `$ref` resolution, `$ref` rewriting on a version change
 * and mapping a validator error (`/items/0/price`) onto the editor all go through here.
 */
import { isObject } from './json.ts';
import type { Json } from './json.ts';

/** `a/b~c` -> `a~1b~0c` */
export const escapeToken = (token: string) => token.replace(/~/g, '~0').replace(/\//g, '~1');
/** `a~1b~0c` -> `a/b~c` (`~1` first: `~01` is `~1` literally, not `/`) */
export const unescapeToken = (token: string) => token.replace(/~1/g, '/').replace(/~0/g, '~');

/** `/items/0/price` -> `['items', 0, 'price']`; `''` (and `/`) = the root. Array indexes become numbers. */
export function pointerSegments(pointer: string): (string | number)[] {
  if (pointer === '' || pointer === '/') return [];
  return pointer.split('/').slice(1).map((raw) => {
    const token = unescapeToken(raw);
    return /^(0|[1-9]\d*)$/.test(token) ? Number(token) : token;
  });
}

/** `['properties', 'a/b']` -> `/properties/a~1b` */
export const joinPointer = (segments: (string | number)[]) =>
  segments.map((s) => `/${escapeToken(String(s))}`).join('');

/** An in-document reference (`#/components/schemas/Order`, percent-encoded like any URI fragment); `undefined` if absent. */
export function resolvePointer(root: Json, ref: string): Json | undefined {
  if (!ref.startsWith('#')) return undefined;
  let node: Json | undefined = root;
  for (const segment of pointerSegments(decodeURIComponent(ref.slice(1)))) {
    if (Array.isArray(node)) node = node[Number(segment)];
    else if (isObject(node)) node = node[String(segment)];
    else return undefined;
  }
  return node;
}
