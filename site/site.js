// @section auth
{
const slot=document.querySelector('[data-auth-slot]');
const params=new URLSearchParams(location.search);
const err=params.get('auth_error');
if(err){
 const msgs={cancelled:'X でのログインをキャンセルしました。',config_missing:'X 認証の設定が未完了のためログインできません。'};
 const bar=document.createElement('div');
 bar.className='auth-banner';
 bar.setAttribute('role','alert');
 const wrap=document.createElement('div');
 wrap.className='wrap';
 const msg=document.createElement('span');
 msg.textContent=msgs[err]||'X でのログインに失敗しました。もう一度お試しください。';
 const close=document.createElement('button');
 close.type='button';
 close.textContent='閉じる';
 close.onclick=()=>bar.remove();
 wrap.append(msg,close);
 bar.append(wrap);
 const header=document.querySelector('header');
 if(header)header.after(bar);
 params.delete('auth_error');
 const q=params.toString();
 history.replaceState(null,'',location.pathname+(q?'?'+q:'')+location.hash);
}
if(slot){
 const loginLink=slot.querySelector('.auth-btn');
 if(loginLink){
  const next=location.pathname+location.search;
  if(next&&next!=='/')loginLink.href='/auth/x/login?next='+encodeURIComponent(next);
 }
 fetch('/api/auth/me',{credentials:'same-origin',headers:{Accept:'application/json'}})
  .then(r=>r.ok?r.json():null)
  .then(data=>{
   if(!data||!data.authenticated||!data.user)return;
   slot.dataset.authState='in';
   const add=document.querySelector('#add');
   if(add){
    document.querySelector('#join').hidden=true;
    add.hidden=false;
   }
   slot.textContent='';
   const trigger=document.createElement('button');
   trigger.type='button';
   trigger.className='auth-trigger';
   trigger.setAttribute('aria-haspopup','menu');
   trigger.setAttribute('aria-expanded','false');
   trigger.setAttribute('aria-label','アカウントメニュー (@'+data.user.username+')');
   trigger.title='@'+data.user.username;
   if(typeof data.user.avatarUrl==='string'&&data.user.avatarUrl.startsWith('https://')){
    const img=document.createElement('img');
    img.className='auth-avatar';
    img.src=data.user.avatarUrl;
    img.alt='';
    img.referrerPolicy='no-referrer';
    trigger.append(img);
   }else{
    const initial=document.createElement('span');
    initial.className='auth-initial';
    initial.setAttribute('aria-hidden','true');
    initial.textContent=(data.user.username||'?').slice(0,1).toUpperCase();
    trigger.append(initial);
   }
   const menu=document.createElement('div');
   menu.className='auth-menu';
   menu.setAttribute('role','menu');
   menu.hidden=true;
   const head=document.createElement('div');
   head.className='auth-menu-head';
   const nameRow=document.createElement('div');
   nameRow.className='auth-menu-name';
   const nameText=document.createElement('span');
   nameText.textContent=data.user.name||data.user.username;
   nameRow.append(nameText);
   if(data.isAdmin){
    const badge=document.createElement('span');
    badge.className='auth-badge';
    badge.textContent='管理者';
    nameRow.append(badge);
   }
   const handle=document.createElement('div');
   handle.className='auth-menu-handle';
   handle.textContent='@'+data.user.username;
   head.append(nameRow,handle);
   menu.append(head);
   if(data.isAdmin){
    const admin=document.createElement('a');
    admin.className='auth-item';
    admin.setAttribute('role','menuitem');
    admin.href='/admin';
    admin.textContent='管理画面';
    menu.append(admin);
   }
   const logout=document.createElement('button');
   logout.type='button';
   logout.className='auth-item auth-item-logout';
   logout.setAttribute('role','menuitem');
   logout.textContent='ログアウト';
   logout.onclick=async()=>{
    logout.disabled=true;
    try{
     const res=await fetch('/auth/logout',{method:'POST',credentials:'same-origin',headers:{Accept:'application/json'}});
     if(res.ok)location.reload();
     else logout.disabled=false;
    }catch{
     logout.disabled=false;
    }
   };
   menu.append(logout);
   const setOpen=open=>{
    menu.hidden=!open;
    trigger.setAttribute('aria-expanded',String(open));
   };
   trigger.onclick=e=>{
    e.stopPropagation();
    setOpen(menu.hidden);
   };
   document.addEventListener('click',e=>{
    if(!menu.hidden&&!slot.contains(e.target))setOpen(false);
   });
   document.addEventListener('keydown',e=>{
    if(e.key==='Escape'&&!menu.hidden){
     setOpen(false);
     trigger.focus();
    }
   });
   slot.append(trigger,menu);
  })
  .catch(()=>{});
}
}

// @section home
{
const still=matchMedia('(prefers-reduced-motion: reduce)').matches;
const $=(selector,root=document)=>root.querySelector(selector);
const $$=(selector,root=document)=>[...root.querySelectorAll(selector)];
const wait=ms=>new Promise(done=>setTimeout(done,ms));
const random=(min,max)=>min+Math.random()*(max-min);
const clamp=(value,min,max)=>Math.min(max,Math.max(min,value));
const smooth=t=>t*t*(3-2*t);
const mix=(a,b,t)=>a+(b-a)*t;

// Muse is redrawn after the proportions, colours and face of Meta's avatar. No official image data is used.
// The body and face never change; each outfit only swaps the parts layered around them.
const LINE='#6a5140';
const HOOD='M100 8C61 8 38 29 34 76C32 100 30 112 26 127C50 141 76 145 100 145S150 141 174 127C170 112 168 100 166 76C162 29 139 8 100 8Z';
const PAW='fill="#cfb99d"';
const WEARS={
 plain:{},
 // Headphones for the character clock.
 music:{
  hat:`<path d="M27 88C20-16 180-16 173 88" stroke-width="16"/><path d="M27 88C20-16 180-16 173 88" stroke="#d3d7dc" stroke-width="9.5"/><path d="M38 47C56 8 98 2 122 9" stroke="#f4f6f8" stroke-width="3"/>
   <path d="M22 66C36 62 43 74 43 91S36 120 22 116C10 113 7 104 7 91S10 69 22 66Z" fill="#aab1b9"/><path d="M178 66C164 62 157 74 157 91S164 120 178 116C190 113 193 104 193 91S190 69 178 66Z" fill="#aab1b9"/>
   <path d="M19 76C15 80 14 86 14 92M181 76C185 80 186 86 186 92" stroke="#e9ecef" stroke-width="4"/>`,
 },
 // Penguin hood and white guitar, as in the guitar room.
 guitar:{
  hood:`<path d="${HOOD}" fill="#414a55"/><path d="M87 33Q100 24 113 33Q100 47 87 33Z" fill="#f3a13c"/><g fill="#fffdf6" stroke="none"><circle cx="70" cy="30" r="5"/><circle cx="130" cy="30" r="5"/></g>`,
  prop:`<path d="M48 150C70 132 128 126 160 140" stroke-width="9"/><path d="M48 150C70 132 128 126 160 140" stroke="#d8694f" stroke-width="4"/>
   <g transform="translate(84 184) rotate(-24)"><path d="M20-6H98V6H20Z" fill="#b98252"/><path d="M95-8 117-13Q124-6 119 2L97 9Z" fill="#b98252"/><path d="M44-6V6M58-6V6M71-6V6M83-6V6" stroke-width="1.8"/>
   <path d="M-40 2C-44-20-28-31-11-25-1-21 4-21 14-28 25-34 35-24 27-14 22-8 22 8 28 14 35 25 23 32 12 27 2 22-5 23-15 28-31 34-42 20-40 2Z" fill="#fffdf6"/><path d="M-14-13C-4-17 8-14 17-11 13-4 13 6 17 12 6 16-6 17-14 12Z" fill="#414a55" stroke="none"/><path d="M-6-9V9M5-9V9" stroke="#fffdf6" stroke-width="3"/><path d="M-26-9V9" stroke-width="4"/></g>
   <path d="M146 134C156 128 168 134 167 146S152 160 145 152 140 138 146 134Z" ${PAW}/><path class="m-strum" d="M62 172C74 168 84 176 82 186S66 200 58 192 53 175 62 172Z" ${PAW}/>`,
 },
 // Shark hood and suit, as on the plan screen.
 shark:{
  back:'<path d="M80 18C80-12 100-32 127-35 115-16 115 0 124 20Z" fill="#6f8ca8"/>',
  suit:'<path d="M29 132C27 160 28 188 40 205C62 217 138 217 160 205C172 188 173 160 171 132Z" fill="#3f4752"/><path d="M70 138 100 196 130 138Z" fill="#fffdf6"/><path d="M100 144 109 154 104 162 110 184 100 195 90 184 96 162 91 154Z" fill="#d8574a"/><path d="M70 140 58 168 100 203 142 168 130 140" stroke="#6b7583" stroke-width="2.6"/>',
  hood:`<path d="${HOOD}" fill="#7f9bb5"/><g fill="#1d1512" stroke="none"><circle cx="60" cy="37" r="5"/><circle cx="140" cy="37" r="5"/></g><path d="M36 98 44 101M35 107 43 110M34 116 42 119M164 98 156 101M165 107 157 110M166 116 158 119" stroke-width="2.6"/>`,
  hat:'<path d="M55 60 64 69 73 52 83 66 92 50 100 65 108 50 117 66 127 52 136 69 145 60C139 47 124 43 100 43S61 47 55 60Z" fill="#fffdf6" stroke-width="2.6"/>',
 },
 // Umbrella and boots for the weather screen.
 umbrella:{
  foot:'#ffcf50',
  prop:`<g transform="rotate(-9 172 158)"><g class="m-umbrella"><path d="M172-40V176Q172 189 160 187" stroke-width="5"/>
   <g transform="translate(172-4) scale(1.35)" stroke-width="2.5"><path d="M-60 0C-58-64 58-64 60 0Q50-10 40 0Q30-11 20 0Q10-11 0 0Q-10-11-20 0Q-30-11-40 0Q-50-10-60 0Z" fill="#8f86f2"/><path d="M-20 0C-19-26-10-42 0-48C10-42 19-26 20 0" fill="#b8b2ff"/><path d="M0-48V-55"/></g></g></g>
   <path d="M162 146C170 139 185 144 185 156S172 172 163 166 156 152 162 146Z" ${PAW}/>`,
 },
 cat:{
  back:'<path d="M160 205C200 212 206 172 190 156" stroke-width="17"/><path d="M160 205C200 212 206 172 190 156" stroke="#d9c4a8" stroke-width="10.5"/>',
  hood:'<path d="M36 122C58 137 142 137 164 122" stroke-width="13"/><path d="M36 122C58 137 142 137 164 122" stroke="#e2725f" stroke-width="7"/><circle cx="100" cy="144" r="10" fill="#ffcf50"/><path d="M100 144V152M91 141H109" stroke-width="2.6"/>',
  hat:'<path d="M43 48 39-2 82 17Z" fill="#d9c4a8"/><path d="M157 48 161-2 118 17Z" fill="#d9c4a8"/><path d="M51 34 49 13 67 21ZM149 34 151 13 133 21Z" fill="#eeb2a0" stroke="none"/><path d="M36 88 14 83M36 98H13M164 88 186 83M164 98H187" stroke-width="2.6"/>',
 },
 chef:{
  hood:'<path d="M52 126C70 140 130 140 148 126L136 152Q100 138 64 152Z" fill="#e2725f"/><path d="M93 143 86 168 100 160 114 168 107 143Z" fill="#e2725f"/>',
  hat:'<path d="M58 28C32 14 42-20 70-15C78-40 124-40 132-15C160-20 168 14 142 28L140 46C118 36 82 36 60 46Z" fill="#fffdf6"/><path d="M80 4V20M100 0V19M120 4V20" stroke="#c9bfae" stroke-width="3"/>',
 },
 space:{
  suit:'<path d="M70 168H130Q136 168 136 174V194Q136 200 130 200H70Q64 200 64 194V174Q64 168 70 168Z" fill="#fffdf6"/><g stroke="none"><circle cx="80" cy="184" r="5.5" fill="#e2725f"/><circle cx="97" cy="184" r="5.5" fill="#ffcf50"/><path d="M110 179H126V189H110Z" fill="#7fb7a4"/></g>',
  hat:'<path d="M134 6 152-16" stroke-width="4"/><circle cx="156" cy="-21" r="8" fill="#e2725f"/><circle cx="100" cy="76" r="79" fill="#d8eef8" fill-opacity=".13"/><path d="M43 48Q52 26 72 17M36 66V67" stroke="#fff" stroke-width="7"/><path d="M42 134C64 156 136 156 158 134L163 148C138 170 62 170 37 148Z" fill="#d3d7dc"/>',
 },
 sprout:{
  hat:'<path d="M100 13C98 0 100-8 100-16"/><path d="M100-15C96-44 70-50 54-42C57-20 76-8 100-15ZM100-15C102-42 126-52 144-45C143-24 124-10 100-15Z" fill="#8ccf8a"/>',
 },
};
const layers=wear=>({back:'',foot:'url(#m-foot)',suit:'',hood:'',hat:'',prop:'',...WEARS[wear]});
const museSvg=wear=>{
 const {back,foot,suit,hood,hat,prop}=layers(wear);
 return `<svg class="muse" data-wear="${wear}" viewBox="0 0 200 242" style="--foot:${foot}" aria-hidden="true"><g fill="none" stroke="${LINE}" stroke-width="3.4" stroke-linecap="round" stroke-linejoin="round">
  <g data-layer="back">${back}</g>
  <path d="M54 218C48 236 55 240 72 240S93 238 91 222Z" style="fill:var(--foot)"/><path d="M146 218C152 236 145 240 128 240S107 238 109 222Z" style="fill:var(--foot)"/>
  <path d="M100 11C63 11 41 30 37 76C35 104 30 126 29 160C28 203 52 225 100 225S172 203 171 160C170 126 165 104 163 76C159 30 137 11 100 11Z" fill="url(#m-fur)"/>
  <g data-layer="suit">${suit}</g>
  <g class="m-arm l"><path d="M32.5 115C31 138 10 150 7 178C5 200 30 203 36 184C40 173 44 162 46 148Z" fill="url(#m-fur)" stroke="none"/><path d="M32.5 115C31 138 10 150 7 178C5 200 30 203 36 184C40 173 44 162 46 148"/></g>
  <g class="m-arm r"><path d="M167.5 115C169 138 190 150 193 178C195 200 170 203 164 184C160 173 156 162 154 148Z" fill="url(#m-fur)" stroke="none"/><path d="M167.5 115C169 138 190 150 193 178C195 200 170 203 164 184C160 173 156 162 154 148"/></g>
  <ellipse cx="100" cy="117" rx="60" ry="19" fill="url(#m-shade)" stroke="none"/>
  <g data-layer="hood">${hood}</g>
  <path d="M100 46C127 46 141 50 148 70C154 90 151 106 139 112C129 117 115 118 100 118S71 117 61 112C49 106 46 90 52 70C59 50 73 46 100 46Z" fill="url(#m-face)" stroke="#b3916d" stroke-width="3"/>
  <circle cx="71" cy="97" r="14" fill="url(#m-cheek)" stroke="none"/><circle cx="129" cy="97" r="14" fill="url(#m-cheek)" stroke="none"/>
  <g class="m-calm"><g class="m-eyes" stroke="none" fill="#1d1512"><ellipse cx="75" cy="83" rx="6.6" ry="7.4"/><ellipse cx="125" cy="83" rx="6.6" ry="7.4"/><g fill="#fff"><circle cx="72.8" cy="80" r="2.1"/><circle cx="122.8" cy="80" r="2.1"/></g></g><path d="M92.5 94.5Q100 102 107.5 94.5" stroke="#5a3a20" stroke-width="3"/></g>
  <g class="m-happy" stroke="#1d1512"><path d="M67 86Q75 75 83 86M117 86Q125 75 133 86"/><path d="M90 93H110Q109 108 100 108T90 93Z" fill="#6b2f22" stroke="#5a3a20" stroke-width="3"/><path d="M95 104Q100 98 105 104 103 107 100 107T95 104Z" fill="#ef8a7c" stroke="none"/></g>
  <g data-layer="hat">${hat}</g>
  <g data-layer="prop">${prop}</g>
  </g></svg>`;
};
const dress=(svg,wear)=>{
 const next=layers(wear);
 svg.dataset.wear=wear;
 svg.style.setProperty('--foot',next.foot);
 for(const g of $$('[data-layer]',svg))g.innerHTML=next[g.dataset.layer];
};
document.body.insertAdjacentHTML('afterbegin',`<svg width="0" height="0" style="position:absolute" aria-hidden="true"><defs>
 <radialGradient id="m-fur" gradientUnits="userSpaceOnUse" cx="0" cy="0" r="1" gradientTransform="translate(86 45) scale(135 203)"><stop stop-color="#ebdcc6"/><stop offset=".35" stop-color="#dac6ab"/><stop offset="1" stop-color="#bda286"/></radialGradient>
 <radialGradient id="m-shade"><stop offset=".3" stop-color="#8f7257" stop-opacity=".34"/><stop offset="1" stop-color="#8f7257" stop-opacity="0"/></radialGradient>
 <linearGradient id="m-foot" x2="0" y2="1"><stop stop-color="#b99e80"/><stop offset="1" stop-color="#d8c4a9"/></linearGradient>
 <radialGradient id="m-face" cx=".5" cy=".4" r=".72"><stop stop-color="#f1dcba"/><stop offset=".62" stop-color="#ead0ac"/><stop offset="1" stop-color="#d9b98f"/></radialGradient>
 <radialGradient id="m-cheek"><stop stop-color="#e98f76" stop-opacity=".85"/><stop offset=".5" stop-color="#e99a80" stop-opacity=".5"/><stop offset="1" stop-color="#e9a58c" stop-opacity="0"/></radialGradient>
 </defs></svg>`);

const stage=$('.collage');
const base=$('.base');
const actor=$('.actor');
const voice=$('.voice');
actor.innerHTML=museSvg('plain');
const muse=$('.muse',actor);
const WEAR={character:'music',room:'guitar',weather:'umbrella',plan:'shark'};
const names=Object.keys(WEAR);

// host: the photo Muse is on. 'base' means inside the standard screen, null means in the air.
let host='base';
// goal: where Muse is staying or heading.
let goal='base';
// job: grows with every new request, so an older movement knows it has to stop.
let job=0;
// opening: true until Muse has landed for the first time.
let opening=true;
// now: position, tilt and scale of Muse's body while it is in the air.
const now={x:0,y:0,turn:0,size:0};
const put=next=>{
 Object.assign(now,next);
 actor.style.transform=`translate(${now.x}px,${now.y}px) translate(-50%,-68%) rotate(${now.turn}deg) scale(${now.size})`;
};
const inStage=element=>{
 const box=stage.getBoundingClientRect(),at=element.getBoundingClientRect();
 return {x:at.left+at.width/2-box.left,y:at.top+at.height/2-box.top};
};
// Read the landing place live, because the photo may be tilting or lifting at that moment.
const spot=name=>{
 if(name==='base')return {...inStage($('.seat')),turn:0,size:0};
 const pose=new DOMMatrix(getComputedStyle($(`.${name} .pose`)).transform);
 return {...inStage($(`.${name} .perch i`)),turn:Math.atan2(pose.m12,pose.m11)*180/Math.PI,size:Math.hypot(pose.m21,pose.m22)};
};
const sit=name=>{
 host=name;
 opening=false;
 if(name==='base'){
  put(spot(name));
  base.classList.remove('away');
  return;
 }
 $(`.${name}`).classList.add('host');
 $(`.${name} .perch`).append(actor);
 actor.style.transform='';
};
const leave=()=>{
 const from=host?spot(host):{...now};
 if(host)$(`.${host}`).classList.remove('host');
 host=null;
 stage.append(actor);
 base.classList.add('away');
 put(from);
 return from;
};

// Join the points smoothly (Catmull-Rom), to follow the hand-drawn arrow in the opening.
const along=(points,t)=>{
 const p=t*(points.length-1),i=Math.min(points.length-2,Math.floor(p)),u=p-i;
 const [a,b,c,d]=[points[i-1]??points[i],points[i],points[i+1],points[i+2]??points[i+1]];
 const at=k=>.5*(2*b[k]+(c[k]-a[k])*u+(2*a[k]-5*b[k]+4*c[k]-d[k])*u*u+(3*b[k]-a[k]-3*c[k]+d[k])*u**3);
 return {x:at('x'),y:at('y')};
};
const arrow=name=>{
 const svg=$$('.trails').find(trails=>trails.clientWidth);
 const line=$(`[data-to=${name}]`,svg),scale=svg.clientWidth/svg.viewBox.baseVal.width,length=line.getTotalLength();
 return Array.from({length:9},(_,i)=>line.getPointAtLength(length*i/8)).map(({x,y})=>({x:x*scale,y:y*scale}));
};
const tween=(ms,draw)=>new Promise(done=>{
 let start;
 requestAnimationFrame(function step(time){
  start??=time;
  const t=Math.min(1,(time-start)/ms);
  if(draw(t)===false)return done(false);
  if(t<1)requestAnimationFrame(step);
  else done(true);
 });
});

const visit=async(name,ms=640,via)=>{
 if(goal===name)return;
 goal=name;
 const mine=++job,back=name==='base',wear=WEAR[name]??'plain';
 if(still){
  leave();
  dress(muse,wear);
  sit(name);
  return;
 }
 const from=leave(),side=Math.sign(spot(name).x-from.x)||1;
 let changed=muse.dataset.wear===wear;
 actor.classList.remove('show');
 actor.classList.add('fly');
 const landed=await tween(ms,t=>{
  if(mine!==job)return false;
  const to=spot(name),k=t<.5?2*t*t:1-(2-2*t)**2/2;
  const rise=clamp(Math.abs(to.x-from.x)*.22,46,Math.max(46,Math.min(from.y,to.y)-actor.offsetHeight*.35));
  const at=via?along([from,...via,{x:to.x-side*26,y:to.y-34},to],k):{x:mix(from.x,to.x,k),y:mix(from.y,to.y,k)-4*rise*k*(1-k)};
  // Grow first when leaving the screen; shrink last when going back into it.
  put({...at,size:mix(from.size,to.size,clamp(back?t*4-3:t*4,0,1)),turn:mix(from.turn,to.turn+side*360,smooth(clamp((t-.12)/.8,0,1)))});
  if(!changed&&t>.5){
   changed=true;
   dress(muse,wear);
   burst(now.x,now.y,9);
  }
 });
 if(!landed)return;
 sit(name);
 $(`.${name} .picture`).animate([{translate:'0 0'},{translate:'0 5%'},{translate:'0 -1.5%'},{translate:'0 0'}],{duration:420,easing:'ease-out'});
 if(back){
  actor.classList.remove('fly');
  return;
 }
 // Land, make one gesture that suits the outfit, then rest.
 actor.classList.replace('fly','show');
 muse.animate([{transform:'scale(1.16,.78)'},{transform:'scale(.95,1.08)',offset:.45},{transform:'none'}],{duration:380,easing:'ease-out'});
 for(let i=0;i<3&&mine===job;i++){
  note(name,i%2?1:-1);
  await wait(300);
 }
 await wait(400);
 if(mine===job)actor.classList.remove('show');
};

// Scraps that fly off when Muse changes clothes, and doodles after landing.
const BITS=[
 ['#ffcf50','M15 1Q16 13 29 15Q16 17 15 29Q14 17 1 15Q14 13 15 1Z'],
 ['#ff9d8c','M15 27C3 18 1 11 4 6C8 2 13 4 15 9C17 4 22 2 26 6C29 11 27 18 15 27Z'],
 ['#96d8c7','M15 4A11 11 0 1 1 14.9 4Z'],
];
const NOTES={
 character:['#e49238','M10 25V7L26 3V21M10 25A4 3.5 0 1 1 9.9 21.5M26 21A4 3.5 0 1 1 25.9 17.5'],
 room:['#ef7f6c','M12 25V4Q14 11 22 13M12 25A4.5 4 0 1 1 11.9 21'],
 plan:['#166250','M4 16 12 25 27 5'],
 weather:['#5a8fc4','M15 3Q25 16 23 21 21 27 15 27 9 27 7 21 5 16 15 3Z'],
};
const scrap=(stroke,fill,d,frames,options)=>{
 stage.insertAdjacentHTML('beforeend',`<svg class="bit" viewBox="0 0 30 30" stroke="${stroke}" fill="${fill}" aria-hidden="true"><path d="${d}"/></svg>`);
 const bit=stage.lastElementChild;
 bit.animate(frames,options).finished.then(()=>bit.remove());
};
const burst=(x,y,count)=>{
 for(let i=0;i<count;i++){
  const [fill,d]=BITS[i%3],angle=(i+random(-.3,.3))/count*Math.PI*2,reach=random(38,82);
  const from=`translate(${x}px,${y}px) translate(-50%,-50%)`,to=`translate(${Math.cos(angle)*reach}px,${Math.sin(angle)*reach}px)`;
  scrap('#223f37',fill,d,[
   {transform:`${from} scale(.1)`,opacity:1,easing:'cubic-bezier(.1,.7,.3,1)'},
   {transform:`${from} ${to} rotate(${random(-90,90)}deg) scale(.6)`,opacity:1,offset:.6},
   {transform:`${from} ${to} translateY(16px) scale(.4)`,opacity:0},
  ],{duration:random(650,900)});
 }
};
const note=(name,side)=>{
 const {x,y}=spot(name),w=actor.offsetWidth,[ink,d]=NOTES[name];
 const at=(dx,dy,more)=>`translate(${x+side*w*dx}px,${y-w*dy}px) translate(-50%,-50%) ${more}`;
 scrap(ink,'none',d,[
  {transform:at(.5,.5,'scale(.2)'),opacity:0},
  {transform:at(.66,.8,`rotate(${side*14}deg)`),opacity:1,offset:.35},
  {transform:at(.74,1.15,`rotate(${side*-8}deg) scale(.9)`),opacity:0},
 ],{duration:1000,easing:'ease-out'});
};

// "Hey Muse!" sends Muse to the next photo.
const speak=async()=>{
 voice.classList.add('say');
 await wait(380);
 voice.classList.remove('say');
};
voice.onclick=async()=>{
 const next=names[(names.indexOf(goal)+1)%names.length];
 if(!still)await speak();
 visit(next);
};

// Muse comes to a photo that is pointed at or focused, but not to one that is only passed over.
// The middle photo is large and often crossed, so it waits longer and never cancels the opening.
for(const name of [...names,'base']){
 const photo=$(`.${name}`),dwell=name==='base'?300:110;
 let pause;
 photo.addEventListener('pointerenter',event=>{
  if(event.pointerType==='mouse'&&!(name==='base'&&opening))pause=setTimeout(visit,dwell,name);
 });
 photo.addEventListener('pointerleave',()=>clearTimeout(pause));
 photo.addEventListener('focus',()=>{
  if(photo.matches(':focus-visible'))visit(name);
 });
}
base.onclick=()=>visit('base');

// The group photo hops once when it is first seen; after that only the Muse being touched hops.
const crowd=$('.crowd');
crowd.innerHTML=['sprout','music','cat','guitar','plain','shark','chef','umbrella','space'].map(museSvg).join('');
const hop=async(one,delay=0)=>{
 await wait(delay);
 one.classList.add('hop');
 await one.animate([
  {transform:'none'},{transform:'scale(1.1,.86)',offset:.2},{transform:'translateY(-17%) scale(.96,1.05)',offset:.52},{transform:'scale(1.06,.93)',offset:.82},{transform:'none'},
 ],{duration:560,easing:'ease-out'}).finished;
 one.classList.remove('hop');
};

if(still)visit('character');
else{
 const group=$$('.muse',crowd);
 for(const one of group)one.addEventListener('pointerenter',()=>{
  if(!one.classList.contains('hop'))hop(one);
 });
 new IntersectionObserver(([entry],observer)=>{
  if(!entry.isIntersecting)return;
  observer.disconnect();
  group.forEach((one,i)=>hop(one,i*75));
 },{threshold:.7}).observe(crowd);
 // The opening plays once. A prerendered page or background tab waits until it is shown.
 const shown=new Promise(done=>{
  if(!document.hidden)done();
  else document.addEventListener('visibilitychange',done,{once:true});
 });
 (async()=>{
  const mine=++job;
  await shown;
  await wait(1050);
  if(mine===job)await speak();
  if(mine===job)visit('character',1450,arrow('character'));
 })();
 // Blinking is the only movement while Muse rests.
 (function blink(){
  setTimeout(()=>{
   $('.m-eyes',muse).animate([{transform:'none'},{transform:'scaleY(.1)'},{transform:'none'}],170);
   blink();
  },random(4500,8000));
 })();
}
}

// @section notes
{
const filters=document.querySelector('.filters');
filters.onclick=e=>{
 const selected=e.target.closest('button');
 if(!selected)return;
 filters.querySelectorAll('button').forEach(b=>b.setAttribute('aria-pressed',String(b===selected)));
 document.querySelectorAll('#notes .entry').forEach(row=>row.hidden=selected.textContent!=='すべて'&&row.dataset.kind!==selected.textContent);
};
}

// @section detail
for(const box of document.querySelectorAll('#detail .prompt')){
const $=s=>box.querySelector(s);
const area=$('textarea');
$('.edit').onclick=()=>{area.focus({preventScroll:true});box.scrollIntoView({block:'start'});};
const transfer=$('.transfer'),feedback=$('.feedback'),copy=$('.copy-btn'),caption=copy.querySelector('span');
const reset=()=>{
 transfer.classList.remove('copied');
 caption.textContent='コピー';
 feedback.textContent='';
 copy.disabled=!area.value.trim();
};
reset();
area.oninput=reset;
copy.onclick=async()=>{
 try{
  await navigator.clipboard.writeText(area.value);
  feedback.textContent='';
  transfer.classList.add('copied');
  caption.textContent='コピー済み';
 }catch{
  reset();
  area.focus();area.select();
  feedback.textContent='選択したプロンプトを手動でコピーしてください。';
 }
};
if(box.matches(':only-child')){
 const fit=()=>{area.style.height='auto';area.style.height=(area.scrollHeight+2)+'px';};
 fit();
 area.addEventListener('input',fit);
 let raf=0;
 window.addEventListener('resize',()=>{if(!raf)raf=requestAnimationFrame(()=>{raf=0;fit();});},{passive:true});
}
}

// @section community
{
const $=s=>document.querySelector(s);
const board=$('[data-board]').dataset.board;
const api='/api/community/'+board;
const list=$('#list');
const search=$('#search');
const notice=$('#notice');
const dialog=$('dialog');
const form=$('form');
const urlInput=form.elements.url;
const preview=$('#preview');
const statusText=$('#status');
const group=$('#group');
const submit=$('.submit');
const names={own:'本人の投稿',shared:'第三者の投稿'};
const messages={
 unauthorized:'ログインの有効期限が切れました。再度ログインしてください。',
 invalid_request:'Xの投稿を開き、共有メニューからコピーしたURLを入力してください。',
 duplicate:'この投稿はすでに掲載されています。',
 not_public:'投稿を確認できません。URLと公開範囲をご確認ください。',
 x_unavailable:'Xに接続できません。しばらくしてからお試しください。',
};
async function request(path,options){
 const response=await fetch(api+path,options);
 const data=await response.json();
 if(!response.ok)throw new Error(data.error);
 return data;
}
function send(path,body){
 return request(path,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)});
}
let widgets;
async function embed(slot,id){
 if(!widgets){
  widgets=new Promise((resolve,reject)=>{
   const script=document.createElement('script');
   script.src='https://platform.x.com/widgets.js';
  script.onload=()=>window.twttr?.ready ? window.twttr.ready(resolve) : reject();
   script.onerror=reject;
   document.head.append(script);
  });
 }
 const x=await widgets;
 if(slot.isConnected)return x.widgets.createTweet(id,slot,{lang:'ja',dnt:true,align:'center'});
}
const observer=new IntersectionObserver(entries=>{
 for(const {target,isIntersecting} of entries){
  if(!isIntersecting)continue;
  observer.unobserve(target);
  embed(target,target.dataset.id).catch(()=>null).then(tweet=>{
   if(!tweet)target.textContent='Xの投稿を表示できません。';
  });
 }
},{rootMargin:'500px'});
function filterPosts(){
 const query=search.value.trim().toLowerCase();
 let count=0;
 for(const article of list.children){
  article.hidden=!article.dataset.search.includes(query);
  if(!article.hidden)count++;
 }
 $('.count').textContent=count+'件';
 const empty=$('.empty');
 empty.hidden=count>0;
 empty.textContent=query?'一致する投稿はありません。':'まだ投稿がありません。';
}
function createPost(post){
 const article=$('#post').content.firstElementChild.cloneNode(true);
 article.className=post.own?'own':'shared';
 const text=post.comment||'@'+post.author+' さんの投稿';
 article.querySelector('.info span').textContent=names[article.className]+' · @'+post.postedBy+(post.own?'':' さんが紹介');
 article.querySelector('.open').href='https://x.com/'+post.author+'/status/'+post.id;
 article.querySelector('.note p').textContent=text;
 article.dataset.search=('@'+post.author+' @'+post.postedBy+' '+text).toLowerCase();
 const slot=article.querySelector('.post');
 slot.dataset.id=post.id;
 const remove=article.querySelector('.remove');
 remove.hidden=!post.canDelete;
 remove.onclick=async()=>{
  if(!confirm('このサイトへの掲載を取り消しますか？ Xの投稿は残ります。'))return;
  remove.disabled=true;
  try{
   await request('/'+post.id,{method:'DELETE'});
   observer.unobserve(slot);
   article.remove();
   filterPosts();
   notice.textContent='掲載を取り消しました。';
  }catch(err){
   remove.disabled=false;
   notice.textContent=messages[err.message]||'掲載を取り消せませんでした。';
   notice.scrollIntoView();
  }
 };
 observer.observe(slot);
 return article;
}
search.oninput=filterPosts;
request('').then(posts=>{
 for(const post of posts)list.append(createPost(post));
 filterPosts();
 $('#add').disabled=false;
 notice.textContent='';
}).catch(()=>{notice.textContent='投稿を取得できませんでした。ページを再読み込みしてください。';});

let timer;
function updatePreview(){
 clearTimeout(timer);
 preview.replaceChildren();
 group.hidden=true;
 submit.disabled=true;
 statusText.textContent='Xの投稿URLを入力すると、ここに投稿が表示されます。';
 if(!urlInput.value)return;
 if(!urlInput.validity.valid){statusText.textContent=messages.invalid_request;return;}
 const slot=document.createElement('div');
 slot.className='post';
 preview.append(slot);
 statusText.textContent='投稿を読み込んでいます…';
 timer=setTimeout(async()=>{
  try{
   const post=await send('/preview',{url:urlInput.value});
   if(!slot.isConnected)return;
   group.className=post.own?'own':'shared';
   group.textContent=names[group.className];
   group.hidden=false;
   const tweet=await embed(slot,post.id);
   if(!slot.isConnected)return;
   if(!tweet)throw new Error('not_public');
   statusText.textContent='';
   submit.disabled=false;
  }catch(err){
   if(slot.isConnected)statusText.textContent=messages[err.message]||messages.x_unavailable;
  }
 },300);
}
urlInput.oninput=updatePreview;
$('#add').onclick=()=>{updatePreview();dialog.showModal();};
$('.close').onclick=$('.cancel').onclick=()=>dialog.close();
dialog.onclose=()=>{
 clearTimeout(timer);
 preview.replaceChildren();
 form.reset();
 $('.fields').scrollTop=0;
};
dialog.oncancel=e=>{if(form.inert)e.preventDefault();};
form.onsubmit=async event=>{
 event.preventDefault();
 if(submit.disabled)return;
 form.inert=true;
 statusText.textContent='投稿しています…';
 try{
  const post=await send('',{url:urlInput.value,comment:form.elements.comment.value});
  dialog.close();
  search.value='';
  list.prepend(createPost(post));
  filterPosts();
  notice.textContent='投稿しました。';
  window.scrollTo(0,0);
 }catch(err){
  statusText.textContent=messages[err.message]||'投稿できませんでした。しばらくしてからお試しください。';
  statusText.scrollIntoView({block:'nearest'});
 }finally{
  form.inert=false;
 }
};
}
