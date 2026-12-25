"""Mede se os alarmes do aplicativo sobrevivem a um fechamento a forca. So dados inventados, nenhum contato."""
import os, re, subprocess, sys, time
os.makedirs('saida',exist_ok=True); ADB=[os.environ['ANDROID_HOME']+'/platform-tools/adb','-s','emulator-5580']; P='com.salaoemdia.app'
APK=sys.argv[1]; VEZES=int(sys.argv[2]); T0=time.time()
VIGIA,ATUAL='ROBOT_WATCHDOG_TICK','UPDATE_CHECK_TICK'
def a(*x,t=120):
    try: r=subprocess.run(ADB+list(x),capture_output=True,timeout=t)
    except subprocess.TimeoutExpired: return ''
    return (r.stdout+r.stderr).decode('utf-8','replace').replace('\r','')
def sh(c,t=60): return a('shell',c,t=t).strip()
def diz(m): print(f'[{time.time()-T0:6.0f}s] {m}',flush=True)
def abre(): sh(f'monkey -p {P} -c android.intent.category.LAUNCHER 1')
N=0
def alarmes(rotulo):
    global N; N+=1; d=sh('dumpsys alarm'); open(f'saida/{N:03d}.txt','w').write(d)
    tags=re.findall(r'Alarm\{\w+ type \d+[^}]*'+re.escape(P)+r'\}\s*\n\s*tag=(\S+)',d)
    r={'vigia':sum(VIGIA in t for t in tags),'atualizacao':sum(ATUAL in t for t in tags)}
    marcado=re.search(r'watchdog_next_tick_at" value="(\d+)"',sh(f'cat /data/data/{P}/shared_prefs/robot_watch.xml'))
    falta=round((int(marcado[1])-int(sh('date +%s'))*1000)/1000) if marcado else None
    diz(f'{rotulo}: vigia={r["vigia"]} atualizacao={r["atualizacao"]} processo={sh("pidof "+P) or "-"} vigia guardado para daqui a {falta}s'); return r
subprocess.run(ADB+['wait-for-device'],timeout=300)
for _ in range(150):
    if sh('getprop sys.boot_completed')=='1': break
    time.sleep(3)
diz('Android '+sh('getprop ro.build.version.release')+' api '+sh('getprop ro.build.version.sdk'))
a('root'); time.sleep(4); subprocess.run(ADB+['wait-for-device'],timeout=60); time.sleep(8)
diz('instalar: '+a('install',APK,t=300).strip()[-40:]); abre(); time.sleep(20)
r=alarmes('primeira abertura'); prep=r['atualizacao']==1
F=f'/data/data/{P}/shared_prefs/messaging_safety.xml'
sh(f'am force-stop {P}'); time.sleep(2); u=sh(f'stat -c %u /data/data/{P}')
sh(f"mkdir -p /data/data/{P}/shared_prefs"); open('m.xml','w').write("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <boolean name=\"operational\" value=\"true\" />\n    <boolean name=\"paused\" value=\"true\" />\n</map>\n")
a('push','m.xml',F); sh(f'chown {u}:{u} {F}; chmod 660 {F}; restorecon {F}')
diz('ouvinte liberado: '+sh(f'cmd notification allow_listener {P}/com.barberflow.app.messaging.WhatsAppNotificationService')); placar=[]
def prepara():
    """Reinstalar por cima faz o aplicativo marcar os dois alarmes de novo."""
    a('install','-r',APK,t=300); time.sleep(8); abre(); time.sleep(15)
for v in range(1,VEZES+1):
    prepara(); antes=alarmes(f'vez {v} antes')
    if antes!={'vigia':1,'atualizacao':1}: diz(f'NAO VALE vez {v}: preparo sem os dois alarmes'); continue
    if v%3==0: sh('input keyevent 3'); time.sleep(3); sh(f'kill -9 $(pidof {P})'); modo='morte comum'
    else: sh(f'am force-stop {P}'); modo='fechado a forca'
    time.sleep(1); alarmes(f'vez {v} logo depois ({modo})'); time.sleep(12); sem=alarmes(f'vez {v} 13 s depois, SEM abrir ({modo})')
    abre(); time.sleep(20); dep=alarmes(f'vez {v} depois de abrir ({modo})')
    placar.append((modo,dep['vigia'],dep['atualizacao'],sem['vigia']))
    if v==VEZES and modo!='morte comum':
        sh('settings put global auto_time 0'); agora=int(sh('date +%s'))+25*60
        sh(f'date @{agora}'); sh('input keyevent 3'); time.sleep(3); abre(); time.sleep(15); alarmes('25 min depois, voltando ao aplicativo')
for modo in ('fechado a forca','morte comum'):
    x=[p for p in placar if p[0]==modo]
    print(f'PLACAR {modo}: {len(x)} vezes; vigia de volta {sum(p[1]>0 for p in x)}; atualizacao de volta {sum(p[2]>0 for p in x)}; vigia de volta SEM abrir {sum(p[3]>0 for p in x)}',flush=True)
print('QUEDAS',sh('logcat -b crash -d | grep -c "Process: '+P+'"'))
if not prep or not placar: print('ERRADO: preparo'); sys.exit(1)
