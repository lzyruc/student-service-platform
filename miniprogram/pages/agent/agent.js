const { request, buildRequestUrl, downloadDocument } = require('../../utils/request.js');
const { MAX_MESSAGE, REQUEST_TIMEOUT, errorMessage, normalizeCertificateCards } = require('../../utils/agent-chat.js');
const { updateSteps, endSteps, normalizeEvidence } = require('../../utils/agent-execution.js');
const { formatMessage } = require('../../utils/message-format.js');
const ENDPOINT = '/api/student/agent/chat/stream';
const CONVERSATIONS = '/api/student/agent/conversations';
const greeting = () => [{ id: 'greeting', role: 'assistant', steps: [], evidence: [], content: '你好，可以问我学业、校园政策，也可以办理在校证明、请假条和用章申请。' }];
const validId = id => Number.isSafeInteger(Number(id)) && Number(id) > 0;
const savedMessages = items => (Array.isArray(items) ? items : []).filter(item => item && ['USER', 'ASSISTANT'].includes(item.role) && typeof item.content === 'string').map(item => ({ id: 'saved-' + item.id, role: item.role.toLowerCase(), content: item.content, nodes: formatMessage(item.content), steps: [], evidence: [], cards: [], expanded: false }));

Page({
  data: {
    inputValue: '', asking: false, bottomId: '', messages: greeting(), executionSteps: [], evidence: [], currentStage: '', realtimeAvailable: false,
    activeConversationId: null, conversationTitle: '新会话', conversationList: [], conversationLoading: false, conversationError: false,
    loadingMessages: false, showConversations: false, conversationHasMore: false, conversationPage: 1, historyHasMore: false, nextBeforeMessageId: null,
    certificateBusy: false, certificateError: '', editingCertificate: null,
    suggestions: ['分析我的学习情况', '实习需要在校证明，帮我申请', '我想请假，帮我准备申请', '本科生休学需要什么条件']
  },
  onLoad() { this._unloaded = false; this._requestVersion = 0; this._nextId = 0; this._sessionToken = ''; this._sessionUrl = ''; this._initialized = false; },
  async onShow() { if (!this.ensureSession()) return; if (!this._initialized) await this.loadConversations(true); else if (this.data.activeConversationId && !this.data.asking) await this.loadCertificateCards(this._requestVersion); },
  onUnload() { this._unloaded = true; this.cancelPending(); this._sessionToken = ''; },
  cancelPending() {
    this._requestVersion++;
    if (this._requestTask && typeof this._requestTask.abort === 'function') this._requestTask.abort();
    this._requestTask = null; wx.hideNavigationBarLoading();
  },
  clearConversation() {
    this.cancelPending();
    if (!this._unloaded) this.setData({ inputValue: '', asking: false, loadingMessages: false, conversationLoading: false, bottomId: '', messages: greeting(), executionSteps: [], evidence: [], currentStage: '', activeConversationId: null, conversationTitle: '新会话', historyHasMore: false, nextBeforeMessageId: null, showConversations: false, certificateBusy: false, certificateError: '', editingCertificate: null });
  },
  newConversation() { if (this.data.asking || this.data.loadingMessages || this.data.conversationLoading) return; this.clearConversation(); this._initialized = true; },
  ensureSession() {
    const token = wx.getStorageSync('token'), role = wx.getStorageSync('role');
    if (!token || (role && role !== 'student')) {
      this.clearConversation(); this.setData({ conversationList: [] });
      wx.showToast({ title: '请先使用学生账号登录', icon: 'none' }); wx.reLaunch({ url: '/pages/login/login' }); return false;
    }
    const url = buildRequestUrl(ENDPOINT);
    if (token !== this._sessionToken || url !== this._sessionUrl) {
      this.clearConversation(); this.setData({ conversationList: [], conversationError: false }); this._initialized = false;
    }
    this._sessionToken = token; this._sessionUrl = url; return true;
  },
  isCurrent(version) {
    if (this._unloaded || version !== this._requestVersion) return false;
    const role = wx.getStorageSync('role');
    if (wx.getStorageSync('token') !== this._sessionToken || (role && role !== 'student') || buildRequestUrl(ENDPOINT) !== this._sessionUrl) {
      this.clearConversation(); this.setData({ conversationList: [] }); this._initialized = false; return false;
    }
    return true;
  },
  expired(error) {
    if (!error || (error.statusCode !== 401 && error.code !== 401)) return false;
    this.clearConversation(); this.setData({ conversationList: [] }); this._initialized = false;
    ['token', 'account', 'studentNo', 'username', 'role'].forEach(key => wx.removeStorageSync(key));
    wx.showToast({ title: '登录已失效，请重新登录', icon: 'none' }); wx.reLaunch({ url: '/pages/login/login' }); return true;
  },
  ownedRequest(url, method, data, version, options = {}) {
    return request(url, method, data, { ...options, onTask: task => { if (this.isCurrent(version)) this._requestTask = task; } });
  },
  async loadConversations(selectLatest = false, page = 1) {
    if (!this.ensureSession() || this.data.conversationLoading) return;
    const version = this._requestVersion;
    this.setData({ conversationLoading: true, conversationError: false });
    try {
      const result = await this.ownedRequest(CONVERSATIONS, 'GET', { page, pageSize: 20 }, version);
      if (!this.isCurrent(version)) return;
      if (!result || !Array.isArray(result.records)) throw new Error('会话列表格式异常');
      const rows = result.records.filter(item => validId(item.id));
      this.setData({ conversationList: page === 1 ? rows : [...this.data.conversationList, ...rows], conversationHasMore: page * 20 < result.total, conversationPage: page, conversationLoading: false });
      this._initialized = true;
      if (selectLatest && !this.data.activeConversationId && rows.length) await this.selectConversationId(rows[0].id);
    } catch (error) {
      if (!this.isCurrent(version) || this.expired(error)) return;
      this.setData({ conversationError: true });
    } finally { if (this.isCurrent(version)) { this._requestTask = null; this.setData({ conversationLoading: false }); } }
  },
  async openConversations() { if (this.data.asking || this.data.loadingMessages) return; this.setData({ showConversations: true }); await this.loadConversations(false); },
  closeConversations() { this.setData({ showConversations: false }); },
  retryConversations() { return this.loadConversations(false); },
  loadMoreConversations() { if (this.data.conversationHasMore) return this.loadConversations(false, this.data.conversationPage + 1); },
  selectConversation(event) { return this.selectConversationId(Number(event.currentTarget.dataset.id)); },
  async selectConversationId(id) {
    if (!validId(id) || this.data.asking) return;
    this.clearConversation();
    const version = this._requestVersion;
    this.setData({ loadingMessages: true });
    try {
      const result = await this.ownedRequest(CONVERSATIONS + '/' + id, 'GET', { limit: 40 }, version);
      if (!this.isCurrent(version)) return;
      if (!result || !result.conversation || Number(result.conversation.id) !== Number(id)) throw new Error('会话内容格式异常');
      const messages = savedMessages(result.messages);
      this.setData({ activeConversationId: Number(id), conversationTitle: result.conversation.title, messages: messages.length ? messages : greeting(), historyHasMore: !!result.hasMore, nextBeforeMessageId: result.nextBeforeMessageId || null, bottomId: messages.length ? messages[messages.length - 1].id : '' });
      await this.loadCertificateCards(version);
    } catch (error) {
      if (!this.isCurrent(version) || this.expired(error)) return;
      this.setData({ conversationError: true }); wx.showToast({ title: '会话无法读取，请刷新列表', icon: 'none' });
    } finally { if (this.isCurrent(version)) { this._requestTask = null; this.setData({ loadingMessages: false }); } }
  },
  refreshCurrentConversation() { if (this.data.activeConversationId) return this.selectConversationId(this.data.activeConversationId); },
  async loadEarlierMessages() {
    if (!this.data.historyHasMore || this.data.loadingMessages || this.data.asking) return;
    const version = this._requestVersion, id = this.data.activeConversationId;
    this.setData({ loadingMessages: true });
    try {
      const result = await this.ownedRequest(CONVERSATIONS + '/' + id, 'GET', { beforeMessageId: this.data.nextBeforeMessageId, limit: 40 }, version);
      if (!this.isCurrent(version)) return;
      const earlier = savedMessages(result.messages);
      this.setData({ messages: [...earlier, ...this.data.messages], historyHasMore: !!result.hasMore, nextBeforeMessageId: result.nextBeforeMessageId || null });
      await this.loadCertificateCards(version);
    } catch (error) { if (this.isCurrent(version) && !this.expired(error)) wx.showToast({ title: '更早消息读取失败', icon: 'none' }); }
    finally { if (this.isCurrent(version)) { this._requestTask = null; this.setData({ loadingMessages: false }); } }
  },
  renameConversation(event) {
    const id = Number(event.currentTarget.dataset.id), row = this.data.conversationList.find(item => Number(item.id) === id);
    if (!row || this.data.asking || this.data.conversationLoading) return;
    const version = this._requestVersion;
    wx.showModal({ title: '重命名会话', editable: true, content: row.title, placeholderText: '输入 1～100 字标题', success: async result => {
      if (!result.confirm || !this.isCurrent(version)) return;
      const title = (result.content || '').trim();
      if (!title || Array.from(title).length > 100) return wx.showToast({ title: '标题需为 1～100 字', icon: 'none' });
      try {
        const renamed = await this.ownedRequest(CONVERSATIONS + '/' + id, 'PATCH', { title }, version);
        if (!this.isCurrent(version)) return;
        if (id === this.data.activeConversationId) this.setData({ conversationTitle: renamed.title });
        await this.loadConversations(false);
      } catch (error) { if (this.isCurrent(version) && !this.expired(error)) wx.showToast({ title: '重命名失败', icon: 'none' }); }
    }});
  },
  deleteConversation(event) {
    const id = Number(event.currentTarget.dataset.id);
    if (!validId(id) || this.data.asking || this.data.conversationLoading) return;
    const version = this._requestVersion;
    wx.showModal({ title: '删除会话', content: '删除后无法恢复这段会话，是否继续？', confirmColor: '#b75b5b', success: async result => {
      if (!result.confirm || !this.isCurrent(version)) return;
      try {
        await this.ownedRequest(CONVERSATIONS + '/' + id, 'DELETE', {}, version);
        if (!this.isCurrent(version)) return;
        if (id === this.data.activeConversationId) this.clearConversation();
        await this.loadConversations(false);
      } catch (error) { if (this.isCurrent(version) && !this.expired(error)) wx.showToast({ title: '删除失败', icon: 'none' }); }
    }});
  },
  onInput(event) { this.setData({ inputValue: event.detail.value }); },
  askSuggested(event) { if (this.data.asking) return; this.setData({ inputValue: event.currentTarget.dataset.question }); return this.sendMessage(); },
  toggleExecution(event) { const id = event.currentTarget.dataset.id; this.setData({ messages: this.data.messages.map(message => message.id === id ? { ...message, expanded: !message.expanded } : message) }); },
  manageTranscript() { wx.navigateTo({ url: '/pages/academic/academic' }); },
  addMessage(role, content, notice = '', cards = []) {
    const id = 'message-' + (++this._nextId);
    this.setData({ messages: [...this.data.messages, { id, role, content, notice, cards: normalizeCertificateCards(cards), nodes: formatMessage(content), steps: role === 'assistant' ? this.data.executionSteps : [], evidence: role === 'assistant' ? this.data.evidence : [], expanded: false }], bottomId: id });
  },
  async loadCertificateCards(version) {
    if (!this.data.activeConversationId || !this.isCurrent(version)) return;
    try {
      const rows = await this.ownedRequest(CONVERSATIONS + '/' + this.data.activeConversationId + '/certificate-cards', 'GET', {}, version);
      if (!this.isCurrent(version)) return;
      const cards = new Map((Array.isArray(rows) ? rows : []).map(row => ['saved-' + row.messageId, normalizeCertificateCards(row.cards)]));
      this.setData({ certificateError: '', messages: this.data.messages.map(message => cards.has(message.id) ? { ...message, cards: cards.get(message.id) } : message) });
    } catch (error) {
      if (this.isCurrent(version) && !this.expired(error)) this.setData({ certificateError: '申请卡片暂未刷新，请稍后重试' });
    }
  },
  certificateCard(event) {
    const message = this.data.messages.find(item => item.id === event.currentTarget.dataset.message);
    return message && (message.cards || [])[Number(event.currentTarget.dataset.index)];
  },
  updateCertificateCard(previous, current) {
    const card = normalizeCertificateCards([current])[0];
    if (!card) throw new Error('申请状态返回不完整，请刷新');
    this.setData({ messages: this.data.messages.map(message => ({ ...message, cards: (message.cards || []).map(item =>
      (previous.draftId && item.draftId === previous.draftId) || (previous.applicationId && item.applicationId === previous.applicationId) ? card : item) })) });
    return card;
  },
  async confirmCertificate(event) {
    const card = this.certificateCard(event);
    if (!card || !card.canConfirm || this.data.certificateBusy || this.data.asking || !this.ensureSession()) return;
    if (this.data.editingCertificate && this.data.editingCertificate.draftId === card.draftId) return;
    const version = this._requestVersion;
    this.setData({ certificateBusy: true });
    try {
      const result = await this.ownedRequest('/api/student/agent/certificate-drafts/' + card.draftId + '/confirm', 'POST', { expectedVersion: card.version }, version);
      if (!this.isCurrent(version)) return;
      this.updateCertificateCard(card, result);
      wx.showToast({ title: '申请已提交', icon: 'success' });
    } catch (error) {
      if (!this.isCurrent(version) || this.expired(error)) return;
      wx.showToast({ title: error.message || '提交结果未确认，请刷新卡片查看', icon: 'none' });
    } finally { if (this.isCurrent(version)) this.setData({ certificateBusy: false }); }
  },
  reviseCertificate(event) {
    const card = this.certificateCard(event);
    if (!card || !card.canConfirm || this.data.certificateBusy || this.data.asking || !this.ensureSession()) return;
    this.setData({ editingCertificate: { draftId: card.draftId, version: card.version, certificateType: card.certificateType,
      messageId: event.currentTarget.dataset.message, purpose: card.purpose, startAt: card.startAt, endAt: card.endAt } });
  },
  cancelCertificateEdit() { if (!this.data.certificateBusy) this.setData({ editingCertificate: null }); },
  certificatePurposeInput(event) { if (this.data.editingCertificate) this.setData({ editingCertificate: { ...this.data.editingCertificate, purpose: event.detail.value } }); },
  certificateStartChange(event) { if (this.data.editingCertificate) this.setData({ editingCertificate: { ...this.data.editingCertificate, startAt: event.detail.value } }); },
  certificateEndChange(event) { if (this.data.editingCertificate) this.setData({ editingCertificate: { ...this.data.editingCertificate, endAt: event.detail.value } }); },
  clearCertificateDates() { if (this.data.editingCertificate && this.data.editingCertificate.certificateType !== '请假条') this.setData({ editingCertificate: { ...this.data.editingCertificate, startAt: '', endAt: '' } }); },
  async saveCertificateEdit(event) {
    const card = this.certificateCard(event), edit = this.data.editingCertificate;
    if (!card || !edit || card.draftId !== edit.draftId || this.data.certificateBusy || this.data.asking || !this.ensureSession()) return;
    const purpose = String(edit.purpose || '').trim(), startAt = edit.startAt || '', endAt = edit.endAt || '';
    if (!purpose || purpose.length > 200) return wx.showToast({ title: '事由须为1～200字', icon: 'none' });
    if (edit.certificateType === '请假条' && (!startAt || !endAt)) return wx.showToast({ title: '请填写请假起止日期', icon: 'none' });
    if (!!startAt !== !!endAt) return wx.showToast({ title: '请完整填写起止日期', icon: 'none' });
    if (startAt && endAt < startAt) return wx.showToast({ title: '结束日期不能早于开始日期', icon: 'none' });
    const version = this._requestVersion;
    this.setData({ certificateBusy: true });
    try {
      const revised = await this.ownedRequest('/api/student/agent/certificate-drafts/' + card.draftId, 'PATCH',
        { expectedVersion: edit.version, certificateType: edit.certificateType, purpose, startAt, endAt }, version);
      if (!this.isCurrent(version)) return;
      this.updateCertificateCard(card, revised); this.setData({ editingCertificate: null });
    } catch (error) { if (this.isCurrent(version) && !this.expired(error)) wx.showToast({ title: error.message || '修改失败，请刷新', icon: 'none' }); }
    finally { if (this.isCurrent(version)) this.setData({ certificateBusy: false }); }
  },
  async refreshCertificate(event) {
    const card = this.certificateCard(event);
    if (!card || this.data.certificateBusy || this.data.asking || !this.ensureSession()) return;
    const version = this._requestVersion;
    this.setData({ certificateBusy: true });
    try {
      const url = '/api/student/agent/' + (card.draftId ? 'certificate-drafts/' + card.draftId : 'certificate-applications/' + card.applicationId);
      const result = await this.ownedRequest(url, 'GET', {}, version);
      if (this.isCurrent(version)) this.updateCertificateCard(card, result);
    } catch (error) { if (this.isCurrent(version) && !this.expired(error)) wx.showToast({ title: error.message || '状态刷新失败', icon: 'none' }); }
    finally { if (this.isCurrent(version)) this.setData({ certificateBusy: false }); }
  },
  async downloadCertificate(event) {
    const card = this.certificateCard(event);
    if (!card || !card.fileAvailable || this.data.certificateBusy || this.data.asking || !this.ensureSession()) return;
    const version = this._requestVersion;
    this.setData({ certificateBusy: true });
    try {
      const fresh = await this.ownedRequest('/api/student/agent/certificate-applications/' + card.applicationId, 'GET', {}, version);
      if (!this.isCurrent(version)) return;
      const latest = this.updateCertificateCard(card, fresh);
      if (!latest.fileAvailable) throw new Error('申请文件暂不可用，请稍后刷新');
      await downloadDocument(latest.downloadPath);
    } catch (error) { if (this.isCurrent(version) && !this.expired(error)) wx.showModal({ title: '无法下载文件', content: error.message || '文件获取失败', showCancel: false }); }
    finally { if (this.isCurrent(version)) this.setData({ certificateBusy: false }); }
  },
  async sendMessage() {
    if (this._unloaded || this.data.asking || this.data.loadingMessages || this.data.conversationLoading || !this.ensureSession()) return;
    const question = this.data.inputValue.trim();
    if (!question) return;
    if (question.length > MAX_MESSAGE) return wx.showToast({ title: '问题请控制在2000字以内', icon: 'none' });
    const version = ++this._requestVersion;
    this.addMessage('user', question);
    this.setData({ inputValue: '', asking: true, bottomId: 'agent-thinking', executionSteps: [], evidence: [], currentStage: '正在连接校园助手' });
    wx.showNavigationBarLoading();
    try {
      if (!this.data.activeConversationId) {
        const conversation = await this.ownedRequest(CONVERSATIONS, 'POST', {}, version);
        if (!this.isCurrent(version)) return;
        if (!conversation || !validId(conversation.id)) throw new Error('会话创建失败');
        this.setData({ activeConversationId: Number(conversation.id), conversationTitle: conversation.title });
      }
      const result = await request(ENDPOINT, 'POST', { conversationId: this.data.activeConversationId, message: question }, {
        timeout: REQUEST_TIMEOUT, stream: true,
        onEvent: event => {
          if (!this.isCurrent(version)) return;
          if (event.type === 'progress') { const steps = updateSteps(this.data.executionSteps, event.data); this.setData({ executionSteps: steps, currentStage: event.data.state === 'running' ? event.data.label : this.data.currentStage }); }
          else if (event.type === 'evidence') { const evidence = normalizeEvidence(event.data); if (evidence) this.setData({ evidence: [...this.data.evidence.filter(item => item.kind !== evidence.kind), evidence] }); }
        },
        onTask: task => { if (this.isCurrent(version)) { this._requestTask = task; this.setData({ realtimeAvailable: typeof task.onChunkReceived === 'function' }); } }
      });
      if (!this.isCurrent(version)) return;
      if (!result || Number(result.conversationId) !== this.data.activeConversationId || typeof result.answer !== 'string' || !result.answer.trim() || !['COMPLETED', 'DATA_UNAVAILABLE', 'TOOL_LIMIT', 'REFUSED', 'OUT_OF_SCOPE', 'NEEDS_CLARIFICATION'].includes(result.status)) throw new Error('暂未收到有效回答，请刷新会话后重试。');
      const notices = { TOOL_LIMIT: '本次仅取得部分结果', DATA_UNAVAILABLE: '暂未取得完整结果', REFUSED: '仅支持查询本人', OUT_OF_SCOPE: '当前能力范围', NEEDS_CLARIFICATION: '请补充问题' };
      this.setData({ executionSteps: endSteps(this.data.executionSteps, false) }); this.addMessage('assistant', result.answer, notices[result.status] || '', result.cards);
      await this.loadConversations(false);
      const active = this.data.conversationList.find(item => Number(item.id) === this.data.activeConversationId);
      if (this.isCurrent(version) && active) this.setData({ conversationTitle: active.title });
    } catch (error) {
      if (!this.isCurrent(version) || this.expired(error)) return;
      this.setData({ executionSteps: endSteps(this.data.executionSteps, true) });
      this.addMessage('assistant', errorMessage(error), '本次未完整接收，请刷新会话确认保存状态'); this.setData({ inputValue: question });
      if (error && (error.statusCode === 404 || error.code === 404)) this.setData({ activeConversationId: null, conversationTitle: '新会话' });
    } finally { if (this.isCurrent(version)) { this._requestTask = null; this.setData({ asking: false }); wx.hideNavigationBarLoading(); } }
  }
});
