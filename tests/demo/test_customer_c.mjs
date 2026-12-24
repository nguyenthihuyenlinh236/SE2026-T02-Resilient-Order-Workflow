import test from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import {installPanel} from './order-panel.mjs';

test('Only the second order loses its response; retry is not a new order',()=>{
  const window={};
  let click;
  const node=()=>({style:{},isConnected:true,setAttribute(){},append(){},scrollIntoView(){}});
  const document={
    createElement:node,querySelector:()=>null,
    querySelectorAll:()=>[{textContent:'Đăng xuất'}],getElementById:()=>null,
    addEventListener:(_,fn)=>{click=fn}
  };
  vm.runInNewContext('('+installPanel.toString()+')()',{document,window,setInterval(){},clearInterval(){}});
  const call=window.__rowDemo66;
  const press=textContent=>click({isTrusted:true,target:{closest:()=>({textContent,closest:()=>true})}});
  for(const round of [1,2,3]){
    press('Đặt hàng');
    assert.equal(call('take'),round===2);
    if(round===2){
      press('Gửi lại cùng yêu cầu');
      assert.equal(call('take'),null);
    }
    assert.equal(call('done',{round,next:round<3,title:'OK'}),true);
  }
});
