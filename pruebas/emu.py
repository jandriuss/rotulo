import subprocess,time,json,re,os,sys,urllib.request,xml.etree.ElementTree as ET
import websocket
P='co.rotulo.app'; OUT='pruebas/res-'+sys.argv[1]; os.makedirs(OUT,exist_ok=True); log=open(OUT+'/log.txt','w'); n=[0]
def say(*a):
    s=' '.join(str(x) for x in a); print(s,flush=True); log.write(s+'\n'); log.flush()
def adb(*a,t=60): return subprocess.run(['adb',*a],capture_output=True,text=True,timeout=t).stdout
def sh(c,t=60): return adb('shell',c,t=t)
def shot(name): n[0]+=1; open(f'{OUT}/{n[0]:02d}-{name}.png','wb').write(subprocess.run(['adb','exec-out','screencap','-p'],capture_output=True).stdout)
def nodes():
    for _ in range(4):
        sh('uiautomator dump /data/local/tmp/u.xml'); x=sh('cat /data/local/tmp/u.xml')
        try: return [e.attrib for e in ET.fromstring(x[x.index('<'):]).iter('node')]
        except Exception: time.sleep(1)
    return []
def find(rx,tries=12,cls=None):
    for _ in range(tries):
        for a in nodes():
            if (re.search(rx,a.get('text','')) or re.search(rx,a.get('content-desc',''))) and (not cls or cls in a['class']): return a
        time.sleep(1)
def tapn(a):
    x=list(map(int,re.findall(r'\d+',a['bounds']))); sh(f"input tap {(x[0]+x[2])//2} {(x[1]+x[3])//2}"); time.sleep(1.5)
def tap(rx,**k):
    a=find(rx,**k)
    if not a: shot('NO-'+re.sub(r'\W+','_',rx)[:30]); say('NO ENCONTRADO',rx,[x['text'] for x in nodes() if x.get('text')][:40]); raise SystemExit(1)
    tapn(a); return a
def texts(): return [a['text'] for a in nodes() if a.get('text')]
class Page:
    def __init__(s):
        for _ in range(20):
            pid=sh('pidof '+P).strip()
            if pid:
                adb('forward','tcp:9333',f'localabstract:webview_devtools_remote_{pid}')
                try:
                    j=json.load(urllib.request.urlopen('http://127.0.0.1:9333/json',timeout=5)); s.ws=websocket.create_connection(j[0]['webSocketDebuggerUrl'],timeout=60,suppress_origin=True); s.i=0; return
                except Exception as e: err=e
            time.sleep(1)
        raise err
    def ev(s,js,gesture=False):
        s.i+=1; s.ws.send(json.dumps({'id':s.i,'method':'Runtime.evaluate','params':{'expression':js,'awaitPromise':True,'returnByValue':True,'userGesture':gesture}}))
        while True:
            m=json.loads(s.ws.recv())
            if m.get('id')==s.i: r=m['result']; return r['result'].get('value') if 'exceptionDetails' not in r else 'EXC '+json.dumps(r['exceptionDetails'])[:400]
def wait(pg,js,t=40):
    for _ in range(t*2):
        v=pg.ev(js)
        if v and not str(v).startswith('EXC'): return v
        time.sleep(.5)
    return v
S='window.__rotulo.S'
sh('settings put global window_animation_scale 0;settings put global transition_animation_scale 0;settings put global animator_duration_scale 0')
sh('mkdir -p "/sdcard/.privado" "/sdcard/Sin galeria" "/sdcard/Movies"; touch "/sdcard/Sin galeria/.nomedia"')
adb('push','/tmp/v.mp4','/sdcard/.privado/peli oculta.mp4'); adb('push','/tmp/v.mp4','/sdcard/Movies/normal.mp4'); adb('push','/tmp/v.ts','/sdcard/.privado/otra.ts'); sh('echo nada > /sdcard/.privado/nota.txt')
sh(f'pm grant {P} android.permission.POST_NOTIFICATIONS'); sh(f'am start -W -n {P}/.MainActivity'); time.sleep(6); shot('inicio'); pg=Page()
say('== 1 abrir de carpeta oculta, sin permiso todavía')
tap('^Elegir video$'); shot('dialogo'); say('dialogo',texts()); tap('Todas las carpetas'); shot('explicacion'); say(texts()[:3]); tap('^Dar permiso$'); time.sleep(2); shot('ajustes'); say('ajustes',texts()[:12])
sw=[a for a in nodes() if 'Switch' in a['class'] or a.get('checkable')=='true']; say('interruptores',len(sw)); tapn(sw[0]) if sw else sh(f'appops set {P} MANAGE_EXTERNAL_STORAGE allow'); shot('ajustes2'); say('permiso',sh(f'appops get {P} MANAGE_EXTERNAL_STORAGE').strip()); say('proceso vivo',sh('pidof '+P).strip())
sh('input keyevent BACK'); time.sleep(2); shot('explorador'); say('explorador',texts()); tap(r'^📁\s+\.privado$'); time.sleep(1); shot('oculta'); say('dentro',texts()); tap('peli oculta'); time.sleep(2)
say('abierto',wait(pg,f'{S}.dur>0&&!{S}.loading&&JSON.stringify([{S}.name,{S}.dur,{S}.file.size])'),'tamaño real',sh('stat -c %s "/sdcard/.privado/peli oculta.mp4"').strip()); shot('abierta')
say('audio nativo',pg.ev("(async()=>{const r=await(await fetch('/pcm/open/0/5000')).json();const b=await(await fetch('/pcm/next/16000')).arrayBuffer();await fetch('/pcm/close');return JSON.stringify([r.ok,r.error||'',b.byteLength,RotuloAndroid.nativeAudioFor("+S+".name,"+S+".file.size)])})()"))
say('== 2 guardar .srt junto al video oculto')
def quieto():
    time.sleep(3)
    pg.ev("for(const b of document.querySelectorAll('#subsPanel button'))if(b.textContent.trim()==='Pausar')b.click();0"); say('quieto',wait(pg,f'!{S}.gen.running&&!{S}.imp.running'))
quieto()
leer="(async()=>{const o=[];for(let k=0;k<3;k++){const r=await(await fetch('/pcm/open/'+k*3000+'/12000')).json();const x=await fetch('/pcm/next/32000');const b=await x.arrayBuffer();const v=new Int16Array(b);let m=0;for(const q of v)m=Math.max(m,Math.abs(q));o.push([r.ok,r.startSec,b.byteLength,m,x.headers.get('x-rotulo-end')||'']);await fetch('/pcm/close')}return JSON.stringify(o)})()"
say('audio con la app quieta',pg.ev(leer)); say('registro de la app',pg.ev("document.querySelector('#genLog')&&document.querySelector('#genLog').textContent.split('\\n').filter(x=>/audio|error|falló/i.test(x)).join(' || ')"))
pg.ev(f"window.__rotulo.commit();{S}.subs=[{{id:'a',start:1,end:2,text:'Hola señor ñandú',orig:'x',sy:1}}];window.__rotulo.commit();const q=t=>document.querySelector('[aria-label='+t+'],[title='+t+']');q('Deshacer').click();q('Rehacer').click();0"); time.sleep(1)
say('botón',pg.ev("(()=>{const b=document.querySelector('[data-sa=srtas]');if(!b)return 'no está';b.scrollIntoView({block:'center'});return b.textContent})()")); shot('panel')
def srtas(): pg.ev("document.querySelector('[data-sa=srtas]').click()",True); time.sleep(2)
srtas(); shot('guardar'); say('empieza en',texts()[:3]); tap('^Guardar aquí$'); time.sleep(2); shot('guardado'); say('toast',pg.ev("document.querySelector('#toast').textContent")); say(sh('ls -la /sdcard/.privado; cat "/sdcard/.privado/peli oculta.srt"'))
pg.ev(f"{S}.subs[0].text='Versión dos'"); srtas(); tap('^Guardar aquí$'); shot('ya-existe'); say('ya existe',texts()); tap('(?i)^Reemplazar$'); time.sleep(1); say(sh('cat "/sdcard/.privado/peli oculta.srt"; ls -A /sdcard/.privado'))
srtas(); tap('^Guardar aquí$'); tap('(?i)otro nombre'); time.sleep(1); say(sh('ls -A /sdcard/.privado'))
srtas(); tap('^Nueva carpeta$'); time.sleep(1); shot('nueva'); sh('input text .nueva'); time.sleep(1); tap('(?i)^Crear$'); time.sleep(1); say('en',texts()[:3]); tap('^Guardar aquí$'); time.sleep(1); say(sh('ls -A /sdcard/.privado/.nueva'))
srtas(); sh('input keyevent BACK'); sh('input keyevent BACK'); sh('input keyevent BACK'); time.sleep(1); say('subir hasta cancelar:',pg.ev("document.querySelector('#toast').textContent"),texts()[:2])
say('== 3 mover un video de la Galería a la carpeta oculta')
mk="(()=>{RotuloAndroid.begin(NAME,'video/mp4');RotuloAndroid.append(btoa('x'.repeat(300000)));return window.U=RotuloAndroid.end()})()"
pg.ev("window.R=null;const o=window.__saved;window.__saved=e=>{if(e.progress==null)window.R=e;o(e)};0")
say('en galería',pg.ev(mk.replace('NAME',"'exportado.mp4'")),sh('ls /sdcard/Movies/Rotulo')); pg.ev("RotuloAndroid.moveAs('m1',U)"); time.sleep(2); tap('^Guardar aquí$'); say('resultado',json.dumps(wait(pg,'window.R'))); time.sleep(3)
say('origen',sh('ls -A /sdcard/Movies/Rotulo'),'destino',sh('ls -lA /sdcard/.privado/.nueva /sdcard/.privado | grep exportado')); say('se puede volver a abrir',pg.ev("(async()=>{RotuloAndroid.preparePick(R.uri);return 'ok'})()"))
say('== 4 abrir el .ts oculto y la carpeta sin galería'); pg.ev("document.querySelector('#btnOpen').click()",True); time.sleep(2); tap('Todas las carpetas') if find('Todas las carpetas',3) else say('se entregó directo el preparado:',wait(pg,f'{S}.name')); 
time.sleep(1); say(texts()[:14]); shot('segunda-vez')
if find('otra.ts',2): tap('otra.ts'); time.sleep(3); say('ts',wait(pg,f"/otra/.test({S}.name)&&{S}.dur>0&&!{S}.loading&&JSON.stringify([{S}.name,{S}.dur])",60))
else:
    pg.ev("document.querySelector('#btnOpen').click()",True); time.sleep(2); tap('Todas las carpetas'); shot('recuerda'); say('recuerda la carpeta',texts()[:8])
    if not find('otra.ts',2): sh('input keyevent BACK'); time.sleep(1); say(texts()[:10])
    tap('otra.ts'); time.sleep(3); say('ts',wait(pg,f"/otra/.test({S}.name)&&{S}.dur>0&&!{S}.loading&&JSON.stringify([{S}.name,{S}.dur])",60))
shot('ts'); pg.ev("document.querySelector('#btnOpen').click()",True); time.sleep(2); tap('Todas las carpetas'); sh('input keyevent BACK'); time.sleep(1); say('raíz',texts()); shot('raiz'); 
for _ in range(4): sh('input keyevent BACK'); time.sleep(.6)
say('tras cancelar sigue el video',pg.ev(f'{S}.name'),texts()[:1])
say('== 5 sin permiso: selector de Android'); sh(f'appops set --uid {P} MANAGE_EXTERNAL_STORAGE default'); say('permiso',sh(f'appops get {P} MANAGE_EXTERNAL_STORAGE').strip()); time.sleep(2); sh(f'am force-stop {P}'); sh(f'am start -W -n {P}/.MainActivity'); time.sleep(6); pg=Page()
pg.ev("window.R=null;window.__saved=e=>{if(e.progress==null)window.R=e};RotuloAndroid.saveTextAs('t1','mi peli.srt','hola ñ');0"); time.sleep(2); shot('donde'); say(texts()); tap('^Elegir una carpeta$'); time.sleep(3); shot('selector-android'); say('selector',texts()[:20]); tap('(?i)^(save|guardar)$'); say(json.dumps(wait(pg,'window.R'))); say(sh('find /sdcard/ -name "mi peli*" -exec ls -la {} \\; -exec cat {} \\;'))
pg.ev("window.R=null;"+mk.replace('NAME',"'exportado2.mp4'")); pg.ev("RotuloAndroid.moveAs('m2',U)"); time.sleep(2); tap('^Elegir una carpeta$'); time.sleep(3); tap('(?i)^(save|guardar)$'); say(json.dumps(wait(pg,'window.R'))); time.sleep(2); say(sh('find /sdcard/ -name "exportado2*" -exec ls -la {} \\;'))
pg.ev("window.R=null;RotuloAndroid.saveTextAs('t3','x.srt','x');0"); time.sleep(2); sh('input keyevent BACK'); time.sleep(1); say('cancelar',json.dumps(pg.ev('window.R')))
pg.ev("document.querySelector('#btnOpen').click()",True); time.sleep(2); tap('Galería o archivos'); time.sleep(3); shot('selector-abrir'); say('abrir con Android',texts()[:14]); sh('input keyevent BACK'); time.sleep(1); sh('input keyevent BACK'); time.sleep(1)
say('errores',adb('logcat','-d','-s','AndroidRuntime:E')[-1500:]); say('FIN')
