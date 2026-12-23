import { Children, cloneElement, isValidElement, lazy, Suspense } from 'react';
import type { CSSProperties, ReactNode } from 'react';
import { Link, Navigate, Route, Routes, useLocation } from 'react-router-dom';
import { ProLayout, SettingDrawer } from '@ant-design/pro-components';
import { Button, Spin, theme } from 'antd';
import {
  ApartmentOutlined,
  BookOutlined,
  BranchesOutlined,
  BugOutlined,
  CodeOutlined,
  CloudDownloadOutlined,
  DiffOutlined,
  FileExcelOutlined,
  FileTextOutlined,
  FunctionOutlined,
  GlobalOutlined,
  KeyOutlined,
  LinkOutlined,
  LockOutlined,
  PartitionOutlined,
  SafetyOutlined,
  SettingOutlined,
  SwapOutlined,
  TableOutlined,
  ToolOutlined,
} from '@ant-design/icons';
import { useI18n } from './locales';
import { useLayoutSettings } from './layoutSettings';
import { MatrixPage } from './pages/Matrix';
import { ConfigPage } from './pages/Config';
import { TopologyPage } from './pages/Topology';
import { SplunkPage } from './pages/Splunk';
import { AesPage } from './pages/Aes';
import { VeracodePage } from './pages/Veracode';
import { ReportTemplatesPage } from './pages/Veracode/templates';
import { MigrationRiskPage } from './pages/MigrationRisk';
import { DependencyDiffPage } from './pages/DependencyDiff';
import { InstallPage } from './pages/Ccrg/Install';
import { PromptPage } from './pages/Ccrg/Prompt';
import { ComparisonPage } from './pages/Ccrg/Comparison';
import { YamlPage } from './pages/Ccrg/Yaml';
import { ShortcutPage } from './pages/Ccrg/Shortcut';
import { SecurePage } from './pages/Ccrg/Secure';
import { DictPage } from './pages/Ccrg/Dict';

/**
 * Lazily loaded: the page bundles Monaco (several MB with its workers), which no other page needs.
 */
const JsonSchemaPage = lazy(() => import('./pages/JsonSchema'));

/**
 * ProLayout draws a menu icon only on the first level (BaseMenu: `level === 0`), so the CCRG pages' icons vanished
 * inside their group. It still renders the icon slot there, hidden: fill it when ProLayout left it empty. With split
 * menus the same items are level 0 and already carry their icon, which this leaves alone.
 */
function withMenuIcon(dom: ReactNode, icon: ReactNode): ReactNode {
  if (!icon || !isValidElement<{ children?: ReactNode }>(dom)) return dom;
  const [slot, ...rest] = Children.toArray(dom.props.children);
  if (!isValidElement<{ style?: CSSProperties; children?: ReactNode }>(slot) || slot.props.style?.display !== 'none') {
    return dom;
  }
  return cloneElement(dom, undefined, cloneElement(slot, { style: undefined }, icon), ...rest);
}

export function App() {
  const { t, toggleLang } = useI18n();
  const { pathname } = useLocation();
  const { token } = theme.useToken();
  const { settings, setSettings } = useLayoutSettings();

  /**
   * Bridges antd design tokens into the CSS variables `index.css` uses for cell highlighting. This
   * keeps the stylesheet free of hard-coded colours and free of `.ant-*` overrides, so the
   * highlighting follows whatever theme the root ConfigProvider sets.
   */
  const tokenVars = {
    '--env-matrix-conflict-bg': token.colorErrorBg,
    '--env-matrix-conflict-border': token.colorError,
    '--env-matrix-dirty-border': token.colorWarning,
    '--env-matrix-selected-bg': token.controlItemBgActive,
    '--ccrg-group-bg': token.colorSuccessBg,
    '--ccrg-today-bg': token.colorSuccessBg,
    '--ccrg-yesterday-bg': token.colorWarningBg,
  } as CSSProperties;

  return (
    <div style={{ height: '100%', ...tokenVars }}>
      <ProLayout
        title={t('app.title')}
        logo={false}
        // layout / navTheme / fixed header & sider / content width / split menus: from the drawer
        {...settings}
        siderWidth={208}
        location={{ pathname }}
        route={{
          path: '/',
          routes: [
            { path: '/', name: t('nav.matrix'), icon: <TableOutlined /> },
            { path: '/topology', name: t('nav.topology'), icon: <ApartmentOutlined /> },
            { path: '/config', name: t('nav.config'), icon: <SettingOutlined /> },
            { path: '/splunk', name: t('nav.splunk'), icon: <KeyOutlined /> },
            { path: '/aes', name: t('nav.aes'), icon: <LockOutlined /> },
            { path: '/veracode', name: t('nav.veracode'), icon: <BugOutlined /> },
            { path: '/veracode-templates', name: t('nav.veracodeTemplates'), icon: <FileExcelOutlined /> },
            { path: '/migration-risk', name: t('nav.migrationRisk'), icon: <BranchesOutlined /> },
            { path: '/json-schema', name: t('nav.jsonSchema'), icon: <FunctionOutlined /> },
            { path: '/dependency-diff', name: t('nav.depDiff'), icon: <PartitionOutlined /> },
            {
              // The old ccrg-tool-ui (Vue), migrated; backend is ccrg-tool-starter behind /api/ccrg.
              path: '/ccrg',
              name: t('nav.ccrg'),
              icon: <ToolOutlined />,
              routes: [
                { path: '/ccrg/install', name: t('nav.ccrg.install'), icon: <CloudDownloadOutlined /> },
                { path: '/ccrg/report', name: t('nav.ccrg.report'), icon: <FileTextOutlined /> },
                { path: '/ccrg/batch', name: t('nav.ccrg.batch'), icon: <DiffOutlined /> },
                { path: '/ccrg/crossover', name: t('nav.ccrg.crossover'), icon: <SwapOutlined /> },
                { path: '/ccrg/yaml', name: t('nav.ccrg.yaml'), icon: <CodeOutlined /> },
                { path: '/ccrg/shortcut', name: t('nav.ccrg.shortcut'), icon: <LinkOutlined /> },
                { path: '/ccrg/secure', name: t('nav.ccrg.secure'), icon: <SafetyOutlined /> },
                { path: '/ccrg/dict', name: t('nav.ccrg.dict'), icon: <BookOutlined /> },
              ],
            },
          ],
        }}
        menuItemRender={(item, dom) => <Link to={item.path ?? '/'}>{withMenuIcon(dom, item.icon)}</Link>}
        actionsRender={() => [
          <Button key="lang" type="text" icon={<GlobalOutlined />} onClick={toggleLang}>
            {t('nav.lang')}
          </Button>,
        ]}
        // No avatar/footer chrome: this is an internal tool with no accounts behind it.
        avatarProps={false}
      >
        <Routes>
          <Route path="/" element={<MatrixPage />} />
          <Route path="/topology" element={<TopologyPage />} />
          <Route path="/config" element={<ConfigPage />} />
          <Route path="/splunk" element={<SplunkPage />} />
          <Route path="/aes" element={<AesPage />} />
          <Route path="/veracode" element={<VeracodePage />} />
          <Route path="/veracode-templates" element={<ReportTemplatesPage />} />
          <Route path="/migration-risk" element={<MigrationRiskPage />} />
          <Route path="/dependency-diff" element={<DependencyDiffPage />} />
          <Route
            path="/json-schema"
            element={<Suspense fallback={<Spin style={{ display: 'block', margin: '96px auto' }} />}><JsonSchemaPage /></Suspense>}
          />
          <Route path="/ccrg" element={<Navigate to="/ccrg/install" replace />} />
          <Route path="/ccrg/install" element={<InstallPage />} />
          <Route path="/ccrg/report" element={<PromptPage />} />
          {/* keyed: one component, two saved forms — a shared instance would carry state across */}
          <Route path="/ccrg/batch" element={<ComparisonPage key="batch" mode="batch" />} />
          <Route path="/ccrg/crossover" element={<ComparisonPage key="crossover" mode="crossover" />} />
          <Route path="/ccrg/yaml" element={<YamlPage />} />
          <Route path="/ccrg/shortcut" element={<ShortcutPage />} />
          <Route path="/ccrg/secure" element={<SecurePage />} />
          <Route path="/ccrg/dict" element={<DictPage />} />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      </ProLayout>
      {/*
        * Ant Design Pro's "page style setting" drawer (the handle on the right edge). Persisted by
        * LayoutSettingsProvider instead of the drawer's default of writing every setting into the
        * query string, which would leak into every link and into pages that read their own params.
        * No copy button / hint: they exist to paste into a umi `defaultSettings`, which this app
        * does not have, and the clipboard API is unavailable over plain HTTP.
        */}
      <SettingDrawer
        pathname={pathname}
        enableDarkTheme
        disableUrlParams
        hideCopyButton
        hideHintAlert
        settings={settings}
        onSettingChange={setSettings}
      />
    </div>
  );
}
