@echo off
rem Starts the server. Requires: mvn -q compile, scripts\gen-dev-certs.cmd, scripts\create-demo-accounts.cmd
rem   set STREAMCOLLAB_KEYSTORE_PASSWORD=<pw>
rem   scripts\run-server.cmd [config\local-server.properties]
set CONFIG=%~1
if "%CONFIG%"=="" set CONFIG=config\local-server.properties
if not exist "%CONFIG%" (
  echo Missing %CONFIG% - copy config\server.example.properties to it first.
  exit /b 2
)
java -cp target\classes org.streamcollab.server.app.ServerMain --config "%CONFIG%"
