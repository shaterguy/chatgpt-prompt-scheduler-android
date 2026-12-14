package com.shaterguy.chatgptpromptscheduler;

import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;
import static com.shaterguy.chatgptpromptscheduler.RequestProfileEngine.*;

public final class NativeProfilePreparationTest {
    private static final String ENV = """
        const assert=require('node:assert/strict');
        const atoms=new Map(),cookies=new Map(),events=[];
        let reject=false;
        const env={origin:'https://chatgpt.com',
          atoms:{k:(k,f)=>atoms.has(k)?atoms.get(k):f,u:(k,v)=>atoms.set(k,v),f:()=>events.push('publish')},
          cookie:{a:k=>cookies.get(k),b:()=>undefined,c:(k,v)=>{/* setCookie deleteCookie */ cookies.set(k,v);return true;}},
          flush:async()=>events.push('durable'),
          api:{safePatch:async(path,args)=>{events.push({path,query:args.parameters.query});return {success:!reject};},
            safeGet:async()=>{throw Error('Unexpected preference readback');}}};
        env.atoms.write=env.atoms.u;
        """;

    @Test public void profileUsesCanonicalOperationsRatherThanDisplayAliases() {
        TargetProfile p = new TargetProfile(Mode.CHAT, "", "future-display", List.of(
                Operation.set("model", "future-canonical-model"), Operation.set("thinking_effort", "extended"),
                Operation.remove("conversation_origin"), Operation.remove("service_tier")));
        String json = NativeProfilePreparationScript.profileJson(p);
        assertTrue(json.contains("future-canonical-model"));
        assertTrue(json.contains("extended"));
        assertFalse(json.contains("future-display"));
    }

    @Test public void instantAndProClearPreviouslySelectedThinkingEffort() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              for(const model of ['fixture-instant','fixture-pro']){
                atoms.set('chatgpt-last-selected-model-v1',{slug:'prior',thinkingEffort:'max'});
                const p={mode:'chat',model,thinking_effort:null,effortOperation:'REMOVE'};
                const r=await applyPreference(env,p);
                assert.equal(r.serverAcknowledged,true);
                assert.deepEqual(events.filter(x=>x.query).at(-1).query,{model_slug:model});
                assert.deepEqual(atoms.get('chatgpt-last-selected-home-model-v1'),{slug:model,thinkingEffort:null});
              }
              assert.deepEqual(events.slice(-2),['publish','durable']);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void workUltraPreservesValidLastStartedConfigWithoutReadback() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              const prior={modelSettings:{defaultModelSlug:'keep'},lastStartedModelConfig:{modelSlug:'prior',thinkingEffort:'standard'}};
              cookies.set('oai-tpp-model-settings',JSON.stringify(prior));
              const p={mode:'work',model:'fixture-work',thinking_effort:'ultra',effortOperation:'SET'};
              const r=await applyPreference(env,p),c=JSON.parse(cookies.get('oai-tpp-model-settings'));
              assert.equal(r.serverAcknowledged,true);assert.equal(c.thinkingEffort,'ultra');
              assert.equal(c.modelSettings.defaultModelSlug,'keep');
              assert.deepEqual(c.lastStartedModelConfig,prior.lastStartedModelConfig);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void acknowledgementAndPersistenceFailuresPreventPreparedReceipt() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              const p={mode:'chat',model:'fixture-model',thinking_effort:'extended',effortOperation:'SET'};
              reject=true;await assert.rejects(applyPreference(env,p));assert.equal(atoms.size,0);
              reject=false;env.flush=async()=>{throw Error('durable-failure');};
              let prepared=false;await assert.rejects(applyPreference(env,p).then(()=>prepared=true));assert.equal(prepared,false);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void workPreparationDoesNotReadBackPreferencesAfterWriting() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              let reads=0;
              env.api.safeGet=async()=>{reads++;return {settings:{tpp_last_used_model_config:{}}};};
              const p={mode:'work',model:'fixture-work',thinking_effort:'standard',effortOperation:'SET'};
              await applyPreference(env,p);
              assert.equal(reads,0);
              assert.equal(JSON.parse(cookies.get('oai-tpp-model-settings')).modelSettings.lastUsedModelSlug,p.model);
              assert.deepEqual(events.slice(-2),['publish','durable']);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void preparationDoesNotReadNativeSelectionsBackAfterWriting() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              env.atoms.k=()=>{throw Error('Unexpected selection readback');};
              const p={mode:'chat',model:'fixture-model',thinking_effort:'extended',effortOperation:'SET'};
              await applyPreference(env,p);
              assert.deepEqual(atoms.get('chatgpt-last-selected-home-model-v1'),
                {slug:p.model,thinkingEffort:p.thinking_effort});
              assert.deepEqual(events.slice(-2),['publish','durable']);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void preparedEntryNeverIncludesModelOrEffortParameters() {
        assertEquals("https://chatgpt.com/?surface=chat&disable_auto_send=1", NativeProfilePreparationScript.homeUrl(Mode.CHAT));
        assertEquals("https://chatgpt.com/?surface=work&disable_auto_send=1", NativeProfilePreparationScript.homeUrl(Mode.WORK));
        Schedule s = new Schedule();s.targetType="project";s.targetUrl="https://chatgpt.com/g/g-p-fixture/project";
        assertEquals(s.targetUrl, NativeProfilePreparationScript.targetUrl(s, Mode.WORK));
    }

    @Test public void preparationPollingPatchesOnceAndKeepsCompletedReceipt() throws Exception {
        TargetProfile p = chatProfile();
        // Official CDN modules cannot load in Node; provide their API boundary, keeping the full polling script.
        String prepare = NativeProfilePreparationScript.build(p,"run-fixture", System.currentTimeMillis() + 90_000L)
                .replace("await import(runtime)", "await Promise.resolve({__webpack_require__:nativeRequire})");
        run(ENV + browserBoundary() + "const prepare=" + RequestProfileScript.jsQuote(prepare) + ";" + """
            (async()=>{
              const tick=()=>new Promise(r=>setImmediate(r));
              let release,patchCount=0;
              env.api.safePatch=async()=>{patchCount++;await new Promise(r=>release=r);return {success:true};};
              const poll=source=>JSON.parse(eval(source));
              assert.equal(poll(prepare).status,'RETRY');await tick();
              for(let i=0;i<10;i++)assert.equal(poll(prepare).status,'RETRY');
              assert.equal(patchCount,1);release();await tick();
              assert.equal(poll(prepare).status,'PREPARED');assert.equal(patchCount,1);
              for(let i=0;i<10;i++)assert.equal(poll(prepare).status,'PREPARED');
              assert.equal(patchCount,1);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void decemberWriterShiftPreservesChatAndWorkWithoutCallingRecordUpdater() throws Exception {
        for (Mode mode : List.of(Mode.CHAT, Mode.WORK)) {
            TargetProfile profile = new TargetProfile(mode, "", "gpt-6.2.extra-high", List.of(
                    Operation.set("model","gpt-6-2-thinking"), Operation.set("thinking_effort","max"),
                    Operation.remove("conversation_origin"), Operation.remove("service_tier")));
            String script = NativeProfilePreparationScript.build(profile,"writer-shift",System.currentTimeMillis()+90_000L);
            run(ENV + browserBoundary() + "const script=" + RequestProfileScript.jsQuote(script)
                    + ",work=" + (mode == Mode.WORK) + ";" + """
                (async()=>{
                  // Dec 14: u now updates records. Only v accepts the full selection.
                  let records=0;
                  env.atoms.w=env.atoms.v;
                  env.atoms.v=env.atoms.u;
                  env.atoms.u=function(e,t){records++;return Object.keys(t.entries)};
                  nativeRequire.m.Nwp9=function(e,t,n){var s=n("kpIY");
                    return (e,l,n)=>n?.publishDelayMs==null?s.v(e,l):s.w(e,l,n.publishDelayMs)};
                  global.importModule=async()=>({__webpack_require__:nativeRequire});
                  const poll=()=>JSON.parse(eval(script));
                  assert.equal(poll().status,'RETRY');
                  await new Promise(resolve=>setImmediate(resolve));
                  const done=poll();
                  assert.equal(done.status,'PREPARED',done.detail);
                  assert.equal(done.diagnostics.receipt.serverAcknowledged,true);
                  assert.equal(poll().status,'PREPARED');
                  assert.equal(done.diagnostics.receipt.atomWriter,'v');
                  assert.equal(records,0);
                  const selection={slug:'gpt-6-2-thinking',thinkingEffort:'max'};
                  assert.deepEqual([...atoms],work?[
                    ['chatgpt-last-selected-tpp-model-v1',selection],
                    ['chatgpt-work-model-picker-selection-mode-v1','model']
                  ]:[
                    ['chatgpt-last-selected-model-v1',selection],
                    ['chatgpt-last-selected-home-model-v1',selection]
                  ]);
                  assert.equal(cookies.get('codex_composer_mode'),work?'work':'chat');
                  assert.deepEqual(events,[{
                    path:work?'/settings/user_tpp_last_used_model_config':'/settings/user_last_used_model_config',
                    query:{model_slug:selection.slug,thinking_effort:selection.thinkingEffort}
                  },'publish','durable']);
                })().catch(e=>{console.error(e);process.exitCode=1;});
                """);
        }
    }

    @Test public void unverifiedAtomWriterStopsBeforeAnyPreferenceChange() throws Exception {
        String script=NativeProfilePreparationScript.build(chatProfile(),"unknown-writer",System.currentTimeMillis()+90_000L);
        run(ENV + browserBoundary() + "const script=" + RequestProfileScript.jsQuote(script) + ";" + """
            (async()=>{
              global.importModule=async()=>({__webpack_require__:nativeRequire});
              env.atoms.w=env.atoms.v;
              env.atoms.v=env.atoms.u;
              env.atoms.r=function(e,t){return Object.keys(t.entries)};
              for(const factory of [
                function(e,t,n){var s=n("kpIY");return (e,l,n)=>n?.publishDelayMs==null?s.x(e,l):s.w(e,l,n.publishDelayMs)},
                function(e,t,n){var s=n("kpIY");return (e,l,n)=>n?.publishDelayMs==null?s.r(e,l):s.w(e,l,n.publishDelayMs)},
                function(e,t,n){var s=n("kpIY");return [
                  (e,l,n)=>n?.publishDelayMs==null?s.u(e,l):s.w(e,l,n.publishDelayMs),
                  (e,l,n)=>n?.publishDelayMs==null?s.v(e,l):s.w(e,l,n.publishDelayMs)]}
              ]){
                delete window.__chatgptPromptSchedulerNativeProfile;
                nativeRequire.m.Nwp9=factory;
                const poll=()=>JSON.parse(eval(script));
                assert.equal(poll().status,'RETRY');
                await new Promise(resolve=>setImmediate(resolve));
                const done=poll();
                assert.equal(done.status,'NATIVE_PREFERENCE_FAILED');
                assert.equal(done.diagnostics.error.message,'ATOM_WRITER_CONTRACT_CHANGED');
                assert.equal(poll().status,done.status);
                assert.equal(events.length+atoms.size+cookies.size,0);
              }
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void currentHomePreloadsFindTheRuntimeOnTheFirstAttempt() throws Exception {
        String paths;
        try (var input = getClass().getResourceAsStream("/chatgpt-modulepreloads-20261201.txt")) {
            assertNotNull(input);
            paths = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        String script = NativeProfilePreparationScript.build(chatProfile(), "current-home", System.currentTimeMillis() + 90_000L);
        run(ENV + browserBoundary() + "const paths=" + RequestProfileScript.jsQuote(paths)
                + ",script=" + RequestProfileScript.jsQuote(script) + ";" + """
            (async()=>{
              const folder='/cdn/assets/startup-v2/optimized/assets/';
              const runtime=folder+'633146.eea36c6a12.js';
              const pageScripts=document.querySelectorAll;
              const distractors=['https://example.org'+runtime,location.origin+'/outside/633146.0000.js',
                location.origin+folder+'other.css','https://other@chatgpt.com'+runtime];
              const urls=distractors.concat(paths.trim().split(/\\s+/).map(path=>location.origin+path));
              document.querySelectorAll=selector=>selector.includes('script[src]')
                ?urls.map(href=>({href})):pageScripts(selector);
              performance.getEntriesByType=()=>[];
              const imports=[];
              global.importModule=async url=>{imports.push(url);return {__webpack_require__:nativeRequire};};
              const poll=()=>JSON.parse(eval(script));
              assert.equal(poll().status,'RETRY');
              await new Promise(resolve=>setImmediate(resolve));
              const done=poll();
              assert.equal(done.status,'PREPARED');
              assert.equal(done.diagnostics.discovery.assetCount,29);
              assert.equal(done.diagnostics.discovery.attempt,1);
              assert.deepEqual(imports,[location.origin+runtime]);
              assert.equal(done.diagnostics.receipt.serverAcknowledged,true);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void delayedRuntimePreservesTheRequestedProfileAndPatchesOnce() throws Exception {
        String script = NativeProfilePreparationScript.build(chatProfile(), "delayed", 90_000L);
        run(ENV + browserBoundary() + "const script=" + RequestProfileScript.jsQuote(script) + ";" + """
            (async()=>{
              let now=1000, releasePatch;
              Date.now=()=>now;
              const base='https://chatgpt.com/cdn/assets/';
              const files=Array.from({length:48},(_,i)=>({name:base+i+'.js'}));
              performance.getEntriesByType=()=>files;
              const reads=[];
              global.fetch=async url=>{
                reads.push(url);
                return {ok:true,status:200,text:async()=>url.includes('late.js')
                  ?'export { __webpack_require__ }':'export {}'};
              };
              global.importModule=async()=>({__webpack_require__:nativeRequire});
              const patches=[];
              env.api.safePatch=async(path,args)=>{
                patches.push(args.parameters.query);
                await new Promise(resolve=>releasePatch=resolve);
                return {success:true};
              };
              const poll=()=>JSON.parse(eval(script)),tick=()=>new Promise(r=>setImmediate(r));
              assert.equal(poll().status,'RETRY');
              await tick();
              const miss=poll();
              assert.match(miss.detail,/RUNTIME_NOT_FOUND/);
              assert.equal(miss.diagnostics.discovery.checkedFiles.length,48);
              assert.equal(miss.diagnostics.discovery.checkedFiles[0].path,'/cdn/assets/0.js');
              assert.equal(patches.length,0);
              files.push({name:base+'late.js?private=omit'});
              now+=5000;
              assert.equal(poll().status,'RETRY');
              await tick();
              for(let i=0;i<8;i++)assert.equal(poll().status,'RETRY');
              assert.equal(reads.length,49);
              assert.deepEqual(patches,[{model_slug:'fixture-model',thinking_effort:'extended'}]);
              releasePatch();await tick();
              for(let i=0;i<8;i++){
                const done=poll();
                assert.equal(done.status,'PREPARED');
                assert.equal(done.diagnostics.receipt.serverAcknowledged,true);
                assert.equal(done.diagnostics.discovery.runtimePath,'/cdn/assets/late.js');
                assert.ok(!JSON.stringify(done.diagnostics).includes('private=omit'));
              }
              assert.equal(patches.length,1);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void lateDiscoveryCannotWriteSettingsAfterTheRunDeadline() throws Exception {
        String script = NativeProfilePreparationScript.build(chatProfile(), "deadline", 90_000L);
        run(ENV + browserBoundary() + "const script=" + RequestProfileScript.jsQuote(script) + ";" + """
            (async()=>{
              let now=2000, releaseImport, imports=0;
              Date.now=()=>now;
              global.importModule=()=>{imports++;return new Promise(resolve=>releaseImport=resolve);};
              const poll=()=>JSON.parse(eval(script));
              assert.equal(poll().status,'RETRY');
              now=90_000;
              releaseImport({__webpack_require__:nativeRequire});
              await new Promise(resolve=>setImmediate(resolve));
              for(let i=0;i<5;i++)assert.equal(poll().status,'RETRY');
              assert.equal(imports,1);
              assert.equal(events.length,0);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void priorSendMarkerSkipsAllPreferenceWrites() throws Exception {
        String script=NativeProfilePreparationScript.build(chatProfile(),"run-fixture", System.currentTimeMillis() + 90_000L);
        run(ENV + browserBoundary() + "const script=" + RequestProfileScript.jsQuote(script) + ";" + """
            window['chatgpt-prompt-scheduler:submit:run-fixture']='already-clicked';
            assert.equal(JSON.parse(eval(script)).status,'SUBMITTED');
            assert.equal(events.length,0);assert.equal(window.__chatgptPromptSchedulerNativeProfile,undefined);
            """);
    }

    @Test public void readyComposerPreparesWhileDocumentIsStillInteractive() throws Exception {
        String prepare=NativeProfilePreparationScript.build(chatProfile(),"run-interactive", System.currentTimeMillis() + 90_000L)
                .replace("await import(runtime)","await Promise.resolve({__webpack_require__:nativeRequire})");
        run(ENV + browserBoundary() + "const prepare=" + RequestProfileScript.jsQuote(prepare) + ";" + """
            (async()=>{
              document.readyState='interactive';
              assert.equal(JSON.parse(eval(prepare)).status,'RETRY');
              await new Promise(r=>setImmediate(r));
              assert.equal(JSON.parse(eval(prepare)).status,'PREPARED');
              assert.deepEqual(events.filter(x=>x.query).map(x=>x.query),[
                {model_slug:'fixture-model',thinking_effort:'extended'}]);
              assert.deepEqual(atoms.get('chatgpt-last-selected-home-model-v1'),
                {slug:'fixture-model',thinkingEffort:'extended'});
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void cookieWriterUsesExportCAndAcceptsVoidWhenReadbackMatches() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              env.cookie.b=()=>{throw Error('reader-must-not-write');};
              const write=env.cookie.c;env.cookie.c=(...args)=>{write(...args);};
              for(const mode of ['chat','work','chat']){
                const r=await applyPreference(env,{mode,model:'fixture-model',thinking_effort:'max'},'native');
                assert.equal(r.modeMatches,true);assert.equal(cookies.get('codex_composer_mode'),mode);
              }
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void cookieReadbackMismatchPreservesFailurePhaseAndAcknowledgement() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              cookies.set('codex_composer_mode','work');env.cookie.c=()=>true;
              const p={mode:'chat',model:'fixture-model',thinking_effort:'max'};
              await assert.rejects(applyPreference(env,p),e=>e.phase==='composer-mode'&&e.receipt.serverAcknowledged===true&&e.receipt.modeReadback==='work');
              assert.equal(events.includes('durable'),false);
              await assert.rejects(applyPreference(env,{...p,mode:'work'}),e=>e.phase==='native-selection'&&e.message==='WORK_COOKIE_READBACK_MISMATCH');
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void failedPreparationKeepsOnePatchAndExposesActualPhaseOnPolling() throws Exception {
        String prepare=NativeProfilePreparationScript.build(chatProfile(),"run-failure", System.currentTimeMillis() + 90_000L)
                .replace("await import(runtime)","await Promise.resolve({__webpack_require__:nativeRequire})");
        run(ENV + browserBoundary() + "const prepare=" + RequestProfileScript.jsQuote(prepare) + ";" + """
            (async()=>{
              let patches=0;env.api.safePatch=async()=>{patches++;return {success:true};};
              env.cookie.c=(k,v)=>{/* setCookie deleteCookie */ return true;};
              assert.equal(JSON.parse(eval(prepare)).status,'RETRY');
              await new Promise(r=>setImmediate(r));
              for(let i=0;i<5;i++){
                const r=JSON.parse(eval(prepare));assert.equal(r.status,'NATIVE_PREFERENCE_FAILED');
                assert.equal(r.diagnostics.error.phase,'composer-mode');
                assert.match(r.detail,/COMPOSER_MODE_READBACK_MISMATCH/);
                assert.equal(r.diagnostics.receipt.serverAcknowledged,true);
              }
              assert.equal(patches,1);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void originalChatgptCookieFactoryPassesChatAndWorkPreparation() throws Exception {
        String factory;
        try(var in=NativeProfilePreparationTest.class.getResourceAsStream("/native-cookie-factory-20261031.txt")){
            assertNotNull(in);factory=new String(in.readAllBytes(),StandardCharsets.UTF_8);
        }
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + "const factory="+RequestProfileScript.jsQuote(factory)+";"+"""
            (async()=>{
              const registry={codex_composer_mode:{category:'essential',sameSite:'none'},'oai-tpp-model-settings':{category:'essential',sameSite:'lax'}};
              const modules={XgFO:{parse:()=>Object.fromEntries(cookies)},y3LV:{getCookies:()=>Object.fromEntries(cookies),setCookie:(k,v)=>cookies.set(k,v),deleteCookie:k=>cookies.delete(k)},PmzS:{b(){}},NGML:{a:registry,b:k=>Object.hasOwn(registry,k),c:(k,v)=>Object.hasOwn(registry,k)?v:undefined}};
              const req=id=>modules[id];req.d=(target,exports)=>Object.entries(exports).forEach(([k,get])=>Object.defineProperty(target,k,{get}));
              const factories=new Function('window','document','return ({'+factory+'})')({location:{protocol:'https:'}},{cookie:''});
              const exports={};factories.ZhRn({},exports,req);env.cookie=exports;
              cookies.set('codex_composer_mode','work');assert.equal(exports.b('codex_composer_mode','chat'),undefined);
              assert.equal(cookies.get('codex_composer_mode'),'work');
              for(const mode of ['chat','work','chat']){
                const r=await applyPreference(env,{mode,model:'fixture-model',thinking_effort:'max'},'native');
                assert.equal(r.modeMatches,true);
              }
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void plainObjectRejectionKeepsSafeMessageStatusAndPhase() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              env.api.safePatch=async()=>{throw {message:'Invalid arguments',status:400,body:'private'};};
              await assert.rejects(applyPreference(env,{mode:'chat',model:'fixture-model',thinking_effort:'max'}),
                e=>e.message==='Invalid arguments'&&e.status===400&&e.phase==='server-patch'&&!('body' in e));
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void failedAcknowledgementPreservesStatusAndResponseWithoutAcceptingNestedSuccess() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              const p={mode:'chat',model:'fixture-model',thinking_effort:'max'};
              for(const saved of [undefined,null,{success:false,status:400,details:{code:'bad_model'}},
                                  {data:{success:true},status:200}]){
                env.api.safePatch=async()=>saved;
                await assert.rejects(applyPreference(env,p,'server'),e=>{
                  assert.equal(e.phase,'server-acknowledgement');
                  assert.equal(e.receipt.serverAcknowledged,false);
                  assert.equal(e.diagnosticResponse,
                    saved===undefined?'undefined':JSON.stringify(saved));
                  if(saved?.status)assert.equal(e.status,saved.status);
                  return true;
                });
              }
              const massive='X'.repeat(150000)+'END_OF_RESPONSE';
              env.api.safePatch=async()=>({success:false,status:200,error:massive,access_token:'secret'});
              await assert.rejects(applyPreference(env,p,'server'),e=>{
                assert.equal(e.status,200);
                assert.ok(e.diagnosticResponse.includes('END_OF_RESPONSE'));
                assert.ok(e.diagnosticResponse.length>150000);
                assert.ok(!e.diagnosticResponse.includes('secret'));
                return true;
              });
              env.api.safePatch=async()=>{throw {message:'Invalid arguments',status:422,body:'server-detail'};};
              await assert.rejects(applyPreference(env,p,'server'),e=>
                e.phase==='server-patch'&&e.status===422&&e.diagnosticKind==='exception'
                &&e.diagnosticResponse.includes('server-detail'));
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    @Test public void failureCaptureStreamsFullResponseAndReportsUnavailableBridge() throws Exception {
        run("const assert=require('node:assert/strict');" +
            NativeProfilePreparationScript.failureCaptureFunction() + """
            const received=[];
            global.window={SchedulerHttpDiagnostics:{postMessage:s=>received.push(JSON.parse(s))}};
            const payload='Y'.repeat(110000)+'FINAL_FRAGMENT';
            const result=archiveNativePreferenceFailure({
              endpoint:'/settings/user_last_used_model_config',status:200,
              diagnosticResponse:payload,diagnosticKind:'object'
            });
            assert.equal(result.state,'captured');
            assert.equal(received[0].kind,'native-preference-ack');
            assert.equal(received[0].code,200);
            assert.equal(received.at(-1).bodyState,'captured');
            const chunks=received.filter(x=>x.part==='chunk');
            assert.ok(chunks.length>12);
            assert.ok(chunks.every(x=>x.body.length<=8192));
            assert.equal(chunks.map(x=>x.body).join(''),payload);
            assert.ok(received.every(x=>x.id===result.id));
            delete window.SchedulerHttpDiagnostics;
            assert.equal(archiveNativePreferenceFailure({
              endpoint:'/settings/user_last_used_model_config',
              diagnosticResponse:'diagnostic'
            }).state,'bridge_unavailable');
            """);
    }

    @Test public void eligibilityRejectionRemainsFailureAndDoesNotChangeSelectedModel() throws Exception {
        run(ENV + NativeProfilePreparationScript.preferenceFunction() + """
            (async()=>{
              const p={mode:'chat',model:'gpt-6-thinking',thinking_effort:'max',effortOperation:'SET'};
              env.api.safePatch=async()=>({success:false,
                message:"Failed to meet eligibility criteria for updating user's last used model config."});
              await assert.rejects(applyPreference(env,p),e=>{
                assert.equal(e.phase,'server-acknowledgement');
                assert.equal(e.receipt.serverAcknowledged,false);
                assert.equal(e.diagnosticKind,'object');
                assert.match(e.diagnosticResponse,/Failed to meet eligibility criteria/);
                return true;
              });
              assert.equal(atoms.size,0);
              assert.equal(events.includes('publish'),false);
              assert.equal(events.includes('durable'),false);
            })().catch(e=>{console.error(e);process.exitCode=1;});
            """);
    }

    private static TargetProfile chatProfile() {
        return new TargetProfile(Mode.CHAT,"","fixture-signal",List.of(
                Operation.set("model","fixture-model"),Operation.set("thinking_effort","extended"),
                Operation.remove("conversation_origin"),Operation.remove("service_tier")));
    }

    private static String browserBoundary() {
        return """
            global.window=globalThis;global.location=new URL('https://chatgpt.com/');
            global.localStorage={getItem:()=>null};global.sessionStorage={getItem:()=>null};
            global.document={readyState:'complete',querySelectorAll:s=>s.includes('script[src]')?[]:[{isConnected:true,offsetParent:{}}]};
            Object.defineProperty(globalThis,'performance',{value:{getEntriesByType:()=>[{name:'https://chatgpt.com/cdn/assets/633146.123abc.js'}]},configurable:true});
            const nativeRequire=id=>({'Kwur':{Request:env.api},'kpIY':env.atoms,'ZhRn':env.cookie,'YAwS':{flushBrowserHostStorageWrites:env.flush}}[id]);
            delete env.atoms.write; // Browser modules expose only minified names.
            // Dec 1: the immediate and delayed writers were u and v respectively.
            nativeRequire.m={Nwp9:function(a,b,c){var g=c("kpIY");
              return (a,j,c)=>c?.publishDelayMs==null?(0,g.u)(a,j):(0,g.v)(a,j,c.publishDelayMs)}};
            {
              const O=()=>{},b=()=>{},p=new Map(),y=env.atoms.u;
              env.atoms.u=function(e,t){O(),b(e),p.delete(e),y(e,t,!0)};
              env.atoms.v=()=>{throw Error('unexpected delayed publish')};
            }
            """;
    }

    private static void run(String source) throws Exception {
        Process process = new ProcessBuilder("node", "-e", source).redirectErrorStream(true).start();
        boolean done=process.waitFor(20, TimeUnit.SECONDS);
        if(!done)process.destroyForcibly();
        assertTrue("Native preference test timed out",done);
        assertEquals(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8),0,process.exitValue());
    }
}
