@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul

rem ==========================================================================
rem  SALAO EM DIA - Gerador de Codigo de Ativacao (so o dono usa)
rem  Duplo clique, cole o codigo do aparelho que o cliente mandou, e pronto:
rem  o codigo de ativacao fica copiado, e so colar no WhatsApp do cliente.
rem  Antes ele pergunta o tipo: 1 - Permanente (venda), 2 - Teste gratis (7 dias),
rem  3 - Mensal (1 mes), 4 - Trimestral (3 meses) ou 5 - Semestral (6 meses).
rem  Nos planos 3, 4 e 5 ele consulta o registro antes: se o aparelho ja tem plano
rem  valido, pergunta se o novo codigo soma (S) ou conta de hoje (N).
rem  (Texto sem acento de proposito: o cmd do Windows se atrapalha com acento
rem   dentro de arquivo .bat. Os acentos do nome do cliente funcionam.)
rem ==========================================================================

set "ROOT=%~dp0"
set "VAULT=%USERPROFILE%\Documents\SalaoEmDia-Licencas"
set "TOOL_HOME=%VAULT%\bin"
set "TOOL_LIB=%TOOL_HOME%\lib"
set "JBR_HOME=C:\Program Files\Android\Android Studio\jbr"

rem ---- 1. Achar o Java: JAVA_HOME, depois o do Android Studio, depois o PATH ----
set "JAVA_EXE="
if not defined JAVA_HOME goto :java_jbr
set "JAVA_HOME=%JAVA_HOME:"=%"
if not defined JAVA_HOME goto :java_jbr
if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if defined JAVA_EXE goto :java_ok

:java_jbr
if not exist "%JBR_HOME%\bin\java.exe" goto :java_path
set "JAVA_HOME=%JBR_HOME%"
set "JAVA_EXE=%JBR_HOME%\bin\java.exe"
goto :java_ok

:java_path
where java >nul 2>&1
if errorlevel 1 goto :java_missing
set "JAVA_HOME="
set "JAVA_EXE=java"
goto :java_ok

:java_missing
echo.
echo Nao encontrei o Java neste computador.
echo Ele costuma vir junto com o Android Studio, em:
echo   %JBR_HOME%
echo Instale ou repare o Android Studio e abra este arquivo de novo.
echo.
pause
exit /b 1

:java_ok

rem ---- 2. Instalar a ferramenta em SalaoEmDia-Licencas\bin; se o projeto tiver codigo mais novo ou versao diferente, reconstruir e atualizar ----
set "REPO_TOOL=%ROOT%license-tool\build\install\license-tool"
if not exist "%TOOL_LIB%\license-tool.jar" goto :tool_first
if not exist "%ROOT%gradlew.bat" goto :tool_check_dist
if not exist "%REPO_TOOL%\lib\license-tool.jar" goto :tool_rebuild
set "SED_ROOT=%ROOT%"
set "SED_REPO_JAR=%REPO_TOOL%\lib\license-tool.jar"
set "PS_EXE=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
if not exist "%PS_EXE%" set "PS_EXE=powershell"
"%PS_EXE%" -NoProfile -NonInteractive -Command "$ErrorActionPreference='Stop'; $jar = (Get-Item -LiteralPath $env:SED_REPO_JAR).LastWriteTimeUtc; $targets = @('license-tool\src\main','license-tool\build.gradle.kts','licensing-core\src\main','licensing-core\build.gradle.kts'); foreach ($rel in $targets) { $p = Join-Path $env:SED_ROOT $rel; if (Test-Path -LiteralPath $p) { $it = Get-Item -LiteralPath $p; if ($it.PSIsContainer) { $newer = Get-ChildItem -LiteralPath $p -Recurse -File | Where-Object { $_.LastWriteTimeUtc -gt $jar } | Select-Object -First 1; if ($newer) { exit 10 } } elseif ($it.LastWriteTimeUtc -gt $jar) { exit 10 } } }; exit 0" >nul 2>&1
if errorlevel 1 goto :tool_rebuild

:tool_check_dist
rem Sem build no projeto (modo standalone): usa a que ja esta instalada.
if not exist "%REPO_TOOL%\lib\license-tool.jar" goto :tool_ok
fc /b "%REPO_TOOL%\lib\license-tool.jar" "%TOOL_LIB%\license-tool.jar" >nul 2>&1
if errorlevel 1 goto :tool_update
if not exist "%REPO_TOOL%\lib\licensing-core.jar" goto :tool_check_core_stale
fc /b "%REPO_TOOL%\lib\licensing-core.jar" "%TOOL_LIB%\licensing-core.jar" >nul 2>&1
if errorlevel 1 goto :tool_update
goto :tool_ok

:tool_check_core_stale
if exist "%TOOL_LIB%\licensing-core.jar" goto :tool_update
goto :tool_ok

:tool_rebuild
echo Reconstruindo a ferramenta a partir do projeto. Aguarde...
goto :tool_build

:tool_update
echo Atualizando a ferramenta para a versao do projeto...
if not exist "%REPO_TOOL%\lib\license-tool.jar" goto :tool_fail
if exist "%TOOL_LIB%" rmdir /s /q "%TOOL_LIB%" >nul 2>&1
if exist "%TOOL_LIB%" goto :tool_fail
xcopy "%REPO_TOOL%" "%TOOL_HOME%" /E /I /Y /Q >nul
if errorlevel 1 goto :tool_fail
if not exist "%TOOL_LIB%\license-tool.jar" goto :tool_fail
goto :tool_ok

:tool_first
echo Preparando a ferramenta pela primeira vez. Isso demora um pouco, aguarde...
if exist "%ROOT%gradlew.bat" goto :tool_build
echo.
echo Nao achei o gradlew.bat ao lado deste arquivo. Abra este arquivo a partir da pasta do projeto salao-em-dia.
echo.
pause
exit /b 1

:tool_build
if not defined ANDROID_HOME if exist "%LOCALAPPDATA%\Android\Sdk" set "ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk"
pushd "%ROOT%" || goto :tool_fail
call ".\gradlew.bat" --no-daemon -q :license-tool:installDist
set "BUILD_EXIT=%ERRORLEVEL%"
popd
if not "%BUILD_EXIT%"=="0" goto :tool_fail
if not exist "%REPO_TOOL%\lib\license-tool.jar" goto :tool_fail
if exist "%TOOL_LIB%" rmdir /s /q "%TOOL_LIB%" >nul 2>&1
if exist "%TOOL_LIB%" goto :tool_fail
xcopy "%REPO_TOOL%" "%TOOL_HOME%" /E /I /Y /Q >nul
if errorlevel 1 goto :tool_fail
if not exist "%TOOL_LIB%\license-tool.jar" goto :tool_fail
goto :tool_ok

:tool_fail
echo.
echo Nao consegui preparar a ferramenta de ativacao. Chame o programador e mostre esta tela.
echo.
pause
exit /b 1

:tool_ok

rem ---- 3. Perguntar o tipo, o codigo do aparelho e o nome do cliente ----
echo ==================================================
echo   SALAO EM DIA - Gerador de Codigo de Ativacao
echo ==================================================
echo.
echo Que tipo de codigo voce quer gerar?
echo   1 - Permanente (venda)
echo   2 - Teste gratis (7 dias)
echo   3 - Mensal (1 mes)
echo   4 - Trimestral (3 meses)
echo   5 - Semestral (6 meses)
echo.

rem Sem opcao padrao: Enter vazio ou qualquer outra resposta pergunta de novo.
set "TIPO_TRIES=0"
:ask_type
set "TIPO="
set /p "TIPO=Digite 1, 2, 3, 4 ou 5 e aperte Enter: "
if not defined TIPO goto :ask_type_again
set "TIPO=%TIPO:"=%"
if not defined TIPO goto :ask_type_again
set "TIPO=%TIPO: =%"
if not defined TIPO goto :ask_type_again
if "%TIPO%"=="1" goto :type_permanent
if "%TIPO%"=="2" goto :type_trial
if "%TIPO%"=="3" goto :type_monthly
if "%TIPO%"=="4" goto :type_quarterly
if "%TIPO%"=="5" goto :type_semiannual

:ask_type_again
set /a TIPO_TRIES+=1
if %TIPO_TRIES% GEQ 30 goto :ask_type_giveup
echo.
echo Nao entendi. Digite so o numero 1, 2, 3, 4 ou 5 e aperte Enter.
echo.
goto :ask_type

:ask_type_giveup
echo.
echo Nenhuma opcao valida foi escolhida. Nenhum codigo foi gerado.
echo.
pause
exit /b 2

:type_permanent
set "MODE=permanent"
set "MESES="
set "PLAN_LABEL=de ativacao"
goto :ask_device

:type_trial
set "MODE=trial"
set "MESES="
set "PLAN_LABEL=de TESTE GRATIS"
goto :ask_device

:type_monthly
set "MODE=paid"
set "MESES=1"
set "PLAN_LABEL=MENSAL (1 mes)"
goto :ask_device

:type_quarterly
set "MODE=paid"
set "MESES=3"
set "PLAN_LABEL=TRIMESTRAL (3 meses)"
goto :ask_device

:type_semiannual
set "MODE=paid"
set "MESES=6"
set "PLAN_LABEL=SEMESTRAL (6 meses)"

:ask_device
echo.
set "DEVICE_CODE="
set /p "DEVICE_CODE=Cole aqui o codigo do aparelho que o cliente mandou e aperte Enter: "
if not defined DEVICE_CODE goto :invalid_code
set "DEVICE_CODE=%DEVICE_CODE:"=%"
if not defined DEVICE_CODE goto :invalid_code
set "DEVICE_CODE=%DEVICE_CODE:\=%"
if not defined DEVICE_CODE goto :invalid_code
if "%DEVICE_CODE:~0,1%"=="-" goto :invalid_code_flag

set "CLIENTE="
set /p "CLIENTE=Nome do cliente (opcional, pode so apertar Enter): "
if defined CLIENTE set "CLIENTE=%CLIENTE:"=%"
if defined CLIENTE set "CLIENTE=%CLIENTE:\=%"
goto :run_tool

:invalid_code
echo.
echo Nao recebi nenhum codigo. Peca para o cliente copiar de novo em Instalacao ^> Ativacao no app.
echo.
pause
exit /b 2

:invalid_code_flag
echo.
echo Codigo do aparelho invalido. Peca para o cliente copiar de novo em Instalacao ^> Ativacao no app.
echo.
pause
exit /b 2

rem ---- 4. Gerar. A saida (so o codigo de ativacao) vai para um arquivo temporario ----
:run_tool
set "OUT_FILE=%TEMP%\sed-ativacao-%RANDOM%-%RANDOM%.tmp"
echo.
if "%MODE%"=="trial" goto :run_trial
if "%MODE%"=="paid" goto :run_paid
if defined CLIENTE goto :run_with_client
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%TOOL_LIB%\*" com.barberflow.licensetool.MainKt gerar -- "%DEVICE_CODE%" > "%OUT_FILE%"
set "TOOL_EXIT=%ERRORLEVEL%"
goto :run_done

:run_with_client
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%TOOL_LIB%\*" com.barberflow.licensetool.MainKt gerar --cliente="%CLIENTE%" -- "%DEVICE_CODE%" > "%OUT_FILE%"
set "TOOL_EXIT=%ERRORLEVEL%"
goto :run_done

rem Teste gratis: a ferramenta escreve avisos (vencimento, teste repetido) no canal de erro, que aparece
rem aqui na tela; so o codigo vai para o arquivo temporario e para a area de transferencia.
:run_trial
if defined CLIENTE goto :run_trial_with_client
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%TOOL_LIB%\*" com.barberflow.licensetool.MainKt gerar --teste -- "%DEVICE_CODE%" > "%OUT_FILE%"
set "TOOL_EXIT=%ERRORLEVEL%"
goto :run_done

:run_trial_with_client
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%TOOL_LIB%\*" com.barberflow.licensetool.MainKt gerar --teste --cliente="%CLIENTE%" -- "%DEVICE_CODE%" > "%OUT_FILE%"
set "TOOL_EXIT=%ERRORLEVEL%"
goto :run_done

rem Plano pago com prazo (3, 4 e 5): antes de gerar, --consultar le o registro (sem gravar nada) e diz ate quando o
rem aparelho ja tem plano valido (ATE=) e ate quando iria o novo codigo somando (NOVO=). Se o registro nao puder ser
rem lido (Excel aberto), a ferramenta recusa e nada e gerado. Se ja ha plano valido, pergunta S/N:
rem S gera somando; N gera com --do-zero (conta de hoje); outra resposta pergunta de novo (ate 30 vezes).
:run_paid
set "CONSULT_FILE=%TEMP%\af-consulta-%RANDOM%-%RANDOM%.tmp"
set "DO_ZERO_FLAG="
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%TOOL_LIB%\*" com.barberflow.licensetool.MainKt gerar --meses "%MESES%" --consultar -- "%DEVICE_CODE%" > "%CONSULT_FILE%"
set "TOOL_EXIT=%ERRORLEVEL%"
if not "%TOOL_EXIT%"=="0" goto :consult_error

set "PAID_ATE="
set "PAID_NOVO="
for /f "usebackq tokens=1,* delims==" %%A in ("%CONSULT_FILE%") do (
    if "%%A"=="ATE" set "PAID_ATE=%%B"
    if "%%A"=="NOVO" set "PAID_NOVO=%%B"
)
if exist "%CONSULT_FILE%" del /f /q "%CONSULT_FILE%" >nul 2>&1
if not defined PAID_NOVO goto :consult_error_plain
if not defined PAID_ATE goto :run_paid_generate

echo Este aparelho ja tem plano ate %PAID_ATE%. O novo codigo soma e vai ate %PAID_NOVO%. Confirma? (S/N)
set "SOMA_TRIES=0"
:ask_soma
set "RESP="
set /p "RESP=Digite S ou N e aperte Enter: "
if not defined RESP goto :ask_soma_again
set "RESP=%RESP:"=%"
if not defined RESP goto :ask_soma_again
set "RESP=%RESP: =%"
if not defined RESP goto :ask_soma_again
if /i "%RESP%"=="S" goto :run_paid_generate
if /i "%RESP%"=="N" goto :soma_no

:ask_soma_again
set /a SOMA_TRIES+=1
if %SOMA_TRIES% GEQ 30 goto :ask_soma_giveup
echo.
echo Nao entendi. Digite S para somar (ate %PAID_NOVO%) ou N para contar de hoje e aperte Enter.
echo.
goto :ask_soma

:ask_soma_giveup
echo.
echo Nenhuma opcao valida foi escolhida. Nenhum codigo foi gerado.
echo.
pause
exit /b 2

:soma_no
set "DO_ZERO_FLAG=--do-zero"

:run_paid_generate
if defined CLIENTE goto :run_paid_with_client
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%TOOL_LIB%\*" com.barberflow.licensetool.MainKt gerar --meses "%MESES%" %DO_ZERO_FLAG% -- "%DEVICE_CODE%" > "%OUT_FILE%"
set "TOOL_EXIT=%ERRORLEVEL%"
goto :run_done

:run_paid_with_client
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%TOOL_LIB%\*" com.barberflow.licensetool.MainKt gerar --meses "%MESES%" %DO_ZERO_FLAG% --cliente="%CLIENTE%" -- "%DEVICE_CODE%" > "%OUT_FILE%"
set "TOOL_EXIT=%ERRORLEVEL%"
goto :run_done

:consult_error_plain
set "TOOL_EXIT=1"
goto :tool_error

:consult_error
if exist "%CONSULT_FILE%" del /f /q "%CONSULT_FILE%" >nul 2>&1
goto :tool_error

:run_done
if not "%TOOL_EXIT%"=="0" goto :tool_error

rem ---- 5. Copiar para a area de transferencia, sem quebra de linha no final ----
set "SED_OUT=%OUT_FILE%"
powershell -NoProfile -Command "Set-Clipboard -Value ((Get-Content -LiteralPath $env:SED_OUT -Raw).Trim())" >nul 2>&1
if errorlevel 1 goto :clip_fail

if exist "%OUT_FILE%" del /f /q "%OUT_FILE%" >nul 2>&1
echo.
echo ==================================================
echo   PRONTO! O codigo %PLAN_LABEL% foi COPIADO.
echo   Agora e so abrir o WhatsApp do cliente e colar
echo   (segure Ctrl e aperte V) e enviar.
echo ==================================================
echo.
if "%MODE%"=="trial" echo ATENCAO: o cliente precisa do app na versao 0.5.17 ou mais nova.
if "%MODE%"=="trial" echo Em versao mais antiga o codigo de teste e recusado.
if "%MODE%"=="trial" echo.
if "%MODE%"=="paid" echo ATENCAO: o cliente precisa do app na versao 0.5.19 ou mais nova.
if "%MODE%"=="paid" echo Em versao mais antiga o codigo de plano com prazo e recusado.
if "%MODE%"=="paid" echo.
setlocal EnableDelayedExpansion
echo Fica anotado em: !VAULT!\registro.csv
endlocal
echo.
pause
exit /b 0

:clip_fail
echo Nao consegui copiar sozinho. Selecione e copie o codigo abaixo (ele e longo, copie tudo):
echo.
type "%OUT_FILE%"
echo.
if exist "%OUT_FILE%" del /f /q "%OUT_FILE%" >nul 2>&1
if "%MODE%"=="trial" echo ATENCAO: o cliente precisa do app na versao 0.5.17 ou mais nova.
if "%MODE%"=="trial" echo Em versao mais antiga o codigo de teste e recusado.
if "%MODE%"=="trial" echo.
if "%MODE%"=="paid" echo ATENCAO: o cliente precisa do app na versao 0.5.19 ou mais nova.
if "%MODE%"=="paid" echo Em versao mais antiga o codigo de plano com prazo e recusado.
if "%MODE%"=="paid" echo.
setlocal EnableDelayedExpansion
echo Fica anotado em: !VAULT!\registro.csv
endlocal
echo.
pause
exit /b 0

:tool_error
if exist "%OUT_FILE%" del /f /q "%OUT_FILE%" >nul 2>&1
echo.
echo Nenhum codigo de ativacao foi gerado. Leia a mensagem acima.
echo.
pause
exit /b %TOOL_EXIT%
