// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 付款二维码画得慢：旧订单的图晚到，不能盖掉当前订单的图（dev-board#2827）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
const root = new URL('../../src/components/', import.meta.url).pathname;
const later=()=>{let resolve;const promise=new Promise(r=>resolve=r);return{promise,resolve}};
function method(file,name,deps){
 let source=readFileSync(root+file,'utf8');
 const start=source.search(new RegExp('^    (async )?'+name+'\\(','m'));
 assert.ok(start>0);
 source=source.slice(start,source.indexOf('\n    },',start)+6).replace("import('qrcode')",'fakeImport()');
 return new Function(...Object.keys(deps),'return {'+source+'}')(...Object.values(deps))[name];
}
for(const [file,action] of [['RechargeDialog.vue','submit'],['ProSubscribeDialog.vue','startOrder']]){
 test(file+': old QR rendering must not replace the current order QR',async()=>{
  const pending=later(); let account=0, orders=0;
  const deps={getCloudAccountGeneration:()=>account,fakeImport:()=>pending.promise,
   createAccountRecharge:async()=>++orders===1?{amount:5000,codeUrl:'mock-old-order'}:{amount:14900,outTradeNo:'current-order',qrCode:'data:current-order'},
   createAccountSubscriptionOrder:async()=>++orders===1?{amount:990,skuId:'intro',codeUrl:'mock-old-order'}:{amount:14900,skuId:'normal',outTradeNo:'current-order',qrCode:'data:current-order'},
   uni:{showToast(){}},errorText:e=>e.message,openExternalUrl(){}};
  const page={visible:true,_opening:1,site:'cn',isCnSite:true,selectedCents:5000,customInput:'',
   submitting:false,loading:false,bqtOnly:false,stopPolling(){},startPolling(){},$t:k=>k};
  page.askedNow=method(file,'askedNow',deps);
  const run=method(file,action,deps).call(page);
  await new Promise(r=>setImmediate(r));
  // Reopen under another account while the old lazy import waits. The next valid
  // order already includes a data-URL QR, an explicitly supported response.
  account++;page._opening++;page.submitting=false;page.loading=false;
  await method(file,action,deps).call(page);
  assert.equal(page.qrDataUrl,'data:current-order');
  pending.resolve({default:{toDataURL:async()=> 'data:old-order'}});await run;
  assert.equal(page.qrDataUrl,'data:current-order');
 });
}
