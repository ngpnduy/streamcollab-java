'use strict';
const $=id=>document.getElementById(id);
function node(tag,text){const el=document.createElement(tag);el.textContent=text;return el;}
async function action(button,task){if(button.disabled)return;button.disabled=true;$('error').textContent='';try{await task();}catch(e){$('error').textContent=e.message;}finally{button.disabled=false;}}
function render(){
  $('connection').textContent=uiState.connection;
  $('login-panel').hidden=!!uiState.user;$('workspace').hidden=!uiState.user;
  $('users').replaceChildren(...uiState.users.map(u=>node('p','● '+u.name)));
  const selected=$('target').value;$('target').replaceChildren(new Option('Chat chung',''),...uiState.users.map(u=>new Option(u.name,u.id)));$('target').value=selected;
  $('messages').replaceChildren(...uiState.messages.map(m=>{const e=node('div',`${m.sender} → ${m.target||'Chat chung'}\n${m.text}`);e.className='message';e.append(node('small',m.status));return e;}));
  $('transfers').replaceChildren(...uiState.transfers.map(t=>{const e=node('div',t.name);e.className='transfer';e.append(node('small',`${t.direction} · ${t.state} (mock)`));const p=document.createElement('progress');p.max=100;p.value=t.progress;e.append(p,node('small',`${t.progress}% byte mô phỏng`));
    const add=(label,fn)=>{const b=node('button',label);b.onclick=()=>action(b,fn);e.append(b);};
    if(t.state==='OFFERED'){add(t.direction==='SEND'?'Mô phỏng bên nhận đồng ý':'Chấp nhận',()=>api.accept(t));add('Từ chối',()=>api.reject(t));}
    if(['OFFERED','TRANSFERRING','VERIFYING'].includes(t.state))add('Hủy',()=>api.cancel(t));
    if(t.state==='COMPLETED'&&t.direction==='RECEIVE')add('Tải file mẫu',()=>{const url=URL.createObjectURL(new Blob(['StreamCollab mock fixture\n'],{type:'text/plain'}));const a=document.createElement('a');a.href=url;a.download=t.name;a.click();setTimeout(()=>URL.revokeObjectURL(url),1000);});return e;}));
}
document.addEventListener('state-change',render);
$('login').onsubmit=e=>{e.preventDefault();action(e.submitter,()=>api.login($('username').value.trim()||'Demo'));};
$('chat').onsubmit=e=>{e.preventDefault();const text=$('text').value.trim();if(!text)return;action(e.submitter,async()=>{await api.messages({request_id:crypto.randomUUID(),target:$('target').value,text});$('text').value='';});};
$('file-form').onsubmit=e=>{e.preventDefault();action(e.submitter,()=>api.transfers($('file').files[0],$('target').value));};
$('incoming').onclick=e=>action(e.target,()=>api.incoming());$('reconnect').onclick=e=>action(e.target,()=>api.reconnect());$('logout').onclick=()=>api.logout();render();
