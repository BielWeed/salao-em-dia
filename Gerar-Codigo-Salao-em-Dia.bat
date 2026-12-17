@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul

rem ==========================================================================
rem  SALAO EM DIA - Gerador de Codigo de Ativacao (so o dono usa)
rem  Duplo clique, cole o codigo do aparelho que o cliente mandou, e pronto:
rem  o codigo de ativacao fica copiado, e so colar no WhatsApp do cliente.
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

rem ---- 2. Instalar a ferramenta em SalaoEmDia-Licencas\bin; se o projeto tiver uma versao diferente, atualizar ----
set "REPO_TOOL=%ROOT%license-tool\build\install\license-tool"
if not exist "%TOOL_LIB%\license-tool.jar" goto :tool_first
rem Sem build no projeto: usa a que ja esta instalada.
if not exist "%REPO_TOOL%\lib\license-tool.jar" goto :tool_ok
fc /b "%REPO_TOOL%\lib\license-tool.jar" "%TOOL_LIB%\license-tool.jar" >nul 2>&1
if errorlevel 1 goto :tool_update
fc /b "%REPO_TOOL%\lib\licensing-core.jar" "%TOOL_LIB%\licensing-core.jar" >nul 2>&1
if errorlevel 1 goto :tool_update
goto :tool_ok

:tool_update
echo Atualizando a ferramenta para a versao do projeto...
xcopy "%REPO_TOOL%" "%TOOL_HOME%" /E /I /Y /Q >nul
if errorlevel 1 goto :tool_fail
goto :tool_ok

:tool_first
echo Preparando a ferramenta pela primeira vez. Isso demora um pouco, aguarde...
if exist "%ROOT%gradlew.bat" goto :tool_build
echo.
echo Nao achei o gradlew.bat ao lado deste arquivo. Abra este arquivo a partir da pasta do projeto salao-app.
echo.
pause
exit /b 1

:tool_build
if not defined ANDROID_HOME if exist "%LOCALAPPDATA%\Android\Sdk" set "ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk"
pushd "%ROOT%"
call "%ROOT%gradlew.bat" --no-daemon -q :license-tool:installDist
set "BUILD_EXIT=%ERRORLEVEL%"
popd
if not "%BUILD_EXIT%"=="0" goto :tool_fail
if not exist "%ROOT%license-tool\build\install\license-tool\lib\license-tool.jar" goto :tool_fail
xcopy "%ROOT%license-tool\build\install\license-tool" "%TOOL_HOME%" /E /I /Y /Q >nul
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

rem ---- 3. Perguntar o codigo do aparelho e o nome do cliente ----
echo ==================================================
echo   SALAO EM DIA - Gerador de Codigo de Ativacao
echo ==================================================
echo.

set "DEVICE_CODE="
set /p "DEVICE_CODE=Cole aqui o codigo do aparelho que o cliente mandou e aperte Enter: "
if not defined DEVICE_CODE goto :invalid_code
set "DEVICE_CODE=%DEVICE_CODE:"=%"
set "DEVICE_CODE=%DEVICE_CODE:\=%"
if not defined DEVICE_CODE goto :invalid_code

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

rem ---- 4. Gerar. A saida (so o codigo de ativacao) vai para um arquivo temporario ----
:run_tool
set "OUT_FILE=%TEMP%\sed-ativacao-%RANDOM%-%RANDOM%.tmp"
echo.
if defined CLIENTE goto :run_with_client
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%TOOL_LIB%\*" com.barberflow.licensetool.MainKt gerar "%DEVICE_CODE%" > "%OUT_FILE%"
set "TOOL_EXIT=%ERRORLEVEL%"
goto :run_done

:run_with_client
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%TOOL_LIB%\*" com.barberflow.licensetool.MainKt gerar "%DEVICE_CODE%" --cliente "%CLIENTE%" > "%OUT_FILE%"
set "TOOL_EXIT=%ERRORLEVEL%"

:run_done
if not "%TOOL_EXIT%"=="0" goto :tool_error

rem ---- 5. Copiar para a area de transferencia, sem quebra de linha no final ----
set "SED_OUT=%OUT_FILE%"
powershell -NoProfile -Command "Set-Clipboard -Value ((Get-Content -LiteralPath $env:SED_OUT -Raw).Trim())" >nul 2>&1
if errorlevel 1 goto :clip_fail

if exist "%OUT_FILE%" del /f /q "%OUT_FILE%" >nul 2>&1
echo ==================================================
echo   PRONTO! O codigo de ativacao foi COPIADO.
echo   Agora e so abrir o WhatsApp do cliente e colar
echo   (segure Ctrl e aperte V) e enviar.
echo ==================================================
echo.
echo Fica anotado em: %VAULT%\registro.csv
echo.
pause
exit /b 0

:clip_fail
echo Nao consegui copiar sozinho. Selecione e copie o codigo abaixo (ele e longo, copie tudo):
echo.
type "%OUT_FILE%"
echo.
if exist "%OUT_FILE%" del /f /q "%OUT_FILE%" >nul 2>&1
echo Fica anotado em: %VAULT%\registro.csv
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
