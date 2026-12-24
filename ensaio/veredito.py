"""Le os registros de cada caso e decide. Sai vermelho se faltar linha do log, se o caso nao rodou inteiro,
se um aviso sumir da bandeja ou se o som nao for o esperado para o alvo (controle ou conserto)."""
import glob
import re
import sys

alvo, pasta = sys.argv[1], sys.argv[2]
MOTIVOS = {0: 'nenhum', 32: 'sem som', 64: 'atualizacao calada', 512: 'nao perturbe', 1024: 'so o resumo toca',
           2048: 'marcado mudo (FLAG_SILENT)', 4096: 'avisos demais', 8192: 'outro toque insistente', 32768: 'descanso'}
PASSOS = {1: ['horario-a', 'cliente'], 2: ['horario-a', 'robo-parou'], 3: ['horario-a', 'horario-b', 'cliente'],
          4: ['horario-a', 'cliente-mudo'], 5: ['horario-a', 'cliente']}
erros = []


def esperado(caso, passo, nome):
    """True = tem de tocar, False = tem de sair mudo, None = so medir."""
    if nome == 'cliente-mudo':
        return False
    if alvo == 'conserto':
        return True
    if caso == 5:
        return None
    return passo == 1


def linhas(arquivo):
    try:
        return open(arquivo, encoding='utf-8', errors='replace').read().splitlines()
    except FileNotFoundError:
        return []


tabela = []
for caso, nomes in PASSOS.items():
    marcas = linhas(f'{pasta}/caso{caso}-marcas.log')
    eventos = linhas(f'{pasta}/caso{caso}-eventos.log')
    instr = '\n'.join(linhas(f'{pasta}/caso{caso}-instr.log'))
    print(f'\n######## caso {caso} ({alvo})')
    if 'OK (1 test)' not in instr:
        erros.append(f'caso {caso}: o teste no aparelho nao terminou com OK')
    for m in marcas:
        if 'SOMENSAIO' in m:
            print('  ' + m.split('SOMENSAIO:', 1)[1].strip())
    print('  -- registro de eventos do Android')
    for e in eventos:
        if 'com.salaoemdia.app' in e:
            print('  ' + e.strip())

    postas = [re.search(r'POSTA passo=(\d+) nome=(\S+) chave=(\S+)', m) for m in marcas]
    postas = [(int(p[1]), p[2], p[3]) for p in postas if p]
    if [p[1] for p in postas] != nomes:
        erros.append(f'caso {caso}: passos {[p[1] for p in postas]} em vez de {nomes}')
    for passo, nome, chave in postas:
        alertas = [e for e in eventos if 'notification_alert' in e and chave in e]
        if not alertas:
            erros.append(f'caso {caso} passo {passo} ({nome}): FALTA a linha notification_alert')
            continue
        campos = re.search(r'\[(.*)\]', alertas[0])[1].split(',')
        buzz, beep, _blink, polidez, motivo = (int(x) for x in campos[-5:])
        estado = {0: 'normal', 1: 'abaixado', 2: 'mudo'}.get(polidez, polidez)
        quer = esperado(caso, passo, nome)
        tocou = beep == 1
        if quer is not None and tocou != quer:
            erros.append(f'caso {caso} passo {passo} ({nome}): tocou={tocou}, esperado {quer} (motivo {motivo})')
        if len(alertas) > 1:
            print(f'  atencao: {nome} tem {len(alertas)} linhas notification_alert; vale a primeira')
        tabela.append((caso, passo, nome, 'sim' if tocou else 'nao', estado, f'{motivo} {MOTIVOS.get(motivo, "?")}',
                       {True: 'tocar', False: 'mudo', None: 'medir'}[quer], alertas[0].split('notification_alert:', 1)[1].strip()))
        # Na bandeja 5 s depois deste aviso: ele e todos os anteriores do caso.
        foto = [m for m in marcas if re.search(rf'BANDEJA passo={passo} ', m)]
        for outro_passo, outro_nome, outra in postas:
            if outro_passo > passo:
                continue
            _, ident, tag, _ = outra.split('|')
            if not any(f' id={ident} tag={tag} ' in m for m in foto):
                erros.append(f'caso {caso}: {outro_nome} SUMIU da bandeja depois do passo {passo}')
        if not glob.glob(f'{pasta}/caso{caso}-dumpsys-passo{passo}.txt'):
            erros.append(f'caso {caso} passo {passo}: sem leitura do dumpsys')
    if caso == 5:
        fixos = [m for m in marcas if 'BANDEJA' in m and ' id=7102 ' in m]
        if len(fixos) < 3 or not all('primeiroPlano=true' in m for m in fixos):
            erros.append(f'caso 5: o aviso fixo nao ficou na bandeja em primeiro plano ({len(fixos)} fotos)')
        barulho = [e for e in eventos if 'notification_alert' in e and '|7102|' in e
                   and re.search(r'\[.*\|\d+,(1,\d|\d,1),', e)]
        if barulho:
            erros.append(f'caso 5: o aviso fixo fez barulho: {barulho[0]}')
        print(f'  aviso fixo: {len(fixos)} fotos na bandeja, {len(barulho)} linhas com som ou vibracao')

print(f'\n======== RESUMO {alvo}')
print('caso | passo | aviso | tocou | estado | motivo | esperado')
for t in tabela:
    print(' | '.join(str(x) for x in t[:7]))
for t in tabela:
    print(f'caso {t[0]} passo {t[1]} notification_alert: {t[7]}')
if erros:
    print('\nREPROVADO:')
    for e in erros:
        print('  - ' + e)
    sys.exit(1)
print('\nAPROVADO')
