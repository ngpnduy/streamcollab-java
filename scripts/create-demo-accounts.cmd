@echo off
rem Creates config\accounts.properties with alice, bob, carol and user01..user20 (development only).
rem   mvn -q compile
rem   set STREAMCOLLAB_DEMO_PASSWORD=<pw>   (or omit it to be prompted)
rem   scripts\create-demo-accounts.cmd
set COUNT=%~1
if "%COUNT%"=="" set COUNT=20
java -cp target\classes org.streamcollab.server.auth.AccountTool demo config\accounts.properties %COUNT%
