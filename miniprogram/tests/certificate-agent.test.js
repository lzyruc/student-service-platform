const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs'),path=require('node:path'),vm=require('node:vm');
const {normalizeCertificateCards}=require('../utils/agent-chat');
const plain=v=>JSON.parse(JSON.stringify(v));
const draft=()=>({kind:'DRAFT',draftId:'11111111-1111-4111-8111-111111111111',version:1,certificateType:'在校证明',purpose:'实习',status:'待确认',studentName:'张三',studentNo:'20260001',major:'计算机科学与技术',grade:'2026',canConfirm:true,fileAvailable:false});
const application=()=>({...draft(),kind:'APPLICATION',applicationId:500,canConfirm:false,status:'待审核'});
function harness(handler){
 let page;const calls=[],downloads=[],toasts=[],storage={token:'student-token',role:'student'};
 const wx={getStorageSync:k=>storage[k],removeStorageSync:k=>delete storage[k],showToast:o=>toasts.push(o.title),showModal(){},hideNavigationBarLoading(){},showNavigationBarLoading(){},reLaunch(){}};
 const request=(url,method,data,options)=>{calls.push({url,method,data,options});return handler(url,method,data);};
 const buildRequestUrl=url=>'http://local'+url;
 vm.runInNewContext(fs.readFileSync(path.join(__dirname,'../pages/agent/agent.js'),'utf8'),{
  wx,Page:x=>{page=x;},require:name=>name.includes('request.js')?{request,buildRequestUrl,downloadDocument:async url=>{downloads.push(url);}}:require(path.join(__dirname,'../pages/agent',name))
 });
 page.setData=d=>Object.assign(page.data,d);page.onLoad();page._sessionToken=storage.token;page._sessionUrl=buildRequestUrl('/api/student/agent/chat/stream');page._initialized=true;
 page.data.activeConversationId=1;page.data.messages=[{id:'m1',role:'assistant',content:'请核对草稿',cards:normalizeCertificateCards([draft()])}];
 return{page,calls,downloads,toasts,storage,event:{currentTarget:{dataset:{message:'m1',index:0}}}};
}
test('only a click submits expectedVersion, repeated click is blocked, success displays real application',async()=>{
 let resolve;const h=harness(()=>new Promise(r=>{resolve=r;}));
 const first=h.page.confirmCertificate(h.event);await h.page.confirmCertificate(h.event);
 assert.equal(h.calls.length,1);assert.match(h.calls[0].url,/\/certificate-drafts\/.*\/confirm$/);assert.deepEqual(plain(h.calls[0].data),{expectedVersion:1});
 assert.equal(h.page.data.messages[0].cards[0].status,'待确认');
 resolve(application());await first;
 assert.equal(h.page.data.messages[0].cards[0].applicationId,500);assert.equal(h.page.data.messages[0].cards[0].canConfirm,false);
 assert.equal(h.toasts.at(-1),'申请已提交');
});
test('lost confirmation response keeps draft and does not display fake success',async()=>{
 const h=harness(async()=>{throw new Error('网络中断，请刷新确认');});await h.page.confirmCertificate(h.event);
 assert.equal(h.page.data.messages[0].cards[0].applicationId,null);assert.equal(h.page.data.messages[0].cards[0].status,'待确认');assert.ok(!h.toasts.includes('申请已提交'));
});
test('reload restores server-owned cards onto the saved assistant message',async()=>{
 const h=harness(async url=>url.endsWith('/certificate-cards')?[{messageId:123,cards:[application()]}]:{conversation:{id:1,title:'证明申请'},messages:[{id:123,role:'ASSISTANT',content:'请查看申请'}]});
 await h.page.selectConversationId(1);assert.equal(h.page.data.messages[0].id,'saved-123');assert.equal(h.page.data.messages[0].cards[0].applicationId,500);
});
test('late confirmation response never enters another logged-in account',async()=>{
 let resolve;const h=harness(()=>new Promise(r=>{resolve=r;}));const pending=h.page.confirmCertificate(h.event);h.storage.token='other-student';resolve(application());await pending;
 assert.ok(h.page.data.messages.every(m=>!(m.cards||[]).some(c=>c.applicationId===500)));assert.ok(!h.toasts.includes('申请已提交'));
});
test('downloads refresh real status then reuse authenticated document helper',async()=>{
 const approved={...application(),status:'已通过',fileAvailable:true,downloadPath:'/api/file/download/900'};
 const h=harness(async()=>approved);h.page.data.messages[0].cards=normalizeCertificateCards([approved]);await h.page.downloadCertificate(h.event);
 assert.equal(h.calls[0].url,'/api/student/agent/certificate-applications/500');assert.deepEqual(h.downloads,['/api/file/download/900']);
});
test('unsafe download URLs and unapproved files cannot become download actions',()=>{
 for(const url of ['https://other.invalid/file','/api/file/download/1?token=x','javascript:alert(1)']){
  const [c]=normalizeCertificateCards([{...application(),status:'已通过',fileAvailable:true,downloadPath:url}]);assert.equal(c.fileAvailable,false);
 }
 assert.equal(normalizeCertificateCards([{...application(),fileAvailable:true,downloadPath:'/api/file/download/1'}])[0].fileAvailable,false);
 assert.equal(normalizeCertificateCards([{...draft(),status:'已过期'}])[0].canConfirm,false);
});

test('three application types preserve their names and date fields while unsupported types are discarded',()=>{
 const cards=normalizeCertificateCards(['在校证明','请假条','用章申请','未知业务'].map(certificateType=>({...draft(),certificateType,startAt:'2026-11-27',endAt:'2026-11-28'})));
 assert.deepEqual(cards.map(c=>c.certificateType),['在校证明','请假条','用章申请']);
 assert.ok(cards.every(c=>c.startAt==='2026-11-27'&&c.endAt==='2026-11-28'));
});
test('leave can be edited in chat, invalid dates block save and an edit cannot auto-submit',async()=>{
 const leave={...draft(),certificateType:'请假条',purpose:'就医',startAt:'2026-11-27',endAt:'2026-11-28'};
 const h=harness(async()=>({...leave,version:2,purpose:'复诊',endAt:'2026-11-29'}));
 h.page.data.messages[0].cards=normalizeCertificateCards([leave]);h.page.reviseCertificate(h.event);
 assert.equal(h.page.data.editingCertificate.certificateType,'请假条');
 await h.page.confirmCertificate(h.event);assert.equal(h.calls.length,0);
 h.page.certificateEndChange({detail:{value:''}});await h.page.saveCertificateEdit(h.event);assert.equal(h.calls.length,0);assert.match(h.toasts.at(-1),/起止日期/);
 h.page.certificateEndChange({detail:{value:'2026-11-26'}});await h.page.saveCertificateEdit(h.event);assert.equal(h.calls.length,0);assert.match(h.toasts.at(-1),/不能早于/);
 h.page.certificatePurposeInput({detail:{value:'复诊'}});h.page.certificateEndChange({detail:{value:'2026-11-29'}});
 await h.page.saveCertificateEdit(h.event);
 assert.equal(h.calls.length,1);assert.equal(h.calls[0].method,'PATCH');assert.deepEqual(plain(h.calls[0].data),{expectedVersion:1,certificateType:'请假条',purpose:'复诊',startAt:'2026-11-27',endAt:'2026-11-29'});
 assert.equal(h.page.data.editingCertificate,null);assert.equal(h.page.data.messages[0].cards[0].version,2);assert.equal(h.page.data.messages[0].cards[0].canConfirm,true);
 assert.equal(h.page.data.messages[0].cards[0].applicationId,null);assert.ok(!h.toasts.includes('申请已提交'));
});
test('seal editing reuses the same endpoint with no invented date and confirmation sends only the version',async()=>{
 const seal={...draft(),certificateType:'用章申请',purpose:'实习协议盖章'};
 const h=harness(async(url,method)=>method==='PATCH'?{...seal,version:2,purpose:'就业材料盖章'}:{...application(),certificateType:'用章申请',version:2,purpose:'就业材料盖章'});
 h.page.data.messages[0].cards=normalizeCertificateCards([seal]);h.page.reviseCertificate(h.event);h.page.certificatePurposeInput({detail:{value:'就业材料盖章'}});
 await h.page.saveCertificateEdit(h.event);assert.deepEqual(plain(h.calls[0].data),{expectedVersion:1,certificateType:'用章申请',purpose:'就业材料盖章',startAt:'',endAt:''});
 await h.page.confirmCertificate(h.event);assert.deepEqual(plain(h.calls[1].data),{expectedVersion:2});assert.equal(h.page.data.messages[0].cards[0].certificateType,'用章申请');
});
test('stale content version keeps edit visible and never displays a successful submission',async()=>{
 const h=harness(async()=>{throw new Error('草稿已更新，请刷新后重新确认');});h.page.reviseCertificate(h.event);h.page.certificatePurposeInput({detail:{value:'奖学金'}});
 await h.page.saveCertificateEdit(h.event);assert.equal(h.calls.length,1);assert.equal(h.page.data.messages[0].cards[0].version,1);
 assert.ok(h.page.data.editingCertificate);assert.match(h.toasts.at(-1),/草稿已更新/);assert.ok(!h.toasts.includes('申请已提交'));
});
