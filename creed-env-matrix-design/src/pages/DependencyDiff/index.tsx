import { useCallback, useEffect, useMemo, useState } from 'react';
import type { ReactNode } from 'react';
import { PageContainer, ProCard } from '@ant-design/pro-components';
import {
  Alert,
  App as AntdApp,
  Button,
  Checkbox,
  Col,
  Descriptions,
  Empty,
  Input,
  Popconfirm,
  Row,
  Segmented,
  Space,
  Statistic,
  Switch,
  Table,
  Tag,
  Tooltip,
  Typography,
  Upload,
  theme,
} from 'antd';
import type { TableColumnsType } from 'antd';
import {
  ArrowDownOutlined,
  ArrowUpOutlined,
  CheckOutlined,
  DeleteOutlined,
  DisconnectOutlined,
  DownloadOutlined,
  InboxOutlined,
  SwapOutlined,
} from '@ant-design/icons';
import { useI18n } from '../../locales';
import type { MessageKey } from '../../locales';
import { STATUSES, countByStatus, diffReports, parseReport } from './diff';
import type { DepReport, DiffRow, DiffStatus, Side } from './diff';

const { Text } = Typography;

type SideName = 'left' | 'right';
type Filter = 'changes' | 'all' | DiffStatus;

/** The two imported reports, kept across reloads - a report is a few hundred KB at most. */
const REPORTS_KEY = 'dep-diff.reports';
/** Resolved marks and rejected pairs, per pair of reports (see `stateKey`). */
const STATE_PREFIX = 'dep-diff.state:';

const STATUS_COLOR: Record<DiffStatus, string> = {
  suspected: 'orange',
  downgraded: 'red',
  removed: 'magenta',
  added: 'blue',
  changed: 'purple',
  upgraded: 'green',
  unchanged: 'default',
};

interface MarkState {
  resolved: string[];
  rejected: string[];
}

function loadJson<T>(key: string, fallback: T): T {
  try {
    const text = localStorage.getItem(key);
    return text ? (JSON.parse(text) as T) : fallback;
  } catch {
    return fallback;
  }
}

function saveJson(key: string, value: unknown) {
  try {
    localStorage.setItem(key, JSON.stringify(value));
  } catch {
    // quota: the page still works, it just forgets on reload
  }
}

/**
 * Marks belong to a pair of *projects at a label* (label = the git branch by default), not to one file: re-running
 * the script after another fix keeps what was already resolved. Two reports of one project differ by label.
 */
function stateKey(left: DepReport, right: DepReport): string {
  const name = (r: DepReport) => `${r.project?.name ?? ''}:${r.label}`;
  return `${STATE_PREFIX}${name(left)}|${name(right)}`;
}

function download(name: string, data: unknown) {
  const url = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }));
  const a = document.createElement('a');
  a.href = url;
  a.download = name;
  a.click();
  URL.revokeObjectURL(url);
}

export function DependencyDiffPage() {
  const { t } = useI18n();
  const { message } = AntdApp.useApp();
  const { token } = theme.useToken();

  const [reports, setReports] = useState<Partial<Record<SideName, DepReport>>>(() => {
    const stored = loadJson<Partial<Record<SideName, DepReport>>>(REPORTS_KEY, {});
    // a stored report that no longer parses (format change) is dropped, not shown half-broken
    const out: Partial<Record<SideName, DepReport>> = {};
    for (const side of ['left', 'right'] as const) {
      try {
        if (stored[side]) out[side] = parseReport(JSON.stringify(stored[side]));
      } catch {
        // dropped
      }
    }
    return out;
  });
  const [marks, setMarks] = useState<MarkState>({ resolved: [], rejected: [] });
  const [filter, setFilter] = useState<Filter>('changes');
  const [search, setSearch] = useState('');
  const [hideResolved, setHideResolved] = useState(false);

  const { left, right } = reports;
  const key = left && right ? stateKey(left, right) : null;

  useEffect(() => saveJson(REPORTS_KEY, reports), [reports]);
  // marks follow the pair of reports: importing another pair brings its own marks back
  useEffect(() => {
    setMarks(key ? loadJson<MarkState>(key, { resolved: [], rejected: [] }) : { resolved: [], rejected: [] });
  }, [key]);

  const updateMarks = useCallback(
    (change: (current: MarkState) => MarkState) => {
      setMarks((current) => {
        const next = change(current);
        if (key) saveJson(key, next);
        return next;
      });
    },
    [key],
  );

  const resolved = useMemo(() => new Set(marks.resolved), [marks.resolved]);
  const rejected = useMemo(() => new Set(marks.rejected), [marks.rejected]);
  const rows = useMemo(() => (left && right ? diffReports(left, right, rejected) : []), [left, right, rejected]);
  const counts = useMemo(() => countByStatus(rows), [rows]);
  const actionable = rows.filter((r) => r.status !== 'unchanged');
  const resolvedCount = actionable.filter((r) => resolved.has(r.id)).length;

  const shown = useMemo(() => {
    const needle = search.trim().toLowerCase();
    return rows.filter((r) => {
      if (filter === 'changes' ? r.status === 'unchanged' : filter !== 'all' && r.status !== filter) return false;
      if (hideResolved && resolved.has(r.id)) return false;
      if (!needle) return true;
      return [r.left, r.right].some((s) => s && `${s.key} ${s.versions.join(' ')}`.toLowerCase().includes(needle));
    });
  }, [rows, filter, search, hideResolved, resolved]);

  const load = async (side: SideName, file: File) => {
    try {
      const report = parseReport(await file.text());
      setReports((current) => ({ ...current, [side]: report }));
      message.success(t('depDiff.loaded', { label: report.label, count: report.dependencies.length }));
    } catch (e) {
      message.error(t('depDiff.invalid', { file: file.name, error: (e as Error).message }));
    }
  };

  const toggleResolved = (id: string, on: boolean) =>
    updateMarks((m) => ({ ...m, resolved: on ? [...new Set([...m.resolved, id])] : m.resolved.filter((x) => x !== id) }));

  const reject = (row: DiffRow) =>
    updateMarks((m) => ({
      resolved: m.resolved.filter((x) => x !== row.id),
      rejected: [...new Set([...m.rejected, row.id])],
    }));

  const exportResult = () => {
    if (!left || !right) return;
    const meta = (r: DepReport) => ({ label: r.label, project: r.project, java: r.java, scope: r.scope, generatedAt: r.generatedAt });
    const side = (s?: Side) => (s ? { coordinate: s.key, versions: s.versions, scopes: s.scopes, modules: s.modules } : null);
    download(`dependency-diff-${left.label}-vs-${right.label}.json`.replace(/[^\w.-]+/g, '_'), {
      format: 'creed-dep-diff',
      version: 1,
      exportedAt: new Date().toISOString(),
      old: meta(left),
      new: meta(right),
      counts,
      rejectedPairs: marks.rejected,
      rows: rows.map((r) => ({
        status: r.status,
        resolved: resolved.has(r.id),
        old: side(r.left),
        new: side(r.right),
        ...(r.status === 'suspected' ? { score: r.score, direction: r.direction, reason: r.reason } : {}),
      })),
    });
  };

  /** groupId over artifactId; on a pair, the part that differs from the other side is highlighted. */
  const coordinate = (side: Side | undefined, other: Side | undefined) => {
    if (!side) return <Text type="secondary">—</Text>;
    const differs = (a: string, b?: string) => other !== undefined && b !== undefined && a !== b;
    return (
      <Tooltip
        title={
          <>
            <div>{t('depDiff.scopes')}: {side.scopes.join(', ') || '—'}</div>
            <div>{t('depDiff.modules')}: {side.modules.join(', ') || '—'}</div>
          </>
        }
      >
        <Space direction="vertical" size={0}>
          <Text type={differs(side.groupId, other?.groupId) ? 'warning' : 'secondary'} style={{ fontSize: 12 }}>
            {side.groupId}
          </Text>
          <Text strong type={differs(side.artifactId, other?.artifactId) ? 'warning' : undefined}>
            {side.artifactId}
            {side.classifier && <Text type="secondary">:{side.classifier}</Text>}
            {side.type !== 'jar' && <Tag style={{ marginInlineStart: 6 }}>{side.type}</Tag>}
          </Text>
        </Space>
      </Tooltip>
    );
  };

  const versions = (side: Side | undefined, row: DiffRow, isNew: boolean) => {
    if (!side) return null;
    const dir = row.status === 'suspected' ? row.direction : row.status === 'upgraded' ? 'up' : row.status === 'downgraded' ? 'down' : undefined;
    const color = isNew && dir === 'up' ? token.colorSuccessText : isNew && dir === 'down' ? token.colorErrorText : undefined;
    return (
      <Space direction="vertical" size={0}>
        {side.versions.map((v) => (
          <Text key={v} code style={color ? { color } : undefined}>{v}</Text>
        ))}
      </Space>
    );
  };

  const statusTag = (row: DiffRow): ReactNode => {
    const arrow = row.direction === 'up' || row.status === 'upgraded'
      ? <ArrowUpOutlined />
      : row.direction === 'down' || row.status === 'downgraded'
        ? <ArrowDownOutlined />
        : null;
    const tag = (
      <Tag color={STATUS_COLOR[row.status]} icon={arrow} style={{ marginInlineEnd: 0 }}>
        {t(`depDiff.status.${row.status}` as MessageKey)}
      </Tag>
    );
    if (row.status !== 'suspected') return tag;
    return (
      <Tooltip title={row.reason ?? t('depDiff.similarity', { score: Math.round((row.score ?? 0) * 100) })}>
        <Space direction="vertical" size={0} align="center">
          {tag}
          <Text type="secondary" style={{ fontSize: 12 }}>{row.reason ? t('depDiff.known') : `${Math.round((row.score ?? 0) * 100)}%`}</Text>
        </Space>
      </Tooltip>
    );
  };

  const columns: TableColumnsType<DiffRow> = [
    {
      title: `${t('depDiff.old')} · ${left?.label ?? '—'}`,
      children: [
        { title: t('depDiff.coordinate'), key: 'lc', width: 340, render: (_, r) => coordinate(r.left, r.right) },
        { title: t('depDiff.version'), key: 'lv', width: 150, render: (_, r) => versions(r.left, r, false) },
      ],
    },
    { title: t('depDiff.statusCol'), key: 'status', width: 130, align: 'center', render: (_, r) => statusTag(r) },
    {
      title: `${t('depDiff.new')} · ${right?.label ?? '—'}`,
      children: [
        { title: t('depDiff.coordinate'), key: 'rc', width: 340, render: (_, r) => coordinate(r.right, r.left) },
        { title: t('depDiff.version'), key: 'rv', width: 150, render: (_, r) => versions(r.right, r, true) },
      ],
    },
    {
      title: t('depDiff.review'),
      key: 'review',
      width: 170,
      fixed: 'right',
      render: (_, r) =>
        r.status === 'unchanged' ? null : (
          <Space direction="vertical" size={2}>
            <Checkbox checked={resolved.has(r.id)} onChange={(e) => toggleResolved(r.id, e.target.checked)}>
              {t('depDiff.resolved')}
            </Checkbox>
            {r.status === 'suspected' && (
              <Tooltip title={t('depDiff.notMatchHint')}>
                <Button size="small" type="link" icon={<DisconnectOutlined />} style={{ padding: 0 }} onClick={() => reject(r)}>
                  {t('depDiff.notMatch')}
                </Button>
              </Tooltip>
            )}
          </Space>
        ),
    },
  ];

  const reportCard = (side: SideName) => {
    const report = reports[side];
    return (
      <ProCard
        size="small"
        bordered
        title={side === 'left' ? t('depDiff.old') : t('depDiff.new')}
        subTitle={side === 'left' ? t('depDiff.oldHint') : t('depDiff.newHint')}
        extra={
          report && (
            <Button
              size="small"
              icon={<DeleteOutlined />}
              onClick={() => setReports((current) => ({ ...current, [side]: undefined }))}
            >
              {t('depDiff.clear')}
            </Button>
          )
        }
      >
        <Upload.Dragger
          accept=".json,application/json"
          showUploadList={false}
          beforeUpload={(file) => {
            void load(side, file);
            return Upload.LIST_IGNORE;
          }}
          style={{ marginBottom: report ? 12 : 0 }}
        >
          <p style={{ margin: 0 }}>
            <InboxOutlined style={{ fontSize: 28, color: token.colorPrimary }} />
          </p>
          <Text>{report ? t('depDiff.replace') : t('depDiff.drop')}</Text>
        </Upload.Dragger>
        {report && (
          <Descriptions size="small" column={2} bordered>
            <Descriptions.Item label={t('depDiff.label')} span={2}><Text strong>{report.label}</Text></Descriptions.Item>
            <Descriptions.Item label={t('depDiff.project')} span={2}>
              {report.project?.name ?? '—'}
              {report.project?.gitBranch && <Tag style={{ marginInlineStart: 8 }}>{report.project.gitBranch}</Tag>}
              {report.project?.gitCommit && <Text code>{report.project.gitCommit}</Text>}
            </Descriptions.Item>
            <Descriptions.Item label="Java">{report.java ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="Maven">{report.maven ?? '—'}</Descriptions.Item>
            <Descriptions.Item label={t('depDiff.scope')}>{report.scope ?? '—'}</Descriptions.Item>
            <Descriptions.Item label={t('depDiff.counts')}>
              {t('depDiff.countsValue', { deps: report.dependencies.length, modules: report.modules?.length ?? 0 })}
            </Descriptions.Item>
            <Descriptions.Item label={t('depDiff.generatedAt')} span={2}>{report.generatedAt ?? '—'}</Descriptions.Item>
          </Descriptions>
        )}
      </ProCard>
    );
  };

  const filterOptions: Filter[] = ['changes', ...STATUSES, 'all'];

  return (
    <PageContainer title={t('depDiff.title')} subTitle={t('depDiff.subtitle')}>
      <Space direction="vertical" size="middle" style={{ width: '100%' }}>
        <Alert
          type="info"
          showIcon
          message={t('depDiff.howTo')}
          description={
            <Text code copyable style={{ whiteSpace: 'pre-wrap' }}>
              {'.support/legacy-upgrade/dep-report.sh --repo <project> --java-home <jdk-11> --label "JDK 11" -o tmp/dep-old.json\n'
                + '.support/legacy-upgrade/dep-report.sh --repo <project-upgraded> --label "JDK 21" -o tmp/dep-new.json'}
            </Text>
          }
        />

        <Row gutter={[12, 12]} align="stretch">
          <Col xs={24} lg={11}>{reportCard('left')}</Col>
          <Col xs={0} lg={2} style={{ display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
            <Tooltip title={t('depDiff.swap')}>
              <Button
                shape="circle"
                icon={<SwapOutlined />}
                disabled={!left && !right}
                onClick={() => setReports(({ left: l, right: r }) => ({ left: r, right: l }))}
              />
            </Tooltip>
          </Col>
          <Col xs={24} lg={11}>{reportCard('right')}</Col>
        </Row>

        {!left || !right ? (
          <ProCard bordered>
            <Empty description={t('depDiff.needBoth')} />
          </ProCard>
        ) : (
          <>
            <Row gutter={[12, 12]}>
              {STATUSES.map((status) => (
                <Col key={status} xs={12} sm={8} md={6} xl={3}>
                  <ProCard size="small" bordered hoverable onClick={() => setFilter(status)} style={{ cursor: 'pointer' }}>
                    <Statistic title={<Tag color={STATUS_COLOR[status]}>{t(`depDiff.status.${status}` as MessageKey)}</Tag>} value={counts[status]} />
                  </ProCard>
                </Col>
              ))}
              <Col xs={12} sm={8} md={6} xl={3}>
                <ProCard size="small" bordered>
                  <Statistic
                    title={t('depDiff.resolved')}
                    value={resolvedCount}
                    suffix={`/ ${actionable.length}`}
                    valueStyle={resolvedCount === actionable.length ? { color: token.colorSuccess } : undefined}
                  />
                </ProCard>
              </Col>
            </Row>

            <ProCard
              size="small"
              bordered
              title={
                <Space wrap>
                  <Segmented<Filter>
                    size="small"
                    value={filter}
                    onChange={setFilter}
                    options={filterOptions.map((f) => ({
                      value: f,
                      label: `${t(`depDiff.filter.${f}` as MessageKey)} · ${
                        f === 'changes' ? actionable.length : f === 'all' ? rows.length : counts[f]
                      }`,
                    }))}
                  />
                  <Input.Search
                    size="small"
                    allowClear
                    placeholder={t('depDiff.search')}
                    style={{ width: 240 }}
                    onChange={(e) => setSearch(e.target.value)}
                  />
                  <Space size={6}>
                    <Switch size="small" checked={hideResolved} onChange={setHideResolved} />
                    <Text type="secondary" style={{ fontSize: 12 }}>{t('depDiff.hideResolved')}</Text>
                  </Space>
                </Space>
              }
              extra={
                <Space>
                  <Popconfirm
                    title={t('depDiff.resolveShownConfirm', { count: shown.filter((r) => r.status !== 'unchanged').length })}
                    onConfirm={() => updateMarks((m) => ({
                      ...m,
                      resolved: [...new Set([...m.resolved, ...shown.filter((r) => r.status !== 'unchanged').map((r) => r.id)])],
                    }))}
                  >
                    <Button size="small" icon={<CheckOutlined />} disabled={!shown.some((r) => r.status !== 'unchanged')}>
                      {t('depDiff.resolveShown')}
                    </Button>
                  </Popconfirm>
                  <Popconfirm title={t('depDiff.resetConfirm')} onConfirm={() => updateMarks(() => ({ resolved: [], rejected: [] }))}>
                    <Button size="small" danger disabled={marks.resolved.length === 0 && marks.rejected.length === 0}>
                      {t('depDiff.reset')}
                    </Button>
                  </Popconfirm>
                  <Button size="small" icon={<DownloadOutlined />} onClick={exportResult}>
                    {t('depDiff.export')}
                  </Button>
                </Space>
              }
            >
              <Table<DiffRow>
                rowKey="id"
                size="small"
                bordered
                columns={columns}
                dataSource={shown}
                scroll={{ x: 1280 }}
                pagination={{ defaultPageSize: 50, pageSizeOptions: [20, 50, 100, 200], showSizeChanger: true }}
                onRow={(r) => ({ style: resolved.has(r.id) ? { opacity: 0.5 } : undefined })}
              />
            </ProCard>
          </>
        )}
      </Space>
    </PageContainer>
  );
}
