@echo off
set JAVA_HOME=C:\Program Files\Android\Android Studio\jbr
cd /d C:\CallRadar
echo OWNER_START > _own157g.log
rem [2026-12-13] unit tests must pass before building
call C:\CallRadar\_ut.bat
if errorlevel 1 (echo TESTS_FAILED - see _ut.log >> _own157g.log & exit /b 1)
cd /d C:\CallRadar
set GRADLE_USER_HOME=
set TEMP=%USERPROFILE%\AppData\Local\Temp
set TMP=%TEMP%
echo TESTS_OK >> _own157g.log
call gradlew.bat --no-daemon -PownerBuild=true :app:assembleOnestoreRelease >> _own157g.log 2>&1
if errorlevel 1 (echo OWNER_FAILED >> _own157g.log & exit /b 1)
copy /Y app\build\outputs\apk\onestore\release\app-onestore-release.apk _releases\owner\callradar-owner-157g.apk >> _own157g.log
copy /Y app\build\outputs\mapping\onestoreRelease\mapping.txt _releases\owner\mapping-owner-157g.txt >> _own157g.log
echo ALL_DONE >> _own157g.log
