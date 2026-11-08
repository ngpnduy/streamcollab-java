@echo off
rem Creates a development CA, a server certificate signed by it, and a client truststore (Windows).
rem   set STREAMCOLLAB_KEYSTORE_PASSWORD=<pw>
rem   scripts\gen-dev-certs.cmd [extra-ip]      e.g. scripts\gen-dev-certs.cmd 192.168.1.20
rem Output (Git-ignored): config\certs\{dev-ca.p12,dev-ca.crt,server-keystore.p12,client-truststore.p12}
setlocal
if "%STREAMCOLLAB_KEYSTORE_PASSWORD%"=="" (
  echo Set STREAMCOLLAB_KEYSTORE_PASSWORD first
  exit /b 1
)
set PW=%STREAMCOLLAB_KEYSTORE_PASSWORD%
set TRUST_PW=%STREAMCOLLAB_TRUSTSTORE_PASSWORD%
if "%TRUST_PW%"=="" set TRUST_PW=changeit
set DIR=config\certs
set KT=keytool
if not "%JAVA_HOME%"=="" set KT="%JAVA_HOME%\bin\keytool"
set SAN=dns:localhost,ip:127.0.0.1
if not "%~1"=="" set SAN=%SAN%,ip:%~1

if not exist %DIR% mkdir %DIR%
del /q %DIR%\dev-ca.p12 %DIR%\dev-ca.crt %DIR%\server-keystore.p12 %DIR%\server.csr %DIR%\server.crt %DIR%\client-truststore.p12 2>nul

%KT% -genkeypair -alias devca -keyalg EC -groupname secp256r1 -dname "CN=StreamCollab Dev CA" -ext bc:c -validity 365 -keystore %DIR%\dev-ca.p12 -storetype PKCS12 -storepass %PW% -keypass %PW% || exit /b 1
%KT% -exportcert -rfc -alias devca -keystore %DIR%\dev-ca.p12 -storepass %PW% -file %DIR%\dev-ca.crt || exit /b 1
%KT% -genkeypair -alias server -keyalg EC -groupname secp256r1 -dname "CN=localhost" -validity 365 -keystore %DIR%\server-keystore.p12 -storetype PKCS12 -storepass %PW% -keypass %PW% || exit /b 1
%KT% -certreq -alias server -keystore %DIR%\server-keystore.p12 -storepass %PW% -file %DIR%\server.csr || exit /b 1
%KT% -gencert -rfc -alias devca -keystore %DIR%\dev-ca.p12 -storepass %PW% -validity 365 -infile %DIR%\server.csr -outfile %DIR%\server.crt -ext SAN=%SAN% -ext KU=digitalSignature -ext EKU=serverAuth || exit /b 1
%KT% -importcert -noprompt -alias devca -file %DIR%\dev-ca.crt -keystore %DIR%\server-keystore.p12 -storepass %PW% || exit /b 1
%KT% -importcert -noprompt -alias server -file %DIR%\server.crt -keystore %DIR%\server-keystore.p12 -storepass %PW% || exit /b 1
%KT% -importcert -noprompt -alias devca -file %DIR%\dev-ca.crt -keystore %DIR%\client-truststore.p12 -storetype PKCS12 -storepass %TRUST_PW% || exit /b 1
del /q %DIR%\server.csr 2>nul
echo Created %DIR%\server-keystore.p12 (SAN: %SAN%) and %DIR%\client-truststore.p12
endlocal
