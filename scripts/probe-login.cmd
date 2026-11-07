@echo off
rem TLS handshake + login check against a running server (no Client Agent needed).
rem   scripts\probe-login.cmd alice [--logout]       password: prompt or STREAMCOLLAB_PROBE_PASSWORD
if "%~1"=="" (
  echo user id required
  exit /b 2
)
set HOST=%STREAMCOLLAB_HOST%
if "%HOST%"=="" set HOST=localhost
set PORT=%STREAMCOLLAB_PORT%
if "%PORT%"=="" set PORT=9000
java -cp target\classes org.streamcollab.server.app.ControlProbe --host %HOST% --port %PORT% --truststore config\certs\client-truststore.p12 --user %*
