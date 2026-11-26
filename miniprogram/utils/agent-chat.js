// Only send the current message and an owned conversation ID; history lives on the server.
const MAX_MESSAGE = 2000;
const REQUEST_TIMEOUT = 240000;

const errorMessage = error => {
  const status = error && (error.statusCode || error.code);
  if (status === 504 || /timeout/i.test((error && error.errMsg) || '')) return '回答等待超时，请稍后重试。';
  if (status === 502 || status === 503) return '校园助手暂时不可用，请稍后重试。';
  if (status === 403) return '当前账号无权使用校园助手，请使用学生账号登录。';
  if (status === 404) return '会话不存在或已移除，请新建会话后重试。';
  if (status === 409) return '会话已收到新的消息，请刷新会话后重试。';
  return (error && (error.message || (error.data && error.data.message))) || '无法连接校园助手，请检查网络后重试。';
};

const normalizeCertificateCards = value => (Array.isArray(value) ? value : []).slice(0, 20).filter(card => card && ['DRAFT', 'APPLICATION'].includes(card.kind) && ['在校证明','请假条','用章申请'].includes(card.certificateType)).map(card => {
  const draftId = typeof card.draftId === 'string' && /^[a-f0-9-]{36}$/.test(card.draftId) ? card.draftId : '';
  const version = Number.isInteger(card.version) && card.version > 0 ? card.version : null;
  const applicationId = Number.isSafeInteger(card.applicationId) && card.applicationId > 0 ? card.applicationId : null;
  const path = typeof card.downloadPath === 'string' && /^\/api\/file\/download\/\d+$/.test(card.downloadPath) ? card.downloadPath : '';
  const text = field => typeof card[field] === 'string' ? card[field] : '';
  return { kind: card.kind, draftId, version, applicationId, certificateType: card.certificateType, startAt: text('startAt'), endAt: text('endAt'), purpose: text('purpose'), status: text('status'),
    studentName: text('studentName'), studentNo: text('studentNo'), major: text('major'), grade: text('grade'), opinion: text('opinion'),
    expiresAtLabel: text('expiresAt').replace('T',' ').slice(0,16), key: `${card.kind}-${draftId || applicationId}-${version || 0}`,
    canConfirm: card.kind === 'DRAFT' && !!draftId && !!version && card.status === '待确认' && card.canConfirm === true,
    fileAvailable: card.kind === 'APPLICATION' && card.status === '已通过' && card.fileAvailable === true && !!path,
    downloadPath: path };
}).filter(card => card.kind === 'DRAFT' ? !!card.draftId && !!card.version : !!card.applicationId);
module.exports = { MAX_MESSAGE, REQUEST_TIMEOUT, errorMessage, normalizeCertificateCards };
