import assert from 'node:assert/strict';
import {readFileSync,existsSync} from 'node:fs';
import {resolve} from 'node:path';
import {setTimeout as wait} from 'node:timers/promises';

function mount(){
 const box=document.querySelector('#row-demo-monitor'),screen=document.querySelector('#screen');
 if(!box||!screen||document.querySelector('input[type=password]'))return false;
 screen.inert=true;screen.hidden=true;
 box.replaceChildren();
 document.body.prepend(box);
 document.body.style.cssText='display:block;margin:0;padding:0;max-width:none;width:100%;background:#eff5f5';
 box.style.cssText='box-sizing:border-box;display:grid;align-content:center;width:100%;min-height:100dvh;position:relative;background:#eff5f5;color:#112e39;font:16px/1.42 system-ui;padding:clamp(12px,2vw,32px);margin:0';
 const root=box.attachShadow({mode:'open'});
 function el(tag,parent,text='',cls=''){
   const n=document.createElement(tag);n.textContent=text;n.className=cls;parent.append(n);return n;
 }
 el('style',root,`
 :host{grid-template-columns:minmax(0,1fr)}
 *{box-sizing:border-box}
 main{width:min(100%,1340px);margin:auto}
 header,footer,.line,.stats{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}
 small{font-size:13px;font-weight:750;letter-spacing:1.5px;color:#07695e}
 h1{font-size:clamp(26px,2.55vw,40px);letter-spacing:-1px;margin:3px 0}
 p{margin:0;color:#45616b}
 .grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:14px;margin:16px 0}
 label,article{background:white;border:2px solid #dce6e8;border-radius:17px;padding:clamp(14px,1.4vw,23px)}
 label{display:block;cursor:pointer;box-shadow:0 3px 6px #15383f06}
 label:has(:checked){border-color:#88bfb4}
 label:has(:focus-visible),button:focus-visible{outline:3px solid #2264bb;outline-offset:3px}
 label:has(:disabled){cursor:default}
 label[data-state="run"]{border-color:#ae6800;background:#fff8e9}
 label[data-state="pass"]{background:#e4f7ed;border-color:#48a580}
 label[data-state="fail"]{background:#fff2f1;border-color:#cf5851}
 label[data-state="fail"] b{color:#a12520}
 label[data-state="run"] b{color:#894a00}
 b{color:#08695b;font-size:15px}
 input{width:22px;height:22px;accent-color:#087565;margin:0}
 strong{display:block;margin:10px 0 4px;font-size:clamp(18px,1.48vw,23px)}
 button{font:inherit;font-weight:650;cursor:pointer;background:white;color:#154754;border:1px solid #b7cccf;padding:11px 19px;border-radius:11px}
 button.primary{background:#08695b;color:white;border-color:#08695b}
 button:disabled{opacity:.55;cursor:default}
 .stats{background:#103542;color:white;border-radius:16px;padding:16px 20px;margin-top:18px}
 .stats span{flex:1;min-width:200px;font-weight:600}
 .stats em{font-style:normal;color:#ceefe9}
 progress{width:100%;height:8px;accent-color:#63d5b2}
 article{margin-bottom:16px;border-width:1px;overflow-wrap:anywhere}
 article strong{margin-top:0}
 summary{cursor:pointer;color:#08695b;font-weight:650;margin-top:8px}
 li{margin:6px 0}
 footer{justify-content:flex-end}
 footer span{margin-right:auto;font-weight:600}
 @media(max-width:990px){.grid{grid-template-columns:repeat(2,minmax(0,1fr))}}
 @media(max-width:630px){.grid{grid-template-columns:1fr}button,footer span{width:100%}}
 `);
 const main=el('main',root),header=el('header',main),intro=el('div',header);
 el('small',intro,'APP-08   /   MÔI TRƯỜNG THỬ NGHIỆM');
 el('h1',intro,'Phục hồi sau sự cố');
 el('p',intro,'Đã đối chiếu 3 đơn hàng. Các kịch bản dưới đây dùng dữ liệu riêng, độc lập với 3 đơn vừa đặt.');
 const all=el('button',header,'Bỏ chọn tất cả');
 const stats=el('div',main,'','stats'),state=el('span',stats,'Bấm Chạy để kiểm tra cả 6 kịch bản');
 state.setAttribute('role','status');
 const summary=el('em',stats),bar=el('progress',stats);bar.value=0;bar.max=6;
 bar.setAttribute('aria-label','Số kịch bản đã hoàn tất');
 const grid=el('div',main,'','grid');
 const cases=[
 ['RabbitMQ','Gián đoạn kết nối','Khi kết nối trở lại, hệ thống có gửi đúng sự kiện đang chờ?'],
 ['Order','Dịch vụ đơn hàng bị dừng','Sau khi khởi động lại, đơn hàng có tiếp tục được xử lý?'],
 ['Payment','Mất phản hồi thanh toán','Gửi lại yêu cầu có khiến khách bị trừ tiền hai lần?'],
 ['Expiry','Đơn hàng hết hạn','Kiểm tra riêng việc xử lý bù của đơn hàng và hoàn tác tồn kho.'],
 ['Refund','Hoàn tiền','Đối chiếu số tiền ghi có khi hoàn tiền thành công và khi thất bại.'],
 ['Notification','Gửi lại thông báo','Khi lần gửi đầu chưa rõ kết quả, thông báo có được gửi lại thành công?']
 ];
 let choice=null;
 const cards=cases.map(([area,name,desc],i)=>{
   const card=el('label',grid),row=el('div',card,'','line');
   el('small',row,'0'+(i+1)+'  /  '+area.toUpperCase());
   const tag=el('b',row),input=el('input',row);
   input.type='checkbox';input.disabled=true;input.hidden=true;input.checked=true;input.onchange=selection;
   el('strong',card,name);el('p',card,desc);return {card,tag,input};
 });
 const panel=el('article',main);panel.hidden=true;
 const title=el('strong',panel),note=el('p',panel),details=el('details',panel);
 el('summary',details,'Chi tiết kỹ thuật');const list=el('ol',details);
 const footer=el('footer',main),hint=el('span',footer);
 const finish=el('button',footer,'Kết thúc và xuất bằng chứng'),start=el('button',footer,'','primary');
 function selection(){
    const n=cards.filter(x=>x.input.checked).length;
    all.textContent=n===6?'Bỏ chọn tất cả':'Chọn tất cả';
    summary.textContent='Đã chọn '+n+' / 6';
    hint.textContent=n?'Mỗi kịch bản chỉ chạy một lần trong phiên.':'Chọn đủ sáu kịch bản để chạy.';
    start.disabled=!n;start.textContent='Chạy '+n+' kịch bản';
 }
 selection();all.hidden=true;finish.disabled=true;
 all.onclick=e=>{
    if(!e.isTrusted||choice!==null)return;
    const value=cards.some(x=>!x.input.checked);
    cards.forEach(x=>x.input.checked=value);selection();
 };
 start.onclick=e=>{
    if(!e.isTrusted||choice!==null)return;
    const q=[2,3,4,0,1,5].filter(i=>cards[i].input.checked);
    if(q.length!==6)return;
    choice=q;all.hidden=start.hidden=true;finish.disabled=true;
    for(const {input} of cards){input.disabled=true;input.hidden=true}
    state.textContent='Đang khởi động…';bar.max=q.length;
    hint.textContent='Giữ cửa sổ này mở cho đến khi kiểm tra xong.';
 };
 finish.onclick=e=>{if(e.isTrusted&&!finish.disabled)choice=[]};
 window.__recovery66=(op,d)=>{
   if(!box.isConnected||document.querySelector('input[type=password]'))return false;
   if(op==='read')return choice;
   if(op==='end'){
      finish.disabled=false;finish.className='primary';state.textContent=d;
      hint.textContent='Kiểm tra kết quả cuối cùng trong terminal sau khi kết thúc.';return true;
   }
   let pass=0,fail=0;
   cards.forEach(({card,tag},i)=>{
     const s=d.statuses[i];
     if(s==='PASS'){tag.textContent='✓ Đạt';card.dataset.state='pass';pass++}
     else if(s==='FAIL'){tag.textContent='✕ Chưa đạt';card.dataset.state='fail';fail++}
     else if(i===d.idx){tag.textContent='Đang chạy';card.dataset.state='run'}
     else tag.textContent=choice.includes(i)?'Chờ chạy':'Bỏ qua';
   });
   bar.value=pass+fail;
   summary.textContent=pass+' đạt  ·  '+fail+' chưa đạt  ·  '+(choice.length-pass-fail)+' còn lại';
   state.textContent='Kịch bản '+d.pos+'  ·  '+cases[d.idx][1]+'  ·  '+d.state;
   panel.hidden=false;note.textContent=d.notes[d.idx];
   title.textContent=d.rows.length?d.rows.at(-1)[0]:'Đang chuẩn bị môi trường kiểm thử';
   list.replaceChildren();
   for(const [a,v,t] of d.rows)el('li',list,t+'  ·  '+a+'  ·  '+v);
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
 let started=false,seen=0,ended=false,last='',selected=0;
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
     selected=q.length;save('queue.json',JSON.stringify(q));started=true;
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
     const batch=read('batch.json');
     const pass=batch.length===selected&&batch.length>0&&batch.every(r=>r.result==='PASS'&&r.screens==='OK');
     assert(await call('end',pass?'6/6 kịch bản đạt · Bấm Kết thúc để kiểm tra và xuất ZIP':'Có bài chưa đạt · Bấm Kết thúc để lưu log'));
     ended=true;
   }
 }
 throw Error('Checkout timeout');
}
