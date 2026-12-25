import {test} from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync,writeFileSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {recovery} from './recovery-ui.mjs';

function harness(t,loss=true){
 const dir=mkdtempSync(join(tmpdir(),'recovery-test-'));
 t.after(()=>rmSync(dir,{recursive:true,force:true}));
 const put=(name,value)=>writeFileSync(join(dir,name),JSON.stringify(value));
 for(let i=1;i<=3;i++)put('order-'+i+'-proof.json',{replayedAfterLoss:loss&&i===1});
 const seen=[];
 const save=(name,v)=>{
  seen.push(name);
  if(name==='queue.json'){
   assert.deepEqual(JSON.parse(v),[2]);
   put('live.json',{idx:2});
   put('capture.json',{n:1});
  }
  if(name==='ack-1'){
   put('worker-exit.txt',0);put('batch.json',[{result:'PASS',screens:'OK'}]);
  }
 };
 let ended=false;
 async function tab(method,p){
  if(method==='Page.captureScreenshot')return {data:'AA=='};
  if(p.expression.includes('("end",'))ended=true;
  return {result:{value:p.expression.includes('("read",')?(ended?[]:[2]):true}};
 }
 return {seen,run:()=>recovery(tab,{contextId:()=>1},dir,save)};
}
test('recovery receives selected case, captures before acknowledgement and waits for finish',async t=>{
 const h=harness(t);await h.run();assert.deepEqual(h.seen,['queue.json','recovery-1.png','ack-1']);
});
test('recovery refuses a checkout without replay evidence',async t=>{
 await assert.rejects(harness(t,false).run,/Missing replay/);
});
