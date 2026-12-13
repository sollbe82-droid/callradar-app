@echo off
set JAVA_HOME=C:\Program Files\Android\Android Studio\jbr
cd /d C:\CallRadar
echo OWNER_START > _own157d.log
rem [2026-12-13] unit tests must pass before building
call C:\CallRadar\_ut.bat
if errorlevel 1 (echo TESTS_FAILED - see _ut.log >> _own157d.log & exit /b 1)
cd /d C:\CallRadar
set GRADLE_USER_HOME=
set TEMP=%USERPROFILE%\AppData\Local\Temp
set TMP=%TEMP%
echo TESTS_OK >> _own157d.log
call gradlew.bat --no-daemon -PownerBuild=true :app:assembleOnestoreRelease >> _own157d.log 2>&1
if errorlevel 1 (echo OWNER_FAILED >> _own157d.log & exit /b 1)
copy /Y app\build\outputs\apk\onestore\release\app-onestore-release.apk _releases\owner\callradar-owner-157d.apk >> _own157d.log
copy /Y app\build\outputs\mapping\onestoreRelease\mapping.txt _releases\owner\mapping-owner-157d.txt >> _own157d.log
echo ALL_DONE >> _own157d.log
