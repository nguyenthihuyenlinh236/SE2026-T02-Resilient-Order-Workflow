const fs=require('node:fs'), cp=require('node:child_process'), path=require('node:path'), crypto=require('node:crypto'), assert=require('node:assert/strict');
const root=process.cwd(), offline=true;
process.umask(0o077);
const run=(c,...a)=>cp.execFileSync(c,a,{encoding:'utf8'}).trim(), hash=f=>crypto.createHash('sha256').update(fs.readFileSync(f)).digest('hex');
const names=['RabbitOutboxIntegrationTests#brokerOutageAndRestartRecoverSameEvent','RealForwardWorkflowIntegrationTests#autonomousLostReceiptAndCrash'];
const labels=[['Event đã tạo','RabbitMQ đã dừng','Lần 1 · BROKER_CONNECTION_FAILURE · Event chờ gửi','Broker và topology đã sẵn sàng','Lần 2 · PUBLISHED · Đã nhận đúng event'],['Order hoạt động','Đã lưu COMMIT · Phản hồi đang bị giữ','Order đã dừng cưỡng bức','Order khởi động lại','Đã phục hồi receipt · Giữ nguyên SEND','CONFIRMED · Kiểm tra hiệu ứng']];
function instrument(dir,k,stream){
 const file=dir+'/order-service/src/test/java/com/example/orderworkflow/order/'+(k?'':'messaging/')+names[k].split('#')[0]+'.java';
 let s=fs.readFileSync(file,'utf8'),i=0;
 function mark(needle,expr='""',scope=''){
  const start=scope?s.indexOf(scope):0;assert(start>=0);
  const at=s.indexOf(needle,start); assert(at>=0,needle);
  const end=at+needle.length;
  s=s.slice(0,end)+'\n            java.nio.file.Files.writeString(java.nio.file.Path.of('+JSON.stringify(stream)+'), "'+(i++)+' " + '+expr+' + "\\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);'+s.slice(end);
 }
 if(!k){
 const scope='void brokerOutageAndRestartRecoverSameEvent()';
 const m=x=>mark(x,'event.eventId()',scope);
 m('OutboxClaim event = seed();');m('rabbitControl("stop_app");');m('assertPending(event, "BROKER_CONNECTION_FAILURE", 1);');
 m('assertThat(readiness.getExitCode()).as(readiness.getStderr()).isZero();');m('assertTerminalAndOneEvent(event);');
 }else{
 mark('System.out.printf("forward45 Order %s pid=%d%n", epoch, server.pid());','server.pid()');
 mark('assertThat(count(db, "verified_evidence")).isEqualTo(3);','id','private void crashAndRecover(');
 mark('assertThat(server.waitFor(10, TimeUnit.SECONDS)).isTrue();','pid','private void crashAndRecover(');
 mark('assertThat(server.pid()).isNotEqualTo(pid);','server.pid()','private void crashAndRecover(');
 mark('System.out.println("forward45 lost COMMIT receipt recovered, live generation fenced, original SEND preserved");','id');
 // startServer emits the first marker again on restart, only record the original.
 s=s.replace('java.nio.file.Files.writeString(java.nio.file.Path.of('+JSON.stringify(stream)+'), "0 "', 'if ("first".equals(epoch)) java.nio.file.Files.writeString(java.nio.file.Path.of('+JSON.stringify(stream)+'), "0 "');
 }
 fs.writeFileSync(file,s);return file;
}
const pin='c9b90e73bd835b2e22e8d4639d972ac557ef5138';
const titles=['P0-04 · RabbitMQ','P0-03 · Order restart','P0-02 · Payment','P0-05 · Hết hạn','P0-06 · Refund','HP2 · Notification'];
const notes=['Dừng broker thật, khởi động lại và đối chiếu event.','Dừng tiến trình Order sau COMMIT, chờ hết lease.','Mất phản hồi sau commit ở tầng giao dịch, Gate giả lập. Số dư tính tại thời điểm replay.','Hai fixture riêng của Order và Inventory. Không dùng chung đơn.','Hai lần chạy độc lập với Order c9b90e73 và Payment hiện tại.','Luồng backend nội bộ, kiểm tra cùng Order và event.'];
function extra(dir,k){
 let files=[];
 function edit(service,name,fn){
 const f=dir+'/'+service+'-service/src/test/java/com/example/orderworkflow/'+service+'/'+name+'.java';
 const src=fs.readFileSync(f,'utf8');let s=src;
 function after(a,expr){assert.equal(s.split(a).length,2,a);s=s.replace(a,a+'\n        System.out.println("DEMO66 " + '+expr+');')}
 fn(after);fs.writeFileSync(f,s);files.push(f);
 }
 if(k===2)edit('payment','PaymentCaptureIntegrationTests',a=>{
 a('.hasMessage("Fixture lost Capture response after durable commit");','"LOSS " + balance');
 a('.containsExactly(targets.get(3).toString());','"REPLAY " + balance + " " + jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class) + " " + jdbc.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)');
 });
 if(k===3)edit('order','CompensationTerminalProgressIntegrationTests',a=>{
 a('var completeProgress = snapshot();','"CLOSED"');
 a('assertTerminal("EXPIRED", "OrderExpired", undo);','"EXPIRED"');
 });
 return files;
}
const read=f=>fs.readFileSync(f,'utf8');
const mk=p=>fs.mkdirSync(p,{recursive:true});
const safe=x=>/^[a-zA-Z0-9_-]{1,90}$/.test(x);
function extract(k,s){
 const rows=[];
 if(k===2)for(const m of s.matchAll(/^DEMO66 (LOSS|REPLAY) (175|50)(?: (\d+) (\d+))?\r?$/gm)){
 if(m[1]==='LOSS')rows.push(['Mất phản hồi sau commit',m[2]+' VND ban đầu']);
 else rows.push(['Đối chiếu journal và ledger',m[2]+' → '+m[3]+' VND · DEBIT '+m[4]])}
 if(k===3){
 if(s.includes('DEMO66 CLOSED'))rows.push(['Order · Đóng hai nghĩa vụ','UNDO_COMMIT + REFUND']);
 if(s.includes('DEMO66 EXPIRED'))rows.push(['Order · Hết hạn','EXPIRED · OrderExpired']);
 if(/Tests run: 1, Failures: 0, Errors: 0, Skipped: 0/.test(s))rows.push(['Order · Rollback và replay','PASS']);
 if(/Tests run: 1, Failures: 0, Errors: 0, Skipped: 0.*InventoryUndoLostResponseIntegrationTests/.test(s))rows.push(['Inventory · Sau undo','Có thể bán 10 · Giữ 0 · Đã bán 0']);
 if(/Tests run: 2, Failures: 0, Errors: 0, Skipped: 0.*InventoryUndoConcurrencyIntegrationTests/.test(s))rows.push(['Inventory · Undo đồng thời','2 PASS']);
 }
 if(k===4){
 if(s.includes('Refund B2 verified SUCCEEDED debit=1 credit=1 delivery=2')) rows.push(['Hoàn tiền thành công','DEBIT 1 · CREDIT 1 · 500 VND']);
 if(s.includes('Refund B2 verified FAILED debit=1 credit=0 delivery=2'))rows.push(['Hoàn tiền thất bại theo kịch bản','CREDIT 0 · 400 VND · Cần xử lý']);
 }
 if(k===5){
 const a=s.match(/^forward45 CONFIRMED .*?order=(ORD-[a-f0-9-]+)/m);
 if(a)rows.push(['Đơn đã xác nhận',a[1]]);
 for(const [needle,label] of [['topology verified','Topology sẵn sàng'],['confirmed and routed','Broker xác nhận và định tuyến'],['committed intake and broker ACK','Intake đã commit và ACK']])if(s.includes('h08 '+needle))rows.push([label,'OK']);
 const m=s.match(/^h08 scoped (.+)$/m);
 if(m&&a){try{const x=JSON.parse(m[1]),e=x.hp1.event_id;
 if(safe(e)&&x.hp1.order_id===a[1]&&x.hp1.status==='CONFIRMED'&&x.hp1.replay_unchanged===true&&x.confirm_ack===true&&x.returned===false&&x.delivery.event_id===e&&x.intake_commit.event_id===e&&x.ack.event_id===e&&x.delivery.seq<x.intake_commit.seq&&x.intake_commit.seq<x.ack.seq&&x.states.join(',')==='PENDING,UNKNOWN,SENT'&&x.history.map(h=>h.outcome).join(',')==='UNKNOWN,SENT'&&x.receipt.notification_id===x.notification_id&&x.notification_id==='notification:'+e+':OrderConfirmed:internal')rows.push(['PENDING → UNKNOWN → SENT',e],['Receipt khớp event','OK']);
 }catch{}}
 }
 if(k===6){
 const a=s.match(/^forward45 admission order=(ORD-[\da-f-]+)/m);
 if(a)rows.push(['Đơn sau retry',a[1]]);
 if(a&&s.includes('order='+a[1]+' debit=1')&&s.includes('GET=CONFIRMED replay=202'))rows.push(['CONFIRMED','Replay 202 · DEBIT 1']);
 if(s.includes('Visible replay: PASS'))rows.push(['Đã lưu 6 ảnh giao diện','PASS']);
 }
 return rows;
}
function valid(k,s,rows){
 if(k===6)return rows.length===3;
 const counts=[1,1,2,3,1,1],mark=n=>'Tests run: '+n+', Failures: 0, Errors: 0, Skipped: 0';
 if(!s.includes('BUILD SUCCESS')||!s.includes(mark(counts[k]))||s.includes('BUILD FAILURE'))return false;
 if(k===0)return rows.length===5&&new Set(rows.map(r=>r[1])).size===1;
 if(k===1)return rows.length===6&&rows[0][1]===rows[2][1]&&rows[0][1]!==rows[3][1]&&rows[1][1]===rows[4][1];
 if(k===2)return rows.length===4&&['LOSS 175','LOSS 50','REPLAY 175 75 1','REPLAY 50 50 0'].every(t=>s.includes('DEMO66 '+t));
 if(k===3)return rows.length===5&&s.includes(mark(1));
 if(k===4)return rows.length===2&&s.split('BUILD SUCCESS').length===3;
 return rows.length===6;
}
async function main(){
 const folder=path.resolve(process.argv[2]);
 const manifest=JSON.parse(fs.readFileSync(path.join(folder,'manifest.json'),'utf8'));
 const sha=manifest.integration_commit;
 function verify(){
   assert.equal(manifest.unified,true);
   assert.equal(manifest.profile,'interactive-d01');
   assert.equal(manifest.commit,sha);
   assert.equal(run('git','rev-parse','HEAD'),sha);
   assert.equal(run('git','rev-parse','HEAD^{tree}'),manifest.integration_tree);
   assert.equal(manifest.tree,manifest.integration_tree);
   assert.equal(run('git','status','--porcelain'),'','Checkout chưa sạch');
   assert.equal(hash(__filename),manifest.recovery_sha256);
   assert.equal(run('git','rev-parse','HEAD:payment-service'),manifest.payment_subtree);
   run('git','merge-base','--is-ancestor',manifest.payment_commit,sha);
   run('git','cat-file','-e',pin+'^{commit}');
   for(const mod of ['inventory','payment']){
     const jars=fs.globSync(mod+'-service/target/*-SNAPSHOT.jar');
     assert.equal(jars.length,1);
     assert(!fs.lstatSync(jars[0]).isSymbolicLink());
     assert.equal(hash(jars[0]),manifest.jars[jars[0]]);
   }
   run('docker','info','--format','{{.ID}}');
 }
 verify();
 let seq=0;
 function send(name,data){
  const f=path.join(folder,name);
  fs.writeFileSync(f+'.tmp',JSON.stringify(data));fs.renameSync(f+'.tmp',f);
 }
 let batch=[],busy=false,closed=false,idx=-1,rows=[],state='SẴN SÀNG',info='Mỗi lượt lưu evidence riêng',statuses=titles.map(()=>''),pos='';
 function show(){send('live.json',{titles,notes,busy,idx,rows,state,info,statuses,pos})}
 async function one(k){
 idx=k;rows=[];state='CHUẨN BỊ';statuses[k]='…';info='Đang kiểm tra phiên bản';await show();
 verify();
 const base=path.join(folder,'recovery');mk(base);
 const dir=fs.mkdtempSync(base+'/run-'),tmp=dir+'/private',stream=dir+'/markers.txt',log=dir+'/maven.log';
 console.log(titles[k],'EVIDENCE_DIR='+dir);
 info=path.basename(dir)+' · '+(offline?'Maven -o':'Maven');await show();
 const meta={id:k,scenario:titles[k],scope:notes[k],commit:sha,tree:run('git','rev-parse','HEAD^{tree}'),offline,script:hash(__filename),started:new Date().toISOString(),commands:[],files:{},result:'INCOMPLETE'};
 const save=()=>fs.writeFileSync(dir+'/run.json',JSON.stringify(meta,null,2));
 save();let text='',start=Date.now(),missed=false,ok=true;
 const elapsed=()=>Math.floor((Date.now()-start)/1000)+'s';
 const shot=async name=>{
   await show();
   const n=++seq;send('capture.json',{n,k,name});
   for(let i=0;i<100;i++){
     const ack=path.join(folder,'ack-'+n);
     if(fs.existsSync(ack)){
       assert.equal(fs.readFileSync(ack,'utf8'),'OK');
       const image=fs.readFileSync(path.join(folder,'recovery-'+n+'.png'));
       assert(image.subarray(0,8).equals(Buffer.from('89504e470d0a1a0a','hex')));
       fs.writeFileSync(dir+'/'+name+'.png',image);
       return;
     }
     await new Promise(r=>setTimeout(r,100));
   }
   missed=true;
 };
 async function update(){
 state=elapsed();
 let obs=[];
 if(k<2){
 const marks=read(stream).split('\n').slice(0,-1);
 for(let i=0;i<marks.length;i++){const [n,v]=marks[i].split(' ');if(+n!==i||!safe(v))break;obs.push([labels[k][i],v])}
 const m=text.match(/forward45 CONFIRMED trace=[\w-]+ order=(ORD-[\da-f-]+) debit=1 stock=\{[^\n]*?sold_quantity=2\} outbox=1/);
 if(k===1&&m&&obs.length===5&&obs[1][1]===m[1])obs.push([labels[1][5],'Debit 1 · Sold 2 · Outbox 1']);
 }else obs=extract(k,text);
 for(const [a,v] of obs){
 if(rows.some(r=>r[0]===a&&r[1]===v))continue;
 rows.push([a,v,elapsed()]);console.log(a,v);await show();await shot('step-'+rows.length);
 }
 await show();
 }
 async function execute(cwd,argv){
 meta.commands.push(argv);save();
 const fd=fs.openSync(log,'a');
 const child=cp.spawn(argv[0],argv.slice(1),{cwd,stdio:['ignore',fd,fd],env:{...process.env,...(offline?{MAVEN_ARGS:'-o'}:{})}});
 fs.closeSync(fd);
 let done=false,rc=-1;
 child.once('error',()=>{done=true});child.once('close',x=>{done=true;rc=x});
 while(!done){text=read(log);await update();await new Promise(r=>setTimeout(r,450))}
 text=read(log);await update();meta.exit=rc;save();return rc===0;
 }
 const mvn=(mod,test,...args)=>['mvn',...(offline?['-o']:[]),'-B','-ntp','-pl',mod,'-Dtest='+test,...args,'test'];
 try{
 fs.writeFileSync(stream,'');fs.writeFileSync(log,'');
 if(k===4){
 run('git','cat-file','-e',pin+'^{commit}');meta.orderCommit=pin;
 const script='payment-service/src/test/refund-https/run.py';
 for(const f of [script,'payment-service/src/test/refund-https/RealRefundB2Tests.java'])meta.files[f]=hash(f);
 for(const mod of ['inventory','payment']){
 const [jar]=fs.globSync(mod+'-service/target/*-SNAPSHOT.jar');assert(jar,'Thiếu JAR '+mod);meta.files[jar]=hash(jar)}
 ok=await execute(root,['python3','-B',script]);
 }else{
 mk(tmp);run('git','checkout-index','--all','--prefix='+tmp+'/');
 const files=k<2?[instrument(tmp,k,stream)]:extra(tmp,k);
 for(const f of files)meta.files[path.relative(tmp,f)]=hash(f);
 if(k===1||k===5){
 const mods='order-service,inventory-service,payment-service'+(k===5?',notification-service':'');
 ok=await execute(tmp,['mvn',...(offline?['-o']:[]),'-B','-ntp','-pl',mods,'-am','package','-DskipTests']);
 if(ok)for(const m of mods.split(',')){const jar=fs.globSync(m+'/target/*-SNAPSHOT.jar',{cwd:tmp});assert.equal(jar.length,1);meta.files[jar[0]]=hash(tmp+'/'+jar[0])}
 }
 if(k===0||k===1){if(ok)ok=await execute(tmp,mvn('order-service',names[k],...(k?['-Dtest.real.forward.workflow=true']:[])))}
 if(k===2)ok=await execute(tmp,mvn('payment-service','PaymentCaptureIntegrationTests#forwardCaptureRollsBackBeforeCommitAndRecoversAfterResponseLoss'));
 if(k===3){
 ok=await execute(tmp,mvn('order-service','CompensationTerminalProgressIntegrationTests#expiryRequiresUndoAndRefundThenRollsBackAndReplaysTerminalAtomically'));
 if(ok)ok=await execute(tmp,mvn('inventory-service','InventoryUndoConcurrencyIntegrationTests,InventoryUndoLostResponseIntegrationTests'));
 }
 if(k===5&&ok)ok=await execute(tmp,mvn('order-service','RealForwardWorkflowIntegrationTests#autonomousThreeServices','-Dtest.real.forward.workflow=true','-Dtest.h08.internal=true','-Dtest.h08.scope=internal-only'));
 }
 ok=ok&&valid(k,text,rows)&&!missed;
 }catch(e){console.error(e.message);ok=false}
 state=ok?'Đang xác nhận ảnh cuối':'FAIL';
 await shot('final');
 ok=ok&&!missed;
 state=ok?'PASS':'FAIL';statuses[k]=state;await show();
 meta.result=state;meta.ended=new Date().toISOString();meta.steps=rows;meta.screens=missed?'INCOMPLETE':'OK';meta.logSha256=hash(log);save();
 fs.writeFileSync(dir+'/SHA256SUMS',fs.readdirSync(dir).filter(x=>/^(run\.json|markers\.txt|.*\.png)$/.test(x)).sort().map(x=>hash(dir+'/'+x)+'  '+x+'\n').join(''));
 batch.push({scenario:titles[k],run:path.basename(dir),result:meta.result,screens:meta.screens,checksum:hash(dir+'/SHA256SUMS')});
 console.log(state,'EXIT_CODE='+meta.exit,'screens='+meta.screens);
 if(ok&&fs.existsSync(tmp))fs.rmSync(tmp,{recursive:true,force:true});
 }

 const queue=JSON.parse(read(path.join(folder,'queue.json')));
 assert(Array.isArray(queue)&&queue.length>0&&queue.length<=6&&new Set(queue).size===queue.length);
 assert(queue.every(k=>Number.isInteger(k)&&k>=0&&k<6));
 busy=true;
 for(const [i,k] of queue.entries()){
   pos=(i+1)+'/'+queue.length;
   await one(k);
   if(batch.at(-1).screens!=='OK')throw Error('Missing screenshot acknowledgement');
 }
 busy=false;await show();
 send('batch.json',batch);
}
main().catch(e=>{console.error(e.name);process.exitCode=1});
