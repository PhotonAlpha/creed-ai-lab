/**
 * Comparison of two `creed-dep-report` files (`.support/legacy-upgrade/dep-report.sh`): the resolved dependencies of
 * a project before and after an upgrade.
 *
 * Plain TypeScript with no React or antd import, so `npm run test:dep-diff` runs it under plain node.
 */

export interface DepEntry {
  groupId: string;
  artifactId: string;
  type: string;
  classifier: string;
  version: string;
  scopes: string[];
  modules: string[];
  optional?: boolean;
  reactor?: boolean;
}

export interface DepReport {
  format: 'creed-dep-report';
  version: number;
  label: string;
  generatedAt?: string;
  scope?: string;
  java?: string;
  maven?: string;
  project?: { path?: string; name?: string; gitBranch?: string | null; gitCommit?: string | null };
  modules?: { artifactId: string; dependencyCount: number }[];
  dependencies: DepEntry[];
}

/** One library on one side: every version it resolved to, across all modules. */
export interface Side {
  key: string;
  groupId: string;
  artifactId: string;
  classifier: string;
  type: string;
  versions: string[];
  scopes: string[];
  modules: string[];
}

export const STATUSES = ['suspected', 'downgraded', 'removed', 'added', 'changed', 'upgraded', 'unchanged'] as const;
export type DiffStatus = (typeof STATUSES)[number];

export interface DiffRow {
  /** Stable across re-imports of the same pair of projects - what a "resolved" mark is stored under. */
  id: string;
  status: DiffStatus;
  left?: Side;
  right?: Side;
  /** Suspected pairs: how alike the two coordinates are (0..1), and the version direction. */
  score?: number;
  direction?: 'up' | 'down' | 'same';
  /** Suspected pairs from the known-renames table: what the rename is. */
  reason?: string;
}

// ---------------------------------------------------------------------------------------------------------------
// Report parsing

export function parseReport(text: string): DepReport {
  let data: unknown;
  try {
    data = JSON.parse(text);
  } catch (e) {
    throw new Error(`not JSON: ${(e as Error).message}`);
  }
  const report = data as Partial<DepReport>;
  if (!report || typeof report !== 'object' || report.format !== 'creed-dep-report') {
    throw new Error('not a creed-dep-report file (format field missing) - generate it with dep-report.sh');
  }
  if (report.version !== 1) throw new Error(`unsupported report version ${String(report.version)}`);
  if (!Array.isArray(report.dependencies)) throw new Error('dependencies is not an array');
  report.dependencies.forEach((d, i) => {
    if (!d || typeof d.groupId !== 'string' || typeof d.artifactId !== 'string' || typeof d.version !== 'string') {
      throw new Error(`dependencies[${i}] lacks groupId / artifactId / version`);
    }
  });
  return {
    ...report,
    label: report.label || report.project?.name || 'report',
    dependencies: report.dependencies.map((d) => ({
      ...d,
      type: d.type || 'jar',
      classifier: d.classifier || '',
      scopes: Array.isArray(d.scopes) ? d.scopes : [],
      modules: Array.isArray(d.modules) ? d.modules : [],
    })),
  } as DepReport;
}

/** `groupId:artifactId[:classifier][@type]` - the version is what is compared, so it is not part of the key. */
export function coordinateKey(d: Pick<DepEntry, 'groupId' | 'artifactId' | 'classifier' | 'type'>): string {
  return `${d.groupId}:${d.artifactId}${d.classifier ? `:${d.classifier}` : ''}${d.type && d.type !== 'jar' ? `@${d.type}` : ''}`;
}

function sides(report: DepReport): Map<string, Side> {
  const map = new Map<string, Side>();
  for (const d of report.dependencies) {
    const key = coordinateKey(d);
    let side = map.get(key);
    if (!side) {
      side = { key, groupId: d.groupId, artifactId: d.artifactId, classifier: d.classifier, type: d.type,
        versions: [], scopes: [], modules: [] };
      map.set(key, side);
    }
    addAll(side.versions, [d.version]);
    addAll(side.scopes, d.scopes);
    addAll(side.modules, d.modules);
  }
  for (const side of map.values()) side.versions.sort(compareVersions);
  return map;
}

function addAll(target: string[], values: string[]) {
  for (const v of values) if (!target.includes(v)) target.push(v);
}

// ---------------------------------------------------------------------------------------------------------------
// Versions - Maven's ComparableVersion, simplified

const QUALIFIER_RANK: Record<string, number> = {
  alpha: 1, a: 1, beta: 2, b: 2, milestone: 3, m: 3, rc: 4, cr: 4, snapshot: 5,
  '': 6, ga: 6, final: 6, release: 6, sp: 7,
};

type Item = number | string;

function tokenize(version: string): Item[] {
  // separators, and every switch between digits and letters ("1.0rc1" = 1, 0, rc, 1)
  return (version.toLowerCase().match(/\d+|[a-z]+/g) ?? []).map((t) => (/^\d+$/.test(t) ? Number(t) : t));
}

function compareItem(a: Item | undefined, b: Item | undefined): number {
  // a missing item is a 0 next to a number and "release" next to a qualifier
  const x = a ?? (typeof b === 'number' ? 0 : '');
  const y = b ?? (typeof a === 'number' ? 0 : '');
  if (typeof x === 'number' && typeof y === 'number') return x - y;
  if (typeof x === 'number') return y === '' ? Math.sign(x) || 0 : 1; // 1.0.1 > 1.0-rc
  if (typeof y === 'number') return x === '' ? -Math.sign(y) || 0 : -1;
  const rx = QUALIFIER_RANK[x] ?? 8;
  const ry = QUALIFIER_RANK[y] ?? 8;
  if (rx !== ry) return rx - ry;
  return rx === 8 ? x.localeCompare(y) : 0;
}

export function compareVersions(a: string, b: string): number {
  const x = tokenize(a);
  const y = tokenize(b);
  for (let i = 0; i < Math.max(x.length, y.length); i += 1) {
    const c = compareItem(x[i], y[i]);
    if (c !== 0) return Math.sign(c);
  }
  return 0;
}

function highest(versions: string[]): string {
  return versions[versions.length - 1] ?? '';
}

function direction(left: Side, right: Side): 'up' | 'down' | 'same' {
  const c = compareVersions(highest(right.versions), highest(left.versions));
  return c > 0 ? 'up' : c < 0 ? 'down' : 'same';
}

// ---------------------------------------------------------------------------------------------------------------
// Suspected renames: a library removed on the left and one added on the right that look like the same thing

/**
 * Renames no token comparison can see. Matched on the old coordinate; `*` matches any artifactId in that group.
 */
const KNOWN_RENAMES: { from: string; to: string; reason: string }[] = [
  { from: 'mysql:mysql-connector-java', to: 'com.mysql:mysql-connector-j', reason: 'MySQL Connector/J moved to com.mysql' },
  { from: 'commons-lang:commons-lang', to: 'org.apache.commons:commons-lang3', reason: 'Commons Lang 2 → 3' },
  { from: 'com.sun.xml.bind:jaxb-impl', to: 'org.glassfish.jaxb:jaxb-runtime', reason: 'JAXB RI → Jakarta XML Binding runtime' },
  { from: 'javax.xml.bind:jaxb-api', to: 'jakarta.xml.bind:jakarta.xml.bind-api', reason: 'javax → jakarta' },
  { from: 'javax:javaee-api', to: 'jakarta.platform:jakarta.jakartaee-api', reason: 'javax → jakarta' },
  { from: 'io.springfox:*', to: 'org.springdoc:*', reason: 'Springfox → springdoc-openapi' },
  { from: 'junit:junit', to: 'org.junit.jupiter:junit-jupiter-api', reason: 'JUnit 4 → 5' },
  { from: 'org.apache.httpcomponents:httpclient', to: 'org.apache.httpcomponents.client5:httpclient5', reason: 'HttpClient 4 → 5' },
  { from: 'org.apache.httpcomponents:httpcore', to: 'org.apache.httpcomponents.core5:httpcore5', reason: 'HttpCore 4 → 5' },
  { from: 'org.hibernate:hibernate-validator', to: 'org.hibernate.validator:hibernate-validator', reason: 'group moved' },
  { from: 'org.springframework.boot:spring-boot-starter-web', to: 'org.springframework.boot:spring-boot-starter-webmvc', reason: 'Spring Boot 4 starter rename' },
  { from: 'org.springframework.boot:spring-boot-starter-aop', to: 'org.springframework.boot:spring-boot-starter-aspectj', reason: 'Spring Boot 4 starter rename' },
  { from: 'org.springframework.boot:spring-boot-starter-oauth2-resource-server', to: 'org.springframework.boot:spring-boot-starter-security-oauth2-resource-server', reason: 'Spring Boot 4 starter rename' },
];

function knownRename(left: Side, right: Side): string | undefined {
  const l = `${left.groupId}:${left.artifactId}`;
  const r = `${right.groupId}:${right.artifactId}`;
  for (const rule of KNOWN_RENAMES) {
    const [fg, fa] = rule.from.split(':');
    const [tg, ta] = rule.to.split(':');
    const wildcard = fa === '*' || ta === '*';
    if (wildcard ? left.groupId === fg && right.groupId === tg : l === rule.from && r === rule.to) return rule.reason;
  }
  return undefined;
}

/**
 * Words shared by whole families of artifacts. At full weight spring-boot-starter-json and
 * spring-boot-starter-actuator share three tokens out of five and look like one library renamed; dropped
 * altogether, camel-spring-boot shrinks to "camel" and matches camel-api. A quarter of a token's weight is the
 * middle: they still count, but cannot carry a match on their own. ("starter" is not one of them: camel-core and
 * camel-core-starter are different libraries.)
 */
const GENERIC_WEIGHT: Record<string, number> = { spring: 0.25, boot: 0.25, api: 0.25 };

/** javax → jakarta, then drop what never tells two libraries apart (jdk15on, numbers, glued versions, "jakarta"). */
function artifactTokens(artifactId: string): Set<string> {
  const tokens = artifactId
    .toLowerCase()
    .replace(/javax/g, 'jakarta')
    .replace(/jaxb/g, 'xml-bind')
    .split(/[-._]+/)
    // a version glued to a word: camel-http4 → camel-http, httpclient5 → httpclient (log4j / slf4j end in a letter)
    .map((t) => t.replace(/^([a-z]+)\d+$/, '$1'))
    .filter((t) => t && t !== 'jakarta' && !/^\d+$/.test(t) && !/^jdk\d+(on)?$/.test(t) && !/^v\d+$/.test(t));
  return new Set(tokens);
}

function groupTokens(groupId: string): Set<string> {
  return new Set(groupId.toLowerCase().replace(/^javax(\.|$)/, 'jakarta$1').split('.').filter(Boolean));
}

/** Weighted Jaccard: shared weight over the union's weight. */
function jaccard(a: Set<string>, b: Set<string>, weights: Record<string, number> = {}): number {
  const w = (t: string) => weights[t] ?? 1;
  let common = 0;
  let union = 0;
  for (const t of a) {
    union += w(t);
    if (b.has(t)) common += w(t);
  }
  for (const t of b) if (!a.has(t)) union += w(t);
  return union === 0 ? 1 : common / union;
}

/** Below this an artifactId pair is never suspected, however alike the groups are - same group is not enough. */
const MIN_ARTIFACT_SIMILARITY = 0.5;
export const SUSPECT_THRESHOLD = 0.6;

export function similarity(left: Side, right: Side): number {
  if (left.classifier !== right.classifier || left.type !== right.type) return 0;
  const a = jaccard(artifactTokens(left.artifactId), artifactTokens(right.artifactId), GENERIC_WEIGHT);
  if (a < MIN_ARTIFACT_SIMILARITY) return 0;
  const g = jaccard(groupTokens(left.groupId), groupTokens(right.groupId));
  return Math.round((0.7 * a + 0.3 * g) * 100) / 100;
}

/** The id of a suspected pair - also what "not a match" is stored under. */
export function pairId(left: Side, right: Side): string {
  return `${left.key}=>${right.key}`;
}

// ---------------------------------------------------------------------------------------------------------------
// The diff

export function diffReports(oldReport: DepReport, newReport: DepReport, rejectedPairs: ReadonlySet<string> = new Set()): DiffRow[] {
  const left = sides(oldReport);
  const right = sides(newReport);
  const rows: DiffRow[] = [];
  const removed: Side[] = [];
  const added: Side[] = [];

  for (const [key, l] of left) {
    const r = right.get(key);
    if (!r) {
      removed.push(l);
      continue;
    }
    const same = l.versions.length === r.versions.length && l.versions.every((v, i) => v === r.versions[i]);
    const dir = direction(l, r);
    const status: DiffStatus = same ? 'unchanged' : dir === 'up' ? 'upgraded' : dir === 'down' ? 'downgraded' : 'changed';
    rows.push({ id: key, status, left: l, right: r });
  }
  for (const [key, r] of right) if (!left.has(key)) added.push(r);

  // Greedy best-first pairing: every candidate pair scored, highest taken first, each side used once.
  const candidates: { l: Side; r: Side; score: number; reason?: string }[] = [];
  for (const l of removed) {
    for (const r of added) {
      if (rejectedPairs.has(pairId(l, r))) continue;
      const reason = knownRename(l, r);
      const score = reason ? 1 : similarity(l, r);
      if (score >= SUSPECT_THRESHOLD) candidates.push({ l, r, score, reason });
    }
  }
  // A tie (camel-core vs camel-core-engine / camel-core-model) is a guess either way: alphabetical keeps it stable,
  // and "not a match" on the page moves the left side on to the next candidate.
  candidates.sort((a, b) => b.score - a.score || a.l.key.localeCompare(b.l.key) || a.r.key.localeCompare(b.r.key));
  const usedL = new Set<string>();
  const usedR = new Set<string>();
  for (const c of candidates) {
    if (usedL.has(c.l.key) || usedR.has(c.r.key)) continue;
    usedL.add(c.l.key);
    usedR.add(c.r.key);
    rows.push({ id: pairId(c.l, c.r), status: 'suspected', left: c.l, right: c.r, score: c.score,
      direction: direction(c.l, c.r), reason: c.reason });
  }
  for (const l of removed) if (!usedL.has(l.key)) rows.push({ id: `-${l.key}`, status: 'removed', left: l });
  for (const r of added) if (!usedR.has(r.key)) rows.push({ id: `+${r.key}`, status: 'added', right: r });

  const order = new Map(STATUSES.map((s, i) => [s, i]));
  return rows.sort((a, b) => (order.get(a.status)! - order.get(b.status)!)
    || (a.left ?? a.right)!.key.localeCompare((b.left ?? b.right)!.key));
}

export function countByStatus(rows: DiffRow[]): Record<DiffStatus, number> {
  const counts = Object.fromEntries(STATUSES.map((s) => [s, 0])) as Record<DiffStatus, number>;
  for (const row of rows) counts[row.status] += 1;
  return counts;
}
