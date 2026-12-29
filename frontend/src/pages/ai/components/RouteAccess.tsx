import type { AiRoute } from '@/interfaces/ai-route';
import { Alert, Form, Popover, Space, Tag, Tooltip } from 'antd';
import React from 'react';
import { useTranslation } from 'react-i18next';

function useEnterpriseAuth(route?: AiRoute) {
  const { t } = useTranslation();
  const path = route?.pathPredicate?.matchValue;
  if (!route?.enterpriseAuthStatus && path !== '/v1-ent' && !path?.startsWith('/v1-ent/')) {
    return null;
  }
  switch (route?.enterpriseAuthStatus) {
    case 'BOUND':
      return { label: t('aiRoute.access.bound'), detail: t('aiRoute.access.boundDetail'), color: 'success' };
    case 'MISSING':
      return { label: t('aiRoute.access.missing'), detail: t('aiRoute.access.missingDetail'), color: 'error' };
    case 'INVALID':
      return { label: t('aiRoute.access.invalid'), detail: t('aiRoute.access.invalidDetail'), color: 'error' };
    default:
      return { label: t('aiRoute.access.unknown'), detail: t('aiRoute.access.unknownDetail'), color: 'default' };
  }
}

export function EnterpriseAuthNotice({ route, keyEnabled }: { route?: AiRoute; keyEnabled: boolean }) {
  const { t } = useTranslation();
  const auth = useEnterpriseAuth(route);
  if (!auth) {
    return null;
  }
  return (
    <Form.Item label={t('aiRoute.columns.auth')}>
      <Space direction="vertical">
        <Tag color={auth.color}>{auth.label}</Tag>
        {auth.detail}
        {keyEnabled && <Alert type="warning" showIcon message={t('aiRoute.access.conflict')} />}
      </Space>
    </Form.Item>
  );
}

function KeyAccess({ consumers }: { consumers?: string[] }) {
  const { t } = useTranslation();
  if (!Array.isArray(consumers) || !consumers.length) {
    return <Tag color="warning">{t('aiRoute.authEnabledWithoutConsumer')}</Tag>;
  }
  const limit = 3;
  const content = (
    <div style={{ maxHeight: 300, overflow: 'auto' }}>
      {consumers.map(name => <div key={name}>{name}</div>)}
    </div>
  );
  return (
    <Popover content={content}>
      <Space direction="vertical" size={4}>
        {t('aiRoute.access.key')}
        {consumers.slice(0, limit).map(name => (
          <Tag key={name} style={{ maxWidth: 260, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{name}</Tag>
        ))}
        {consumers.length > limit && <Tag>+{consumers.length - limit}</Tag>}
      </Space>
    </Popover>
  );
}

export function RouteAccess({ route }: { route: AiRoute }) {
  const { t } = useTranslation();
  const auth = useEnterpriseAuth(route);
  const keyEnabled = route.authConfig?.enabled === true;
  if (!auth && !keyEnabled) {
    return <>{t('aiRoute.authNotEnabled')}</>;
  }
  return (
    <Space direction="vertical" size={4}>
      {auth && (
        <Tooltip title={auth.detail} trigger={['hover', 'focus']}>
          <Tag color={auth.color} tabIndex={0}>{auth.label}</Tag>
        </Tooltip>
      )}
      {keyEnabled && <KeyAccess consumers={route.authConfig?.allowedConsumers} />}
      {auth && keyEnabled && <Alert type="warning" showIcon message={t('aiRoute.access.conflict')} />}
    </Space>
  );
}
