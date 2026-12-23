/** `npm run test:dep-diff` - the report comparison under plain node (Node 24 strips the types). */
import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { compareVersions, countByStatus, diffReports, parseReport } from './diff.ts';
import type { DepEntry, DepReport } from './diff.ts';

function dep(coordinate: string, version: string, modules = ['app']): DepEntry {
  const [groupId, artifactId, classifier = ''] = coordinate.split(':');
  return { groupId, artifactId, type: 'jar', classifier, version, scopes: ['compile'], modules };
}

function report(label: string, dependencies: DepEntry[]): DepReport {
  return { format: 'creed-dep-report', version: 1, label, dependencies };
}

describe('compareVersions', () => {
  it('orders numbers numerically, not as text', () => {
    assert.equal(compareVersions('2.10.0', '2.9.1'), 1);
    assert.equal(compareVersions('1.0', '1.0.0'), 0);
    assert.equal(compareVersions('1.0', '1.0.1'), -1);
  });
  it('puts qualifiers below the release and sp above it', () => {
    assert.equal(compareVersions('1.0-rc1', '1.0'), -1);
    assert.equal(compareVersions('1.0-alpha', '1.0-beta'), -1);
    assert.equal(compareVersions('1.0-SNAPSHOT', '1.0'), -1);
    assert.equal(compareVersions('5.4.2.Final', '5.4.2'), 0);
    assert.equal(compareVersions('1.0-sp1', '1.0'), 1);
    assert.equal(compareVersions('1.0.1', '1.0-rc'), 1);
  });
});

describe('diffReports', () => {
  const old = report('jdk11', [
    dep('org.slf4j:slf4j-api', '1.7.36'),
    dep('ch.qos.logback:logback-classic', '1.2.3'),
    dep('com.google.guava:guava', '33.0.0'),
    dep('javax.servlet:javax.servlet-api', '4.0.1'),
    dep('javax.xml.bind:jaxb-api', '2.3.1'),
    dep('org.bouncycastle:bcprov-jdk15on', '1.70'),
    dep('org.apache.camel:camel-core', '2.25.4'),
    dep('commons-io:commons-io', '2.11.0'),
  ]);
  const next = report('jdk21', [
    dep('org.slf4j:slf4j-api', '2.0.17'),
    dep('ch.qos.logback:logback-classic', '1.2.3'),
    dep('com.google.guava:guava', '32.1.0'),
    dep('jakarta.servlet:jakarta.servlet-api', '6.1.0'),
    dep('jakarta.xml.bind:jakarta.xml.bind-api', '4.0.2'),
    dep('org.bouncycastle:bcprov-jdk18on', '1.80'),
    dep('org.apache.camel:camel-core-engine', '4.22.0'),
    dep('org.apache.camel:camel-core-model', '4.22.0'),
    dep('io.micrometer:micrometer-core', '1.16.0'),
  ]);

  it('classifies every row', () => {
    const rows = diffReports(old, next);
    const byId = new Map(rows.map((r) => [r.id, r]));
    assert.equal(byId.get('org.slf4j:slf4j-api')?.status, 'upgraded');
    assert.equal(byId.get('ch.qos.logback:logback-classic')?.status, 'unchanged');
    assert.equal(byId.get('com.google.guava:guava')?.status, 'downgraded');
    assert.equal(byId.get('-commons-io:commons-io')?.status, 'removed');
    assert.equal(byId.get('+io.micrometer:micrometer-core')?.status, 'added');
  });

  it('pairs javax → jakarta, jdk15on → jdk18on and camel-core with its closest successor', () => {
    const suspected = diffReports(old, next).filter((r) => r.status === 'suspected').map((r) => r.id).sort();
    assert.deepEqual(suspected, [
      'javax.servlet:javax.servlet-api=>jakarta.servlet:jakarta.servlet-api',
      'javax.xml.bind:jaxb-api=>jakarta.xml.bind:jakarta.xml.bind-api',
      'org.apache.camel:camel-core=>org.apache.camel:camel-core-engine',
      'org.bouncycastle:bcprov-jdk15on=>org.bouncycastle:bcprov-jdk18on',
    ]);
    const counts = countByStatus(diffReports(old, next));
    assert.equal(counts.added, 2); // camel-core-model + micrometer
  });

  it('a rejected pair falls apart and the left side may pair with the next candidate', () => {
    const rows = diffReports(old, next, new Set(['org.apache.camel:camel-core=>org.apache.camel:camel-core-engine']));
    assert.ok(rows.some((r) => r.id === 'org.apache.camel:camel-core=>org.apache.camel:camel-core-model'));
    assert.ok(rows.some((r) => r.id === '+org.apache.camel:camel-core-engine'));
  });

  it('never pairs unrelated libraries of one group', () => {
    const rows = diffReports(
      report('a', [dep('org.apache.commons:commons-text', '1.9')]),
      report('b', [dep('org.apache.commons:commons-compress', '1.26')]),
    );
    assert.deepEqual(rows.map((r) => r.status).sort(), ['added', 'removed']);
  });

  it('keeps every version of a library resolved differently in two modules', () => {
    const rows = diffReports(
      report('a', [dep('x:y', '1.0', ['m1']), dep('x:y', '1.1', ['m2'])]),
      report('b', [dep('x:y', '1.1', ['m1', 'm2'])]),
    );
    assert.equal(rows[0].status, 'changed');
    assert.deepEqual(rows[0].left?.versions, ['1.0', '1.1']);
  });
});

describe('parseReport', () => {
  it('rejects anything that is not a report', () => {
    assert.throws(() => parseReport('nope'), /not JSON/);
    assert.throws(() => parseReport('{"dependencies": []}'), /creed-dep-report/);
    assert.throws(() => parseReport('{"format":"creed-dep-report","version":1,"dependencies":[{}]}'), /dependencies\[0\]/);
  });
  it('fills the optional fields', () => {
    const r = parseReport('{"format":"creed-dep-report","version":1,"project":{"name":"p"},'
      + '"dependencies":[{"groupId":"g","artifactId":"a","version":"1"}]}');
    assert.equal(r.label, 'p');
    assert.deepEqual(r.dependencies[0], { groupId: 'g', artifactId: 'a', version: '1', type: 'jar', classifier: '', scopes: [], modules: [] });
  });
});

describe('glued versions', () => {
  it('pairs camel-http4 with camel-http', () => {
    const rows = diffReports(
      report('a', [dep('org.apache.camel:camel-http4', '2.25.4')]),
      report('b', [dep('org.apache.camel:camel-http', '4.22.0')]),
    );
    assert.equal(rows[0].status, 'suspected');
    assert.equal(rows[0].direction, 'up');
  });
});
