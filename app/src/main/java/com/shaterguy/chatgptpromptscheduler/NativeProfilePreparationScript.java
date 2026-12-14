package com.shaterguy.chatgptpromptscheduler;

/** Saves ChatGPT's own last-used preferences before entering a fresh composer. */
final class NativeProfilePreparationScript {
    private NativeProfilePreparationScript() {}

    static String homeUrl(RequestProfileEngine.Mode mode) {
        return "https://chatgpt.com/?surface=" + (mode == RequestProfileEngine.Mode.WORK ? "work" : "chat")
                + "&disable_auto_send=1";
    }

    static String targetUrl(Schedule schedule, RequestProfileEngine.Mode mode) {
        if ("project".equals(schedule.targetType)) {
            ProjectUrlPolicy.ProjectRef ref = ProjectUrlPolicy.parseProject(schedule.targetUrl);
            if (ref == null) throw new IllegalArgumentException("PROJECT_URL_INVALID");
            return ref.canonicalUrl;
        }
        return homeUrl(mode);
    }

    static String profileJson(RequestProfileEngine.TargetProfile target) {
        String model = null, effort = null, effortOperation = null;
        for (RequestProfileEngine.Operation op : RequestProfileEngine.plan(target).operations) {
            if ("model".equals(op.path) && op.kind == RequestProfileEngine.OperationKind.SET) model = op.value;
            if ("thinking_effort".equals(op.path)) {
                effort = op.value;
                effortOperation = op.kind.name();
            }
        }
        if (model == null || effortOperation == null) throw new IllegalArgumentException("NATIVE_PROFILE_INVALID");
        return "{\"mode\":" + q(target.mode == RequestProfileEngine.Mode.WORK ? "work" : "chat")
                + ",\"model\":" + q(model) + ",\"thinking_effort\":" + (effort == null ? "null" : q(effort))
                + ",\"effortOperation\":" + q(effortOperation) + "}";
    }

    static String key(RequestProfileEngine.TargetProfile target, String runId) {
        return runId + "|" + profileJson(target);
    }

    /** Poll the active attempt; only discovery may restart before a preference write. */
    static String build(RequestProfileEngine.TargetProfile target, String runId, long deadlineMillis) {
        return "(()=>{const deadline=" + deadlineMillis + ",profile=" + profileJson(target) + ",key=" + q(key(target, runId))
                + ",phase=\"prepare\",markerKey=" + q("chatgpt-prompt-scheduler:submit:" + runId) + ";"
                + """
                  const result=(status,detail='',diagnostics={})=>JSON.stringify({status,detail,url:location.href,diagnostics});
                  if(location.origin!=='https://chatgpt.com')return result('TARGET_CONTEXT_MISMATCH','ChatGPT 호스트 확인 실패');
                  let marker='';try{marker=localStorage.getItem(markerKey)||sessionStorage.getItem(markerKey)||window[markerKey]||'';}catch(_){marker=window[markerKey]||'';}
                  if(marker)return result('SUBMITTED','동일 실행의 전송 클릭 기록을 확인했습니다.');
                  if(/^\\/auth\\/(?:login|signup|signin)(?:\\/|$)/.test(location.pathname))return result('AUTH_REQUIRED','ChatGPT 로그인이 필요합니다.');
                  const prior=window.__chatgptPromptSchedulerNativeProfile;
                  const sameRun=prior&&prior.key===key&&prior.phase===phase;
                  const report=s=>result(s.status,s.detail,{receipt:s.receipt,error:s.error||null,
                    discovery:{...s.discovery,checkedFiles:[...s.files.values()]}});
                  // Polling must not restart an in-flight discovery or repeat a preference write.
                  if(sameRun&&(!prior.retryAt||Date.now()<prior.retryAt||Date.now()>=deadline))return report(prior);
                  if(Date.now()>=deadline)return result('RETRY','모델 설정 준비 제한시간 도달');
                  const composer=[...document.querySelectorAll('#prompt-textarea,textarea[data-testid="prompt-textarea"],[contenteditable="true"][data-lexical-editor="true"],main form [contenteditable="true"]')].find(e=>e.isConnected&&e.offsetParent!==null);
                  if(!composer){
                    const auth=[...document.querySelectorAll('a[href],button')].some(e=>e.offsetParent!==null&&/^(?:log in|sign in|sign up|로그인|회원가입)$/i.test(String(e.innerText||e.textContent||'').trim()));
                    return result(auth?'AUTH_REQUIRED':'RETRY',auth?'ChatGPT 로그인이 필요합니다.':'입력창 대기');
                  }
                  const state=sameRun?prior:{key,phase,status:'RETRY',detail:'모델·추론 설정 준비 중',receipt:null,
                    attempts:0,files:new Map(),inspected:new Map(),dependencies:new Set(),failedAt:new Map()};
                  state.retryAt=0;
                  state.discovery={attempt:++state.attempts,assetCount:0,previouslyChecked:state.inspected.size};
                  window.__chatgptPromptSchedulerNativeProfile=state;
                """
                + preferenceFunction() + environmentFunction() + failureCaptureFunction()
                + """
                  (async()=>{
                    const env=await resolveNativeEnvironment(window,state,deadline);
                    if(Date.now()>=deadline||window.__chatgptPromptSchedulerNativeProfile!==state)return;
                    state.receipt=await applyPreference(env,profile);
                    state.status='PREPARED';state.detail='모델·추론 설정 저장 완료';
                  })().catch(e=>{
                    const code=String(e?.message||'');
                    if(e.phase==='runtime-discovery'&&code==='RUNTIME_NOT_FOUND'){
                      state.detail='모델 설정 파일 탐색 대기 (RUNTIME_NOT_FOUND, '+state.attempts+'회)';
                      state.retryAt=Date.now()+Math.min(5000,1000*state.attempts);
                      return;
                    }
                    state.status='NATIVE_PREFERENCE_FAILED';
                    state.receipt=e.receipt||null;
                    const archive=archiveNativePreferenceFailure(e);
                    state.error={phase:e.phase||'runtime-discovery',status:typeof e.status==='number'?e.status:null,message:code.replace(/Bearer\\s+[^\\s]+/gi,'Bearer [redacted]').replace(/([?&](?:token|key|code|auth)[^=]*=)[^&\\s]+/gi,'$1[redacted]').slice(0,300),
                      responseKind:e.diagnosticKind||null,responseKeys:e.diagnosticKeys||[],responseId:archive.id||null,captureState:archive.state};
                    state.detail='모델·추론 설정 실패 ['+state.error.phase+']: '+state.error.message;
                  });
                  return report(state);
                })()
                """;
    }

    static String preferenceFunction() {
        return """
                function safePreferenceDiagnostic(value){
                  const seen=new WeakSet();
                  try{
                    const text=JSON.stringify(value,(key,item)=>{
                      if(/(?:token|authorization|cookie|secret|password|api[_-]?key|credential|e[_-]?mail|session[_-]?id|prompt|input[_-]?text)/i.test(key))return '[redacted]';
                      if(typeof item==='bigint')return item.toString();
                      if(item&&typeof item==='object'){
                        if(seen.has(item))return '[circular]';
                        seen.add(item);
                      }
                      return item;
                    });
                    return text===undefined?String(value):text;
                  }catch(_){return JSON.stringify({type:typeof value,serialization:'failed'});}
                }
                async function applyPreference(env,profile,strategy='combined'){
                  if(env.origin!=='https://chatgpt.com')throw new Error('ChatGPT 화면에서 실행해야 합니다.');
                  if(!['chat','work'].includes(profile?.mode)||!['combined','native','server'].includes(strategy))throw new Error('테스트 조합이 올바르지 않습니다.');
                  const removesEffort=profile.mode==='chat'&&profile.effortOperation==='REMOVE'&&profile.thinking_effort===null;
                  if(typeof profile.model!=='string'||!/^[-a-zA-Z0-9_.]{1,128}$/.test(profile.model)||(!removesEffort&&!['standard','extended','min','max','ultra','xhigh','zero'].includes(profile.thinking_effort)))throw new Error('프로필 원본값이 올바르지 않습니다.');
                  const selection={slug:profile.model,thinkingEffort:profile.thinking_effort};
                  const receipt={mode:profile.mode,model:profile.model,effort:profile.thinking_effort,strategy,serverAcknowledged:null,adapterVersion:'0.1.0-dev10'};
                  if(env.atoms?.writer)receipt.atomWriter=env.atoms.writer;
                  const endpoint=profile.mode==='work'?'/settings/user_tpp_last_used_model_config':'/settings/user_last_used_model_config';
                  let phase='server-patch';
                  try {
                  if(strategy!=='native'){
                    const query={model_slug:profile.model};
                    if(!removesEffort)query.thinking_effort=profile.thinking_effort;
                    const saved=await env.api.safePatch(endpoint,{parameters:{query}});
                    phase='server-acknowledgement';
                    if(saved?.success!==true){
                      receipt.serverAcknowledged=false;
                      const error=new Error('설정 저장 성공 응답을 받지 못했습니다.');
                      error.diagnosticResponse=safePreferenceDiagnostic(saved);
                      error.diagnosticKind=saved===null?'null':Array.isArray(saved)?'array':typeof saved;
                      error.diagnosticKeys=saved&&typeof saved==='object'?Object.keys(saved).slice(0,32):[];
                      const status=typeof saved?.status==='number'?saved.status:typeof saved?.response?.status==='number'?saved.response.status:null;
                      if(status!==null)error.status=status;
                      throw error;
                    }
                    receipt.serverAcknowledged=true;
                  }
                  if(strategy!=='server'){
                    phase='native-selection';
                    if(profile.mode==='chat'){
                      env.atoms.write('chatgpt-last-selected-model-v1',selection);
                      env.atoms.write('chatgpt-last-selected-home-model-v1',selection);
                    }else{
                      let prior={};try{prior=JSON.parse(env.cookie.a('oai-tpp-model-settings')||'{}')||{};}catch{}
                      const cookie={...prior,modelSettings:{defaultModelSlug:prior.modelSettings?.defaultModelSlug??null,lastUsedModelSlug:profile.model},thinkingEffort:profile.thinking_effort,selectionMode:'model'};
                      if(profile.thinking_effort!=='ultra')cookie.lastStartedModelConfig={modelSlug:profile.model,thinkingEffort:profile.thinking_effort};
                      await env.cookie.c('oai-tpp-model-settings',JSON.stringify(cookie),{maxAge:2592000});
                      let stored=null;try{stored=JSON.parse(env.cookie.a('oai-tpp-model-settings')||'null');}catch{}
                      receipt.workCookieMatches=stored?.modelSettings?.lastUsedModelSlug===profile.model&&stored?.thinkingEffort===profile.thinking_effort&&stored?.selectionMode==='model';
                      if(!receipt.workCookieMatches)throw new Error('WORK_COOKIE_READBACK_MISMATCH');
                      env.atoms.write('chatgpt-last-selected-tpp-model-v1',selection);
                      env.atoms.write('chatgpt-work-model-picker-selection-mode-v1','model');
                    }
                    phase='composer-mode';
                    await env.cookie.c('codex_composer_mode',profile.mode,{maxAge:2592000});
                    const actual=env.cookie.a('codex_composer_mode');
                    receipt.modeReadback=['chat','work'].includes(actual)?actual:null;
                    receipt.modeMatches=actual===profile.mode;
                    if(!receipt.modeMatches)throw new Error('COMPOSER_MODE_READBACK_MISMATCH');
                    phase='native-publish';
                    await env.atoms.f();
                    phase='durable-flush';
                    await env.flush();
                  }
                  return receipt;
                  } catch(e) {
                    const error=e instanceof Error?e:new Error(typeof e?.message==='string'?e.message:'NATIVE_CALL_REJECTED');
                    if(typeof e?.status==='number')error.status=e.status;
                    if(typeof e?.response?.status==='number'&&typeof error.status!=='number')error.status=e.response.status;
                    if(phase==='server-patch'||phase==='server-acknowledgement'){
                      error.endpoint=endpoint;
                      if(typeof error.diagnosticResponse!=='string'){
                        error.diagnosticResponse=safePreferenceDiagnostic({
                          kind:'exception',name:typeof e?.name==='string'?e.name:null,
                          message:typeof e?.message==='string'?e.message:null,
                          status:typeof error.status==='number'?error.status:null,
                          response:e?.response??null,data:e?.data??null,body:e?.body??null
                        });
                        error.diagnosticKind='exception';
                        error.diagnosticKeys=[];
                      }
                    }
                    error.phase=phase;error.receipt=receipt;throw error;
                  }
                }
                """;
    }

    static String failureCaptureFunction() {
        return """
                // Preserve the full safePatch semantic failure in existing chunked diagnostics.
                function archiveNativePreferenceFailure(error){
                  const payload=error?.diagnosticResponse;
                  if(typeof payload!=='string')return {state:'not_applicable'};
                  const bridge=window.SchedulerHttpDiagnostics;
                  if(!bridge||typeof bridge.postMessage!=='function')return {state:'bridge_unavailable'};
                  const id='np-'+Math.random().toString(36).slice(2,12)+'-'+Date.now().toString(36);
                  const endpoint=error.endpoint;
                  if(!['/settings/user_last_used_model_config','/settings/user_tpp_last_used_model_config'].includes(endpoint))return {state:'endpoint_unavailable'};
                  try{
                    const emit=item=>bridge.postMessage(JSON.stringify({...item,id}));
                    emit({kind:'native-preference-ack',part:'start',endpoint,method:'PATCH',
                      code:typeof error.status==='number'?error.status:0,responseKind:error.diagnosticKind||'unknown'});
                    for(let index=0;index<payload.length;index+=8192)emit({part:'chunk',body:payload.slice(index,index+8192)});
                    emit({part:'end',bodyState:payload.length?'captured':'empty'});
                    return {state:'captured',id};
                  }catch(_){return {state:'bridge_failed'};}
                }
                """;
    }

    private static String environmentFunction() {
        return """
                function resolveAtomWriter(factory,atoms){
                  if(typeof factory!=='function')return null;
                  // Follow the immediate branch of the persisted-atom caller. A letter alone
                  // is not a contract: the old setter now accepts a record update instead.
                  const source=Function.prototype.toString.call(factory);
                  const binding=source.match(/([\\w$]+)\\s*=\\s*[\\w$]+\\(["']kpIY["']\\)/);
                  if(!binding)return null;
                  // Normalize the previous (0,g.u)(key,value) and current s.v(key,value) forms.
                  const normalized=source.replace(/\\s+/g,'').replace(/\\(0,([\\w$]+\\.[\\w$]+)\\)/g,'$1');
                  const branch=/([\\w$]+)\\?\\.publishDelayMs==null\\?([\\w$]+)\\.([\\w$]+)\\(([\\w$]+),([\\w$]+)\\):\\2\\.([\\w$]+)\\(\\4,\\5,\\1\\.publishDelayMs\\)/g;
                  const calls=[...normalized.matchAll(branch)];
                  if(calls.length!==1||calls[0][2]!==binding[1])return null;
                  const writer=calls[0][3],delayed=calls[0][6];
                  if(writer===delayed||!Object.hasOwn(atoms,writer)||typeof atoms[delayed]!=='function')return null;
                  const write=atoms[writer];
                  if(typeof write!=='function'||write.length!==2||/\\.entries\\b/.test(Function.prototype.toString.call(write)))return null;
                  return {writer,write,f:()=>atoms.f()};
                }
                async function resolveNativeEnvironment(ctx,state,deadline){
                  const trace={adapterVersion:'0.1.0-dev10',phase:'assets',modules:{},sources:[],changes:[]};
                  const fail=(code)=>{const e=new Error(code);e.phase=trace.phase;e.diagnostics=trace;throw e;};
                  const origin=ctx.location.origin;
                  if(origin!=='https://chatgpt.com')fail('CHATGPT_ORIGIN_REQUIRED');
                  const valid=x=>{
                    try{
                      const u=new URL(x,ctx.location.href);
                      return u.origin===origin&&!u.username&&!u.password&&/^\\/cdn\\/assets\\/(?:[A-Za-z0-9_-]+\\/)*[A-Za-z0-9_.-]+\\.js$/.test(u.pathname);
                    }catch{return false;}
                  };
                  const assets=[...new Set([...ctx.document.querySelectorAll('script[src],link[rel="modulepreload"][href]')].map(e=>e.src||e.href).concat(ctx.performance.getEntriesByType('resource').map(e=>e.name)))].filter(valid).map(x=>new URL(x,ctx.location.href).href);
                  const discovery=state.discovery;
                  discovery.assetCount=assets.length;
                  trace.phase='runtime-discovery';
                  // Keep only paths and outcomes across passes. Bundle source text is transient.
                  const pending=(urls,limit,collectDependencies)=>[...urls]
                    .filter(url=>(!state.inspected.has(url)||(collectDependencies&&!state.inspected.get(url)))&&state.failedAt.get(url)!==discovery.attempt)
                    .sort((a,b)=>(state.failedAt.get(a)||0)-(state.failedAt.get(b)||0)).slice(0,limit);
                  async function scan(urls,limit,collectDependencies){
                    for(const url of pending(urls,limit,collectDependencies)){
                      const remaining=deadline-Date.now();
                      if(remaining<=0)break;
                      const file={path:new URL(url).pathname};
                      state.files.set(file.path,file);
                      try{
                        const response=await ctx.fetch(url,{credentials:'same-origin',signal:AbortSignal.timeout(Math.min(10000,remaining))});
                        file.http=response.status;
                        if(!response.ok)throw Error('ASSET_HTTP_'+response.status);
                        const s=await response.text();
                        if(s.length>8000000)throw Error('ASSET_TOO_LARGE');
                        const m=s.match(/import\\s*\\{[^}]*\\b__webpack_require__\\b[^}]*\\}\\s*from\\s*["']([^"']+)["']/);
                        if(m&&valid(new URL(m[1],url).href))return new URL(m[1],url).href;
                        if(/export\\s*\\{[^}]*\\b__webpack_require__\\b/.test(s))return url;
                        if(collectDependencies){
                          for(const match of s.matchAll(/(?:from\\s*|import\\s*)["']([^"']+\\.js)["']/g)){
                            const dep=new URL(match[1],url).href;
                            if(valid(dep))state.dependencies.add(dep);
                          }
                        }
                        state.inspected.set(url,collectDependencies);
                        state.failedAt.delete(url);
                      }catch(e){
                        file.error=String(e.name||'Error');
                        state.failedAt.set(url,discovery.attempt);
                      }
                    }
                    return null;
                  }
                  let runtime=assets.find(x=>/\\/633146\\.[a-f0-9]+\\.js$/.test(new URL(x).pathname));
                  if(!runtime)runtime=await scan(assets,48,true);
                  if(!runtime)runtime=await scan(state.dependencies,24,false);
                  discovery.dependencyCount=state.dependencies.size;
                  if(!runtime){
                    const challenge=ctx.document.querySelector?.('#challenge-running,#challenge-form,script[src*="challenges.cloudflare.com"]');
                    fail(challenge?'CHATGPT_VERIFICATION_PAGE':'RUNTIME_NOT_FOUND');
                  }
                  discovery.runtimePath=new URL(runtime).pathname;
                  trace.runtime=new URL(runtime).pathname;
                  const imported=ctx.importModule?await ctx.importModule(runtime):await import(runtime);
                  const req=imported.__webpack_require__;
                  if(typeof req!=='function')fail('WEBPACK_REQUIRE_MISSING');
                  trace.phase='module-resolution';
                  const predicates={api:m=>m?.Request&&typeof m.Request.safePatch==='function'&&typeof m.Request.safeGet==='function',atoms:m=>['k','f'].every(k=>typeof m?.[k]==='function'),cookie:m=>['a','b','c'].every(k=>typeof m?.[k]==='function'),flush:m=>typeof m?.flushBrowserHostStorageWrites==='function'};
                  const legacy={api:'Kwur',atoms:'kpIY',cookie:'ZhRn',flush:'YAwS'},resolved={};
                  for(const [role,id] of Object.entries(legacy)){
                    try{const m=req(id);if(predicates[role](m)){resolved[role]=m;trace.modules[role]={id,route:'baseline',exports:Object.keys(m).slice(0,40)};}}catch{}
                  }
                  // Only instantiate factories with an exact semantic marker. Never enumerate
                  // and execute all application modules or infer renamed storage setters.
                  for(const [id,factory] of Object.entries(req.m||{})){
                    const s=String(factory);let role=null;
                    if(!resolved.api&&s.includes('safePatch')&&s.includes('safeGet')&&s.includes('Request'))role='api';
                    if(!resolved.flush&&s.includes('flushBrowserHostStorageWrites'))role='flush';
                    if(!role)continue;
                    try{const m=req(id);if(predicates[role](m)){resolved[role]=m;trace.modules[role]={id,route:'semantic-marker',exports:Object.keys(m).slice(0,40)};trace.changes.push({role,previousId:legacy[role],currentId:id});}}catch{}
                  }
                  // Static factory snippets identify actual endpoint/caller changes without
                  // including request headers, session cookies, responses or conversation data.
                  for(const [id,factory] of Object.entries(req.m||{})){
                    const s=String(factory);
                    for(const marker of ['/settings/user_last_used_model_config','/settings/user_tpp_last_used_model_config']){
                      const pos=s.indexOf(marker);
                      if(pos>=0&&trace.sources.length<16)trace.sources.push({moduleId:id,marker,code:s.slice(Math.max(0,pos-220),pos+marker.length+400)});
                    }
                  }
                  const missing=Object.keys(legacy).filter(k=>!resolved[k]);
                  if(missing.length){trace.missing=missing;fail('NATIVE_MODULE_CONTRACT_CHANGED');}
                  const api=resolved.api.Request;
                  trace.apiSignatures={safePatch:Function.prototype.toString.call(api.safePatch).slice(0,1800),safeGet:Function.prototype.toString.call(api.safeGet).slice(0,1000)};
                  trace.cookieSignatures={set:Function.prototype.toString.call(resolved.cookie.c).slice(0,1800),get:Function.prototype.toString.call(resolved.cookie.a).slice(0,1000)};
                  trace.cookieContract={reader:'a',rawReader:'b',writer:'c'};
                  const writerSource=Function.prototype.toString.call(resolved.cookie.c);
                  if(!writerSource.includes('setCookie')||!writerSource.includes('deleteCookie'))fail('COOKIE_WRITER_CONTRACT_CHANGED');
                  trace.phase='atom-writer';
                  const atoms=resolveAtomWriter(req.m?.Nwp9,resolved.atoms);
                  if(!atoms)fail('ATOM_WRITER_CONTRACT_CHANGED');
                  discovery.atomWriter=atoms.writer;
                  trace.phase='ready';
                  return {origin,api,atoms,cookie:resolved.cookie,flush:resolved.flush.flushBrowserHostStorageWrites,diagnostics:trace};
                }

                """;
    }

    private static String q(String value) { return RequestProfileScript.jsQuote(value); }
}
