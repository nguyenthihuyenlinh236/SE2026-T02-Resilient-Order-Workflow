import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {setTimeout as delay} from 'node:timers/promises';
import {formatBalance} from './demo-balance.mjs';

// This function runs only in the demo's isolated main-frame world.
export function installPanel(){
  let completed=0, submitted=false, ready=true, mode=false;
  const box=document.createElement('section');
  box.id='row-demo-monitor';
  box.style.cssText='box-sizing:border-box;max-width:1120px;margin:14px auto;padding:14px 20px;background:#e4f5ee;border:1px solid #9acbbb;border-radius:12px;color:#103b33;font:14px/1.5 system-ui;overflow-wrap:anywhere';
  const status=document.createElement('strong');
  status.setAttribute('role','status');
  status.style.cssText='font:600 18px/1.5 system-ui';
  status.textContent='Chọn sản phẩm và thêm vào giỏ hàng để bắt đầu.';
  box.append(status);
  function mount(){
    if(document.querySelector('input[type=password]')||![...document.querySelectorAll('button')].some(b=>b.textContent.trim()==='Đăng xuất')){
      box.remove();return;
    }
    const screen=document.getElementById('screen');
    if(screen&&!box.isConnected)screen.before(box);
  }
  document.addEventListener('click',e=>{
    const b=e.target.closest?.('button');
    if(!b||b.disabled||!e.isTrusted)return;
    if(b.textContent.trim()==='Đăng xuất'){clearInterval(timer);box.remove();return}
    if(b.textContent.trim()!=='Đặt hàng'||!b.closest('aside.summary'))return;
    if(!ready){e.preventDefault();e.stopImmediatePropagation();return}
    mode=completed===1;submitted=true;ready=false;
    status.textContent='Đang gửi đơn hàng…';
  },true);
  window.__rowDemo66=(op,data)=>{
    if(op==='take'){if(!submitted)return null;submitted=false;return mode}
    if(op==='stop'){clearInterval(timer);box.remove();return true}
    if(op==='safe')return box.isConnected&&!document.querySelector('input[type=password]')&&
      (!data||[...document.querySelectorAll('button')].some(b=>b.textContent.trim()==='Gửi lại cùng yêu cầu'&&!b.disabled));
    status.textContent=data.title;
    box.style.background=data.loss?'#fff5df':'#e4f5ee';
    box.style.color=data.loss?'#7b4005':'#103b33';
    if(op==='done'){
      if(data.round!==completed+1)return false;
      completed=data.round;ready=!!data.next;
      if(ready)status.textContent+=' Bạn có thể tiếp tục mua sắm.';
      else clearInterval(timer);
    }
    mount();box.scrollIntoView({block:'start'});return box.isConnected;
  };
  mount();const timer=setInterval(mount,350);
  return true;
}

export function verifyProof(x,body,n){
  assert.equal(x.round,n);
  assert.equal(x.orderId,body.orderId);
  assert.equal(x.trace,body.correlationId);
  assert.match(x.eventId,/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/);
  for(const k of ['debits','outbox'])assert.equal(x[k],n);
  for(const k of ['sold','reserved','onHand','quantity'])assert.ok(Number.isInteger(x[k])&&x[k]>=0);
  assert.ok(x.quantity>0&&x.sold>=x.quantity&&x.onHand===10&&x.sold<=10&&x.reserved===0);
  assert.equal(x.balance,(1000-x.sold*100).toFixed(2));
  return x;
}

export function panelBridge(tab,isolated,save){
  let active=false,init,latest;
  async function evaluate(expression){
    const r=await tab('Runtime.evaluate',{contextId:await isolated.contextId(),expression,returnByValue:true});
    assert.ok(!r.exceptionDetails);return r.result.value;
  }
  async function call(op,data=null){
    await init;assert(active);
    return evaluate('window.__rowDemo66('+JSON.stringify(op)+','+JSON.stringify(data)+')');
  }
  async function shot(name,key,retry){
    for(let n=0;n<40;n++){
      if(await call('safe',retry)){
        const text=await evaluate('document.body.innerText');
        assert(!text.includes(key));
        const image=await tab('Page.captureScreenshot');
        assert(await call('safe',retry));
        save(name+'.png',Buffer.from(image.data,'base64'));return;
      }
      await delay(100);
    }
    throw Error('Missing panel screenshot');
  }
  return {
    start(){active=true;init=evaluate('('+installPanel.toString()+')()');return init},
    async take(){const v=await call('take');assert.equal(typeof v,'boolean');return v},
    async drop(p,req,n){
      assert.equal(p.responseStatusCode,202);
      const reply=await tab('Fetch.getResponseBody',{requestId:p.requestId});
      const body=JSON.parse(reply.base64Encoded?Buffer.from(reply.body,'base64').toString():reply.body);
      assert.equal(body.status,'PENDING');assert.equal(body.correlationId,req.ipc.trace);
      assert.match(body.orderId,/^ORD-[0-9a-f-]{36}$/);
      await call('update',{title:'Đang gửi đơn hàng…'});
      await shot('order-'+n+'-BEFORE-LOSS',req.ipc.key,false);
      await tab('Fetch.failRequest',{requestId:p.requestId,errorReason:'Failed'});
      return body;
    },
    async lost(req,n){
      await call('update',{title:'Kết nối bị gián đoạn. Bấm “Gửi lại cùng yêu cầu” để kiểm tra đơn hàng. Không tạo đơn mới.',loss:true});
      await shot('order-'+n+'-LOST-202',req.ipc.key,true);
    },
    async pending(req,body,n){
      latest={round:n,orderId:body.orderId,correlationId:body.correlationId,retry:!!req.lost,quantity:req.ipc.observedQuantity};
      await call('update',{title:req.lost?'Đã tìm thấy đơn ban đầu. Đang kiểm tra thanh toán…':'Đã nhận đơn. Đang xử lý…'});
    },
    async confirmed(id,n){
      assert.equal(latest.orderId,id);
      let x;
      for(let i=0;i<100;i++){
        try{x=JSON.parse(readFileSync('panel-'+n+'.json','utf8'));break}
        catch(e){if(e.code!=='ENOENT')throw e;await delay(150)}
      }
      verifyProof(x,latest,n);
      assert.equal(x.quantity,latest.quantity);
      const amount=formatBalance({amount:x.balance,currency:'VND'});
      let shown;for(let i=0;i<40;i++){shown=await evaluate('document.querySelector("#row-demo-balance")?.textContent');
      if(shown?.includes(amount))break;await delay(100)}assert.ok(shown?.includes(amount));
      assert.equal(latest.retry,n===2,'Expected replay on second order only');
      const title=(latest.retry?'Đã xác nhận đơn ban đầu. Bạn chỉ bị trừ tiền một lần. ':'Đặt hàng thành công. ')+'Số dư còn lại: '+amount+'.';
      assert(await call('done',{title,round:n,next:n<3}));
      save('order-'+n+'-proof.json',JSON.stringify({...x,replayedAfterLoss:latest.retry,visibleBalance:amount}));
    },
    stop(){if(active)void call('stop').catch(()=>{})}
  };
}
