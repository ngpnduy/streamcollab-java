@echo off
rem Starts the server with the encrypted reliable UDP adapter (Windows cmd).
rem Requires (once): scripts\gen-dev-certs.cmd, scripts\create-demo-accounts.cmd, config\local-server.properties
rem   set STREAMCOLLAB_KEYSTORE_PASSWORD=<pw>
rem   scripts\run-server.cmd [config\local-server.properties]
setlocal
set CONFIG=%~1
if "%CONFIG%"=="" set CONFIG=config\local-server.properties
if not exist "%CONFIG%" (
  echo Missing %CONFIG% - copy config\server.example.properties to it first.
  exit /b 2
)
rem Compile and resolve the runtime classpath (target\classes + Jackson for the shared UDP codec).
call mvn -q compile dependency:build-classpath -Dmdep.outputFile=target\runtime-classpath.txt -Dmdep.includeScope=runtime || exit /b 1
set /p DEPS=<target\runtime-classpath.txt
java -cp "target\classes;%DEPS%" org.streamcollab.server.app.ServerMain --config "%CONFIG%"
endlocal
