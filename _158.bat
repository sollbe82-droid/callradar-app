@echo off
set JAVA_HOME=C:\Program Files\Android\Android Studio\jbr
cd /d C:\CallRadar
echo STORE_START > _158.log
call C:\CallRadar\_ut.bat
if errorlevel 1 (echo TESTS_FAILED >> _158.log & exit /b 1)
cd /d C:\CallRadar
set GRADLE_USER_HOME=
set TEMP=%USERPROFILE%\AppData\Local\Temp
set TMP=%TEMP%
echo TESTS_OK >> _158.log
call gradlew.bat --no-daemon :app:assembleOnestoreRelease :app:bundlePlayRelease >> _158.log 2>&1
if errorlevel 1 (echo STORE_FAILED >> _158.log & exit /b 1)
copy /Y app\build\outputs\apk\onestore\release\app-onestore-release.apk _releases\v158\app-onestore-release.apk >> _158.log
copy /Y app\build\outputs\mapping\onestoreRelease\mapping.txt _releases\v158\mapping-v158-3.6.3-onestore.txt >> _158.log
copy /Y app\build\outputs\bundle\playRelease\app-play-release.aab _releases\v158\app-play-release.aab >> _158.log
copy /Y app\build\outputs\mapping\playRelease\mapping.txt _releases\v158\mapping-v158-3.6.3-play.txt >> _158.log
echo STORE_DONE >> _158.log
