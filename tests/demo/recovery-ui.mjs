import assert from 'node:assert/strict';
import {readFileSync,existsSync} from 'node:fs';
import {resolve} from 'node:path';
import {setTimeout as wait} from 'node:timers/promises';

function mount(){
 const box=document.querySelector('#row-demo-monitor');
 if(!box || document.querySelector('input[type=password]'))return false;
 const screen=document.querySelector('#screen');
 screen.inert=true;
 screen.hidden=true;
 box.replaceChildren();
 const el=(tag,t,parent=box)=>{
   const x=document.createElement(tag);x.textContent=t;parent.append(x);return x;
 };
 el('h2','Phục hồi sau sự cố');
 el('p','Đã đối chiếu 3 đơn · Mỗi bài sau chạy trên dữ liệu cô lập riêng. Chọn bài rồi bấm Chạy.');
 const choices=el('div','');
 choices.style.cssText='display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:10px';
 let choice=null;
 const inputs=['RabbitMQ','Order restart','Payment','Hết hạn','Refund','Notification'].map((name,k)=>{
   const label=el('label','',choices);
   label.style.cssText='background:white;padding:12px;border-radius:8px;cursor:pointer';
   const input=el('input','',label);input.type='checkbox';input.checked=true;
   el('span',' '+name,label);return input;
 });
 const start=el('button','Chạy các bài đã chọn'),finish=el('button','Kết thúc và xuất bằng chứng');
 for(const b of [start,finish])b.style.cssText='background:#075a49;color:white;padding:12px;margin:14px 10px 4px 0;border:0;border-radius:8px;cursor:pointer';
 const state=el('h3','Chưa chạy kiểm thử phục hồi');
 const note=el('p','');const list=el('div','');
 start.onclick=e=>{
  if(!e.isTrusted||choice!==null)return;
  const q=[2,3,4,0,1,5].filter(i=>inputs[i].checked);
  if(!q.length)return;
  choice=q;start.disabled=finish.disabled=true;
  for(const x of inputs)x.disabled=true;
  state.textContent='Đang khởi động…';
 };
 finish.onclick=e=>{if(e.isTrusted&&!finish.disabled)choice=[]};
 window.__recovery66=(op,d)=>{
   if(!box.isConnected||document.querySelector('input[type=password]'))return false;
   if(op==='read')return choice;
   if(op==='end'){finish.disabled=false;state.textContent=d;return true}
   state.textContent=d.pos+'   '+d.titles[d.idx]+' · '+d.state;
   note.textContent=d.notes[d.idx];
   inputs.forEach((x,i)=>x.nextElementSibling.textContent=' '+d.titles[i]+'  '+d.statuses[i]);
   list.replaceChildren();
   for(const [a,v,t] of d.rows){
     const row=el('div',t+'  ·  '+a+'   '+v,list);
     row.style.cssText='font-size:14px;border-top:1px solid #bcd6cd;padding:8px';
   }
   return true;
 };
 box.scrollIntoView();return true;
}

export async function recovery(tab,isolated,dir,save){
 const id=await isolated.contextId();
 async function evaluate(expression){
   const x=await tab('Runtime.evaluate',{contextId:id,expression,returnByValue:true});
   assert(!x.exceptionDetails);return x.result.value;
 }
 const call=(op,d=null)=>evaluate('window.__recovery66('+JSON.stringify(op)+','+JSON.stringify(d)+')');
 const read=f=>JSON.parse(readFileSync(resolve(dir,f),'utf8'));
 const has=f=>existsSync(resolve(dir,f));
 const proofs=[1,2,3].map(n=>read('order-'+n+'-proof.json'));
 assert(proofs.some(p=>p.replayedAfterLoss),'Missing replay');
 assert(await evaluate('('+mount.toString()+')()'));
 let started=false,seen=0,ended=false,last='';
 const until=Date.now()+3300000;
 while(Date.now()<until){
   await wait(250);
   if(!started||ended){
     const q=await call('read');
     if(q===null)continue;
     assert(Array.isArray(q));
     if(!q.length)return;
     if(ended)continue;
     assert(q.length<=6&&new Set(q).size===q.length&&q.every(x=>Number.isInteger(x)&&x>=0&&x<6));
     save('queue.json',JSON.stringify(q));started=true;
   }
   if(has('live.json')){
     const d=read('live.json'),s=JSON.stringify(d);
     if(s!==last){assert(await call('render',d));last=s}
   }
   if(has('capture.json')){
     const {n}=read('capture.json');
     if(n>seen){
       assert(n===seen+1&&n<100);
       assert(await call('render',read('live.json')));
       const shot=await tab('Page.captureScreenshot',{format:'png',captureBeyondViewport:true});
       assert(await call('render',read('live.json')));
       save('recovery-'+n+'.png',Buffer.from(shot.data,'base64'));
       save('ack-'+n,'OK');seen=n;
     }
   }
   if(has('worker-exit.txt')){
     assert.equal(read('worker-exit.txt'),0);
     const pass=read('batch.json').every(r=>r.result==='PASS'&&r.screens==='OK');
     assert(await call('end',pass?'Đã chạy xong · Bấm Kết thúc để kiểm tra và xuất ZIP':'Có bài chưa đạt · Bấm Kết thúc để lưu log'));
     ended=true;
   }
 }
 throw Error('Checkout timeout');
}
