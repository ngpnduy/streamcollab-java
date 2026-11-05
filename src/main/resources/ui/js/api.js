'use strict';
// Mock adapter only. Full wire schemas/token bootstrap remain owned by Members 3/5.
window.api = (() => {
  let generation=0, counter=0;
  const delay=ms=>new Promise(resolve=>setTimeout(resolve,ms));
  const refresh=()=>updateState({});
  const online=()=>{if(uiState.connection!=='ONLINE')throw Error('Hãy chờ kết nối ONLINE.');};
  async function advance(t) {
    const session=generation;
    for(const step of [25,50,75,100]) { await delay(450); if(session!==generation||t.state!=='TRANSFERRING')return; t.progress=step;refresh(); }
    t.state='VERIFYING';refresh();await delay(700);
    if(session===generation&&t.state==='VERIFYING'){t.state='COMPLETED';refresh();}
  }
  return {
    async login(name){const session=++generation;updateState({connection:'CONNECTING'});await delay(300);if(session!==generation)return;updateState({connection:'AUTHENTICATING'});await delay(300);if(session!==generation)return;updateState({connection:'ONLINE',user:name,users:[{id:'b',name:'Bình'},{id:'c',name:'Chi'}]});},
    logout(){generation++;updateState({connection:'DISCONNECTED',user:null,users:[],messages:[],transfers:[]});},
    async reconnect(){generation++;for(const t of uiState.transfers)if(!['COMPLETED','REJECTED','CANCELLED','FAILED'].includes(t.state))t.state='FAILED';updateState({connection:'RECONNECTING'});const session=generation;await delay(900);if(session===generation)updateState({connection:'ONLINE'});},
    async messages({request_id,target,text}){online();let m=uiState.messages.find(x=>x.id===request_id);if(m)return;m={id:request_id,text,target,status:'Đang gửi',sender:uiState.user};uiState.messages.push(m);refresh();const session=generation;await delay(350);if(session!==generation)return;m.status='Server đã chấp nhận (mock)';refresh();if(target){await delay(400);if(session!==generation)return;m.status='Người nhận đã nhận (mock)';refresh();}},
    async transfers(file,target){online();if(!target)throw Error('Chọn người nhận riêng để gửi file.');const t={id:++counter,name:file.name,state:'OFFERED',progress:0,direction:'SEND'};uiState.transfers.push(t);refresh();},
    incoming(){online();uiState.transfers.push({id:++counter,name:'hello-demo.txt',state:'OFFERED',progress:0,direction:'RECEIVE'});refresh();},
    accept(t){online();if(t.state!=='OFFERED')return;t.state='TRANSFERRING';refresh();advance(t);},
    cancel(t){if(['COMPLETED','CANCELLED','REJECTED','FAILED'].includes(t.state))return;t.state='CANCELLED';refresh();},
    reject(t){if(t.state==='OFFERED'){t.state='REJECTED';refresh();}}
  };
})();
